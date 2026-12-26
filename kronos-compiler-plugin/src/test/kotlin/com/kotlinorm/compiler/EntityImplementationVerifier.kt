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

import com.kotlinorm.compiler.utils.AppendGeneratedEntityFieldId
import com.kotlinorm.compiler.utils.GeneratedEntityMapId
import com.kotlinorm.compiler.utils.GeneratedEntitySnapshotId
import com.kotlinorm.compiler.utils.KPojoFqName
import com.kotlinorm.compiler.utils.KPojoMembers
import com.kotlinorm.compiler.utils.NamingStrategyMembers
import com.kotlinorm.compiler.utils.NewColumnsName
import com.kotlinorm.compiler.utils.entityMetadataNames
import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrProperty
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrSetField
import org.jetbrains.kotlin.ir.expressions.IrVararg
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.test.model.TestFile

/** Fail a source entity box test if a missing FIR implementation would otherwise be masked by IR. */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal class EntityImplementationVerifier private constructor(
    private val targets: Set<String>,
) : IrGenerationExtension {
    companion object {
        private const val ANONYMOUS_ROW = "<anonymous KPojo>"
        private const val INDEXED_ROW = "IndexedWriteRow"
        private val namingRows = setOf("ExactName", "CustomRow", "PinnedRow", "DynamicRow", "UserURLLog", "MixedRow", "FixedColumn")
        // Counts after TO_MAP filtering: 4, 0, and 13, including explicitly null values.
        private val snapshotCapacities = mapOf("MapUser" to 6, "EmptyExport" to 0, "WideExport" to 18)
        private val fixtures = mapOf(
            "kpojoGeneratedBodies/toDataMap.kt" to snapshotCapacities.keys,
            "kpojoGeneratedBodies/indexedWritesRespectNames.kt" to setOf(INDEXED_ROW),
            "kpojoFieldMetadata/entityNaming.kt" to namingRows,
            "kpojoFieldMetadata/deferredColumns.kt" to setOf("DeferredRow"),
            "staticTypeMetadata/projectedContainerMetadata.kt" to setOf("ProjectedFields"),
            "kpojoFieldMetadata/resolvedEntityMembers.kt" to setOf(
                "LateRow", "NestedRow", "LocalRow", "ExplicitRow", "SingleRow", "EnumRow", "IndexedRow"
            ),
            "kpojoFieldMetadata/constructionMetadata.kt" to setOf("ConstructionRow", "EmptyRow", "RelationRow"),
            "kpojoFieldMetadata/sharedTypeDescriptors.kt" to setOf("DescriptorRow"),
            "kpojoFieldMetadata/platformFieldMetadata.kt" to setOf("PlatformRow"),
            "kpojoFieldMetadata/anonymousFieldMetadata.kt" to setOf("Owner", ANONYMOUS_ROW),
            "kpojoFieldMetadata/inheritedColumnMetadata.kt" to setOf("LeftFirst", "RightFirst", "InheritedUser"),
            "kpojoGeneratedBodies/customAccessorStorage.kt" to setOf("StoredName"),
            "kpojoFieldMetadata/projectedContainerMetadata.kt" to setOf("ProjectedContainers"),
            "kpojoFieldMetadata/cascadeFieldPolicies.kt" to setOf("RelatedRow", "PolicyOwner"),
            "kpojoFieldMetadata/scopedParameterMetadata.kt" to setOf("ScopedRow"),
        )

        /** Include the suite directory because distinct fixtures share the same Kotlin file name. */
        fun forFiles(files: List<TestFile>): EntityImplementationVerifier? {
            val targets = files.flatMap { file ->
                fixtures["${file.originalFile.parentFile.name}/${file.name}"].orEmpty()
            }.toSet()
            return if (targets.isEmpty()) null else EntityImplementationVerifier(targets)
        }
    }

    /** An object expression has no stable class name. Ignore unrelated synthetic classes. */
    private fun IrClass.fixtureName(): String =
        if (name.isSpecial && superTypes.any { it.classFqName == KPojoFqName }) ANONYMOUS_ROW else name.asString()

    /**
     * Inspect the class immediately after FIR2IR. The fixture has unrelated overloads.
     * Compare against the complete contract so missing declarations, fake overrides and
     * partially generated members cannot pass just because a particular call is unused.
     */
    override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
        val remaining = targets.toMutableSet()
        // Function bodies can contain classes absent from the package's declaration list.
        moduleFragment.acceptChildrenVoid(object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) {
                if (element is IrClass && element.fixtureName() in targets) {
                    // Check every matching object even when several share the anonymous name.
                    remaining.remove(element.fixtureName())
                    verifyContract(element)
                    if (element.fixtureName() == INDEXED_ROW) verifyIndexedWrites(element)
                    if (targets == namingRows) verifyNaming(element)
                    if (targets == snapshotCapacities.keys) {
                        verifySnapshotCapacity(element, snapshotCapacities.getValue(element.fixtureName()))
                    }
                }
                element.acceptChildrenVoid(this)
            }
        })
        check(remaining.isEmpty()) { "Missing FIR2IR fixture classes: $remaining" }
    }

    /**
     * Check signatures as well as names. IndexedRow's source get(Int) has
     * a body even if the plugin forgot to supply get(String). Require real
     * initializers for every metadata property, including unused strategies.
     */
    private fun verifyContract(row: IrClass) {
        val implemented = row.declarations.filterIsInstance<IrSimpleFunction>()
            .filter { method ->
                val expected = KPojoMembers.parameterClassIds[method.name] ?: return@filter false
                val arguments = method.parameters.filter { it.kind == IrParameterKind.Regular }
                method.body != null && arguments.map { it.type.classFqName } == expected.map { it.asSingleFqName() }
            }.map { it.name }
        val initialized = row.declarations.filterIsInstance<IrProperty>()
            .filter { it.backingField?.initializer != null }.map { it.name }

        // The fixture intentionally exercises both kinds of generated declaration.
        // Only direct final entities qualify for scalar export. Require complete FIR
        // implementations in the export fixtures, including the all-ignored case.
        val required = when (row.name.asString()) {
            INDEXED_ROW -> KPojoMembers.methods - KPojoMembers.exportValue
            in snapshotCapacities -> KPojoMembers.methods - KPojoMembers.setAt
            else -> KPojoMembers.methods - KPojoMembers.exportValue - KPojoMembers.setAt
        }
        val missingMethods = required - implemented.toSet()
        val missingProperties = entityMetadataNames - initialized.toSet()
        check(missingMethods.isEmpty() && missingProperties.isEmpty()) {
            "Missing on ${row.name} before Kronos IR: methods=$missingMethods, properties=$missingProperties"
        }
    }
}

