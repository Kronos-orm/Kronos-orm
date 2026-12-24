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

// Verifies WHERE lowers condition functions and arithmetic operators on generated projection aliases.

import com.kotlinorm.Kronos
import com.kotlinorm.annotations.PrimaryKey
import com.kotlinorm.annotations.Table
import com.kotlinorm.beans.config.Naming
import com.kotlinorm.beans.parser.NoneDataSourceWrapper
import com.kotlinorm.database.SqlManager
import com.kotlinorm.enums.DBType
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.functions.bundled.exts.StringFunctions.length
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.select
import com.kotlinorm.orm.select.where
import com.kotlinorm.orm.update.update
import com.kotlinorm.orm.upsert.upsert
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.table.SqlTable

@Table("tb_filter_function_operator")
data class FilterFunctionOperatorUser(
    var id: Int? = null,
    var username: String? = null,
) : KPojo

fun box(): String {
    with(Kronos) {
        naming.column = Naming.LINE_HUMP
        naming.table = Naming.LINE_HUMP
    }

    checkFilterComparisons()
    checkFilterFunctions()
    checkMembershipBoundaries()
    checkStringPredicates()
    checkReversedComparisons()
    checkFilteredMutations()
    checkInsertMapping()
    checkConflictAndLegacyAssignments()
    val statement = FilterFunctionOperatorUser()
        .select { [it.id.alias("uid"), it.username.alias("displayName")] }
        .select().where { length(it.displayName) > 2 && it.uid + 1 > 7 }
        .toSqlQuery() as SqlQuery.Select

    return checkProjectionFilter(statement)
}

private fun checkProjectionFilter(statement: SqlQuery.Select): String {
    val source = statement.from.singleOrNull() as? SqlTable.Subquery
        ?: return "Fail: outer source was ${statement.from}"
    val where = statement.where as? SqlExpr.Binary
        ?: return "Fail: outer where was ${statement.where}"
    val lengthPredicate = where.left as? SqlExpr.Binary
        ?: return "Fail: length predicate was ${where.left}"
    val plusPredicate = where.right as? SqlExpr.Binary
        ?: return "Fail: plus predicate was ${where.right}"
    return checkProjectionPredicates(source, where, lengthPredicate, plusPredicate)
}

private fun checkProjectionPredicates(
    source: SqlTable.Subquery,
    where: SqlExpr.Binary,
    lengthPredicate: SqlExpr.Binary,
    plusPredicate: SqlExpr.Binary
): String {
    val lengthExpr = lengthPredicate.left as? SqlExpr.Function
        ?: return "Fail: length expression was ${lengthPredicate.left}"
    val lengthColumn = lengthExpr.args.singleOrNull() as? SqlExpr.Column
    val plusExpr = plusPredicate.left as? SqlExpr.Binary
        ?: return "Fail: plus expression was ${plusPredicate.left}"
    val plusColumn = plusExpr.left as? SqlExpr.Column

    val failures = listOfNotNull(
        expectFilterLowering(source.query is SqlQuery.Select) { "source query was ${source.query}" },
        expectFilterLowering(where.operator == SqlBinaryOperator.And) { "where operator was ${where.operator}" },
        expectFilterLowering(lengthPredicate.operator == SqlBinaryOperator.GreaterThan) {
            "length predicate operator was ${lengthPredicate.operator}"
        },
        expectFilterLowering(lengthExpr.name.last == "LENGTH") { "length function was ${lengthExpr.name}" },
        expectFilterLowering(lengthColumn?.tableName == "q" && lengthColumn.columnName == "displayName") {
            "length column was $lengthColumn"
        },
        expectFilterLowering(lengthPredicate.right is SqlExpr.Parameter) {
            "length predicate right was ${lengthPredicate.right}"
        },
        expectFilterLowering(plusPredicate.operator == SqlBinaryOperator.GreaterThan) {
            "plus predicate operator was ${plusPredicate.operator}"
        },
        expectFilterLowering(plusExpr.operator == SqlBinaryOperator.Plus) {
            "plus expression operator was ${plusExpr.operator}"
        },
        expectFilterLowering(plusColumn?.tableName == "q" && plusColumn.columnName == "uid") {
            "plus column was $plusColumn"
        },
        expectFilterLowering(plusExpr.right == SqlExpr.NumberLiteral("1")) {
            "plus expression right was ${plusExpr.right}"
        },
        expectFilterLowering(plusPredicate.right is SqlExpr.Parameter) {
            "plus predicate right was ${plusPredicate.right}"
        },
    )

    return failures.firstOrNull() ?: "OK"
}

