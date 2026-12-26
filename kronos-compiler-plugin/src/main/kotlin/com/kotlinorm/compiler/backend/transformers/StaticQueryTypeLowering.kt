/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

@file:OptIn(UnsafeDuringIrConstructionAPI::class)
@file:Suppress("DEPRECATION")

package com.kotlinorm.compiler.backend.transformers

import com.kotlinorm.compiler.backend.generators.StaticQueryFields
import com.kotlinorm.compiler.backend.symbols.typeOfFunctionSymbol
import com.kotlinorm.compiler.utils.FirstOrNullFunctionName
import com.kotlinorm.compiler.utils.GeneratedContextClassPrefix
import com.kotlinorm.compiler.utils.GeneratedProjectionPackageFqName
import com.kotlinorm.compiler.utils.GeneratedScalarTypeInfoId
import com.kotlinorm.compiler.utils.KPojoClassId
import com.kotlinorm.compiler.utils.KPojoConstructionPlanId
import com.kotlinorm.compiler.utils.KSelectableClassId
import com.kotlinorm.compiler.utils.KSelectableFqName
import com.kotlinorm.compiler.utils.KotlinStdlib
import com.kotlinorm.compiler.utils.PhysicalSelectionFqName
import com.kotlinorm.compiler.utils.SelectClauseClassId
import com.kotlinorm.compiler.utils.SelectClauseFqName
import com.kotlinorm.compiler.utils.SelectConstructorProjectionCallableId
import com.kotlinorm.compiler.utils.SelectExtensionId
import com.kotlinorm.compiler.utils.SelectGeneratedProjectionCallableId
import com.kotlinorm.compiler.utils.SelectPackageFqName
import com.kotlinorm.compiler.utils.SelectQueryFunctionNames
import com.kotlinorm.compiler.utils.StaticTypeInfoFqName
import com.kotlinorm.compiler.utils.ToListFunctionName
import com.kotlinorm.compiler.utils.targetTypeInfoParameter
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.ir.builders.IrBuilderWithScope
import org.jetbrains.kotlin.ir.builders.irAs
import org.jetbrains.kotlin.ir.builders.irBlock
import org.jetbrains.kotlin.ir.builders.irBoolean
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irGet
import org.jetbrains.kotlin.ir.builders.irNull
import org.jetbrains.kotlin.ir.builders.irString
import org.jetbrains.kotlin.ir.builders.irTemporary
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrPackageFragment
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.IrSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrSimpleType
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.types.defaultType
import org.jetbrains.kotlin.ir.types.makeNullable
import org.jetbrains.kotlin.ir.util.constructors
import org.jetbrains.kotlin.ir.util.functions
import org.jetbrains.kotlin.ir.util.isNullable
import org.jetbrains.kotlin.ir.util.kotlinFqName
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

/**
 * JVM only, after FIR result registration and projection materialization. Hoist the
 * typeOf calls hidden inside the library's inline SELECT entry points. The holder
 * owns closed type literals, immutable descriptors and lazy context construction plans.
 * Keep every entity, wrapper, factory invocation and callback at the call site.
 */
