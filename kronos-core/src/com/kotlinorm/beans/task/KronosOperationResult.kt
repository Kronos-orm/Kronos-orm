/**
 * Copyright 2022-2025 kronos-orm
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

package com.kotlinorm.beans.task

/**
 * Aggregated outcome of one or more action tasks.
 *
 * [lastInsertId] is present only when an executing wrapper can express the first generated
 * key as a `Long`. Other generated-key shapes remain on the originating atomic task.
 *
 * @property affectedRows total number of affected rows reported by the executed tasks
 * @property lastInsertId numeric generated identity returned by the final applicable insert
 */
data class KronosOperationResult(
    val affectedRows: Int = 0,
    val lastInsertId: Long? = null
) {
    /** Successful batch entries for which the driver could not report a row count. */
    var unknownRowCountEntries: Int = 0
        internal set

    internal var batchElapsedMillis: Long? = null

    /** Mutable operation-local output shared with action completion hooks. */
    val stash = mutableMapOf<String, Any?>()
}
