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

package com.kotlinorm.beans.dsl

import com.kotlinorm.syntax.statement.SqlSelectItem

/**
 * Assigns stable result names while preserving explicitly requested names.
 * The first occurrence keeps its name and later occurrences use `_1`, `_2`, ... .
 */
internal fun List<KTableForSelect.ProjectionItem>.withUniqueOutputNames(): List<KTableForSelect.ProjectionItem> {
    // Even one item needs a snapshot: a callback can mutate its list after returning.
    // There is no second label to collide with, so avoid both intermediate name lists.
    if (size == 1) {
        val item = first()
        return listOf(item.withOutputName(item.requestedOutputName()))
    }
    // For small DTOs compare at most 28 label pairs instead of allocating a name list
    // and a hash set. Any collision falls through to the full reservation algorithm.
    if (size <= PAIRWISE_LABEL_LIMIT && !hasRepeatedLabel()) {
        return map { it.withOutputName(it.requestedOutputName()) }
    }
    val requestedNames = map { it.requestedOutputName() }
    val allocatedNames = allocateProjectionNames(requestedNames)
    return mapIndexed { index, item -> item.withOutputName(allocatedNames[index]) }
}

/** Blank outputs have no referenceable label, so repeated raw expressions may coexist. */
private fun List<KTableForSelect.ProjectionItem>.hasRepeatedLabel(): Boolean {
    for (i in 1 until size) {
        val label = this[i].requestedOutputName()
        if (label.isNullOrBlank()) continue
        for (j in 0 until i) if (this[j].requestedOutputName() == label) return true
    }
    return false
}

/**
 * Reserve user-supplied labels before allocating suffixes, so an existing id_1
 * always keeps that name. A unique projection needs no suffix map or new list.
 */
internal fun allocateProjectionNames(requestedNames: List<String?>): List<String?> {
    if (requestedNames.size < 2) return requestedNames
    val reservedNames = hashSetOf<String>()
    var collision = false
    for (name in requestedNames) {
        if (!name.isNullOrBlank() && !reservedNames.add(name)) collision = true
    }
    if (!collision) return requestedNames
    // All names are known, including labels that occur after the first duplicate.
    val usedNames = linkedSetOf<String>()
    val nextSuffixByName = mutableMapOf<String, Int>()

    return requestedNames.map { requestedName ->
        if (requestedName.isNullOrBlank() || usedNames.add(requestedName)) {
            requestedName
        } else {
            var suffix = (nextSuffixByName[requestedName] ?: 1)
            var candidate: String
            do {
                candidate = "${requestedName}_${suffix++}"
            } while (candidate in reservedNames || candidate in usedNames)
            nextSuffixByName[requestedName] = suffix
            usedNames += candidate
            candidate
        }
    }
}

private fun KTableForSelect.ProjectionItem.requestedOutputName(): String? =
    when (this) {
        is KTableForSelect.ProjectionItem.FieldItem -> field.name.ifBlank { field.columnName }
        is KTableForSelect.ProjectionItem.SelectItemValue -> (item as? SqlSelectItem.Expr)
            ?.let { it.metadata?.outputName ?: it.alias }
        is KTableForSelect.ProjectionItem.ScalarSubqueryValue -> alias
    }

private fun KTableForSelect.ProjectionItem.withOutputName(
    outputName: String?
): KTableForSelect.ProjectionItem =
    when (this) {
        is KTableForSelect.ProjectionItem.FieldItem ->
            if (this.outputName == outputName) this else copy(outputName = outputName)
        is KTableForSelect.ProjectionItem.SelectItemValue -> {
            val renamed = item.withOutputName(outputName)
            if (renamed === item) this else copy(item = renamed)
        }
        is KTableForSelect.ProjectionItem.ScalarSubqueryValue -> {
            val resolvedName = outputName ?: alias
            val renamed = item.withOutputName(resolvedName)
            if (alias == resolvedName && renamed === item) this else copy(alias = resolvedName, item = renamed)
        }
    }

private fun SqlSelectItem.withOutputName(outputName: String?): SqlSelectItem =
    when {
        this !is SqlSelectItem.Expr || outputName == null -> this
        metadata?.outputName == outputName && alias == outputName -> this
        else -> copy(
            alias = outputName,
            metadata = metadata?.copy(outputName = outputName)
        )
    }

private const val PAIRWISE_LABEL_LIMIT = 8
