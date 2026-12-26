/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.interfaces

/**
 * Optional single-pass reduction for row-mapping connectors.
 *
 * Each row is valid only during its own synchronous [foldRows] callback. Apply the
 * operation once per row in result order, release cursor resources on every exit
 * and return the original accumulator unchanged if the result set was empty.
 */
interface KronosRowFoldingDataSourceWrapper : KronosRowMappingDataSourceWrapper {
    fun <A> foldRows(task: KAtomicQueryTask, initial: A, operation: (A, KronosRow) -> A): A
}
