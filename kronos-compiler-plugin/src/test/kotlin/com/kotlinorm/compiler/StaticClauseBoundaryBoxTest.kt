/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package com.kotlinorm.compiler

import com.kotlinorm.compiler.backend.transformers.MAX_STATIC_PREDICATE_DEPTH
import com.kotlinorm.compiler.backend.transformers.MAX_STATIC_PREDICATE_LEAVES
import com.kotlinorm.compiler.backend.transformers.StaticQueryAst
import com.kotlinorm.compiler.backend.transformers.StaticQueryCallback
import com.kotlinorm.compiler.backend.transformers.StaticQueryLowering
import com.kotlinorm.compiler.backend.transformers.StaticQueryLowering.Inputs
import com.kotlinorm.compiler.utils.KTableForConditionFqName
import com.kotlinorm.compiler.utils.KTableForSelectFqName
import com.kotlinorm.compiler.utils.KTableForSortFqName
import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.jetbrains.kotlin.compiler.plugin.registerExtension
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.builders.irAs
import org.jetbrains.kotlin.ir.builders.irBlockBody
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irGet
import org.jetbrains.kotlin.ir.builders.irImplicitCast
import org.jetbrains.kotlin.ir.builders.irInt
import org.jetbrains.kotlin.ir.builders.irNull
import org.jetbrains.kotlin.ir.builders.irReturn
import org.jetbrains.kotlin.ir.builders.irString
import org.jetbrains.kotlin.ir.builders.irUnit
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.test.builders.TestConfigurationBuilder
import org.jetbrains.kotlin.test.model.TestModule
import org.jetbrains.kotlin.test.services.EnvironmentConfigurator
import org.jetbrains.kotlin.test.services.TestServices
import org.junit.jupiter.api.Test

/** Check real callbacks before JVM lowering, then run the original consumers. */
class StaticClauseBoundaryBoxTest : AbstractKronosJvmBoxSuite("condition") {
    override fun configure(builder: TestConfigurationBuilder) {
        super.configure(builder)
        builder.useConfigurators(::ClauseBoundaryConfigurator)
    }

    @Test
    fun staticRecorderBoundaries() = box("staticRecorderBoundaries")

    @Test
    fun staticClauseFallbacks() = box("staticClauseFallbacks")
}

@OptIn(ExperimentalCompilerApi::class)
private class ClauseBoundaryConfigurator(services: TestServices) : EnvironmentConfigurator(services) {
    override fun CompilerPluginRegistrar.ExtensionStorage.registerCompilerExtensions(
        module: TestModule,
        configuration: CompilerConfiguration
    ) {
        if (module.files.any { it.name == "staticRecorderBoundaries.kt" }) {
            IrGenerationExtension.registerExtension(RecorderBoundaries)
        }
    }
}

/** Change one input at a time and restore it before code generation. No substitute IR is executed. */
private inline fun IrCall.withInput(index: Int, input: IrExpression?, verify: () -> Unit) {
    val original = arguments[index]
    try {
        arguments[index] = input
        verify()
    } finally {
        arguments[index] = original
    }
}

private object RecorderBoundaries : IrGenerationExtension {
    override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
        val file = moduleFragment.files.single { file ->
            file.declarations.any { it is IrClass && it.name.asString() == "BoundaryRow" }
        }
        val row = file.declarations.filterIsInstance<IrClass>().single { it.name.asString() == "BoundaryRow" }
        val functions = file.declarations.filterIsInstance<IrSimpleFunction>().associateBy { it.name.asString() }
        fun clause(name: String, method: String = "where", scope: FqName = KTableForConditionFqName): Recorder {
            val calls = mutableListOf<IrCall>()
            functions.getValue(name).acceptChildrenVoid(object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) {
                    if (element is IrCall && element.symbol.owner.name.asString() == method) calls.add(element)
                    element.acceptChildrenVoid(this)
                }
            })
            return Recorder(pluginContext, file, row, calls.single(), scope)
        }
        clause("named").apply {
            callbackBoundaries()
            namedField()
        }
        clause("scalar").typedColumn()
        clause("pair").pair()
        clause("members").membership()
        clause("grouped", "groupBy", KTableForSelectFqName).grouping()
        clause("grouped", "orderByDesc", KTableForSortFqName).ordering()
        clause("tree").logical()
    }
}

