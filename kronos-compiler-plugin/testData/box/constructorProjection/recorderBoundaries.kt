/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

import com.kotlinorm.annotations.Column
import com.kotlinorm.annotations.Table
import com.kotlinorm.beans.dsl.KTableForSelect
import com.kotlinorm.beans.dsl.KTableForSort
import com.kotlinorm.functions.compiledProjectColumn
import com.kotlinorm.functions.compiledProjectField
import com.kotlinorm.functions.compiledProjectFunction
import com.kotlinorm.functions.compiledProjectNullaryFunction
import com.kotlinorm.functions.compiledProjectPair
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.syntax.expr.SqlBuiltinFunction
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.statement.SqlSelectItem

@Table("recorder_source")
data class RecorderRow(@Column("item_id") var id: Int = 0, var label: String = "") : KPojo

// Explicit parameters leave these input expressions untouched by the DSL receiver rewrite.
// Their IR order matches the compiler-generated selection receiver and its current row.
private typealias Fields = (KTableForSelect<RecorderRow>, RecorderRow) -> Any?

private fun record(row: RecorderRow, block: Fields): KTableForSelect<RecorderRow> =
    KTableForSelect<RecorderRow>().also { block(it, row) }

private fun staticPair(row: RecorderRow, block: Fields) = record(row, block)
private fun staticTotals(row: RecorderRow, block: Fields) = record(row, block)
private fun dynamicFields(row: RecorderRow, block: Fields) = record(row, block)

private fun KTableForSelect<RecorderRow>.labels() = fields.map { it.name }

private fun KTableForSelect<RecorderRow>.functions() =
    selectItems.map { (it as SqlSelectItem.Expr).expr as SqlExpr.Function }

/**
 * Preserve raw recorder calls inside the inline body for the IR observer. The actual runtime
 * still resolves the same repeated field twice and keeps each aggregate in its own position.
 */
private inline fun <reified T> checkStatic(row: RecorderRow) {
    check(T::class == RecorderRow::class)
    val repeated = staticPair(row) { scope, selectedRow ->
        compiledProjectPair(scope, selectedRow, "id", "__kronos_arg_1", "fir_first", "id", "__kronos_arg_2", "fir_second")
    }
    check(repeated.labels() == listOf("__kronos_arg_1", "__kronos_arg_2"))
    check(repeated.fields.map { it.columnName } == listOf("item_id", "item_id"))
    val totals = staticTotals(row) { scope, selectedRow ->
        compiledProjectColumn(scope, selectedRow, "id", "__kronos_arg_1", "fir_group", 0x0001_0002L)
        compiledProjectFunction(scope, selectedRow, "id", "max", "__kronos_arg_2", "fir_max", 0x0001_0006L)
        compiledProjectNullaryFunction(scope, "count", "__kronos_arg_3", "fir_count")
    }
    check(totals.labels() == listOf("__kronos_arg_1"))
    check(totals.functions().map { it.builtinFunction } == listOf(SqlBuiltinFunction.Maximum, SqlBuiltinFunction.Count))
    check((totals.functions().first().args.single() as SqlExpr.Column).columnName == "item_id")
}

/** Recorders with computed names or the wrong scope must preserve every execution-local read. */
private inline fun <reified T> checkCaptures(row: RecorderRow, name: String, alias: String, site: String) {
    check(T::class == RecorderRow::class)
    val other = RecorderRow()
    other.__columns.first { it.name == "id" }.columnName = "alternate_id"
    val outer = KTableForSelect<RecorderRow>()
    val untouched = dynamicFields(row) { _, selectedRow ->
        compiledProjectColumn(outer, selectedRow, "id", "__kronos_arg_1", "fir_scope", 0x0001_0002L)
    }
    check(untouched.fields.isEmpty() && outer.labels() == listOf("__kronos_arg_1"))
    val captured = dynamicFields(row) { scope, _ ->
        compiledProjectColumn(scope, other, "id", "__kronos_arg_1", "fir_owner", 0x0001_0002L)
    }
    check(captured.fields.single().columnName == "alternate_id")
    val property = dynamicFields(row) { scope, selectedRow ->
        compiledProjectColumn(scope, selectedRow, name, "__kronos_arg_1", "fir_property", 0x0001_0002L)
    }
    check(property.fields.single().columnName == "label")
    val renamed = dynamicFields(row) { scope, selectedRow ->
        compiledProjectColumn(scope, selectedRow, "id", alias, "fir_aliased", 0x0001_0002L)
    }
    check(renamed.labels() == listOf(alias))
    val located = dynamicFields(row) { scope, selectedRow ->
        compiledProjectColumn(scope, selectedRow, "label", "__kronos_arg_1", site, 0x0001_0002L)
    }
    check(located.fields.single().columnName == "label")
}