inline fun expectFilterLowering(condition: Boolean, message: () -> String): String? =
    if (condition) null else "Fail: ${message()}"

@Table("tb_filter_values")
data class FilterValues(val id: Long = 0L, val label: String = "", val note: String? = null) : KPojo

private fun SqlQuery.predicate(): SqlExpr = checkNotNull((this as SqlQuery.Select).where)

private fun checkFilterComparisons() {
    val source = FilterValues(7L)
    val lower = 1L
    val upper = 9L
    val included = source.select { it.id }.where { it.id in lower..upper }.toSqlQuery().predicate()
    val excluded = source.select { it.id }.where { it.id !in lower..upper }.toSqlQuery().predicate()
    check(included is SqlExpr.Between && !included.withNot) { included }
    check(excluded == included.copy(withNot = true)) { excluded }

    val nullable: String? = null
    val either = source.where { it.note == nullable || it.note != null }.toSqlQuery().predicate()
    check(either is SqlExpr.Binary && either.operator == SqlBinaryOperator.Or) { either }
    check((either.left as SqlExpr.Binary).operator == SqlBinaryOperator.Is(withNot = false)) { either.left }
    check((either.right as SqlExpr.Binary).operator == SqlBinaryOperator.Is(withNot = true)) { either.right }

    val reversed = source.select { it.id }.where { 3L < it.id }.toSqlQuery().predicate()
    check(reversed is SqlExpr.Binary && reversed.operator == SqlBinaryOperator.GreaterThan) { reversed }
    val fromModel = source.select { it.id }.where { it.id.eq }.toSqlQuery().predicate()
    check(fromModel is SqlExpr.Binary && fromModel.operator == SqlBinaryOperator.Equal) { fromModel }
}

private fun checkFilterFunctions() {
    val source = FilterValues()
    val arithmetic = source.select { it.id }.where { (it.id - 1L) * 2L / 3L % 4L > 0L }.toSqlQuery().predicate()
    var value = (arithmetic as SqlExpr.Binary).left
    for (operator in listOf(SqlBinaryOperator.Mod, SqlBinaryOperator.Div, SqlBinaryOperator.Times, SqlBinaryOperator.Minus)) {
        val binary = value as SqlExpr.Binary
        check(binary.operator == operator) { binary }
        value = binary.left
    }
    check((value as SqlExpr.Column).columnName == "id")

    val prefix = source.select { it.id }.where { it.label.startsWith("prefix", false) }.toSqlQuery().predicate()
    check(prefix is SqlExpr.Like) { prefix }
    val suffix = source.select { it.id }.where { it.label.endsWith("suffix") }.toSqlQuery().predicate()
    check(suffix is SqlExpr.Like) { suffix }
    val normalized = source.select { it.id }.where {
        it.label.substring(1, 4).lowercase().replace("a", "b", false) == "bob"
    }.toSqlQuery().predicate()
    val replacement = (normalized as SqlExpr.Binary).left as SqlExpr.Function
    check(replacement.name.last == "REPLACE") { replacement }
    val lower = replacement.args.first() as SqlExpr.Function
    check(lower.name.last == "LOWER" && lower.args.single() is SqlExpr.Function) { lower }
}

private object FilterDialect : KronosDataSourceWrapper by NoneDataSourceWrapper {
    override val dbType = DBType.Postgres
    override val sqlDialect get() = SqlManager.dialectOf(dbType)
}

private fun checkMembershipBoundaries() {
    val row = FilterValues()
    val candidates: Collection<Long?>? = listOf(1L, 4L)
    val member = row.select { it.id }.where { it.id in candidates }.toSqlQuery().predicate()
    check(member is SqlExpr.In && !member.withNot) { member }
    check((member.expr as SqlExpr.Column).columnName == "id") { member }
    val empty: Collection<Long?>? = emptyList()
    val none = row.select { it.id }.where { it.id in empty }.toSqlQuery().predicate()
    check(none == SqlExpr.BooleanLiteral(false)) { none }

    val singleton = 5L..5L
    val bound = row.select { it.id }.where { it.id between singleton }.toSqlQuery().predicate()
    check(bound is SqlExpr.Between && bound.start == SqlExpr.NumberLiteral("5")) { bound }
    check(bound.end == bound.start) { bound }
}

