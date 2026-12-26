/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

@file:OptIn(UnsafeDuringIrConstructionAPI::class)
@file:Suppress("DEPRECATION")

package com.kotlinorm.compiler.backend.transformers

import com.kotlinorm.compiler.backend.utils.findAnnotation
import com.kotlinorm.compiler.backend.utils.getAnnotationStringValue
import com.kotlinorm.compiler.fir.projection.ProjectionSymbols
import com.kotlinorm.compiler.utils.CompiledHelper
import com.kotlinorm.compiler.utils.ConstructorSelectClauseClassId
import com.kotlinorm.compiler.utils.EntityNamingSymbols
import com.kotlinorm.compiler.utils.GeneratedContextClassPrefix
import com.kotlinorm.compiler.utils.GeneratedProjectionClassPrefix
import com.kotlinorm.compiler.utils.KTableForConditionFqName
import com.kotlinorm.compiler.utils.KTableForSelectFqName
import com.kotlinorm.compiler.utils.KTableForSortFqName
import com.kotlinorm.compiler.utils.PhysicalSelectionFqName
import com.kotlinorm.compiler.utils.SelectClauseFqName
import com.kotlinorm.compiler.utils.SelectGeneratedProjectionCallableId
import com.kotlinorm.compiler.utils.SelectGroupByFunctionName
import com.kotlinorm.compiler.utils.SelectOrderByDescFunctionName
import com.kotlinorm.compiler.utils.SelectPackageFqName
import com.kotlinorm.compiler.utils.SelectSortingFunctionNames
import com.kotlinorm.compiler.utils.SelectTakeFunctionName
import com.kotlinorm.compiler.utils.SqlOrderingItemFqName
import com.kotlinorm.compiler.utils.SyntaxExprPackageFqName
import com.kotlinorm.compiler.utils.SyntaxSqlExprFqName
import com.kotlinorm.compiler.utils.WhereFunctionName
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irNull
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrGetObjectValue
import org.jetbrains.kotlin.ir.expressions.IrTypeOperator
import org.jetbrains.kotlin.ir.expressions.IrTypeOperatorCall
import org.jetbrains.kotlin.ir.symbols.IrClassSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrSimpleType
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.IrTypeProjection
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.util.isNullable
import org.jetbrains.kotlin.ir.util.kotlinFqName
import org.jetbrains.kotlin.ir.util.properties
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.types.Variance

/**
 * FIR keeps the actual DSL callback for diagnostics and for every unsupported target.
 * In JVM IR consume a single closed recorder only after the receiver's generated types
 * have been linked. The receiver still runs first. Only syntax reaches the initializer.
 */
internal class StaticQueryLowering(private val context: IrPluginContext) {
    val emitter = StaticQueryAstEmitter(context)
    val immediate = ImmediateSelections(context)
    private val projections = StaticProjectionPairLowering(context, emitter)
    private val predicates = StaticPredicateLowering(context, emitter)

    fun finish(file: IrFile) {
        immediate.finish()
        emitter.finish(file)
    }

    fun lowerLiteralLimit(file: IrFile, call: IrCall): IrCall? =
        when (call.symbol.owner.name) {
            SelectSkipFunctionName, SelectTakeFunctionName -> emitter.lowerLiteralLimit(file, call, context)
            else -> null
        }

