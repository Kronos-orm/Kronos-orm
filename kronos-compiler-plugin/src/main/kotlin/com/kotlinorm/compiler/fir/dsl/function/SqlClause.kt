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

package com.kotlinorm.compiler.fir.dsl.function

import com.kotlinorm.compiler.utils.DistinctFunctionName
import com.kotlinorm.compiler.utils.HavingFunctionName
import com.kotlinorm.compiler.utils.QueryShapeTerminals
import com.kotlinorm.compiler.utils.RowPredicateNames
import com.kotlinorm.compiler.utils.SelectSortingFunctionNames
import com.kotlinorm.compiler.utils.SetFunctionName
import com.kotlinorm.compiler.utils.ProjectionFunctionNames
import com.kotlinorm.compiler.utils.SelectGeneratedProjectionFunctionName
import com.kotlinorm.compiler.utils.SelectGroupByFunctionName
import com.kotlinorm.compiler.utils.UpdateFunctionName
import org.jetbrains.kotlin.name.Name

/** SQL evaluation order determines which clauses can see grouped rows and window results.
 * Query shape is checked only at a terminal, after GROUP BY and ORDER BY can be supplied.
 */
internal enum class SqlClause(val allowsAggregates: Boolean = true, val allowsWindows: Boolean = false) {
    SELECT(allowsWindows = true),
    ORDER_BY(allowsWindows = true),
    GROUP_BY(allowsAggregates = false),
    ROW_PREDICATE(allowsAggregates = false),
    ASSIGNMENT(allowsAggregates = false),
    HAVING,
    DISTINCT,
    TERMINAL,
    OTHER;

    companion object {
        private val clauses = buildMap<Name, SqlClause> {
            for (name in ProjectionFunctionNames) put(name, SELECT)
            put(SelectGeneratedProjectionFunctionName, SELECT)
            for (name in SelectSortingFunctionNames) put(name, ORDER_BY)
            put(SelectGroupByFunctionName, GROUP_BY)
            put(HavingFunctionName, HAVING)
            for (name in RowPredicateNames) put(name, ROW_PREDICATE)
            put(UpdateFunctionName, ASSIGNMENT)
            put(SetFunctionName, ASSIGNMENT)
            put(DistinctFunctionName, DISTINCT)
            for (name in QueryShapeTerminals) put(name, TERMINAL)
        }

        fun resolve(name: Name?): SqlClause = clauses[name] ?: OTHER
    }
}
