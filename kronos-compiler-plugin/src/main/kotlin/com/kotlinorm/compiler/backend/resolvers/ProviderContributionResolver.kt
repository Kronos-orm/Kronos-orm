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

package com.kotlinorm.compiler.backend.resolvers

import com.kotlinorm.compiler.backend.utils.collectConcreteEnumLeaves
import com.kotlinorm.compiler.backend.utils.concreteEnumClassOrNull
import com.kotlinorm.compiler.backend.utils.declaredType
import com.kotlinorm.compiler.backend.utils.propertyMapping
import com.kotlinorm.compiler.core.ErrorReporter
import com.kotlinorm.compiler.model.MappingAction
import com.kotlinorm.compiler.utils.ErrorMessages
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrSimpleType
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.defaultType
import org.jetbrains.kotlin.ir.util.defaultType
import org.jetbrains.kotlin.ir.util.file
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.properties

internal data class ProviderContributions(
    val kPojoClasses: List<IrClass>,
    val enumClasses: List<IrClass>,
    val staticMetadataTypes: List<IrSimpleType>
) {
    fun isEmpty(): Boolean =
        kPojoClasses.isEmpty() && enumClasses.isEmpty() && staticMetadataTypes.isEmpty()

    /**
     * Keep the registration order of the unpartitioned body. All factories precede
     * enum readers, which in turn precede type descriptors. Small providers need
     * no extra methods and keep their original mixed contribution.
     */
    fun batches(limit: Int): List<ProviderContributions> {
        if (kPojoClasses.size + enumClasses.size + staticMetadataTypes.size <= limit) return listOf(this)
        return buildList {
            kPojoClasses.chunked(limit).forEach { add(ProviderContributions(it, emptyList(), emptyList())) }
            enumClasses.chunked(limit).forEach { add(ProviderContributions(emptyList(), it, emptyList())) }
            staticMetadataTypes.chunked(limit).forEach { add(ProviderContributions(emptyList(), emptyList(), it)) }
        }
    }
}

/**
 * Resolves declaration ownership once, before the generator appends synthetic files.
 *
 * Input:  User.kt declares User(status: Status), Status.kt declares Status,
 *         and Query.kt calls queryList<User>().
 * Output: User.kt owns the User factory, Status.kt owns the enum factory, and
 *         Query.kt owns its result descriptor. A module provider combines all three.
 *
 * FIR knows the declared types. Only IR sees the final files, materialized projections
 * and substituted type graph. A dependency KLIB can contain header-only stubs, so its
 * producer must contribute the factories for its own declarations.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal class ProviderContributionResolver(
    private val pluginContext: IrPluginContext,
    module: IrModuleFragment,
    kPojoClasses: Collection<IrClass>,
    staticallyTypedEnums: Collection<IrClass>,
    errorReporter: ErrorReporter,
) {
    private val files = module.files.toSet()
    private val models = kPojoClasses.filter { it.belongsToModule() }
        .distinctBy { it.fqNameWhenAvailable ?: it.symbol }
        .sortedBy { it.fqNameWhenAvailable?.asString() ?: it.name.asString() }
    private val factories = models.filter { it.isGeneratedFactoryCandidate() }
    private val enums = resolveEnums(staticallyTypedEnums + module.accessibleSourceEnums(), errorReporter)

    // A synthetic projection keeps the original file entry even when its IrFile is distinct.
    private val modelsByFile by lazy { models.groupBy { it.file.fileEntry.name } }
    private val factoriesByFile by lazy { factories.groupBy { it.file.fileEntry.name } }
    private val enumsByFile by lazy { enums.groupBy { it.file.fileEntry.name } }

    fun forModule(queryTypes: Collection<IrType>): ProviderContributions =
        contributions(models, factories, enums, queryTypes)

    fun forSource(file: IrFile, queryTypes: Collection<IrType>): ProviderContributions {
        val name = file.fileEntry.name
        return contributions(
            modelsByFile[name].orEmpty(),
            factoriesByFile[name].orEmpty(),
            enumsByFile[name].orEmpty(),
            queryTypes,
        )
    }

    private fun IrClass.belongsToModule(): Boolean = runCatching { file in files }.getOrDefault(false)

    /** Direct scalar enum properties require a factory. Nested and serialized enums are optional. */
    private fun resolveEnums(roots: Collection<IrClass>, errorReporter: ErrorReporter): List<IrClass> {
        val required = roots.toMutableSet()
        val discovered = linkedSetOf<IrClass>()
        collectFieldEnums(required, discovered)
        return (required + discovered).filter { it.belongsToModule() }.filter { enumClass ->
            val accessible = enumClass.isAccessibleFromGeneratedProvider()
            if (!accessible && enumClass in required) {
                errorReporter.reportError(
                    enumClass,
                    ErrorMessages.inaccessibleEnumMetadata(enumClass.fqNameWhenAvailable)
                )
            }
            accessible
        }.sortedBy { it.fqNameWhenAvailable?.asString() ?: it.name.asString() }
    }

    /**
     * A direct enum column needs a registered factory. Serialized values can instead
     * delegate to their codec, so their enum leaves are optional metadata.
     */
    private fun collectFieldEnums(required: MutableSet<IrClass>, discovered: MutableSet<IrClass>) {
        for (model in factories) {
            for (property in model.properties) {
                // Source fields already have FIR mappings. IR-only projections expose the same
                // flags through their copied annotations, including serialization on aliases.
                val mapping = property.propertyMapping()
                if (mapping.ignores(MappingAction.ALL)) continue
                if (mapping.cascade && !mapping.serialized) continue
                val type = property.declaredType() ?: continue
                if (!mapping.serialized) type.concreteEnumClassOrNull()?.let(required::add)
                type.collectConcreteEnumLeaves(discovered)
            }
        }
    }

    /**
     * Collect static descriptors starting from explicit query results, model fields and enums. Keep
     * descriptor roots independent of factory eligibility because a model can participate in metadata
     * without being constructible by this provider.
     */
    private fun contributions(
        metadataModels: List<IrClass>,
        factoryModels: List<IrClass>,
        enumClasses: List<IrClass>,
        queryTypes: Collection<IrType>,
    ): ProviderContributions {
        val staticMetadataTypes = with(pluginContext) {
            collectStaticTypeMetadataTypes(buildList {
                addAll(queryTypes)
                addAll(metadataModels.map { it.defaultType })
                addAll(enumClasses.map { it.defaultType })
                metadataModels.forEach { kPojo ->
                    kPojo.properties.mapNotNullTo(this) { it.declaredType() }
                }
            })
        }
        return ProviderContributions(factoryModels, enumClasses, staticMetadataTypes)
    }

    /** Declaration ownership keeps factories available when only a later use site is recompiled. */
    private fun IrModuleFragment.accessibleSourceEnums(): List<IrClass> = buildList {
        fun collect(declaration: IrClass) {
            if (declaration.kind == ClassKind.ENUM_CLASS && declaration.isAccessibleFromGeneratedProvider()) {
                add(declaration)
            }
            declaration.declarations.filterIsInstance<IrClass>().forEach(::collect)
        }
        files.forEach { it.declarations.filterIsInstance<IrClass>().forEach(::collect) }
    }
}