    fun lower(file: IrFile, call: IrCall): IrExpression? {
        val function = call.symbol.owner
        val name = function.name
        if (name in projectionRecorders) return projections.lower(file, call)
        if (name == SelectGeneratedProjectionCallableId.callableName) return projection(file, call)
        val where = name == WhereFunctionName
        val group = name == SelectGroupByFunctionName
        if (!where && !group && name !in SelectSortingFunctionNames) return null

        val owner = function.parent as? IrClass ?: return null
        if (owner.modality != Modality.FINAL || owner.kotlinFqName !in clauseTypes ||
            function.returnType.classOrNull != owner.symbol || function.typeParameters.isNotEmpty() ||
            function.parameters.firstOrNull()?.kind != IrParameterKind.DispatchReceiver
        ) return null
        val scopeType = when {
            where -> KTableForConditionFqName
            group -> KTableForSelectFqName
            else -> KTableForSortFqName
        }
        val callback = StaticQueryCallback.match(call, scopeType) ?: return null
        if (where && callback.recorder.matches(CompiledHelper.LOGICAL_FILTER, 5)) {
            return predicates.lower(file, call, callback)
        }

        // The member is not generic. Recover the extension's type arguments from the
        // actual receiver, including the projection and its materialized sort context.
        val receiver = call.arguments[0]?.type as? IrSimpleType ?: return null
        if (receiver.classOrNull != owner.symbol || receiver.isNullable()) return null
        val types = receiver.arguments.map {
            val argument = it as? IrTypeProjection ?: return null
            if (argument.variance != Variance.INVARIANT || argument.type.classOrNull == null ||
                argument.type.isNullable()
            ) return null
            argument.type
        }
        val source = types.firstOrNull()?.classOrNull?.owner ?: return null
        if (!source.canResolvePhysicalColumns()) return null
        val expected = if (where || group) types.first() else types.getOrNull(ProjectionSymbols.contextIndex) ?: types.first()
        if (!callback.acceptsRow(expected)) return null
        val input = Inputs(callback.recorder, source)
        val binding = when {
            where -> input.where(callback, context)
            group -> input.group(callback)
            else -> input.order(callback, name == SelectOrderByDescFunctionName)
        }
        val replacement = replace(file, call, types, binding ?: return null) ?: return null
        // Empty IN may evaluate the runtime no-value strategy using the source map.
        if (binding.nodeType == binaryType || binding.id == bindOrder || binding.id == bindGroup) {
            immediate.propagate(replacement)
        }
        return replacement
    }

    /** The callback may still refer to the FIR stub for this very same generated context. */
    private fun StaticQueryCallback.acceptsRow(expected: IrType): Boolean {
        if (row.type == expected) return true
        val id = expected.classFqName ?: return false
        return id.shortName().asString().startsWith(GeneratedContextClassPrefix) &&
            !row.type.isNullable() && row.type.classFqName == id
    }

    private fun projection(file: IrFile, call: IrCall): IrExpression? {
        val function = call.symbol.owner
        if (function.kotlinFqName != SelectGeneratedProjectionCallableId.asSingleFqName() ||
            function.typeParameters.size != ProjectionSymbols.typeCount
        ) return null
        // Exclude KSelectable<S> and database-qualified overloads.
        val receiver = function.parameters.firstOrNull() ?: return null
        if (receiver.kind != IrParameterKind.ExtensionReceiver || receiver.type.classOrNull != null) return null
        val callback = StaticQueryCallback.match(call, KTableForSelectFqName) ?: return null
        val types = call.typeArguments.map { it ?: return null }
        val root = callback.recorder
        val binding = when {
            root.matches(CompiledHelper.PROJECT_NULLARY_FUNCTION, 4) -> {
                val name = root.text(1) ?: return null
                val alias = root.text(2) ?: return null
                if (name !in staticNullaryFunctions || root.text(3)?.startsWith("fir_") != true) return null
                // Blank explicit labels still require ordinary runtime name allocation.
                if (alias.isNotEmpty() && alias.isBlank()) return null
                val selection = StaticQueryAst.NullaryProjection(name, alias, standalone = true)
                Binding(selectExpression, selection, PhysicalSelectionFqName, emptyList())
            }
            root.matches(CompiledHelper.PROJECT_FIELD, 4) -> {
                val source = types.firstOrNull()?.classOrNull?.owner ?: return null
                if (!source.canResolvePhysicalColumns() || callback.row.type != types.first() ||
                    !root.reads(1, callback.row)
                ) return null
                val input = Inputs(root, source)
                if (!input.site(3)) return null
                val name = root.text(2) ?: return null
                val item = StaticQueryAst.Projection(input.column(name) ?: return null, name)
                Binding(SelectGeneratedProjectionCallableId, item, selectItemType, listOf(root.arguments[2]!!), position = 2)
            }
            else -> return null
        }
        return replace(file, call, types, binding)
    }

    /** Resolve the exact extension overload before publishing a field. Missing runtime support retains the recorder. */
    private fun replace(file: IrFile, call: IrCall, types: List<IrType>, binding: Binding): IrCall? {
        val old = call.symbol.owner
        val target = context.referenceFunctions(binding.id).singleOrNull { symbol ->
            val function = symbol.owner
            val parameters = function.parameters
            function.typeParameters.size == types.size &&
                parameters.size == binding.inputs.size + 2 &&
                parameters[0].kind == IrParameterKind.ExtensionReceiver &&
                parameters[0].type.classFqName == old.parameters[0].type.classFqName &&
                parameters[binding.position].type.classFqName == binding.nodeType
        } ?: return null
        val node = emitter.emit(file, call, binding.ast) ?: return null
        val builder = DeclarationIrBuilder(context, call.symbol, call.startOffset, call.endOffset)
        return builder.irCall(target).apply {
            type = if (old.parameters[0].kind == IrParameterKind.DispatchReceiver) call.arguments[0]!!.type else call.type
            for (index in types.indices) typeArguments[index] = types[index]
            arguments[0] = call.arguments[0]
            var next = 0
            for (index in 1 until arguments.size) {
                arguments[index] = if (index == binding.position) node else binding.inputs[next++]
            }
        }
    }