internal class StaticQueryTypeLowering(
    private val context: IrPluginContext,
    private val immediate: ImmediateSelections
) {
    private val fields = StaticQueryFields(context, "\$KronosTypes\$")
    private val readers = mutableMapOf<IrFile, MutableMap<Any, IrSimpleFunctionSymbol>>()
    private val typeOf by lazy { with(context) { typeOfFunctionSymbol } }
    private val scalarDescriptor by lazy { context.referenceFunctions(GeneratedScalarTypeInfoId).singleOrNull() }

    fun finish(file: IrFile) {
        readers.remove(file)
        fields.finish(file)
    }

    /**
     * Only an entity extension has the simple source semantics required here. A Pair receiver,
     * a derived query, an inline body or a generic result keeps the original callable and mapper.
     * Resolve all optional runtime symbols before replacing the callback.
     */
    fun lowerConstructor(
        file: IrFile, call: IrCall, emitter: StaticQueryAstEmitter, scope: IrSymbol?
    ): IrCall? {
        val function = call.symbol.owner
        if (function.name != SelectConstructorProjectionCallableId.callableName || !function.isInline ||
            function.kotlinFqName != SelectConstructorProjectionCallableId.asSingleFqName() ||
            function.parameters.firstOrNull()?.kind != IrParameterKind.ExtensionReceiver ||
            function.parameters[0].type.classOrNull != null || call.arguments.size != 3 ||
            call.typeArguments.size != 2 || call.arguments[0] == null || scope == null
        ) return null
        val select = constructorWithSelection ?: directConstructor ?: return null
        val source = call.typeArguments[0] ?: return null
        val result = call.typeArguments[1] ?: return null
        val mapper = call.arguments[2] ?: return null
        val columns = call.constructorColumns(source) ?: return null
        val marker = context.referenceClass(KPojoClassId)?.defaultType ?: return null
        val tokens = tokens(file, call, marker, result) ?: return null
        val items = emitter.constructorColumns(file, call, columns) ?: return null
        val builder = DeclarationIrBuilder(context, scope, call.startOffset, call.endOffset)
        return builder.irCall(select).apply {
            type = call.type
            typeArguments[0] = source
            typeArguments[1] = result
            arguments[0] = call.arguments[0]
            arguments[1] = items
            arguments[2] = mapper
            tokens.forEachIndexed { i, token -> arguments[i + 3] = token }
            if (select == constructorWithSelection) {
                arguments[6] = builder.irNull()
                immediate.record(this, this, 6, constructor = true)
            }
        }
    }

    fun lower(file: IrFile, call: IrCall, scope: IrSymbol?): IrExpression? {
        val function = call.symbol.owner
        val name = function.name
        if (name.asString() == "cascade") immediate.cascade(call)
        if (name.asString() in SelectQueryFunctionNames) {
            if (call.typeArguments.isEmpty()) immediate.constructorTerminal(call)
            return terminal(file, call)
        }
        if (name !in selectors || function.parameters.firstOrNull()?.kind != IrParameterKind.ExtensionReceiver ||
            function.parameters[0].type.classOrNull != null || !function.isInline
        ) return null
        val types = call.typeArguments.map { it ?: return null }
        val target = function.kotlinFqName
        val builder = DeclarationIrBuilder(context, scope ?: return null, call.startOffset, call.endOffset)
        return when {
            target == SelectExtensionId.asSingleFqName() && types.size == 1 && call.arguments.size == 2 -> {
                // T.select(fields) already delegates to selectWithType, including a default null callback.
                val select = selectWithType ?: return null
                val tokens = tokens(file, call, types.first()) ?: return null
                builder.irCall(select).apply {
                    type = call.type
                    typeArguments[0] = types.first()
                    arguments[0] = call.arguments[0]
                    arguments[1] = tokens[0]
                    arguments[2] = tokens[1]
                    arguments[3] = call.arguments[1] ?: builder.irNull()
                    immediate.record(this, this, 3)
                }
            }
            target == SelectConstructorProjectionCallableId.asSingleFqName() &&
                types.size == 2 && call.arguments.size == 3 -> {
                val select = constructor ?: return null
                val marker = context.referenceClass(KPojoClassId)?.defaultType ?: return null
                val tokens = tokens(file, call, marker, types[1]) ?: return null
                builder.irCall(select).apply {
                    type = call.type
                    types.forEachIndexed { i, t -> typeArguments[i] = t }
                    for (i in 0..2) arguments[i] = call.arguments[i]
                    tokens.forEachIndexed { i, token -> arguments[i + 3] = token }
                }
            }
            types.size == 3 && target == SelectGeneratedProjectionCallableId.asSingleFqName() ->
                projection(file, call, builder, types, column = call.arguments.size == 3)
            types.size == 3 && target == expression.asSingleFqName() ->
                projection(file, call, builder, types, column = false, aggregate = true)
            else -> null
        }
    }

    /** Reproduce the two capture calls in Patch.kt and SelectGeneratedExpression.kt, in order. */
    private fun projection(
        file: IrFile, call: IrCall, builder: DeclarationIrBuilder, types: List<IrType>,
        column: Boolean, aggregate: Boolean = false
    ): IrExpression? {
        if (call.arguments.size != (if (column) 3 else 2) || column && call.text(1) == null) return null
        val original = generated ?: return null
        val capture = when {
            column -> captureColumn ?: return null
            aggregate -> captureExpression ?: return null
            else -> null
        }
        val expected = if (aggregate) PhysicalSelectionFqName else itemType
        if (capture != null && call.arguments.lastOrNull()?.type?.classFqName != expected) return null
        val tokens = tokens(file, call, types[1], types[2]) ?: return null
        val plan = contextPlan(file, call, types[2], tokens[2])
        val select = if (plan == null) original else generatedWithPlan ?: return null
        fun query(receiver: IrExpression) = builder.irCall(select).apply {
            type = call.type
            types.forEachIndexed { i, t -> typeArguments[i] = t }
            arguments[0] = receiver
            arguments[1] = if (capture == null) call.arguments[1] ?: builder.irNull() else builder.irNull()
            arguments[2] = tokens[0]
            arguments[3] = tokens[1]
            arguments[4] = plan ?: tokens[2]
        }
        val source = call.arguments[0] ?: return null
        if (capture == null) return query(source)
        // The temporary also preserves left-to-right evaluation of the original
        // receiver and SQL item before the context factory can run.
        lateinit var start: IrCall
        val result = builder.irBlock(resultType = call.type) {
            val receiver = irTemporary(source)
            val item = irTemporary(call.arguments.last()!!)
            start = query(irGet(receiver))
            val clause = irTemporary(start)
            +irCall(capture).apply {
                arguments[0] = irGet(clause)
                if (column) arguments[1] = call.arguments[1]
                arguments[if (column) 2 else 1] = irGet(item)
            }
            +irGet(clause)
        }
        immediate.record(result, start, 1)
        return result
    }

    /**
     * A mapper, explicit null, custom descriptor or context overload must keep
     * its own argument evaluation. A generated scalar has three literal operands.
     * listAs and firstAs are the original terminal bodies, including all hooks.
     */
    private fun terminal(file: IrFile, call: IrCall): IrExpression? {
        val function = call.symbol.owner
        if (call.arguments.size != 3 || function.typeParameters.size != 1 ||
            function.parameters[0].kind != IrParameterKind.DispatchReceiver ||
            function.parameters[1].kind != IrParameterKind.Regular ||
            function.parameters[1].type.classFqName != wrapper ||
            function.parameters[2].name != targetTypeInfoParameter ||
            function.parameters[2].type.classFqName != StaticTypeInfoFqName
        ) return null
        val owner = function.kotlinFqName.parent()
        val target = if (function.name.asString() == ToListFunctionName) {
            if (owner != SelectClauseFqName) return null
            listAs
        } else {
            if (owner != SelectClauseFqName && owner != KSelectableFqName) return null
            firstAs
        } ?: return null
        val type = call.typeArguments.singleOrNull() ?: return null
        val actual = if (function.name.asString() == FirstOrNullFunctionName) type.makeNullable() else type
        val descriptor = call.arguments[2] as? IrCall ?: return null
        if (descriptor.symbol != scalarDescriptor || descriptor.arguments.size != 3) return null
        val key = descriptor.text(0) ?: return null
        val nullable = (descriptor.arguments[1] as? IrConst)?.value as? Boolean ?: return null
        val serializable = (descriptor.arguments[2] as? IrConst)?.value as? Boolean ?: return null
        if (key !in scalars || actual.classFqName?.asString() != key || actual.isNullable() != nullable) return null
        val token = token(file, call, actual) ?: return null
        val info = read(file, call, Scalar(key, nullable, serializable)) { builder ->
            builder.irCall(descriptor.symbol).apply {
                arguments[0] = builder.irString(key)
                arguments[1] = builder.irBoolean(nullable)
                arguments[2] = builder.irBoolean(serializable)
            }
        } ?: return null
        val builder = DeclarationIrBuilder(context, call.symbol, call.startOffset, call.endOffset)
        val value = builder.irCall(target).apply {
            arguments[0] = call.arguments[0]
            arguments[1] = call.arguments[1] ?: builder.irNull()
            arguments[2] = token
            arguments[3] = info
        }
        immediate.consume(call)
        return builder.irAs(value, call.type)
    }

    private data class ContextPlan(val type: IrType)

    /**
     * The token has already been published in this holder or an earlier part.
     * Refer to that exact token so no circular initializer, second typeOf or
     * factory resolution enters class initialization. Older runtimes continue
     * using the original KType overload.
     */
    private fun contextPlan(file: IrFile, call: IrCall, type: IrType, token: IrCall): IrCall? {
        val name = type.classFqName ?: return null
        if (name.parent() != GeneratedProjectionPackageFqName ||
            !name.shortName().asString().startsWith(GeneratedContextClassPrefix) ||
            generatedWithPlan == null
        ) return null
        val constructor = planConstructor ?: return null
        return read(file, call, ContextPlan(type)) { builder ->
            builder.irCall(constructor).apply { arguments[0] = token }
        }
    }

    private data class Scalar(val key: String, val nullable: Boolean, val serializable: Boolean)

    private fun tokens(file: IrFile, call: IrCall, result: IrType, extra: IrType? = null): List<IrCall>? {
        if (!result.closed() || extra != null && !extra.closed()) return null
        return listOfNotNull(result, result.makeNullable(), extra).map { token(file, call, it) ?: return null }
    }

    // Generic KType.arguments may be mutable through a JVM array view. Local
    // and nested classes need their original access scope and class identity.
    private fun IrType.closed(): Boolean {
        if (this !is IrSimpleType || arguments.isNotEmpty() || annotations.isNotEmpty()) return false
        val owner = classOrNull?.owner ?: return false
        return owner.parent is IrPackageFragment && owner.typeParameters.isEmpty() &&
            (owner.visibility == DescriptorVisibilities.PUBLIC || owner.visibility == DescriptorVisibilities.INTERNAL)
    }

    private fun token(file: IrFile, call: IrCall, type: IrType): IrCall? {
        if (!type.closed()) return null
        return read(file, call, type) { builder -> builder.irCall(typeOf).apply { typeArguments[0] = type } }
    }

    private fun read(
        file: IrFile, call: IrCall, key: Any, initializer: (IrBuilderWithScope) -> IrExpression
    ): IrCall? {
        val types = readers.getOrPut(file) { mutableMapOf() }
        val existing = types[key]
        if (existing != null) {
            return DeclarationIrBuilder(context, call.symbol, call.startOffset, call.endOffset).irCall(existing)
        }
        val read = fields.read(file, call, 1, initializer) ?: return null
        types[key] = read.symbol
        return read
    }

    private fun selector(id: CallableId, count: Int, vararg parameters: FqName) = lazy {
        context.referenceFunctions(id).singleOrNull {
            val f = it.owner
            f.typeParameters.size == count && f.parameters.size == parameters.size + 1 &&
                f.parameters[0].kind == IrParameterKind.ExtensionReceiver && f.parameters[0].type.classOrNull == null &&
                parameters.indices.all { i -> f.parameters[i + 1].type.classFqName == parameters[i] }
        }
    }

    private val selectWithType by selector(CallableId(SelectPackageFqName, Name.identifier("selectWithType")),
        1, kType, kType, function2)
    private val constructorColumns = CallableId(SelectPackageFqName, Name.identifier("selectConstructorColumns"))
    private val constructorWithSelection by selector(
        constructorColumns, 2, FqName("kotlin.collections.List"), function1, kType, kType, kType, function2
    )
    private val directConstructor by selector(
        constructorColumns,
        2, FqName("kotlin.collections.List"), function1, kType, kType, kType
    )
    private val constructor by selector(SelectConstructorProjectionCallableId, 2, function2, function1, kType, kType, kType)
    private val generated by selector(SelectGeneratedProjectionCallableId, 3, function2, kType, kType, kType)
    private val generatedWithPlan by selector(
        SelectGeneratedProjectionCallableId, 3, function2, kType, kType, KPojoConstructionPlanId.asSingleFqName()
    )
    private val planConstructor by lazy {
        context.referenceClass(KPojoConstructionPlanId)?.constructors?.singleOrNull {
            it.owner.visibility == DescriptorVisibilities.PUBLIC &&
                it.owner.parameters.singleOrNull()?.type?.classFqName == kType
        }
    }
    private val captureExpression by lazy {
        context.referenceFunctions(CallableId(SelectPackageFqName, Name.identifier("captureExpression"))).singleOrNull {
            it.owner.parameters.map { arg -> arg.type.classFqName } == listOf(SelectClauseFqName, PhysicalSelectionFqName)
        }
    }
    private val captureColumn by lazy {
        context.referenceClass(SelectClauseClassId)?.owner?.functions?.singleOrNull {
            it.name.asString() == "captureColumn" && it.parameters.size == 3 && it.parameters[2].type.classFqName == itemType
        }?.symbol
    }

    private fun terminal(list: Boolean) = lazy {
        val owner = if (list) SelectClauseClassId else KSelectableClassId
        val name = if (list) "listAs" else "firstAs"
        context.referenceClass(owner)?.owner?.functions?.singleOrNull {
            it.name.asString() == name && it.typeParameters.isEmpty() && it.parameters.size == 4 &&
                it.parameters[1].type.classFqName == wrapper && it.parameters[2].type.classFqName == kType &&
                it.parameters[3].type.classFqName == StaticTypeInfoFqName
        }?.symbol
    }
    private val listAs by terminal(true)
    private val firstAs by terminal(false)

    private companion object {
        val expression = CallableId(SelectPackageFqName, Name.identifier("selectGeneratedExpression"))
        val selectors = setOf(SelectExtensionId.callableName, SelectConstructorProjectionCallableId.callableName,
            SelectGeneratedProjectionCallableId.callableName, expression.callableName)
        val kType = FqName("kotlin.reflect.KType")
        val function1 = KotlinStdlib.unaryFunction.asSingleFqName()
        val function2 = KotlinStdlib.binaryFunction.asSingleFqName()
        val itemType = FqName("com.kotlinorm.syntax.statement.SqlSelectItem.Expr")
        val wrapper = FqName("com.kotlinorm.interfaces.KronosDataSourceWrapper")
        val scalars = setOf("Byte", "Short", "Int", "Long", "Float", "Double", "Char", "Boolean", "String")
            .mapTo(mutableSetOf()) { "kotlin.$it" }
    }
}