/** A fallback-only implementation would pass the semantic checks but miss all indexed writes. */
@OptIn(UnsafeDuringIrConstructionAPI::class)
private fun verifyIndexedWrites(row: IrClass) {
    val writer = row.declarations.filterIsInstance<IrSimpleFunction>().single { it.name == KPojoMembers.setAt }
    val positions = mutableListOf<Int>()
    val names = mutableListOf<String>()
    val writes = mutableListOf<String>()
    var fallbacks = 0
    checkNotNull(writer.body).acceptChildrenVoid(object : IrVisitorVoid() {
        override fun visitElement(element: IrElement) {
            if (element is IrConst) when (val value = element.value) {
                is Int -> positions += value
                is String -> names += value
            }
            if (element is IrSetField) writes += element.symbol.owner.name.asString()
            if (element is IrCall && element.symbol.owner.name == KPojoMembers.set) fallbacks++
            element.acceptChildrenVoid(this)
        }
    })
    // A computed column occupies position one. Both ignored fields are absent from this layout.
    check(positions == listOf(0, 2, 3)) { "Unexpected indexed positions $positions" }
    check(names == listOf("id", "text", "active") && writes == names && fallbacks == 1) {
        "Indexed writes were $writes with guards $names and $fallbacks fallback calls"
    }
}

