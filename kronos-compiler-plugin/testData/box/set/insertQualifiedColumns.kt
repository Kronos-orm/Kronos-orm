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

// Verifies qualified references use their declaring entity in a callback with several return paths.

import com.kotlinorm.annotations.Column
import com.kotlinorm.annotations.Table
import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.KTableForInsertSelect
import com.kotlinorm.beans.dsl.KronosFunctionExpr
import com.kotlinorm.functions.KronosFunctionExpressions
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr

@Table("first_table")
data class FirstRow(@Column("first_code") var code: Int? = null) : KPojo

@Table("second_table")
data class SecondRow(@Column("second_code") var code: Int? = null) : KPojo

private fun collect(block: KTableForInsertSelect<FirstRow>.(FirstRow) -> Any?): List<Any?> {
    val scope = KTableForInsertSelect<FirstRow>()
    scope.block(FirstRow())
    return scope.values
}

/** Verify both callback return paths and the qualified owner of a column inside arithmetic. */
fun box(): String {
    val other = SecondRow(17)
    // The early return binds a foreign class reference and the mapping row by their respective owners.
    for (short in listOf(true, false)) {
        val values = collect {
            if (short) return@collect listOf(SecondRow::code, it::code)
            listOf(it.code, other::code, other.code)
        }
        val names = values.map { (it as? Field)?.let { field -> field.tableName to field.columnName } }
        val first = "first_table" to "first_code"
        val second = "second_table" to "second_code"
        val expected = if (short) listOf(second, first) else listOf(first, second, second)
        if (names != expected) return "Fail: short=$short, expected $expected, saw $values"
    }
    return checkQualifiedAddition(other)
}

/** A captured entity property in arithmetic must remain a SQL column, even if its getter returns 17. */
private fun checkQualifiedAddition(other: SecondRow): String {
    val values = KronosFunctionExpressions.withQualifiedFieldArgs {
        collect { other.code + 1 }
    }
    // The SQL tree must contain a column operand even though other.code has a Kotlin value.
    val addition = (values.singleOrNull() as? KronosFunctionExpr)?.expr as? SqlExpr.Binary
        ?: return "Fail: expected SQL addition, saw $values"
    val expected = SqlExpr.Binary(
        SqlExpr.Column("second_table", "second_code"),
        SqlBinaryOperator.Plus,
        SqlExpr.NumberLiteral("1")
    )
    if (addition != expected) {
        return "Fail: expected second_table.second_code + 1, saw $addition"
    }
    return "OK"
}
