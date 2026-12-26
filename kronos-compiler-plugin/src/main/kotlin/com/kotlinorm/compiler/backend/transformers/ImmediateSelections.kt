/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

@file:OptIn(UnsafeDuringIrConstructionAPI::class)
@file:Suppress("DEPRECATION")

package com.kotlinorm.compiler.backend.transformers

import com.kotlinorm.compiler.fir.entity.KronosEntityKey
import com.kotlinorm.compiler.utils.AppendGeneratedEntityFieldId
import com.kotlinorm.compiler.utils.ConstructorSelectClauseClassId
import com.kotlinorm.compiler.utils.GeneratedEntityMapId
import com.kotlinorm.compiler.utils.GeneratedEntitySnapshotId
import com.kotlinorm.compiler.utils.KPojoFqName
import com.kotlinorm.compiler.utils.KPojoMembers
import com.kotlinorm.compiler.utils.SelectClauseFqName
import com.kotlinorm.compiler.utils.SelectPackageFqName
import com.kotlinorm.compiler.utils.SelectQueryFunctionNames
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.builders.irGetObject
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrField
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrGetField
import org.jetbrains.kotlin.ir.expressions.IrGetValue
import org.jetbrains.kotlin.ir.expressions.IrReturn
import org.jetbrains.kotlin.ir.expressions.IrVararg
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.util.functions
import org.jetbrains.kotlin.ir.util.hasAnnotation
import org.jetbrains.kotlin.ir.util.kotlinFqName
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.name.StandardClassIds
import java.util.IdentityHashMap

/**
 * A fresh SELECT can lose the eager value snapshot only when both ends are known.
 * Track the actual expression produced by our emitter, including its private temporary
 * block. Only the next receiver can carry this proof forward. A variable, arbitrary
 * block, callback or unrecognized call breaks the chain, even if its result type fits.
 */
internal class ImmediateSelections(private val context: IrPluginContext) {
    private class Origin(val call: IrCall, val fields: Int, var noCascade: Boolean)
    private val origins = IdentityHashMap<IrExpression, Origin>()
    private val pure = mutableMapOf<IrClass, Boolean>()
    private val token by lazy {
        context.referenceClass(ClassId.topLevel(SelectPackageFqName.child(Name.identifier("ImmediateSelection"))))
            ?.takeIf { it.owner.kind == ClassKind.OBJECT }
    }

    fun finish() = origins.clear()

    fun record(result: IrExpression, call: IrCall, fields: Int, constructor: Boolean = false) {
        val callback = call.arguments[fields] as? IrConst ?: return
        if (callback.value == null) origins[result] = Origin(call, fields, constructor)
    }

    /** Only the compiler's binary comparisons, order and group bindings reach this point. */
    fun propagate(call: IrCall) {
        val origin = origins.remove(call.arguments[0] ?: return) ?: return
        origins[call] = origin
    }

    fun cascade(call: IrCall) {
        if (call.arguments.size != 2 || (call.arguments[1] as? IrConst)?.value != false ||
            call.symbol.owner.kotlinFqName != cascadeName
        ) return
        val origin = origins.remove(call.arguments[0] ?: return) ?: return
        origin.noCascade = true
        origins[call] = origin
    }

    /** ConstructorQuery disables cascading in its initializer. No mapper overload is eligible. */
    fun constructorTerminal(call: IrCall) {
        val method = call.symbol.owner
        if (method.name.asString() !in SelectQueryFunctionNames ||
            method.parameters.size != 2 || method.typeParameters.isNotEmpty() ||
            method.parameters[0].kind != IrParameterKind.DispatchReceiver ||
            method.parameters[1].kind != IrParameterKind.Regular ||
            method.parameters[1].type.classFqName != wrapperType ||
            method.kotlinFqName.parent() !in constructorOwners
        ) return
        consume(call)
    }

    /** The caller has already checked the exact terminal and all of its operands. */
    fun consume(terminal: IrCall) {
        val origin = origins.remove(terminal.arguments[0] ?: return) ?: return
        if (!origin.noCascade) return
        val start = origin.call
        val entity = start.typeArguments.firstOrNull()?.classOrNull?.owner ?: return
        if (start.arguments[0]?.type?.classOrNull != entity.symbol || !pure.getOrPut(entity) { entity.pureExport() }) return
        val marker = token ?: return
        val builder = DeclarationIrBuilder(context, start.symbol, start.startOffset, start.endOffset)
        start.arguments[origin.fields] = builder.irGetObject(marker)
    }

    private companion object {
        val cascadeName = SelectClauseFqName.child(Name.identifier("cascade"))
        val constructorOwners = setOf(
            ConstructorSelectClauseClassId.asSingleFqName(), SelectPackageFqName.child(Name.identifier("ConstructorQuery"))
        )
        val wrapperType = FqName("com.kotlinorm.interfaces.KronosDataSourceWrapper")
    }
}

private val volatileAnnotations = listOf(FqName("kotlin.jvm.Volatile"), FqName("kotlin.concurrent.Volatile"))
private val mapPut = StandardClassIds.MutableMap.asSingleFqName().child(Name.identifier("put"))