/** Non-positional labels and older recorder layouts must never be mistaken for DTO argument slots. */
private inline fun <reified T> checkLayout(row: RecorderRow) {
    check(T::class == RecorderRow::class)
    val duplicates = dynamicFields(row) { scope, selectedRow ->
        compiledProjectPair(scope, selectedRow, "id", "__kronos_arg_1", "fir_a", "label", "__kronos_arg_1", "fir_b")
    }
    check(duplicates.labels() == listOf("__kronos_arg_1", "__kronos_arg_1"))
    val externalSite = dynamicFields(row) { scope, selectedRow ->
        compiledProjectPair(scope, selectedRow, "id", "__kronos_arg_1", "fir_left", "id", "__kronos_arg_2", "external")
    }
    check(externalSite.labels() == listOf("__kronos_arg_1", "__kronos_arg_2"))
    val versioned = dynamicFields(row) { scope, selectedRow ->
        compiledProjectColumn(scope, selectedRow, "label", "__kronos_arg_1", "fir_versioned", 7L)
    }
    check(versioned.fields.single().columnName == "label")
    val plain = dynamicFields(row) { scope, selectedRow -> compiledProjectField(scope, selectedRow, "id", "fir_plain") }
    check(plain.labels() == listOf("id"))
    val empty = dynamicFields(row) { _, _ -> null }
    check(empty.fields.isEmpty() && empty.selectItems.isEmpty())
}

/** Unsupported aggregate shapes stay executable with the same names, aliases and source column. */
private inline fun <reified T> checkFunctions(row: RecorderRow, function: String) {
    check(T::class == RecorderRow::class)
    val scalar = dynamicFields(row) { scope, selectedRow ->
        compiledProjectFunction(scope, selectedRow, "label", "lower", "__kronos_arg_1", "fir_lower", 0x0001_0006L)
    }
    check((scalar.functions().single().args.single() as SqlExpr.Column).columnName == "label")
    val changed = dynamicFields(row) { scope, selectedRow ->
        compiledProjectFunction(scope, selectedRow, "id", "max", "__kronos_arg_1", "fir_other_shape", 9L)
    }
    check(changed.functions().single().builtinFunction == SqlBuiltinFunction.Maximum)
    val external = dynamicFields(row) { scope, _ ->
        compiledProjectNullaryFunction(scope, "count", "__kronos_arg_1", "external_count")
    }
    check(external.functions().single().builtinFunction == SqlBuiltinFunction.Count)
    val computed = dynamicFields(row) { scope, _ ->
        compiledProjectNullaryFunction(scope, function, "__kronos_arg_1", "fir_computed")
    }
    check(computed.functions().single().builtinFunction == SqlBuiltinFunction.Count)
}

/**
 * In a non-inline caller, the real pair lowering may replace both reads. A runtime second label
 * prevents replacing either read. It must run once per evaluation, after the property argument.
 */
private fun verifyPairCapture(row: RecorderRow) {
    val fixed = record(row) { scope, selectedRow ->
        compiledProjectPair(scope, selectedRow, "id", "", "fir_primary", "label", "title", "fir_title")
    }
    check(fixed.labels() == listOf("id", "title"))
    val events = mutableListOf<String>()
    fun property() = "label".also { events += "property" }
    fun label() = "dynamic".also { events += "label" }
    fun site() = "fir_dynamic".also { events += "site" }
    val computed = record(row) { scope, selectedRow ->
        compiledProjectPair(scope, selectedRow, "id", "first", "fir_a", property(), label(), site())
    }
    check(events == listOf("property", "label", "site"))
    check(computed.labels() == listOf("first", "dynamic"))
    val changingLabel = record(row) { scope, selectedRow ->
        compiledProjectPair(scope, selectedRow, "id", "first", "fir_b", "label", label(), "fir_title_2")
    }
    check(changingLabel.labels() == listOf("first", "dynamic") && events.size == 4)
    val changingSite = record(row) { scope, selectedRow ->
        compiledProjectPair(scope, selectedRow, "id", "first", "fir_c", "label", "last", site())
    }
    check(changingSite.labels() == listOf("first", "last") && events.last() == "site")
}

/** Direct recorder calls outside an ordinary selection scope must not borrow another row. */
private fun verifyScopes(row: RecorderRow) {
    val alternate = RecorderRow()
    alternate.__columns.first { it.name == "id" }.columnName = "alternate_key"
    var reads = 0
    fun current() = alternate.also { reads++ }
    val captured = record(row) { scope, _ ->
        compiledProjectColumn(scope, current(), "id", "chosen", "fir_selected", 0x0001_0002L)
    }
    check(captured.fields.single().columnName == "alternate_key" && reads == 1)
    val detached = KTableForSelect<RecorderRow>()
    val unchanged = record(row) { _, selectedRow ->
        compiledProjectColumn(detached, selectedRow, "id", "detached", "fir_detached", 0x0001_0002L)
    }
    check(unchanged.fields.isEmpty() && detached.labels() == listOf("detached"))
    val sorted = KTableForSort<RecorderRow>()
    recordSorted(sorted, row)
    check(sorted.labels() == listOf("ordered"))
    val plain = record(row) { scope, selectedRow ->
        compiledProjectColumn(scope, selectedRow, "label", "  ", "fir_blank", 0x0001_0002L)
    }
    check(plain.labels() == listOf("  "))
}

private fun recordSorted(scope: KTableForSort<RecorderRow>, row: RecorderRow) {
    compiledProjectColumn(scope, row, "label", "ordered", "fir_sorted", 0x0001_0002L)
}

fun box(): String {
    val row = RecorderRow()
    verifyPairCapture(row)
    verifyScopes(row)
    checkStatic<RecorderRow>(row)
    checkCaptures<RecorderRow>(row, "label", "custom", "fir_runtime")
    checkLayout<RecorderRow>(row)
    checkFunctions<RecorderRow>(row, "count")
    return "OK"
}
