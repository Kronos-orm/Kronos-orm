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

@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)

package com.kotlinorm.utils

import com.kotlinorm.Kronos
import com.kotlinorm.Kronos.logging
import com.kotlinorm.beans.logging.KLogMessage
import com.kotlinorm.beans.logging.log
import com.kotlinorm.beans.task.ActionEvent
import com.kotlinorm.beans.task.KronosAtomicBatchTask
import com.kotlinorm.beans.task.KronosAtomicQueryTask
import com.kotlinorm.beans.task.KronosOperationResult
import com.kotlinorm.database.SqlManager.renderStatement
import com.kotlinorm.database.SqlManager.statementsOf
import com.kotlinorm.enums.KOperationType.SELECT
import com.kotlinorm.enums.KOperationType.INSERT
import com.kotlinorm.enums.QueryType
import com.kotlinorm.enums.QueryType.First
import com.kotlinorm.enums.QueryType.ToList
import com.kotlinorm.enums.QueryType.ToMap
import com.kotlinorm.enums.QueryType.ToMapList
import com.kotlinorm.interfaces.KAtomicActionTask
import com.kotlinorm.interfaces.KAtomicTask
import com.kotlinorm.interfaces.KBatchTask
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.interfaces.infoIfEnabled
import com.kotlinorm.syntax.statement.SqlDmlStatement
import com.kotlinorm.utils.DataSourceUtil.orDefault
import kotlin.jvm.JvmName
import kotlin.reflect.typeOf
import kotlin.time.TimeSource

context(wrapper: KronosDataSourceWrapper)
@JvmName("executeInContext")
fun KAtomicActionTask.execute(): KronosOperationResult = execute(wrapper)

/**
 * Executes the given atomic action task using the provided data source wrapper.
 *
 * @param wrapper The data source wrapper to use for executing the task. Can be null.
 * @return A KronosOperationResult object containing the number of affected rows and the last inserted ID (if applicable).
 *         If the ID of the operation is specified by the user, the ID after the previous auto-increment is returned
 */
fun KAtomicActionTask.execute(wrapper: KronosDataSourceWrapper?): KronosOperationResult {
    val task = this
    var unknown = 0
    val dataSource = wrapper.orDefault()
    ActionEvent.beforeActionEvents.forEach { e -> e.invoke(task, dataSource) }
    val started = if (task is KBatchTask) TimeSource.Monotonic.markNow() else null
    val affectRows = if (task is KBatchTask) {
        val counts = dataSource.batchUpdate(task as KronosAtomicBatchTask)
        unknown = counts.count { it == SUCCESS_NO_INFO }
        counts.knownAffectedRows()
    } else {
        dataSource.update(task)
    }
    if (task !is KBatchTask && affectRows > 0 && !dataSource.capturesGeneratedKeysAtomically) {
        task.captureGeneratedKeyFallback(dataSource)
    }
    ActionEvent.afterActionEvents.forEach { e -> e.invoke(task, dataSource) }
    stash.putAll(task.stash)
    return logAndReturn(KronosOperationResult(affectRows, task.lastInsertId).apply {
        unknownRowCountEntries = unknown
        batchElapsedMillis = started?.elapsedNow()?.inWholeMilliseconds
        stash.putAll(task.stash)
    })
}

private fun KAtomicActionTask.captureGeneratedKeyFallback(dataSource: KronosDataSourceWrapper) {
    val keyField = generatedKeyField ?: return
    if (operationType != INSERT || lastInsertId != null) return
    val insert = statement as? SqlDmlStatement.Insert ?: return
    val fallbackStatement = statementsOf(dataSource.dbType)
        .lastInsertIdFallback(insert, keyField)
        ?: return
    val rendered = renderStatement(dataSource, fallbackStatement)

    val fallbackValue = dataSource.first(
        KronosAtomicQueryTask(
            sql = rendered.sql,
            paramMap = rendered.parameters,
            statement = fallbackStatement,
            targetType = typeOf<Long?>(),
            listParameterOccurrences = rendered.listParameterOccurrences
        )
    )
    lastInsertId = fallbackValue.toLongOrZero()
}

private fun Any?.toLongOrZero(): Long? =
    when (this) {
        null -> 0L
        is Number -> toLong()
        else -> toString().toLongOrNull()
    }

var handleLogResult: (task: KAtomicTask, result: Any?, queryType: QueryType?) -> Unit = { task, result, queryType ->
    fun resultArr(): Array<KLogMessage> {
        return when (task.operationType) {
            SELECT -> when (queryType) {
                ToList, ToMapList -> log {
                    -"Found rows: ${(result as List<*>?)!!.size}"[black, bold]
                }

                ToMap, First -> log {
                    -"Found rows: ${if (result == null) 0 else 1}"[black, bold]
                }

                else -> arrayOf()
            }

            else -> {
                result as KronosOperationResult
                log {
                    -"Affected rows: ${result.affectedRows}"[black, bold]
                    if (result.unknownRowCountEntries > 0) {
                        +"Unknown row counts: ${result.unknownRowCountEntries}"[black, bold]
                    }
                    if (result.lastInsertId != null && result.lastInsertId != 0L) {
                        +"Last insert ID: ${result.lastInsertId}"[black, bold]
                    }
                }
            }
        }
    }
    logging.logger(Kronos).infoIfEnabled {
        if (task is KronosAtomicBatchTask) {
            log {
                -"Executing ["[green]
                -task.operationType.name[red, bold]
                +"] task:"[green]
                -" ♦ "[cyan]
                +"SQL:\t\t"[black, bold]
                +task.sql[blue]
                -" ♦ "[cyan]
                +"Batch entries: ${task.paramMapArr?.size ?: 0}"[black, bold]
                (result as? KronosOperationResult)?.batchElapsedMillis?.let { +"Elapsed: ${it} ms"[black, bold] }
                +resultArr()
                +"-----------------------"[black, bold]
            }
        } else {
            log {
                -"Executing ["[green]
                -task.operationType.name[red, bold]
                +"] task:"[green]
                -" ♦ "[cyan]
                +"SQL:\t"[black, bold]
                +task.sql[blue]
                -" ♦ "[cyan]
                +"PARAMS:\t"[black, bold]
                +task.paramMap.filterNot { it.value == null }.toString()[magenta]
                +resultArr()
                +"-----------------------"[black, bold]
            }
        }
    }
}

fun <T> KAtomicTask.logAndReturn(
    result: T, queryType: QueryType? = null
) = result.also {
    handleLogResult(this, it, queryType)
}

internal const val SUCCESS_NO_INFO = -2

/** JDBC SUCCESS_NO_INFO contributes no known rows. Never turn an execution failure into success. */
fun IntArray.knownAffectedRows(): Int = sumOf { count ->
    check(count >= 0 || count == SUCCESS_NO_INFO) { "Batch entry failed (update count $count)" }
    count.coerceAtLeast(0)
}