private fun checkStringPredicates() {
    val row = FilterValues(label = "A%_")
    val pattern = "A%"
    val raw = row.select { it.id }.where { it.label like pattern }.toSqlQuery().predicate()
    check(raw is SqlExpr.Like && raw.escape == null) { raw }
    val (_, escaped) = row.select { it.id }.where { it.label.startsWith }.build(FilterDialect)
    check("A\\%\\_%" in escaped.values) { escaped }
    val negative = row.select { it.id }.where { it.label.notLike }.toSqlQuery().predicate()
    check(negative is SqlExpr.Like && negative.withNot) { negative }
    val regex = row.select { it.id }.where { it.label regexp "^A" }.toSqlQuery().predicate()
    check((regex as SqlExpr.Binary).operator == SqlBinaryOperator.Regexp) { regex }
    val (_, literal) = row.select { it.id }.where { it.label.contains("ab%", false) }.build(FilterDialect)
    check("%ab\\%%" in literal.values) { literal }
}

private fun checkReversedComparisons() {
    val row = FilterValues()
    val threshold = 8L
    val left = row.select { it.id }.where { threshold >= it.id }.toSqlQuery().predicate()
    val right = row.select { it.id }.where { it.id <= threshold }.toSqlQuery().predicate()
    // Captured parameters carry the source call site. Normalize only that identity.
    check(left is SqlExpr.Binary && right is SqlExpr.Binary)
    check(left.left == right.left && left.operator == SqlBinaryOperator.LessThanEqual && left.operator == right.operator)
    check(left.right is SqlExpr.Parameter && right.right is SqlExpr.Parameter)
    val (_, leftValues) = row.select { it.id }.where { threshold >= it.id }.build(FilterDialect)
    val (_, rightValues) = row.select { it.id }.where { it.id <= threshold }.build(FilterDialect)
    check(leftValues.values.toList() == listOf(threshold) && rightValues.values.toList() == listOf(threshold))
    val missing: String? = null
    val (sql, values) = row.where { missing != it.note && it.id == threshold }.build(FilterDialect)
    check("IS NOT NULL" in sql && threshold in values.values) { "$sql $values" }
    check(null !in values.values) { values }
    val literal = row.select { it.id }.where { it.note == null }.toSqlQuery().predicate()
    check((literal as SqlExpr.Binary).operator == SqlBinaryOperator.Is(withNot = false)) { literal }
}

private fun checkFilteredMutations() {
    val row = FilterValues(11, "existing", "Text")
    val ignored = row.where { (it.id == 11L).takeIf(false) }
    check(runCatching { ignored.delete() }.exceptionOrNull() is IllegalArgumentException)
    check(runCatching { ignored.update { it.label = "unsafe" } }.exceptionOrNull() is IllegalArgumentException)

    val missing: String? = null
    val selected = row.where { it.note == missing && it.id == 11L }
    val (delete, deleteValues) = selected.delete().build(FilterDialect)
    val (update, updateValues) = selected.update { target ->
        target.label = target.note?.lowercase() ?: target.label
    }.build(FilterDialect)
    check("COALESCE" in update && "LOWER" in update) { update }
    check("IS NULL" in delete && "IS NULL" in update) { "$delete $update" }
    check(11L in deleteValues.values && 11L in updateValues.values) { "$deleteValues $updateValues" }
    check(row == FilterValues(11, "existing", "Text"))
}

@Table("tb_filtered_archive")
data class FilterArchive(@PrimaryKey var id: Long? = null, var label: String? = null) : KPojo

private fun checkInsertMapping() {
    val threshold = 13L
    val fallback = "anonymous"
    val (sql, args) = FilterValues().select { [it.id, it.label] }.where { it.id > threshold }
        .insertInto<FilterArchive> { [it.id, fallback] }
        .build(FilterDialect)
    check("INSERT INTO" in sql && "SELECT" in sql && "WHERE" in sql) { sql }
    check(threshold in args.values && fallback in args.values) { args }
}

private fun checkConflictAndLegacyAssignments() {
    val row = FilterArchive(1L, "incoming")
    val (conflict, args) = row.upsert().onConflict { it.id }.update { current, incoming ->
        current.label = incoming.label ?: current.label
    }.build(FilterDialect)
    check("COALESCE" in conflict && "EXCLUDED." in conflict) { conflict }
    check("incoming" in args.values && row.label == "incoming") { args }

    val (plain, bound) = row.update().set { it.label = null }.by { it.id }.build(FilterDialect)
    check("WHERE" in plain && 1L in bound.values) { "$plain $bound" }
    check(null in bound.values) { bound }
}
