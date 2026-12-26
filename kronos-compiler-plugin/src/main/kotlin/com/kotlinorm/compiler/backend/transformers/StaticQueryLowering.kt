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
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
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
        val name = call.symbol.owner.name
        if (name in projectionRecorders) return projections.lower(file, call)
        if (name == SelectGeneratedProjectionCallableId.callableName) return projection(file, call)
        val scopeType = when (name) {
            WhereFunctionName -> KTableForConditionFqName
            SelectGroupByFunctionName -> KTableForSelectFqName
            in SelectSortingFunctionNames -> KTableForSortFqName
            else -> return null
        }
        return lowerClause(file, call, scopeType)
    }

    private fun lowerClause(file: IrFile, call: IrCall, scopeType: FqName): IrCall? {
        val function = call.symbol.owner
        val owner = function.clauseOwner() ?: return null
        val callback = StaticQueryCallback.match(call, scopeType) ?: return null
        // Logical predicates keep their original scope and bind inside the callback.
        if (function.name == WhereFunctionName && callback.recorder.matches(CompiledHelper.LOGICAL_FILTER, 5)) {
            return predicates.lower(file, call, callback)
        }
        val types = call.receiverTypes(owner) ?: return null
        val binding = clauseBinding(function.name, callback, types) ?: return null
        val replacement = replace(file, call, types, binding) ?: return null
        binding.propagateIfIndependent(replacement)
        return replacement
    }

    /** Only final, non-generic builder methods returning their own receiver can be replaced. */
    private fun IrSimpleFunction.clauseOwner(): IrClass? {
        val owner = parent as? IrClass ?: return null
        if (owner.modality != Modality.FINAL || owner.kotlinFqName !in clauseTypes ||
            returnType.classOrNull != owner.symbol || typeParameters.isNotEmpty() ||
            parameters.firstOrNull()?.kind != IrParameterKind.DispatchReceiver
        ) return null
        return owner
    }

    /** Recover the extension's type arguments from the actual receiver, including its materialized sort context. */
    private fun IrCall.receiverTypes(owner: IrClass): List<IrType>? {
        val receiver = arguments[0]?.type as? IrSimpleType ?: return null
        if (receiver.classOrNull != owner.symbol || receiver.isNullable()) return null
        return receiver.arguments.map {
            val argument = it as? IrTypeProjection ?: return null
            if (!argument.isConcreteRow()) return null
            argument.type
        }
    }

    private fun IrTypeProjection.isConcreteRow() =
        variance == Variance.INVARIANT && type.classOrNull != null && !type.isNullable()

    private fun List<IrType>.physicalSource(): IrClass? {
        val source = firstOrNull()?.classOrNull?.owner ?: return null
        return source.takeIf { it.canResolvePhysicalColumns() }
    }

    private fun clauseBinding(name: Name, callback: StaticQueryCallback, types: List<IrType>): Binding? {
        val source = types.physicalSource() ?: return null
        val expected = if (name in SelectSortingFunctionNames) {
            types.getOrNull(ProjectionSymbols.contextIndex) ?: types.first()
        } else types.first()
        if (!callback.acceptsRow(expected)) return null
        val input = Inputs(callback.recorder, source)
        return when (name) {
            WhereFunctionName -> input.where(callback, context)
            SelectGroupByFunctionName -> input.group(callback)
            else -> input.order(callback, name == SelectOrderByDescFunctionName)
        }
    }

    /** Empty IN may evaluate the runtime no-value strategy using the source map. */
    private fun Binding.propagateIfIndependent(replacement: IrCall) {
        if (nodeType == binaryType || id == bindOrder || id == bindGroup) immediate.propagate(replacement)
    }

    /** The callback may still refer to the FIR stub for this very same generated context. */
    private fun StaticQueryCallback.acceptsRow(expected: IrType): Boolean {
        if (row.type == expected) return true
        val id = expected.classFqName ?: return false
        return id.shortName().asString().startsWith(GeneratedContextClassPrefix) &&
            !row.type.isNullable() && row.type.classFqName == id
    }

    private fun projection(file: IrFile, call: IrCall): IrExpression? {
        if (!call.symbol.owner.isSourceProjection()) return null
        val callback = StaticQueryCallback.match(call, KTableForSelectFqName) ?: return null
        val types = call.typeArguments.map { it ?: return null }
        val root = callback.recorder
        val binding = when {
            root.matches(CompiledHelper.PROJECT_NULLARY_FUNCTION, 4) -> root.nullaryProjection()
            root.matches(CompiledHelper.PROJECT_FIELD, 4) -> fieldProjection(callback, types)
            else -> null
        }
        return replace(file, call, types, binding ?: return null)
    }

    /** Exclude KSelectable<S> and database-qualified overloads. */
    private fun IrSimpleFunction.isSourceProjection(): Boolean {
        if (kotlinFqName != SelectGeneratedProjectionCallableId.asSingleFqName() ||
            typeParameters.size != ProjectionSymbols.typeCount
        ) return false
        val receiver = parameters.firstOrNull() ?: return false
        return receiver.kind == IrParameterKind.ExtensionReceiver && receiver.type.classOrNull == null
    }

    private fun IrCall.nullaryProjection(): Binding? {
        val name = text(1) ?: return null
        val alias = text(2) ?: return null
        if (name !in staticNullaryFunctions || text(3)?.startsWith("fir_") != true) return null
        // Blank explicit labels still require ordinary runtime name allocation.
        if (alias.isNotEmpty() && alias.isBlank()) return null
        val selection = StaticQueryAst.NullaryProjection(name, alias, standalone = true)
        return Binding(selectExpression, selection, PhysicalSelectionFqName, emptyList())
    }

    private fun fieldProjection(callback: StaticQueryCallback, types: List<IrType>): Binding? {
        val source = types.physicalSource() ?: return null
        val root = callback.recorder
        if (callback.row.type != types.first() || !root.reads(1, callback.row)) return null
        val input = Inputs(root, source)
        if (!input.site(3)) return null
        val name = root.text(2) ?: return null
        val item = StaticQueryAst.Projection(input.column(name) ?: return null, name)
        return Binding(SelectGeneratedProjectionCallableId, item, selectItemType, listOf(root.arguments[2]!!), position = 2)
    }

    /** Resolve the exact extension overload before publishing a field. Missing runtime support retains the recorder. */
    private fun IrSimpleFunction.acceptsBinding(old: IrSimpleFunction, typeCount: Int, binding: Binding): Boolean =
        typeParameters.size == typeCount &&
            parameters.size == binding.inputs.size + 2 &&
            parameters[0].kind == IrParameterKind.ExtensionReceiver &&
            parameters[0].type.classFqName == old.parameters[0].type.classFqName &&
            parameters[binding.position].type.classFqName == binding.nodeType

    private fun replace(file: IrFile, call: IrCall, types: List<IrType>, binding: Binding): IrCall? {
        val old = call.symbol.owner
        val target = context.referenceFunctions(binding.id).singleOrNull {
            it.owner.acceptsBinding(old, types.size, binding)
        } ?: return null
        val node = emitter.emit(file, call, binding.ast) ?: return null
        val builder = DeclarationIrBuilder(context, call.symbol, call.startOffset, call.endOffset)
        val result = builder.irCall(target)
        result.type = if (old.parameters[0].kind == IrParameterKind.DispatchReceiver) call.arguments[0]!!.type else call.type
        for (index in types.indices) result.typeArguments[index] = types[index]
        result.arguments[0] = call.arguments[0]
        var next = 0
        for (index in 1 until result.arguments.size) {
            result.arguments[index] = if (index == binding.position) node else binding.inputs[next++]
        }
        return result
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
            val direction = orderDirection(descending) ?: return null
            val column = column(text(2) ?: return null) ?: return null
            return Binding(bindOrder, StaticQueryAst.Order(column, direction), SqlOrderingItemFqName, listOf(args[2]!!))
        }

        /** An explicit asc()/desc() overrides the enclosing clause's default. */
        private fun orderDirection(descending: Boolean): Boolean? = when (text(3)) {
            "asc" -> false
            "desc" -> true
            "" -> descending
            else -> null
        }

        fun where(callback: StaticQueryCallback, context: IrPluginContext): Binding? {
            if (call.matches(CompiledHelper.FILTER, 2)) return membership(callback)
            if (args.size < 2 || !site(1)) return null
            return when {
                call.matches(CompiledHelper.FIELD_FILTER, 5) -> fieldFilter(callback, context)
                call.matches(CompiledHelper.COLUMN_FILTER, 7) -> columnFilter(callback)
                call.matches(CompiledHelper.COLUMN_PAIR_FILTER, 7) -> pairFilter(callback)
                else -> null
            }
        }

        /** A null source type requests the original named comparison and its patchable label. */
        private fun fieldFilter(callback: StaticQueryCallback, context: IrPluginContext): Binding? {
            val field = args[3].recordedField(callback.row) ?: return null
            if (!callback.fixed(args[4])) return null
            val node = comparison(1, true, field.text(1) ?: return null) ?: return null
            val builder = DeclarationIrBuilder(context, call.symbol, call.startOffset, call.endOffset)
            return Binding(bindWhere, node, binaryType, listOf(field.arguments[1]!!, args[4]!!, builder.irNull()))
        }

        private fun columnFilter(callback: StaticQueryCallback): Binding? {
            if (!call.reads(3, callback.row) || !callback.fixed(args[5]) || !scalarSource(args[6])) return null
            val node = comparison(1, false, text(4) ?: return null) ?: return null
            return Binding(bindWhere, node, binaryType, listOf(args[4]!!, args[5]!!, args[6]!!))
        }

        /** Unpack only compiler-generated operands whose captured values are safe to lift. */
        private fun operand(index: Int, callback: StaticQueryCallback): Inputs? {
            val inner = args[index] as? IrCall ?: return null
            if (!inner.matches(CompiledHelper.COLUMN_OPERAND, 4)) return null
            val input = Inputs(inner, source)
            if (!input.site(0) || !callback.fixed(input.args[3])) return null
            return input
        }

        /** Eliminate both operand factories and bind the original scalar values in source order. */
        private fun pairFilter(callback: StaticQueryCallback): Binding? {
            if (!call.reads(3, callback.row) || !scalarSource(args[5])) return null
            val left = operand(4, callback) ?: return null
            val right = operand(6, callback) ?: return null
            if (left.text(0) == right.text(0)) return null
            return pairBinding(left, right)
        }

        private fun pairBinding(left: Inputs, right: Inputs): Binding? {
            val connective = connective(2) ?: return null
            val first = left.comparison(0, false, left.text(2) ?: return null) ?: return null
            val second = right.comparison(0, false, right.text(2) ?: return null) ?: return null
            val node = StaticQueryAst.Pair(first, connective, second)
            val values = listOf(left.args[2]!!, left.args[3]!!, args[5]!!, right.args[2]!!, right.args[3]!!)
            return Binding(bindWhere, node, binaryType, values)
        }

        private fun membership(callback: StaticQueryCallback): Binding? {
            val inner = args[1] as? IrCall ?: return null
            if (!inner.matches(CompiledHelper.FIELD_MEMBERSHIP, 5) || !inner.reads(0, callback.scope)) return null
            val field = inner.arguments[2].recordedField(callback.row) ?: return null
            val values = inner.arguments[3] ?: return null
            if (!callback.fixed(values) || values.type.classFqName !in StaticPredicateLowering.collections) return null
            return Inputs(inner, source).membershipBinding(field, values)
        }

        /** The nested membership recorder owns both the site and the negation flag. */
        private fun membershipBinding(field: IrCall, values: IrExpression): Binding? {
            if (!site(1)) return null
            val node = membership(field.text(1) ?: return null) ?: return null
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
            val suffix = parameterSuffix(op)
            return StaticQueryAst.Comparison(
                table() ?: return null, column, op,
                if (named) null else text(index), if (named) name + suffix else null
            )
        }

        private fun parameterSuffix(op: IrClassSymbol): String = when (op.owner.name.asString()) {
            "GreaterThan", "GreaterThanEqual" -> "Min"
            "LessThan", "LessThanEqual" -> "Max"
            else -> ""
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
