/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

@file:OptIn(UnsafeDuringIrConstructionAPI::class)
@file:Suppress("DEPRECATION")

package com.kotlinorm.compiler.backend.transformers

import com.kotlinorm.compiler.backend.generators.StaticQueryFields
import com.kotlinorm.compiler.backend.symbols.typeOfFunctionSymbol
import com.kotlinorm.compiler.fir.projection.ProjectionSymbols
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
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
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
        if (!call.isConstructorProjection() || scope == null) return null
        val select = constructorWithSelection ?: directConstructor ?: return null
        return constructorProjection(file, call, emitter, select, scope)
    }

    private fun IrCall.isConstructorProjection(): Boolean {
        val function = symbol.owner
        return function.name == SelectConstructorProjectionCallableId.callableName && function.isInline &&
            function.kotlinFqName == SelectConstructorProjectionCallableId.asSingleFqName() &&
            function.hasEntityReceiver() && arguments.size == CONSTRUCTOR_INPUTS &&
            typeArguments.size == 2 && arguments[0] != null
    }

    /** Bind the source and result types to the same mapper that FIR supplied. */
    private fun constructorProjection(
        file: IrFile, call: IrCall, emitter: StaticQueryAstEmitter,
        select: IrSimpleFunctionSymbol, scope: IrSymbol
    ): IrCall? {
        val source = call.typeArguments[0] ?: return null
        val result = call.typeArguments[1] ?: return null
        val mapper = call.arguments[2] ?: return null
        val columns = call.constructorColumns(source) ?: return null
        val tokens = constructorTokens(file, call, result) ?: return null
        val items = emitter.constructorColumns(file, call, columns) ?: return null
        val builder = DeclarationIrBuilder(context, scope, call.startOffset, call.endOffset)
        val query = builder.irCall(select)
        with(query) {
            type = call.type
            typeArguments[0] = source
            typeArguments[1] = result
            arguments[0] = call.arguments[0]
            arguments[1] = items
            arguments[2] = mapper
            tokens.forEachIndexed { i, token -> arguments[i + CONSTRUCTOR_INPUTS] = token }
        }
        return recordConstructor(query, builder)
    }

    /** Only the newer overload has a callback slot for the immediate-selection marker. */
    private fun recordConstructor(query: IrCall, builder: DeclarationIrBuilder): IrCall {
        if (query.symbol == constructorWithSelection) {
            query.arguments[CONSTRUCTOR_CALLBACK_INDEX] = builder.irNull()
            immediate.record(query, query, CONSTRUCTOR_CALLBACK_INDEX, constructor = true)
        }
        return query
    }

    private fun constructorTokens(file: IrFile, call: IrCall, result: IrType): List<IrCall>? {
        val marker = context.referenceClass(KPojoClassId)?.defaultType ?: return null
        return tokens(file, call, marker, result)
    }

    fun lower(file: IrFile, call: IrCall, scope: IrSymbol?): IrExpression? {
        val function = call.symbol.owner
        val name = function.name
        if (name.asString() == "cascade") immediate.cascade(call)
        if (name.asString() in SelectQueryFunctionNames) {
            if (call.typeArguments.isEmpty()) immediate.constructorTerminal(call)
            return terminal(file, call)
        }
        if (name !in selectors || !function.hasEntityReceiver() || !function.isInline) return null
        return lowerSelection(file, call, scope)
    }

    private fun lowerSelection(file: IrFile, call: IrCall, scope: IrSymbol?): IrExpression? {
        val types = call.typeArguments.map { it ?: return null }
        val target = call.symbol.owner.kotlinFqName
        val builder = DeclarationIrBuilder(context, scope ?: return null, call.startOffset, call.endOffset)
        return when (target) {
            SelectExtensionId.asSingleFqName() -> entitySelection(file, call, builder, types)
            SelectConstructorProjectionCallableId.asSingleFqName() -> constructorSelection(file, call, builder, types)
            SelectGeneratedProjectionCallableId.asSingleFqName() ->
                projection(file, call, builder, types, column = call.arguments.size == COLUMN_INPUTS)
            expression.asSingleFqName() -> projection(file, call, builder, types, column = false, aggregate = true)
            else -> null
        }
    }

    /** A concrete receiver such as a derived query has a different projection contract. */
    private fun IrSimpleFunction.hasEntityReceiver(): Boolean =
        parameters.firstOrNull()?.kind == IrParameterKind.ExtensionReceiver && parameters[0].type.classOrNull == null

    /** T.select(fields) delegates to selectWithType, including the default null callback. */
    private fun entitySelection(
        file: IrFile, call: IrCall, builder: DeclarationIrBuilder, types: List<IrType>
    ): IrCall? {
        if (types.size != 1 || call.arguments.size != 2) return null
        val select = selectWithType ?: return null
        val source = types.first()
        val tokens = tokens(file, call, source) ?: return null
        return builder.irCall(select).apply {
            type = call.type
            typeArguments[0] = source
            arguments[0] = call.arguments[0]
            arguments[1] = tokens[0]
            arguments[2] = tokens[1]
            arguments[SELECT_CALLBACK_INDEX] = call.arguments[1] ?: builder.irNull()
            immediate.record(this, this, SELECT_CALLBACK_INDEX)
        }
    }

    /** Preserve the original column callback and mapper when only their type literals can be shared. */
    private fun constructorSelection(
        file: IrFile, call: IrCall, builder: DeclarationIrBuilder, types: List<IrType>
    ): IrCall? {
        if (types.size != 2 || call.arguments.size != CONSTRUCTOR_INPUTS) return null
        val select = constructor ?: return null
        val tokens = constructorTokens(file, call, types[1]) ?: return null
        return builder.irCall(select).apply {
            type = call.type
            types.forEachIndexed { i, t -> typeArguments[i] = t }
            for (i in 0 until CONSTRUCTOR_INPUTS) arguments[i] = call.arguments[i]
            tokens.forEachIndexed { i, token -> arguments[i + CONSTRUCTOR_INPUTS] = token }
        }
    }

    /** Reproduce the two capture calls in Patch.kt and SelectGeneratedExpression.kt, in order. */
    private fun projection(
        file: IrFile, call: IrCall, builder: DeclarationIrBuilder, types: List<IrType>,
        column: Boolean, aggregate: Boolean = false
    ): IrExpression? {
        if (!call.hasProjectionInputs(types, column)) return null
        val original = generated ?: return null
        val capture = when {
            column -> captureColumn
            aggregate -> captureExpression
            else -> null
        }
        if (!call.acceptsCapture(capture, column, aggregate)) return null
        val start = projectionCall(file, call, builder, types, original, capture == null) ?: return null
        return captureProjection(call, builder, start, capture, column)
    }

    private fun IrCall.hasProjectionInputs(types: List<IrType>, column: Boolean): Boolean {
        if (types.size != ProjectionSymbols.typeCount) return false
        return if (column) arguments.size == COLUMN_INPUTS && text(1) != null else arguments.size == 2
    }

    private fun IrCall.acceptsCapture(capture: IrSimpleFunctionSymbol?, column: Boolean, aggregate: Boolean): Boolean {
        if (capture == null) return !column && !aggregate
        val expected = if (aggregate) PhysicalSelectionFqName else itemType
        return arguments.lastOrNull()?.type?.classFqName == expected
    }

    /** Select the constructor plan only when the loaded runtime supplies its exact overload. */
    private fun projectionCall(
        file: IrFile, call: IrCall, builder: DeclarationIrBuilder, types: List<IrType>,
        original: IrSimpleFunctionSymbol, keepCallback: Boolean
    ): IrCall? {
        val tokens = tokens(file, call, types[1], types[2]) ?: return null
        val plan = contextPlan(file, call, types[2], tokens[2])
        val select = if (plan == null) original else generatedWithPlan ?: return null
        return builder.irCall(select).apply {
            type = call.type
            types.forEachIndexed { i, t -> typeArguments[i] = t }
            arguments[1] = if (keepCallback) call.arguments[1] ?: builder.irNull() else builder.irNull()
            arguments[2] = tokens[0]
            arguments[3] = tokens[1]
            arguments[4] = plan ?: tokens[2]
        }
    }

    /** Evaluate the receiver and SQL item in order before invoking the context factory. */
    private fun captureProjection(
        call: IrCall, builder: DeclarationIrBuilder, start: IrCall, capture: IrSimpleFunctionSymbol?, column: Boolean
    ): IrExpression? {
        val source = call.arguments[0] ?: return null
        if (capture == null) {
            start.arguments[0] = source
            return start
        }
        val result = builder.irBlock(resultType = call.type) {
            val receiver = irTemporary(source)
            val item = irTemporary(call.arguments.last()!!)
            start.arguments[0] = irGet(receiver)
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
        val target = call.terminalTarget() ?: return null
        val actual = call.terminalResultType() ?: return null
        val descriptor = call.arguments[2] as? IrCall ?: return null
        val scalar = descriptor.scalarFor(actual) ?: return null
        val token = token(file, call, actual) ?: return null
        val info = read(file, call, scalar) { builder ->
            builder.irCall(descriptor.symbol).apply {
                arguments[0] = builder.irString(scalar.key)
                arguments[1] = builder.irBoolean(scalar.nullable)
                arguments[2] = builder.irBoolean(scalar.serializable)
            }
        } ?: return null
        return emitTerminal(call, target, token, info)
    }

    private fun IrCall.terminalResultType(): IrType? {
        val type = typeArguments.singleOrNull() ?: return null
        return if (symbol.owner.name.asString() == FirstOrNullFunctionName) type.makeNullable() else type
    }

    private fun emitTerminal(call: IrCall, target: IrSimpleFunctionSymbol, token: IrCall, info: IrCall): IrExpression {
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

    private fun IrCall.isTypedTerminal(): Boolean {
        val function = symbol.owner
        if (arguments.size != TYPED_TERMINAL_INPUTS || function.typeParameters.size != 1) return false
        val parameters = function.parameters
        return parameters[0].kind == IrParameterKind.DispatchReceiver &&
            parameters[1].kind == IrParameterKind.Regular && parameters[1].type.classFqName == wrapper &&
            parameters[2].name == targetTypeInfoParameter && parameters[2].type.classFqName == StaticTypeInfoFqName
    }

    /** Only SelectClause supplies listAs. Both terminal owners can dispatch firstAs. */
    private fun IrCall.terminalTarget(): IrSimpleFunctionSymbol? {
        if (!isTypedTerminal()) return null
        val owner = symbol.owner.kotlinFqName.parent()
        if (symbol.owner.name.asString() == ToListFunctionName) return if (owner == SelectClauseFqName) listAs else null
        return if (owner == SelectClauseFqName || owner == KSelectableFqName) firstAs else null
    }

    /** Validate the literals before publishing either the KType or its descriptor. */
    private fun IrCall.scalarFor(actual: IrType): Scalar? {
        if (symbol != scalarDescriptor || arguments.size != SCALAR_DESCRIPTOR_INPUTS) return null
        val key = text(0) ?: return null
        val nullable = (arguments[1] as? IrConst)?.value as? Boolean ?: return null
        val serializable = (arguments[2] as? IrConst)?.value as? Boolean ?: return null
        if (!actual.matchesScalar(key, nullable)) return null
        return Scalar(key, nullable, serializable)
    }

    private fun IrType.matchesScalar(key: String, nullable: Boolean): Boolean =
        key in scalars && classFqName?.asString() == key && isNullable() == nullable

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
        const val CONSTRUCTOR_INPUTS = 3 // receiver, column callback and mapper
        const val COLUMN_INPUTS = 3 // receiver, property name and projection item
        const val SELECT_CALLBACK_INDEX = 3
        const val CONSTRUCTOR_CALLBACK_INDEX = 6
        const val TYPED_TERMINAL_INPUTS = 3 // receiver, wrapper and type descriptor
        const val SCALAR_DESCRIPTOR_INPUTS = 3 // classifier key, nullability and serialization flag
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
