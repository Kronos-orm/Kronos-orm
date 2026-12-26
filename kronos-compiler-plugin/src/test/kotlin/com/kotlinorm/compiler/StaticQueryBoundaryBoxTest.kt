/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

package com.kotlinorm.compiler

import org.junit.jupiter.api.Test

/** Exercise compiler-owned SQL nodes and the live DSL paths that surround them. */
class StaticQueryBoundaryBoxTest : AbstractKronosJvmBoxSuite("select") {
    /** Bounds compose in source order, including partial updates when a later call fails. */
    @Test
    fun literalPageComposition() = box("literalPageComposition")

    /** Projection metadata remains local when the physical source or the output scope changes. */
    @Test
    fun staticProjectionBoundary() = box("staticProjectionBoundary")
}
