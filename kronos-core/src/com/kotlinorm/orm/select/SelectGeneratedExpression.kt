/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)

package com.kotlinorm.orm.select

import com.kotlinorm.beans.dsl.KTableForSelect
import com.kotlinorm.beans.dsl.PhysicalSelection
import com.kotlinorm.functions.compiledNullaryProjection
import com.kotlinorm.interfaces.KPojo

/**
 * Build the complete SELECT list once in the generated file holder. For example,
 * count().alias("total") has a fixed label and no source columns. Close the list
 * before publication. It contains no entity, Field, parameter value or SQL result.
 * A mixed projection still needs per-query label allocation in the normal recorder.
 */
@PublishedApi
internal fun generatedFunctionSelection(name: String, alias: String): PhysicalSelection {
    val selection = PhysicalSelection()
    check(selection.append(compiledNullaryProjection(name, alias)))
    selection.close()
    return selection
}

/** Preserve construction of the live projection context, including user factories. */
@PublishedApi
internal inline fun <T : KPojo, reified R : KPojo, reified C : KPojo> T.selectGeneratedExpression(
    selection: PhysicalSelection
): SelectClause<T, R, C> = selectGeneratedProjection<T, R, C>().apply { captureExpression(selection) }

/**
 * The single closed expression reads no row properties and needs no callback scope.
 * Keep alias resolution and rebinding for derived and dynamically routed sources.
 * SQL functions, including volatile functions, still execute on the database.
 */
@PublishedApi
internal fun SelectClause<*, *, *>.captureExpression(selection: PhysicalSelection) {
    val binding = context.sourceBinding
    if (!binding.requiresRebinding && !binding.derived) {
        context.adoptPhysicalSelection(selection)
        return
    }
    context.withSourceScope {
        val item = selection.items.single()
        context.setProjectionItems(listOf(KTableForSelect.ProjectionItem.SelectItemValue(item)), null)
    }
}
