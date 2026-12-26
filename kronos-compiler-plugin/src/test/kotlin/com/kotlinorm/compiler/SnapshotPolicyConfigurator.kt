/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

@file:OptIn(UnsafeDuringIrConstructionAPI::class)

package com.kotlinorm.compiler

import com.kotlinorm.compiler.backend.generators.StaticQueryFields
import com.kotlinorm.compiler.backend.transformers.ImmediateSelections
import com.kotlinorm.compiler.utils.KPojoMembers
import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.jetbrains.kotlin.compiler.plugin.registerExtension
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.ir.builders.irBlockBody
import org.jetbrains.kotlin.ir.builders.irReturn
import org.jetbrains.kotlin.ir.builders.irString
import org.jetbrains.kotlin.ir.builders.irVararg
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrGetField
import org.jetbrains.kotlin.ir.expressions.IrGetObjectValue
import org.jetbrains.kotlin.ir.expressions.IrReturn
import org.jetbrains.kotlin.ir.expressions.IrVararg
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.test.model.TestModule
import org.jetbrains.kotlin.test.services.EnvironmentConfigurator
import org.jetbrains.kotlin.test.services.TestServices

/** Run after the production plugin, only on the fixture containing the marker calls. */
@OptIn(ExperimentalCompilerApi::class)
internal class SnapshotPolicyConfigurator(services: TestServices) : EnvironmentConfigurator(services) {
    override fun CompilerPluginRegistrar.ExtensionStorage.registerCompilerExtensions(
        module: TestModule,
        configuration: CompilerConfiguration
    ) {
        if (module.files.any { it.name == "snapshotPolicy.kt" }) {
            IrGenerationExtension.registerExtension(SnapshotPolicyFixture)
        }
    }
}

/**
 * Use actual FIR exporters. Another IR plugin could replace a key or a field
 * read with arbitrary code. Snapshot elision must fail closed in that case.
 */
private object SnapshotPolicyFixture : IrGenerationExtension {
    override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
        val file = moduleFragment.files.single { source ->
            source.declarations.any { it is IrClass && it.name.asString() == "Small" }
        }
        val methods = file.declarations.filterIsInstance<IrSimpleFunction>().associateBy { it.name.asString() }
        fun probe(name: String) = SnapshotProbe(pluginContext, methods.getValue(name))
        val small = probe("small")
        small.checkChain()
        small.checkLocalExport()
        probe("packed").checkPackedExport()
        probe("inherited").expectMarker(false)
        probe("guarded").expectMarker(false)
        verifyStaticFields(pluginContext, file, small.terminal, methods)
    }

    /**
     * An initializer that declines after a holder has been selected must not
     * reserve a slot or consume capacity. Fill the remaining budget exactly,
     * then run a reader from the second holder in the compiled box.
     */
    private fun verifyStaticFields(
        context: IrPluginContext,
        file: IrFile,
        call: IrCall,
        methods: Map<String, IrSimpleFunction>
    ) {
        val conflict = StaticQueryFields(context, "Occupied")
        check(conflict.read(file, call, 1) { error("name collision") } == null)
        conflict.finish(file)
        val fields = StaticQueryFields(context, "SnapshotTest")
        val budget = StaticQueryFields.MAX_INITIALIZER_UNITS
        check(fields.read(file, call, 0) { error("zero weight") } == null)
        check(fields.read(file, call, budget + 1) { error("oversized initializer") } == null)
        check(fields.read(file, call, budget) { null } == null)
        val first = checkNotNull(fields.read(file, call, 1) { it.irString("first") })
        check(fields.read(file, call, budget - 1) { null } == null)
        val last = checkNotNull(fields.read(file, call, budget - 1) { it.irString("last") })
        val overflow = checkNotNull(fields.read(file, call, 1) { it.irString("overflow") })
        check(first.symbol.owner.parent === last.symbol.owner.parent)
        check(first.symbol.owner.parent !== overflow.symbol.owner.parent)
        check(last.symbol.owner.name.asString() == "read1")
        check(overflow.symbol.owner.name.asString() == "read0")
        fields.finish(file)
        // Use the emitted readers instead of merely inspecting their declarations.
        methods.getValue("firstSite").returnReader(context, first)
        methods.getValue("lastSite").returnReader(context, last)
        methods.getValue("nextSite").returnReader(context, overflow)
    }

    private fun IrSimpleFunction.returnReader(context: IrPluginContext, reader: IrCall) {
        body = DeclarationIrBuilder(context, symbol).irBlockBody { +irReturn(reader) }
    }
}

