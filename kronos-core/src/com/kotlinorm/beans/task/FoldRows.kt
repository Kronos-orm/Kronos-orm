/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.beans.task

import com.kotlinorm.enums.QueryType
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.interfaces.KronosRow
import com.kotlinorm.interfaces.KronosRowFoldingDataSourceWrapper
import com.kotlinorm.interfaces.requireKronosRowMapping
import kotlin.jvm.JvmName

/** Use the connector supplied by the surrounding context, exactly as the row mapper does. */
context(wrapper: KronosDataSourceWrapper)
@JvmName("foldRowsInContext")
fun <A> KronosQueryTask.foldRows(initial: A, operation: (A, KronosRow) -> A): A =
    foldRows(initial, wrapper, operation)

/**
 * Reduce active rows in result order, for example to group an ordered JOIN by parent id.
 * JDBC performs one pass without storing an intermediate list. A connector providing only
 * row mapping can still reduce the rows through its synchronous mapper.
 *
 * Read all required values inside [operation]. The row expires on callback exit, even on
 * failure. Empty queries return [initial]. Successful hooks receive the final accumulator
 * with [QueryType.Fold]. A failure stops iteration and skips the successful after hooks.
 *
 * @throws UnsupportedOperationException for cascades or connectors without live row mapping.
 */
fun <A> KronosQueryTask.foldRows(
    initial: A,
    wrapper: KronosDataSourceWrapper? = null,
    operation: (A, KronosRow) -> A
): A {
    requireKronosRowMapping()
    return executeQuery(wrapper, QueryType.Fold) { dataSource, task ->
        if (dataSource is KronosRowFoldingDataSourceWrapper) {
            dataSource.foldRows(task, initial, operation)
        } else {
            // Keep older row connectors usable without retaining live rows or converting
            // them to maps. Only the connector's list of Unit results is discarded.
            var result = initial
            dataSource.requireKronosRowMapping().toList<Unit>(task) { row -> result = operation(result, row) }
            result
        }
    }
}
