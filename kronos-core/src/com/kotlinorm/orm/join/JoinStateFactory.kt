/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.join

import com.kotlinorm.beans.dsl.KSelectable
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.types.ToSelect
import com.kotlinorm.utils.createKPojo
import kotlin.reflect.KType
import kotlin.reflect.typeOf

@PublishedApi
internal inline fun <T1 : KPojo, reified R : KPojo, reified C : KPojo> JoinSource<T1, *>.selectGeneratedProjection(
    noinline fields: ToSelect<T1, Any?> = null
): JoinedSelectQuery<T1, R, C> {
    val projectionType = typeOf<R>()
    return createJoinedSelectQuery(
        projectionType = projectionType,
        nullableProjectionType = typeOf<R?>(),
        contextPojo = createKPojo<C>(),
        fields = fields
    )
}

@PublishedApi
internal inline fun <reified T1 : KPojo> tableJoinState(
    root: T1,
    vararg right: KPojo
): JoinSourceState<T1> = tableJoinState(root, typeOf<T1>(), typeOf<T1?>(), right.asList())

@PublishedApi
internal inline fun <reified T1 : KPojo, reified T2 : KPojo> selectableJoinState(
    left: T1,
    right: KSelectable<T2>
): Pair<JoinSourceState<T1>, T2> =
    tableSelectableJoinState(left, typeOf<T1>(), typeOf<T1?>(), right)

@PublishedApi
internal inline fun <reified T1 : KPojo, reified T2 : KPojo> selectableLeftJoinState(
    left: KSelectable<T1>,
    right: T2
): Triple<JoinSourceState<T1>, T1, T2> = selectableTableJoinState(left, right)

@PublishedApi
internal inline fun <reified T1 : KPojo> prependJoinState(
    root: T1,
    nested: JoinSourceState<*>
): JoinSourceState<T1> = tableRawJoinState(root, typeOf<T1>(), typeOf<T1?>(), nested)

@PublishedApi
@Suppress("UNCHECKED_CAST")
internal inline fun <reified T : KPojo> JoinSourceState<*>.sourceAt(index: Int): T =
    sources[index] as T

@PublishedApi
internal fun <T1 : KPojo> appendJoinState(
    nested: JoinSourceState<T1>,
    right: KPojo
): JoinSourceState<T1> = rawTableJoinState(nested, right)

/** A physical operand already owns the row through its leaf. */
private fun tableOperand(source: KPojo): FromSourceNode.Leaf =
    FromSourceNode.Leaf(FromSourceLeaf(source))

/** Retain the same generated row for the DSL receiver and its derived table. */
private fun <T : KPojo> selectableOperand(query: KSelectable<T>): FromSourceNode.Leaf =
    FromSourceNode.Leaf(FromSourceLeaf(createKPojo(query.selectedType), query))

/** Reject incomplete nested JOINs before exposing their existing tree to the parent. */
private fun rawOperand(state: JoinSourceState<*>): FromSourceNode = state.requireComplete().current

/**
 * Start from the first operand. Leaf nodes already contain the complete row inventory,
 * so the state can flatten them once without an intermediate list of operand wrappers.
 */
private fun <T1 : KPojo> joinState(
    root: T1,
    sourceType: KType,
    nullableSourceType: KType,
    operands: List<FromSourceNode>
): JoinSourceState<T1> {
    require(operands.size >= 2) { "JOIN requires at least two operands." }
    return JoinSourceState(
        root = root,
        sourceType = sourceType,
        nullableSourceType = nullableSourceType,
        operands = operands,
        current = operands.first(),
        nextOperandIndex = 1
    )
}

/**
 * Keep the root first and append each physical source directly in argument order.
 * A join with many inputs needs one operand list and no intermediate right-side copy.
 */
@PublishedApi
internal fun <T1 : KPojo> tableJoinState(
    root: T1,
    sourceType: KType,
    nullableSourceType: KType,
    right: List<KPojo>
): JoinSourceState<T1> = joinState(
    root,
    sourceType,
    nullableSourceType,
    buildList(right.size + 1) {
        add(tableOperand(root))
        for (row in right) add(tableOperand(row))
    }
)

@PublishedApi
@Suppress("UNCHECKED_CAST")
internal fun <T1 : KPojo, T2 : KPojo> tableSelectableJoinState(
    left: T1,
    sourceType: KType,
    nullableSourceType: KType,
    right: KSelectable<T2>
): Pair<JoinSourceState<T1>, T2> {
    val rightOperand = selectableOperand(right)
    return joinState(left, sourceType, nullableSourceType, listOf(tableOperand(left), rightOperand)) to
        rightOperand.source.pojo as T2
}

@PublishedApi
@Suppress("UNCHECKED_CAST")
internal fun <T1 : KPojo, T2 : KPojo> selectableTableJoinState(
    left: KSelectable<T1>,
    right: T2
): Triple<JoinSourceState<T1>, T1, T2> {
    val leftOperand = selectableOperand(left)
    val root = leftOperand.source.pojo as T1
    return Triple(
        joinState(root, left.selectedType, left.nullableSelectedType, listOf(leftOperand, tableOperand(right))),
        root,
        right
    )
}

@PublishedApi
@Suppress("UNCHECKED_CAST")
internal fun <T1 : KPojo, T2 : KPojo> selectableSelectableJoinState(
    left: KSelectable<T1>,
    right: KSelectable<T2>
): JoinSourceState<T1> {
    val leftOperand = selectableOperand(left)
    val root = leftOperand.source.pojo as T1
    return joinState(root, left.selectedType, left.nullableSelectedType, listOf(leftOperand, selectableOperand(right)))
}

@PublishedApi
internal fun <T1 : KPojo> tableRawJoinState(
    root: T1,
    sourceType: KType,
    nullableSourceType: KType,
    right: JoinSourceState<*>
): JoinSourceState<T1> =
    joinState(root, sourceType, nullableSourceType, listOf(tableOperand(root), rawOperand(right)))

@PublishedApi
@Suppress("UNCHECKED_CAST")
internal fun <T1 : KPojo> selectableRawJoinState(
    left: KSelectable<T1>,
    right: JoinSourceState<*>
): JoinSourceState<T1> {
    val leftOperand = selectableOperand(left)
    val root = leftOperand.source.pojo as T1
    return joinState(root, left.selectedType, left.nullableSelectedType, listOf(leftOperand, rawOperand(right)))
}

@PublishedApi
internal fun <T1 : KPojo> rawTableJoinState(
    left: JoinSourceState<T1>,
    right: KPojo
): JoinSourceState<T1> = joinState(
    left.root,
    left.sourceType,
    left.nullableSourceType,
    listOf(rawOperand(left), tableOperand(right))
)

@PublishedApi
internal fun <T1 : KPojo, T2 : KPojo> rawSelectableJoinState(
    left: JoinSourceState<T1>,
    right: KSelectable<T2>
): JoinSourceState<T1> = joinState(
    left.root,
    left.sourceType,
    left.nullableSourceType,
    listOf(rawOperand(left), selectableOperand(right))
)

@PublishedApi
internal fun <T1 : KPojo> rawRawJoinState(
    left: JoinSourceState<T1>,
    right: JoinSourceState<*>
): JoinSourceState<T1> = joinState(
    left.root,
    left.sourceType,
    left.nullableSourceType,
    listOf(rawOperand(left), rawOperand(right))
)
