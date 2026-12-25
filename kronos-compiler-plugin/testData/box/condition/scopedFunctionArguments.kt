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

import com.kotlinorm.annotations.KronosFunction
import com.kotlinorm.annotations.Table
import com.kotlinorm.beans.dsl.KTableForCondition
import com.kotlinorm.functions.SqlScalarScope
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.types.ToFilter

@Table("argument_row")
data class ArgumentRow(val label: String = "Ada", val code: String? = "a") : KPojo

private data class Labels(val prefix: String)

private fun leadingLetter(value: String): String = value.take(1)

@KronosFunction(" ")
private fun SqlScalarScope.labelKey(vararg parts: String): String = parts.joinToString("")

@KronosFunction("normalize_label")
private fun SqlScalarScope.normalize(value: String): String = value.trim()

private fun read(callback: ToFilter<ArgumentRow, Boolean?>): SqlExpr? {
    val scope = KTableForCondition<ArgumentRow>()
    callback(scope, ArgumentRow())
    return scope.sqlExpr
}

fun box(): String {
    nestedFunctions()
    rejectedInputs()
    rejectUnsupportedOverloads(false)
    kotlinSubstringArguments()
    return "OK"
}

/**
 * The nested function supplies a SQL name, while the outer annotation is blank.
 * Its varargs include a row expression, a Kotlin getter and a Kotlin call.
 */
private fun nestedFunctions() {
    val labels = Labels("prefix")
    val result = read { labelKey(normalize(it.label), labels.prefix, labels.prefix.take(2)) == "key" }
    val comparison = result as SqlExpr.Binary
    check(comparison.operator == SqlBinaryOperator.Equal)
    val key = comparison.left as SqlExpr.Function
    check(key.name.last == "labelKey")
    // SQL operands keep their original position alongside evaluated Kotlin arguments.
    val nested = key.args.first() as SqlExpr.Function
    check(nested.name.last == "normalize_label")
    check((nested.args.single() as SqlExpr.Column).columnName == "label")
    check(key.args.drop(1) == listOf(SqlExpr.StringLiteral("prefix"), SqlExpr.StringLiteral("pr")))
}

/** A failed operand must prevent the entire function tree from leaking into the SQL collector. */
private fun rejectedInputs() {
    val other = ArgumentRow("Bob")
    val captured = "abc"
    check(read { normalize(other.label) == "Bob" } == null)
    check(read { labelKey(it.label, normalize(other.label)) == "AdaBob" } == null)
    check(read { labelKey(it.label, leadingLetter(it.label)) == "AdaA" } == null)
    val raw: Any = captured
    check(read { normalize(raw as String) == "abc" } == null)
    check(read { labelKey(it.label, "${captured}!") == "Adaabc!" } == null)
}

/** A dynamic ignoreCase flag cannot be treated as an omitted argument, even when false at runtime. */
private fun rejectUnsupportedOverloads(flag: Boolean) {
    check(read { it.label.replace("a", "b", true) == "bdb" } == null)
    check(read { it.code?.replace("a", "b", flag) == "b" } == null)
    check(read { it.label.replace('a', 'b', true) == "bdb" } == null)
    check(read { it.label.replace("a", "b", ignoreCase = false) == "Adb" } is SqlExpr.Binary)
}

/** Only a supported column-based substring is SQL. Captured arithmetic is evaluated in Kotlin. */
private fun kotlinSubstringArguments() {
    val start = 1
    val word = "Ada"
    check(read { it.label.substring(start, start + 1) == "d" } is SqlExpr.Binary)
    check(read { it.label.substring(leadingLetter(it.label).length) == "da" } == null)
    check(read { normalize(word.substring(1)) == "da" } is SqlExpr.Binary)
}