/**
 * Match only our own exporter in this compilation. A foreign method, virtual dispatch,
 * delegated access, volatile read or value-class conversion can have observable effects.
 * The two FIR forms are a fresh map plus appends, or one fresh vararg of key/value pairs.
 * Inspect the actual body so changing the generator to call a getter fails closed.
 */
private fun IrClass.pureExport(): Boolean {
    if (!isDirectEntity()) return false
    val method = generatedExporter() ?: return false
    val body = (method.body as? IrBlockBody)?.statements ?: return false
    val result = body.lastOrNull() as? IrReturn ?: return false
    if (result.returnTargetSymbol != method.symbol) return false
    return if (body.size == 1) isPackedSnapshot(method, result.value)
    else isLocalSnapshot(method, body, result)
}

/** The receiver must have a single, statically known KPojo implementation. */
private fun IrClass.isDirectEntity(): Boolean =
    parent is IrFile && kind == ClassKind.CLASS && modality == Modality.FINAL && !isValue &&
        typeParameters.isEmpty() && superTypes.filterNot {
            it.classFqName == StandardClassIds.Any.asSingleFqName()
        }.singleOrNull()?.classFqName == KPojoFqName

/** Check provenance as well as the signature before relying on the FIR export format. */
private fun IrClass.generatedExporter(): IrSimpleFunction? {
    val method = functions.singleOrNull { it.name == KPojoMembers.toDataMap && it.parameters.size == 1 } ?: return null
    if (method.isFakeOverride) return null
    val origin = method.origin as? IrDeclarationOrigin.GeneratedByPlugin ?: return null
    return if (origin.pluginKey === KronosEntityKey) method else null
}

/** Only direct reads from the method's receiver or its owning class are safe to elide. */
private fun IrClass.isStoredRead(method: IrSimpleFunction, value: Any?): Boolean {
    val read = value as? IrGetField ?: return false
    val receiver = (read.receiver as? IrGetValue)?.symbol ?: return false
    if (receiver != method.parameters[0].symbol && receiver != thisReceiver?.symbol) return false
    return read.symbol.owner.isPlainStorageOf(this)
}

/** A volatile read, delegated property or lateinit check can be observable even if its value is unused. */
private fun IrField.isPlainStorageOf(entity: IrClass): Boolean {
    val property = correspondingPropertySymbol?.owner ?: return false
    return parent === entity && !isStatic && !property.isDelegated && !property.isLateinit &&
        type.classOrNull?.owner?.isValue == false &&
        volatileAnnotations.none { hasAnnotation(it) || property.hasAnnotation(it) }
}

/**
 * The packed factory receives alternating literal names and field reads. Check
 * its exact array shape before indexing the value that follows each name.
 */
private fun IrClass.isPackedSnapshot(method: IrSimpleFunction, result: IrExpression): Boolean {
    val factory = result as? IrCall ?: return false
    if (factory.symbol.owner.kotlinFqName != GeneratedEntitySnapshotId.asSingleFqName()) return false
    val slots = factory.arguments.singleOrNull() as? IrVararg ?: return false
    if (!slots.hasSnapshotPairs()) return false
    return hasStoredEntries(method, slots)
}

/** A computed key or a value getter would make skipping the export observable. */
private fun IrClass.hasStoredEntries(method: IrSimpleFunction, slots: IrVararg): Boolean {
    val values = slots.elements
    for (index in values.indices step 2) {
        if ((values[index] as? IrConst)?.value !is String) return false
        if (!isStoredRead(method, values[index + 1])) return false
    }
    return true
}

/** The packed FIR exporter writes five to thirty-two fields into an Any? vararg. */
private fun IrVararg.hasSnapshotPairs(): Boolean =
    varargElementType.classFqName == StandardClassIds.Any.asSingleFqName() &&
        elements.size in 10..64 && elements.size % 2 == 0

/**
 * The unpacked exporter creates one local map, writes only to that local, then
 * returns it. Any extra statement could publish the map or invoke user code.
 */
private fun IrClass.isLocalSnapshot(method: IrSimpleFunction, body: List<IrStatement>, result: IrReturn): Boolean {
    val map = body.first() as? IrVariable ?: return false
    if (!map.isReturnedSnapshot(result)) return false
    for (index in 1 until body.lastIndex) {
        val write = body[index] as? IrCall ?: return false
        if (!isSnapshotWrite(method, map, write)) return false
    }
    return true
}

/** Match the generated map factory and the identity of the returned variable. */
private fun IrVariable.isReturnedSnapshot(result: IrReturn): Boolean {
    val factory = initializer as? IrCall ?: return false
    return factory.symbol.owner.kotlinFqName == GeneratedEntityMapId.asSingleFqName() &&
        (factory.arguments.singleOrNull() as? IrConst)?.value is Int &&
        (result.value as? IrGetValue)?.symbol == symbol
}

/** Both appendGeneratedEntityField and MutableMap.put use the same three IR argument slots. */
private fun IrClass.isSnapshotWrite(method: IrSimpleFunction, map: IrVariable, write: IrCall): Boolean {
    val target = write.symbol.owner.kotlinFqName
    if (target != AppendGeneratedEntityFieldId.asSingleFqName() && target != mapPut) return false
    val args = write.arguments
    return args.size == 3 && (args[0] as? IrGetValue)?.symbol == map.symbol &&
        (args[1] as? IrConst)?.value is String && isStoredRead(method, args[2])
}