/** Every positive match uses the compiler's actual symbols, receiver and capture declarations. */
private class Recorder(
    private val context: IrPluginContext,
    private val file: IrFile,
    row: IrClass,
    private val call: IrCall,
    private val scope: FqName
) {
    private val callback = checkNotNull(StaticQueryCallback.match(call, scope))
    private val builder = DeclarationIrBuilder(context, callback.function.symbol)
    private val root = callback.recorder
    private val input = Inputs(root, row)
    private val lowering = StaticQueryLowering(context)
    private val otherRow = builder.irGet(callback.scope)
    private val otherScope = builder.irGet(callback.row)
    private val absent = builder.irString("unknownField")
    private val badSite = builder.irString("fir_bad-site")

    /** Rejecting a shape must not publish a new call or partially rewrite the old callback. */
    private fun IrCall.reject(index: Int, value: IrExpression?) {
        withInput(index, value) {
            check(lowering.lower(file, call) == null) { "Accepted ${symbol.owner.name} argument $index" }
        }
        check(StaticQueryCallback.match(call, scope)?.recorder === root)
    }

    fun callbackBoundaries() {
        check(StaticQueryCallback.match(call, KTableForSortFqName) == null)
        call.reject(0, null)
        call.reject(1, builder.irNull())
        root.reject(0, otherScope)
        check(!callback.fixed(otherRow) && !callback.fixed(otherScope))
        check(!callback.fixed(builder.irNull()) && callback.fixed(builder.irInt(0)))
        val function = callback.function
        val original = function.body
        try {
            fun matches() = StaticQueryCallback.match(call, scope)?.recorder === root
            function.body = null
            check(!matches())
            function.body = builder.irBlockBody { +root; +irReturn(irNull()) }
            check(matches())
            function.body = builder.irBlockBody { +root; +irReturn(irUnit()) }
            check(matches())
            function.body = builder.irBlockBody { +root; +irReturn(irInt(1)) }
            check(!matches())
            function.body = builder.irBlockBody { +root; +irUnit() }
            check(!matches())
            function.body = builder.irBlockBody { +irReturn(irNull()) }
            check(!matches())
            function.body = builder.irBlockBody { +irAs(root, root.type) }
            check(!matches())
            function.body = builder.irBlockBody { +irUnit(); +root; +irReturn(irNull()) }
            check(!matches())
        } finally {
            function.body = original
        }
    }

    fun namedField() {
        val binding = checkNotNull(input.where(callback, context))
        val node = binding.ast as StaticQueryAst.Comparison
        check(node.parameter == "id" && node.site == null && node.column == "row_key")
        val field = root.arguments[3] as IrCall
        field.reject(0, otherRow)
        field.reject(1, builder.irInt(1))
        field.reject(1, absent)
        root.reject(3, builder.irNull())
        root.reject(4, otherScope)
        root.reject(4, null)
        root.reject(1, badSite)
        root.reject(1, builder.irString("manual"))
        root.reject(1, builder.irString("fir_" + "a".repeat(125)))
        root.withInput(1, builder.irString("fir_" + "A".repeat(124))) { check(input.site(1)) }
    }

    fun typedColumn() {
        val node = checkNotNull(input.where(callback, context)).ast as StaticQueryAst.Comparison
        check(node.parameter == null && node.table == "ledger_2026" && node.site != null)
        root.reject(2, builder.irUnit())
        root.reject(3, otherRow)
        root.reject(4, absent)
        root.reject(4, builder.irInt(1))
        root.reject(5, builder.irNull())
        root.reject(6, call.arguments[0])
        root.reject(6, builder.irUnit())
        val operator = checkNotNull(root.arguments[2])
        root.reject(2, builder.irAs(operator, operator.type))
        root.withInput(2, builder.irImplicitCast(operator, operator.type)) {
            check(input.comparison(1, true, "id")?.parameter == "idMin")
        }
    }

    fun pair() {
        val binding = checkNotNull(input.where(callback, context))
        val pair = binding.ast as StaticQueryAst.Pair
        val left = root.arguments[4] as IrCall
        val right = root.arguments[6] as IrCall
        check(pair.left.site != pair.right.site && pair.connective.owner.name.asString() == "Or")
        check(binding.inputs[1] === left.arguments[3] && binding.inputs[4] === right.arguments[3])
        root.reject(2, left.arguments[1])
        root.reject(3, otherRow)
        root.reject(4, builder.irNull())
        root.reject(5, left)
        root.reject(6, root.arguments[5])
        left.reject(0, badSite)
        right.reject(0, left.arguments[0])
        left.reject(1, root.arguments[2])
        right.reject(1, builder.irInt(1))
        left.reject(2, absent)
        right.reject(2, builder.irNull())
        left.reject(3, otherScope)
        right.reject(3, builder.irNull())
    }

    fun membership() {
        val node = checkNotNull(input.where(callback, context)).ast as StaticQueryAst.Membership
        check(node.negated && node.parameter == "idList" && node.column == "row_key")
        val inner = root.arguments[1] as IrCall
        val field = inner.arguments[2] as IrCall
        root.reject(1, builder.irNull())
        root.reject(1, field)
        inner.reject(0, otherScope)
        inner.reject(1, badSite)
        inner.reject(2, builder.irNull())
        inner.reject(3, builder.irNull())
        inner.reject(3, builder.irInt(1))
        inner.reject(4, builder.irInt(0))
        field.reject(1, absent)
    }

    fun grouping() {
        check(input.group(callback)?.ast == StaticQueryAst.Group("row_key"))
        root.reject(1, otherRow)
        root.reject(2, absent)
        root.reject(2, builder.irNull())
        root.reject(3, badSite)
    }

    fun ordering() {
        fun checkDirection(descending: Boolean, expected: Boolean) {
            check(input.order(callback, descending)?.ast == StaticQueryAst.Order("row_key", expected))
        }
        checkDirection(true, false)
        root.withInput(3, builder.irString("desc")) { checkDirection(false, true) }
        root.withInput(3, builder.irString("")) {
            checkDirection(false, false)
            checkDirection(true, true)
        }
        root.reject(1, otherRow)
        root.reject(2, absent)
        root.reject(2, builder.irNull())
        root.reject(3, builder.irString("descending"))
        root.reject(4, badSite)
        root.reject(5, builder.irInt(0))
    }

    /** One invalid leaf must keep the whole tree dynamic, including previously matched siblings. */
    fun logical() {
        val branch = root.arguments[3] as IrCall
        val scalar = branch.arguments[2] as IrCall
        val members = branch.arguments[3] as IrCall
        val named = root.arguments[4] as IrCall
        root.reject(1, badSite)
        root.reject(2, named.arguments[2])
        root.reject(3, builder.irNull())
        root.reject(4, builder.irNull())
        branch.reject(0, badSite)
        branch.reject(1, named.arguments[2])
        scalar.reject(0, otherScope)
        scalar.reject(1, badSite)
        scalar.reject(3, otherRow)
        scalar.reject(4, absent)
        scalar.reject(4, builder.irNull())
        scalar.reject(6, builder.irNull())
        scalar.reject(6, named)
        members.reject(2, otherRow)
        members.reject(3, builder.irInt(1))
        members.reject(4, builder.irNull())
        named.reject(3, otherRow)
        named.reject(2, root.arguments[2])
        oversizedPredicates(branch, scalar)
    }

    /** Reuse one real leaf so depth and breadth are the only constraints being exercised. */
    private fun oversizedPredicates(branch: IrCall, leaf: IrCall) {
        fun and(left: IrCall, right: IrCall) = builder.irCall(branch.symbol).apply {
            arguments[0] = branch.arguments[0]
            arguments[1] = branch.arguments[1]
            arguments[2] = left
            arguments[3] = right
        }
        var deep = leaf
        repeat(MAX_STATIC_PREDICATE_DEPTH) { deep = and(deep, leaf) }
        root.reject(3, deep)

        fun balanced(leaves: Int): IrCall {
            if (leaves == 1) return leaf
            val half = leaves / 2
            return and(balanced(half), balanced(leaves - half))
        }
        // The root still has its original right-hand named comparison.
        root.reject(3, balanced(MAX_STATIC_PREDICATE_LEAVES))
    }
}
