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

import org.junit.jupiter.api.Test

/**
 * Verifies metadata extracted from KPojo declarations and annotations.
 *
 * The suite covers table names, column annotations, common strategies, and ignore
 * rules as they appear in generated `__columns` and related KPojo metadata properties.
 */
class KPojoFieldMetadataBoxTest : AbstractKronosJvmBoxSuite("kpojoFieldMetadata") {
    /**
     * Verifies table name metadata from `@Table` and naming strategy fallback.
     */
    @Test
    fun tableMetadata() = box("tableMetadata")

    /** Check naming precedence on entities, inherited fields, strategy fields and generated projections. */
    @Test
    fun entityNaming() = box("entityNaming")

    /**
     * Verifies generated column metadata from column-related annotations.
     */
    @Test
    fun columnMetadata() = box("columnMetadata")

    /** Request generated members before an inferred field type and a custom getter are resolved. */
    @Test
    fun resolvedEntityMembers() = box("resolvedEntityMembers")

    /** Empty read-only descriptor lists can be shared while columns and strategies stay local. */
    @Test
    fun constructionMetadata() = box("constructionMetadata")

    /** Reuse immutable type graphs for complete substituted types without aliasing different projections. */
    @Test
    fun sharedTypeDescriptors() = box("sharedTypeDescriptors")

    /** Delayed materialization captures configuration and retains complete, instance-local metadata. */
    @Test
    fun deferredColumns() = box("deferredColumns")

    /** Java platform fields keep Kotlin nullability separate from SQL constraints. */
    @Test
    fun platformFieldMetadata() = box("platformFieldMetadata")

    /** Verify substituted parent columns and the strategy bound to the same inherited field. */
    @Test
    fun inheritedColumnMetadata() = box("inheritedColumnMetadata")

    /** Verify annotations and runtime storage on an anonymous object with no named entity declaration. */
    @Test
    fun anonymousFieldMetadata() = box("anonymousFieldMetadata")

    /** Kotlin owns the KPojo contract only when that interface is delegated. */
    @Test
    fun delegatedEntityContract() = box("delegatedEntityContract")

    /** Verify that a local model binds its generic ancestors to concrete iterable and map types. */
    @Test
    fun scopedParameterMetadata() = box("scopedParameterMetadata")

    /** Verify that binary visibility and local overrides affect inherited strategies and columns together. */
    @Test
    fun binaryFieldPolicies() = box("binaryFieldPolicies")

    /** Verify compound relation policies and explicitly empty annotation arrays. */
    @Test
    fun cascadeFieldPolicies() = box("cascadeFieldPolicies")

    /** Preserve nested projection variance and unsigned array elements in the runtime descriptors. */
    @Test
    fun projectedContainerMetadata() = box("projectedContainerMetadata")

    /**
     * Verifies generated common strategy metadata such as primary key and lifecycle fields.
     */
    @Test
    fun strategyMetadata() = box("strategyMetadata")

    /**
     * Verifies class-level and property-level common strategy disable metadata.
     */
    @Test
    fun strategyDisableMetadata() = box("strategyDisableMetadata")

    /**
     * Verifies ignore rules that control generated column and map-conversion behavior.
     */
    @Test
    fun ignoreRules() = box("ignoreRules")

    /**
     * Verifies @Ignore without explicit targets behaves as IgnoreAction.ALL.
     */
    @Test
    fun defaultIgnoreRules() = box("defaultIgnoreRules")

    /**
     * Verifies richer column metadata including primary-key variants and cascade exclusion.
     */
    @Test
    fun richColumnMetadata() = box("richColumnMetadata")

    /**
     * Verifies inferred KColumnType metadata for Kotlin and Java field types.
     */
    @Test
    fun inferredColumnTypeMatrix() = box("inferredColumnTypeMatrix")

    /**
     * Verifies compiler-generated static type descriptors on KPojo fields and providers.
     */
    @Test
    fun staticTypeMetadata() = box("staticTypeMetadata")
}