/**
 * Check the actual lowering before the backend can repair a missing initializer.
 * Explicit and fixed table names must be literals. A custom or global naming rule
 * must dispatch at construction, except for the explicitly named column in PinnedRow.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
private fun verifyNaming(row: IrClass) {
    val properties = row.declarations.filterIsInstance<IrProperty>().associateBy { it.name }
    val table = properties.getValue(KPojoMembers.tableName).backingField!!.initializer!!.expression
    val columns = properties.getValue(KPojoMembers.columns).backingField!!.initializer!!
    val name = row.name.asString()
    val fixed = name in setOf("ExactName", "UserURLLog", "FixedColumn", "MixedRow")
    check((table is IrConst) == (fixed || name == "PinnedRow")) { "Unexpected table initializer on $name" }

    // Simple fields capture globals through the template. Direct calls remain
    // mandatory when an annotation supplies a custom singleton.
    val template = name in setOf("DynamicRow", "ExactName", "UserURLLog")
    check(((columns.expression as? IrCall)?.symbol?.owner?.name == NewColumnsName) == template) {
        "Unexpected column factory on $name"
    }
    var calls = 0
    columns.acceptChildrenVoid(object : IrVisitorVoid() {
        override fun visitElement(element: IrElement) {
            if (element is IrCall && element.symbol.owner.name == NamingStrategyMembers.toDatabase) calls++
            element.acceptChildrenVoid(this)
        }
    })
    val expected = when {
        name == "PinnedRow" || name == "MixedRow" -> 1
        fixed || template -> 0
        else -> 2
    }
    check(calls == expected) { "Expected $expected naming calls in $name columns, got $calls" }
}

/**
 * Inspect the generated method before JVM lowering. The small and empty
 * exports need one capacity literal. A packed export must have exactly one
 * fresh array of the corresponding size and no per-property writes.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
private fun verifySnapshotCapacity(row: IrClass, expected: Int) {
    val export = row.declarations.filterIsInstance<IrSimpleFunction>().single {
        it.name == KPojoMembers.toDataMap && it.body != null
    }
    val capacities = mutableListOf<Any?>()
    val appendedNames = mutableListOf<Any?>()
    val snapshots = mutableListOf<IrVararg>()
    export.acceptChildrenVoid(object : IrVisitorVoid() {
        override fun visitElement(element: IrElement) {
            if (element is IrCall && element.symbol.owner.name == GeneratedEntityMapId.callableName) {
                capacities += (element.arguments.singleOrNull() as? IrConst)?.value
            }
            if (element is IrCall && element.symbol.owner.name == GeneratedEntitySnapshotId.callableName) {
                snapshots += element.arguments.singleOrNull() as? IrVararg
                    ?: error("Packed snapshot must use a fresh vararg in ${row.name}")
            }
            // Short exports still use the direct appender, including ignored-field gaps.
            if (element is IrCall && element.symbol.owner.name == AppendGeneratedEntityFieldId.callableName) {
                appendedNames += (element.arguments[1] as? IrConst)?.value
            }
            element.acceptChildrenVoid(this)
        }
    })
    val names = when (row.name.asString()) {
        "MapUser" -> listOf("id", "name", "age", "active")
        "WideExport" -> ('a'..'m').map { it.toString() }
        else -> emptyList()
    }
    if (row.name.asString() == "WideExport") {
        check(capacities.isEmpty() && appendedNames.isEmpty()) { "Wide export also populated a second map" }
        val slots = snapshots.single().elements
        // The old hint was ceil(field count / 0.75). Allocate precisely two slots per actual field.
        check(slots.size == expected * 3 / 4 * 2 && slots.all { it is IrExpression }) {
            "Expected an unspread array of ${names.size} name/value pairs for ${row.name}"
        }
        val keys = slots.indices.step(2).map { (slots[it] as? IrConst)?.value }
        check(keys == names) { "Unexpected packed snapshot keys for ${row.name}: $keys" }
    } else {
        check(snapshots.isEmpty()) { "Small export must keep its spare capacity" }
        check(appendedNames == names) { "Unexpected direct snapshot writes for ${row.name}: $appendedNames" }
        check(capacities == listOf(expected)) { "Expected capacity $expected for ${row.name}, got $capacities" }
    }
}
