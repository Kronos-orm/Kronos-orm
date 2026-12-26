/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

package com.kotlinorm.compiler

import com.kotlinorm.compiler.backend.transformers.StaticQueryAst
import com.kotlinorm.compiler.backend.transformers.constructorColumns
import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.jetbrains.kotlin.compiler.plugin.registerExtension
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.test.builders.TestConfigurationBuilder
import org.jetbrains.kotlin.test.model.TestModule
import org.jetbrains.kotlin.test.services.EnvironmentConfigurator
import org.jetbrains.kotlin.test.services.TestServices
import org.junit.jupiter.api.Test

/** Check both the optimizer's decision and the results of the actual runtime recorders. */
class ConstructorRecorderBoxTest : AbstractKronosJvmBoxSuite("constructorProjection") {
    override fun configure(builder: TestConfigurationBuilder) {
        super.configure(builder)
        builder.useConfigurators(::ConstructorRecorderConfigurator)
    }

    @Test
    fun recorderBoundaries() = box("recorderBoundaries")
}

@OptIn(ExperimentalCompilerApi::class)
private class ConstructorRecorderConfigurator(services: TestServices) : EnvironmentConfigurator(services) {
    override fun CompilerPluginRegistrar.ExtensionStorage.registerCompilerExtensions(
        module: TestModule,
        configuration: CompilerConfiguration
    ) {
        IrGenerationExtension.registerExtension(RecorderVerifier)
    }
}

/**
 * The fixture uses inline functions to keep raw recorders visible until this extension runs.
 * Inspect the original Kotlin IR without editing it. Labels, sites and owner expressions are
 * deliberately varied independently, including shapes that current FIR never emits by itself.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
private object RecorderVerifier : IrGenerationExtension {
    override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
        var pairs = 0
        var aggregates = 0
        var dynamic = 0
        moduleFragment.acceptChildrenVoid(object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) {
                if (element is IrCall) {
                    when (element.symbol.owner.name.asString()) {
                        "staticPair" -> {
                            check(element.columns() == expectedPair)
                            pairs++
                        }
                        "staticTotals" -> {
                            check(element.columns() == expectedTotals)
                            aggregates++
                        }
                        "dynamicFields" -> {
                            check(element.columns() == null) { "Unstable projection at ${element.startOffset}" }
                            dynamic++
                        }
                    }
                }
                element.acceptChildrenVoid(this)
            }
        })
        check(pairs == 1 && aggregates == 1 && dynamic >= 12) {
            "Missing recorder fixture calls: pairs=$pairs aggregates=$aggregates dynamic=$dynamic"
        }
    }

    private fun IrCall.columns() = constructorColumns(checkNotNull(arguments[0]).type)

    private val expectedPair = listOf(
        "id" to StaticQueryAst.Projection("item_id", "__kronos_arg_1"),
        "id" to StaticQueryAst.Projection("item_id", "__kronos_arg_2")
    )
    private val expectedTotals = listOf(
        "id" to StaticQueryAst.Projection("item_id", "__kronos_arg_1"),
        "id" to StaticQueryAst.UnaryProjection("max", "item_id", "__kronos_arg_2"),
        "" to StaticQueryAst.NullaryProjection("count", "__kronos_arg_3")
    )
}