    internal class Binding(
        val id: CallableId,
        val ast: StaticQueryAst,
        val nodeType: FqName,
        val inputs: List<IrExpression>,
        val position: Int = 1
    )

    /** Core validates these candidate names against each live Field, including aliases and runtime naming. */
    internal class Inputs(private val call: IrCall, private val source: IrClass) {
        private val args get() = call.arguments

        /** Only a single source field recorder can be removed without reordering callback effects. */
        fun group(callback: StaticQueryCallback): Binding? {
            if (!call.matches(CompiledHelper.PROJECT_FIELD, 4) || !call.reads(1, callback.row) || !site(3)) return null
            val field = text(2) ?: return null
            val node = StaticQueryAst.Group(column(field) ?: return null)
            return Binding(bindGroup, node, groupType, listOf(args[2]!!))
        }

        fun order(callback: StaticQueryCallback, descending: Boolean): Binding? {
            if (!call.matches(CompiledHelper.SORT_COLUMN, 6) || !call.reads(1, callback.row) ||
                !site(4) || literal(5) != 0x0001_0003L
            ) return null
            val direction = when (text(3)) {
                "asc" -> false
                "desc" -> true
                "" -> descending
                else -> return null
            }
            val column = column(text(2) ?: return null) ?: return null
            return Binding(bindOrder, StaticQueryAst.Order(column, direction), SqlOrderingItemFqName, listOf(args[2]!!))
        }

        fun where(callback: StaticQueryCallback, context: IrPluginContext): Binding? {
            if (call.matches(CompiledHelper.FILTER, 2)) return membership(callback)
            if (args.size < 2 || !site(1)) return null
            return when {
                call.matches(CompiledHelper.FIELD_FILTER, 5) -> {
                    val field = args[3].recordedField(callback.row) ?: return null
                    if (!callback.fixed(args[4])) return null
                    val node = comparison(1, true, field.text(1) ?: return null) ?: return null
                    val builder = DeclarationIrBuilder(context, call.symbol, call.startOffset, call.endOffset)
                    Binding(bindWhere, node, binaryType, listOf(field.arguments[1]!!, args[4]!!, builder.irNull()))
                }
                call.matches(CompiledHelper.COLUMN_FILTER, 7) -> {
                    if (!call.reads(3, callback.row) || !callback.fixed(args[5]) || !scalarSource(args[6])) return null
                    val node = comparison(1, false, text(4) ?: return null) ?: return null
                    Binding(bindWhere, node, binaryType, listOf(args[4]!!, args[5]!!, args[6]!!))
                }
                call.matches(CompiledHelper.COLUMN_PAIR_FILTER, 13) -> {
                    if (!call.reads(3, callback.row) || !site(4) || !site(9) || text(4) == text(9) ||
                        !callback.fixed(args[7]) || !callback.fixed(args[12]) || !scalarSource(args[8])
                    ) return null
                    val connective = connective(2) ?: return null
                    val left = comparison(4, false, text(6) ?: return null) ?: return null
                    val right = comparison(9, false, text(11) ?: return null) ?: return null
                    val node = StaticQueryAst.Pair(left, connective, right)
                    Binding(bindWhere, node, binaryType, listOf(args[6]!!, args[7]!!, args[8]!!, args[11]!!, args[12]!!))
                }
                else -> null
            }
        }

        private fun membership(callback: StaticQueryCallback): Binding? {
            val inner = args[1] as? IrCall ?: return null
            if (!inner.matches(CompiledHelper.FIELD_MEMBERSHIP, 5) || !inner.reads(0, callback.scope)) return null
            val field = inner.arguments[2].recordedField(callback.row) ?: return null
            val values = inner.arguments[3] ?: return null
            if (!callback.fixed(values) || values.type.classFqName !in StaticPredicateLowering.collections) return null
            val input = Inputs(inner, source)
            if (!input.site(1)) return null
            val node = input.membership(field.text(1) ?: return null) ?: return null
            return Binding(bindWhere, node, membershipType, listOf(field.arguments[1]!!, values))
        }