/** Each probe uses a fresh policy cache, just as a new compilation does. */
private class SnapshotProbe(private val context: IrPluginContext, function: IrSimpleFunction) {
    val terminal = ((function.body as IrBlockBody).statements.single() as IrReturn).value as IrCall
    private val start = terminal.arguments[0] as IrCall
    private val builder = DeclarationIrBuilder(context, function.symbol)
    private val export: IrBlockBody
        get() {
            val entity = requireNotNull(start.typeArguments.single()?.classOrNull).owner
            return entity.declarations.filterIsInstance<IrSimpleFunction>()
                .single { it.name == KPojoMembers.toDataMap && it.body != null }.body as IrBlockBody
        }

    /** Preserve the original call for the JVM verifier, including on a failed assertion. */
    fun expectMarker(expected: Boolean) {
        val selections = ImmediateSelections(context)
        val original = start.arguments[1]
        try {
            selections.record(start, start, 1, constructor = true)
            selections.consume(terminal)
            check((start.arguments[1] is IrGetObjectValue) == expected) { "Unexpected snapshot policy for ${start.typeArguments}" }
        } finally {
            start.arguments[1] = original
        }
    }

    /** Still-cascading, escaped and explicit-callback calls must retain their eager export. */
    fun checkChain() {
        val selections = ImmediateSelections(context)
        val original = start.arguments[1]
        selections.record(start, start, 1)
        selections.consume(terminal)
        check(start.arguments[1] === original)
        selections.record(start, start, 1, constructor = true)
        selections.finish()
        selections.consume(terminal)
        check(start.arguments[1] === original)
        start.withArgument(0, builder.irString("different receiver")) { expectMarker(false) }
        start.withArgument(1, builder.irString("explicit callback")) { expectMarker(false) }
        start.withArgument(1, requireNotNull(start.arguments[0])) { expectMarker(false) }
        expectMarker(true)
    }

    /**
     * Reject a write to another map, a computed key or a non-field value.
     * A read of the right field through an unrelated receiver is unsafe too.
     */
    fun checkLocalExport() {
        val statements = export.statements
        val map = statements.first() as IrVariable
        val factory = map.initializer as IrCall
        val write = statements[1] as IrCall
        val label = requireNotNull(write.arguments[1])
        val read = write.arguments[2] as IrGetField
        checkLocalIdentity(map, statements.last() as IrReturn, label)
        factory.withArgument(0, label) { expectMarker(false) }
        write.withArgument(0, label) { expectMarker(false) }
        write.withArgument(1, read) { expectMarker(false) }
        write.withArgument(2, label) { expectMarker(false) }
        val receiver = read.receiver
        try {
            read.receiver = null
            expectMarker(false)
            read.receiver = start.arguments[0]
            expectMarker(false)
        } finally {
            read.receiver = receiver
        }
        expectMarker(true)
    }

    /** The exported object must be exactly the local initialized by the generated factory. */
    private fun checkLocalIdentity(map: IrVariable, result: IrReturn, label: IrExpression) {
        val factory = map.initializer
        val original = result.value
        try {
            map.initializer = null
            expectMarker(false)
            map.initializer = start
            expectMarker(false)
            map.initializer = factory
            result.value = label
            expectMarker(false)
        } finally {
            map.initializer = factory
            result.value = original
        }
    }

    /** A short, odd, reordered or computed vararg cannot be treated as an unobservable snapshot. */
    fun checkPackedExport() {
        val factory = (export.statements.single() as IrReturn).value as IrCall
        val slots = factory.arguments.single() as IrVararg
        val values = slots.elements.map { it as IrExpression }
        fun reject(entries: List<IrExpression>) {
            val changed = builder.irVararg(slots.varargElementType, entries)
            factory.withArgument(0, changed) { expectMarker(false) }
        }
        expectMarker(true)
        reject(values.take(8))
        reject(values.dropLast(1))
        reject(values.drop(1) + values.first())
        reject(values.dropLast(1) + builder.irString("computed"))
        factory.withArgument(0, values.first()) { expectMarker(false) }
        expectMarker(true)
    }

    private inline fun IrCall.withArgument(index: Int, replacement: IrExpression, checkPolicy: () -> Unit) {
        val previous = arguments[index]
        try {
            arguments[index] = replacement
            checkPolicy()
        } finally {
            arguments[index] = previous
        }
    }
}
