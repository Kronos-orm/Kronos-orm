/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.join

import com.kotlinorm.beans.dsl.KTableForCondition
import com.kotlinorm.beans.dsl.SourceIdentityScope
import com.kotlinorm.enums.KOperationType
import com.kotlinorm.exceptions.EmptyFieldsException
import com.kotlinorm.functions.KronosFunctionExpressions.withQualifiedFieldArgs
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.syntax.table.SqlJoinType
import com.kotlinorm.types.ToFilter
import com.kotlinorm.types.ToSelect
import com.kotlinorm.utils.copySourceValues
import kotlin.reflect.KType

sealed interface JoinResult

abstract class JoinSource<T1 : KPojo, Self : JoinSource<T1, Self>> @PublishedApi internal constructor(
    @PublishedApi internal val joinState: JoinSourceState<T1>
) : JoinResult {
    @PublishedApi
    internal abstract fun recreate(state: JoinSourceState<T1>): Self

    fun leftJoin(on: ToFilter<T1, Boolean?>): Self =
        recreate(joinState.append(SqlJoinType.Left, on))

    fun rightJoin(on: ToFilter<T1, Boolean?>): Self =
        recreate(joinState.append(SqlJoinType.Right, on))

    fun innerJoin(on: ToFilter<T1, Boolean?>): Self =
        recreate(joinState.append(SqlJoinType.Inner, on))

    fun fullJoin(on: ToFilter<T1, Boolean?>): Self =
        recreate(joinState.append(SqlJoinType.Full, on))

    fun crossJoin(): Self =
        recreate(joinState.append(SqlJoinType.Cross, null))

    /** Resolve the projection against the completed JOIN and its ordered source rows. */
    fun select(fields: ToSelect<T1, Any?> = null): JoinedSelectQuery<T1, T1, T1> =
        createJoinedSelectQuery(
            projectionType = joinState.sourceType,
            nullableProjectionType = joinState.nullableSourceType,
            contextPojo = joinState.root,
            fields = fields
        )

    @PublishedApi
    internal fun <Selected : KPojo, Context : KPojo> createJoinedSelectQuery(
        projectionType: KType,
        nullableProjectionType: KType,
        contextPojo: Context,
        fields: ToSelect<T1, Any?>
    ): JoinedSelectQuery<T1, Selected, Context> =
        JoinedSelectQuery(
            state = joinState.requireComplete(),
            projectionType = projectionType,
            nullableProjectionType = nullableProjectionType,
            contextPojo = contextPojo,
            fields = fields
        )
}

@PublishedApi
internal class JoinSourceState<T1 : KPojo> private constructor(
    val root: T1,
    val sourceType: KType,
    val nullableSourceType: KType,
    val operands: List<FromSourceNode>,
    val current: FromSourceNode,
    val nextOperandIndex: Int,
    private val rows: SourceRows
) {
    /** Flatten the complete operand tree once, including rows of nested JOIN operands. */
    private class SourceRows(operands: List<FromSourceNode>) {
        val leaves: List<FromSourceLeaf> = buildList(operands.size) {
            for (operand in operands) operand.appendLeavesTo(this)
        }
        val sources: List<KPojo> = List(leaves.size) { leaves[it].pojo }
    }

    constructor(
        root: T1,
        sourceType: KType,
        nullableSourceType: KType,
        operands: List<FromSourceNode>,
        current: FromSourceNode,
        nextOperandIndex: Int
    ) : this(root, sourceType, nullableSourceType, operands, current, nextOperandIndex, SourceRows(operands))

    val leaves: List<FromSourceLeaf> get() = rows.leaves
    val sources: List<KPojo> get() = rows.sources
    private val sourceIdentityFrame = SourceIdentityScope.frame(sources)

    /**
     * Appending an ON condition changes the tree but never the ordered source rows.
     * Share that inventory across steps while creating a new identity frame each time.
     * Subsequent correlations may assign aliases and must not affect sibling branches.
     */
    fun append(joinType: SqlJoinType, on: ToFilter<T1, Boolean?>?): JoinSourceState<T1> {
        check(nextOperandIndex < operands.size) {
            "JOIN has no remaining source for ${joinType.displayName()}Join()."
        }
        val condition = if (joinType == SqlJoinType.Cross) {
            null
        } else {
            captureCondition(on ?: throw EmptyFieldsException())
        }
        return JoinSourceState(
            root = root,
            sourceType = sourceType,
            nullableSourceType = nullableSourceType,
            operands = operands,
            current = FromSourceNode.Join(
                left = current,
                joinType = joinType,
                right = operands[nextOperandIndex],
                condition = condition
            ),
            nextOperandIndex = nextOperandIndex + 1,
            rows = rows
        )
    }

    fun requireComplete(): JoinSourceState<T1> {
        check(nextOperandIndex == operands.size) {
            "JOIN requires ${operands.size - 1} relation calls before select; " +
                "${operands.size - nextOperandIndex} source(s) remain."
        }
        return this
    }

    internal inline fun <T> withSourceScope(block: () -> T): T =
        SourceIdentityScope.withQueryFrame(sourceIdentityFrame, block)

    /**
     * Evaluate each source at this callback boundary. Keep the first generated snapshot
     * compact when possible, but always detach it before incorporating the next row.
     * Later sources override earlier keys even when the replacement value is null.
     */
    fun captureSourceValues(): MutableMap<String, Any?> {
        val current = sources
        val values = current.first().toDataMap().copySourceValues()
        for (index in 1 until current.size) values.putAll(current[index].toDataMap())
        return values
    }

    fun qualifierFor(source: KPojo): String =
        sourceIdentityFrame.aliasForSource(source) ?: source.__tableName

    /**
     * Snapshot ON bindings before any later clause can modify the callback or its aliases.
     * A comparison of two physical columns contributes neither named values nor slots.
     */
    private fun captureCondition(
        on: ToFilter<T1, Boolean?>
    ): JoinConditionSnapshot = withSourceScope {
        val receiver = KTableForCondition<T1>()
        receiver.sourceValues = captureSourceValues()
        receiver.operationType = KOperationType.SELECT
        withQualifiedFieldArgs { on.invoke(receiver, root) }
        // The callback may retain its receiver. Copy its mutable state before
        // reading qualifiers, which may themselves invoke custom table getters.
        JoinConditionSnapshot(
            expression = receiver.sqlExpr ?: throw EmptyFieldsException(),
            parameters = receiver.capturedValues.toMap(),
            parameterFields = receiver.capturedFields.toMap(),
            compiledSqlSlots = receiver.compiledSqlSlots.takeUnless { it.isEmpty }?.detachedCopy(),
            qualifiers = JoinSourceSnapshot.capture(sources, ::qualifierFor)
        )
    }

    private fun SqlJoinType.displayName(): String = when (this) {
        SqlJoinType.Inner -> "inner"
        SqlJoinType.Left -> "left"
        SqlJoinType.Right -> "right"
        SqlJoinType.Full -> "full"
        SqlJoinType.Cross -> "cross"
        is SqlJoinType.UnsafeCustom -> "custom"
    }
}
