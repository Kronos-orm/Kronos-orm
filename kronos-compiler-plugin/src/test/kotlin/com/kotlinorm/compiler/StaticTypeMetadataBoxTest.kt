/**
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.kotlinorm.compiler

import com.kotlinorm.compiler.backend.generators.createColumns
import com.kotlinorm.compiler.backend.generators.createKronosSpecialField
import com.kotlinorm.compiler.backend.generators.createTableIndexes
import com.kotlinorm.compiler.backend.generators.createTableName
import com.kotlinorm.compiler.backend.resolvers.staticClassifierKey
import com.kotlinorm.compiler.utils.EntityStrategy
import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.jetbrains.kotlin.compiler.plugin.registerExtension
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.fir.extensions.FirExtensionRegistrar
import org.jetbrains.kotlin.ir.builders.irBlockBody
import org.jetbrains.kotlin.ir.builders.irReturn
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrSimpleType
import org.jetbrains.kotlin.test.builders.TestConfigurationBuilder
import org.jetbrains.kotlin.test.model.TestModule
import org.jetbrains.kotlin.test.services.EnvironmentConfigurator
import org.jetbrains.kotlin.test.services.TestServices
import org.junit.jupiter.api.Test

/** Verifies static type metadata emitted for query task construction and typed terminal calls. */
class StaticTypeMetadataBoxTest : AbstractKronosJvmBoxSuite("staticTypeMetadata") {
    override fun configure(builder: TestConfigurationBuilder) {
        super.configure(builder)
        builder.useConfigurators(::TableMetadataConfigurator)
    }

    @Test
    fun boundedMetadata() = box("boundedMetadata")

    @Test
    fun projectedContainerMetadata() = box("projectedContainerMetadata")

    @Test
    fun irTableMetadata() = box("irTableMetadata")

    @Test
    fun directAtomicQueryTask() = box("directAtomicQueryTask")

    @Test
    fun typedTerminalCalls() = box("typedTerminalCalls")

    @Test
    fun explicitScalarTerminalFallback() = box("explicitScalarTerminalFallback")

    @Test
    fun scalarFactoryCompatibility() = box("scalarFactoryCompatibility")

    @Test
    fun metadataPhaseAgreement() = box("metadataPhaseAgreement")

    @Test
    fun selectorAbiFallback() = box("selectorAbiFallback")

    @Test
    fun dynamicAndExplicitTargetMetadata() = box("dynamicAndExplicitTargetMetadata")
}

/** Register the metadata probes only for boxes that supply their corresponding source stubs. */
@OptIn(ExperimentalCompilerApi::class)
private class TableMetadataConfigurator(services: TestServices) : EnvironmentConfigurator(services) {
    override fun CompilerPluginRegistrar.ExtensionStorage.registerCompilerExtensions(
        module: TestModule,
        configuration: CompilerConfiguration
    ) {
        if (module.files.any { it.name == "boundedMetadata.kt" }) {
            FirExtensionRegistrar.registerExtension(BoundedMetadataRegistrar())
        }
        if (module.files.any { it.name == "irTableMetadata.kt" }) {
            IrGenerationExtension.registerExtension(TableMetadataFixture)
        }
        if (module.files.any { it.name == "scalarFactoryCompatibility.kt" }) {
            IrGenerationExtension.registerExtension(ScalarFactoryCompatibilityFixture)
        }
        if (module.files.any { it.name == "metadataPhaseAgreement.kt" }) {
            FirExtensionRegistrar.registerExtension(BoundedMetadataRegistrar())
            IrGenerationExtension.registerExtension(ScalarFactoryCompatibilityFixture)
        }
        if (module.files.any { it.name == "selectorAbiFallback.kt" }) {
            IrGenerationExtension.registerExtension(SelectorAbiFixture)
        }
    }
}

/** Run production IR generators against an annotated class with no FIR KPojo checker results. */
@OptIn(UnsafeDuringIrConstructionAPI::class)
private object TableMetadataFixture : IrGenerationExtension {
    /**
     * Supply executable getters only in this fixture. The box checks the generated table, field and
     * index objects at runtime, independent of how the backend represents lists and varargs.
     */
    override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
        val declarations = moduleFragment.files.flatMap { it.declarations }
        val schemas = declarations.filterIsInstance<IrClass>().associateBy { it.name.asString() }
        val schema = schemas.getValue("EventSchema")
        val deleteStrategies = mapOf(
            "generatedDefaultDelete" to schema,
            "generatedSoftDelete" to schemas.getValue("SoftDeleteSchema"),
            "generatedDisabledField" to schemas.getValue("DisabledFieldSchema"),
            "generatedDisabledTable" to schemas.getValue("DisabledTableSchema"),
        )
        verifyParameterKeys(schema)

        // Bind each return to the stub that owns its body. Unrelated functions retain their source.
        for (function in declarations.filterIsInstance<IrSimpleFunction>()) {
            val builder = DeclarationIrBuilder(pluginContext, function.symbol)
            val result = when (function.name.asString()) {
                "generatedColumns" -> with(pluginContext) { builder.createColumns(schema, schema, null, emptySet()) }
                "generatedTable" -> with(pluginContext) { builder.createTableName(schema) }
                "generatedIndexes" -> with(pluginContext) { builder.createTableIndexes(schema) }
                else -> {
                    val owner = deleteStrategies[function.name.asString()] ?: continue
                    with(pluginContext) { builder.createKronosSpecialField(owner, EntityStrategy.LOGIC_DELETE) }
                }
            }
            function.body = builder.irBlockBody { +irReturn(result.expression) }
        }
    }

    /** A method's own type slot must not collide with a slot inherited from its enclosing class. */
    private fun verifyParameterKeys(schema: IrClass) {
        val methods = schema.declarations.filterIsInstance<IrSimpleFunction>().associateBy { it.name.asString() }
        val methodSlot = methods.getValue("mirror").returnType as IrSimpleType
        val classSlot = methods.getValue("key").returnType as IrSimpleType
        check(methodSlot.staticClassifierKey() == "type-parameter:metadatatest.EventSchema.mirror:A:0")
        check(classSlot.staticClassifierKey() == "type-parameter:metadatatest.EventSchema:B:1")
    }
}
