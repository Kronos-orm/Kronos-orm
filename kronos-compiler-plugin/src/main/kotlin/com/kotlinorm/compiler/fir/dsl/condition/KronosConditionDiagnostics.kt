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

package com.kotlinorm.compiler.fir.dsl.condition

import com.kotlinorm.compiler.fir.utils.kronosDiagnosticPsiElementClass
import org.jetbrains.kotlin.diagnostics.KtDiagnosticFactory0
import org.jetbrains.kotlin.diagnostics.KtDiagnosticFactoryToRendererMap
import org.jetbrains.kotlin.diagnostics.KtDiagnosticsContainer
import org.jetbrains.kotlin.diagnostics.Severity
import org.jetbrains.kotlin.diagnostics.SourceElementPositioningStrategies
import org.jetbrains.kotlin.diagnostics.rendering.BaseDiagnosticRendererFactory

/**
 * FIR diagnostics for condition expressions that reference unavailable SQL sources.
 */
object KronosConditionDiagnostics : KtDiagnosticsContainer() {
    val UNREGISTERED_CONDITION_SOURCE: KtDiagnosticFactory0 = KtDiagnosticFactory0(
        "KRONOS_UNREGISTERED_CONDITION_SOURCE",
        Severity.ERROR,
        SourceElementPositioningStrategies.DEFAULT,
        kronosDiagnosticPsiElementClass(),
        getRendererFactory()
    )

    private fun diagnostic(name: String, severity: Severity = Severity.ERROR) =
        KtDiagnosticFactory0(name, severity, SourceElementPositioningStrategies.DEFAULT,
            kronosDiagnosticPsiElementClass(), getRendererFactory())

    val INVALID_INSERT_ROWS = diagnostic("KRONOS_INVALID_INSERT_ROWS")
    val INVALID_FILTERED_UPDATE = diagnostic("KRONOS_INVALID_FILTERED_UPDATE")
    val INVALID_CONFLICT_UPDATE = diagnostic("KRONOS_INVALID_CONFLICT_UPDATE")
    val IGNORED_WRITE_CONDITION = diagnostic("KRONOS_IGNORED_WRITE_CONDITION")
    val AGGREGATE_POSITION = diagnostic("KRONOS_AGGREGATE_POSITION")
    val NESTED_AGGREGATE = diagnostic("KRONOS_NESTED_AGGREGATE")
    val WINDOW_POSITION = diagnostic("KRONOS_WINDOW_POSITION")
    val WINDOW_REQUIRES_OVER = diagnostic("KRONOS_WINDOW_REQUIRES_OVER")
    val INVALID_MODIFIER = diagnostic("KRONOS_INVALID_MODIFIER")
    val MODIFIER_ORDER = diagnostic("KRONOS_MODIFIER_ORDER")
    val MISSING_WITHIN = diagnostic("KRONOS_MISSING_WITHIN")
    val INVALID_OVER = diagnostic("KRONOS_INVALID_OVER")
    val NESTED_WINDOW = diagnostic("KRONOS_NESTED_WINDOW")
    val UNION_ARITY = diagnostic("KRONOS_UNION_ARITY")
    val UNION_TYPE = diagnostic("KRONOS_UNION_TYPE")
    val UNGROUPED_COLUMN = diagnostic("KRONOS_UNGROUPED_COLUMN", Severity.WARNING)
    val DISTINCT_ORDER = diagnostic("KRONOS_DISTINCT_ORDER", Severity.WARNING)
    val NULLABLE_COUNT = diagnostic("KRONOS_NULLABLE_COUNT", Severity.INFO)
    val POSTGRES_FUNCTION = diagnostic("KRONOS_POSTGRES_FUNCTION", Severity.INFO)

    override fun getRendererFactory(): BaseDiagnosticRendererFactory = KronosConditionDiagnosticMessages
}

/**
 * User-facing messages for Kronos condition diagnostics.
 */
object KronosConditionDiagnosticMessages : BaseDiagnosticRendererFactory() {
    override val MAP by KtDiagnosticFactoryToRendererMap("KronosCondition") { map ->
        map.put(KronosConditionDiagnostics.IGNORED_WRITE_CONDITION,
            "This Kotlin extension does not generate a SQL predicate. Use a comparison operator in the write filter.")
        map.put(KronosConditionDiagnostics.INVALID_INSERT_ROWS,
            "Use a flat insert mapping or nonempty rows of equal width. Do not mix rows and individual values.")
        map.put(KronosConditionDiagnostics.INVALID_FILTERED_UPDATE,
            "Assign at least one field of the filtered row directly in the update lambda. Use SQL expressions on the right-hand side.")
        map.put(KronosConditionDiagnostics.INVALID_CONFLICT_UPDATE,
            "Assign only to current row fields using SQL expressions. The incoming row is read-only.")
        map.put(KronosConditionDiagnostics.AGGREGATE_POSITION, "Aggregate functions are not allowed here. Filter groups in having or select from a derived query.")
        map.put(KronosConditionDiagnostics.NESTED_AGGREGATE, "Aggregate calls cannot be nested at the same query level. Select the inner aggregate in a derived query.")
        map.put(KronosConditionDiagnostics.WINDOW_POSITION, "Window functions are allowed only in projections and sorting. Filter their results in an outer query.")
        map.put(KronosConditionDiagnostics.WINDOW_REQUIRES_OVER, "This window function requires .over { ... }.")
        map.put(KronosConditionDiagnostics.INVALID_MODIFIER, "This SQL function does not support the specified modifier. Use sortedBy or sortedByDescending for ordered aggregates and withinGroup for ordered-set aggregates.")
        map.put(KronosConditionDiagnostics.MODIFIER_ORDER, "Apply an ordering modifier or withinGroup first, then filter, then over. Use each modifier only once. Ordered aggregates cannot use over.")
        map.put(KronosConditionDiagnostics.MISSING_WITHIN, "Ordered-set aggregates require withinGroup with a sort expression.")
        map.put(KronosConditionDiagnostics.INVALID_OVER, "Only an aggregate or a window function can be used with over.")
        map.put(KronosConditionDiagnostics.NESTED_WINDOW, "A window function cannot occur inside an aggregate or another window.")
        map.put(KronosConditionDiagnostics.UNION_ARITY, "UNION projections must have the same number of columns.")
        map.put(KronosConditionDiagnostics.UNION_TYPE, "UNION columns at the same position have incompatible types.")
        map.put(KronosConditionDiagnostics.UNGROUPED_COLUMN, "Check GROUP BY for this non-aggregated column.")
        map.put(KronosConditionDiagnostics.DISTINCT_ORDER, "Check that this ORDER BY expression is selected when using DISTINCT.")
        map.put(KronosConditionDiagnostics.NULLABLE_COUNT, "COUNT(column) skips NULL values. Use count() to count rows.")
        map.put(KronosConditionDiagnostics.POSTGRES_FUNCTION, "SQL array ANY and ALL require PostgreSQL.")
        map.put(
            KronosConditionDiagnostics.UNREGISTERED_CONDITION_SOURCE,
            "KPojo property is not a registered SQL source in this condition; use .value for its Kotlin value"
        )
    }
}