        fun membership(name: String): StaticQueryAst.Membership? {
            val column = column(name) ?: return null
            val negated = literal(4) as? Boolean ?: return null
            return StaticQueryAst.Membership(table() ?: return null, column, name + "List", negated)
        }

        fun connective(index: Int) = operator(index, logicalOperators)

        /** A named comparison retains its public label. The slot form always starts at zero in its own site. */
        fun comparison(index: Int, named: Boolean, name: String): StaticQueryAst.Comparison? {
            val op = operator(index + 1, comparisons) ?: return null
            val column = column(name) ?: return null
            val suffix = when (op.owner.name.asString()) {
                "GreaterThan", "GreaterThanEqual" -> "Min"
                "LessThan", "LessThanEqual" -> "Max"
                else -> ""
            }
            return StaticQueryAst.Comparison(
                table() ?: return null, column, op,
                if (named) null else text(index), if (named) name + suffix else null
            )
        }

        private fun table(): String? {
            val annotation = source.findAnnotation(EntityNamingSymbols.table.asSingleFqName())
            return getAnnotationStringValue(annotation).orEmpty().ifEmpty { source.name.asString() }.simpleIdentifier()
        }

        fun column(name: String): String? {
            val property = source.properties.firstOrNull { it.name.asString() == name } ?: return null
            val annotation = property.findAnnotation(EntityNamingSymbols.column.asSingleFqName())
            return getAnnotationStringValue(annotation).orEmpty().ifEmpty { name }.simpleIdentifier()
        }

        private fun operand(index: Int): IrExpression? {
            val raw = args[index]
            return if (raw is IrTypeOperatorCall && raw.operator == IrTypeOperator.IMPLICIT_CAST) raw.argument else raw
        }

        fun scalarSource(value: IrExpression?): Boolean =
            value is IrCall && value.arguments.isEmpty() && value.symbol.owner.kotlinFqName in scalarSources

        private fun operator(index: Int, allowed: Set<String>): IrClassSymbol? {
            val symbol = (operand(index) as? IrGetObjectValue)?.symbol ?: return null
            val id = symbol.owner.kotlinFqName
            return symbol.takeIf { id.parent() == operatorType && id.shortName().asString() in allowed }
        }

        private fun literal(index: Int): Any? = (args[index] as? IrConst)?.value
        private fun text(index: Int) = call.text(index)
        fun site(index: Int): Boolean = text(index)?.let { it.startsWith("fir_") && it.simpleIdentifier() != null } == true
        private fun String.simpleIdentifier(): String? = takeIf { length in 1..128 && all { c ->
            c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_'
        } }
    }

    private companion object {
        val functions = CompiledHelper.COLUMN.fqName.parent()
        val clauseTypes = setOf(SelectClauseFqName, ConstructorSelectClauseClassId.asSingleFqName())
        val bindWhere = CallableId(functions, Name.identifier("bindWhere"))
        val bindGroup = CallableId(functions, Name.identifier("bindGroup"))
        val groupType = FqName("com.kotlinorm.syntax.group.SqlGroup")
        val bindOrder = CallableId(functions, Name.identifier("bindOrder"))
        val binaryType = SyntaxSqlExprFqName.child(Name.identifier("Binary"))
        val membershipType = SyntaxSqlExprFqName.child(Name.identifier("In"))
        val operatorType = SyntaxExprPackageFqName.child(Name.identifier("SqlBinaryOperator"))
        val selectExpression = CallableId(SelectPackageFqName, Name.identifier("selectGeneratedExpression"))
        val selectItemType = FqName("com.kotlinorm.syntax.statement.SqlSelectItem.Expr")
        val scalarSources = setOf(
            CompiledHelper.INT_SOURCE.fqName, CompiledHelper.LONG_SOURCE.fqName,
            CompiledHelper.STRING_SOURCE.fqName, CompiledHelper.BOOLEAN_SOURCE.fqName
        )
        val comparisons = setOf("Equal", "NotEqual", "LessThan", "LessThanEqual", "GreaterThan", "GreaterThanEqual")
        val logicalOperators = setOf("And", "Or")
    }
}

/**
 * A generated projection can still be a lazy FIR stub during this traversal.
 * Resolving its properties before projection materialization fails inside FIR2IR.
 * Its output names belong to the derived source, so bind them on that source.
 */
internal fun IrClass.canResolvePhysicalColumns(): Boolean =
    !name.asString().startsWith(GeneratedProjectionClassPrefix)
