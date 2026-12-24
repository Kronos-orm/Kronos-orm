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

// Verifies comparison operators are lowered into syntax SqlExpr conditions.

import com.kotlinorm.Kronos
import com.kotlinorm.annotations.Table
import com.kotlinorm.beans.config.Naming
import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.KTableForCondition.Companion.afterFilter
import com.kotlinorm.compiler.support.CompilerTestDataSourceWrapper
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.where
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.types.ToFilter
import com.kotlinorm.utils.toDatabaseParameterValue

@Table(name = "tb_condition_user")
data class ConditionUser(
    var id: Int? = null,
    var name: String? = null,
    var age: Int = 0,
) : KPojo {
    fun column(name: String): Field {
        return __columns.single { it.name == name }
    }
}

data class CapturedCondition(
    val expr: SqlExpr?,
    val parameters: Map<String, Any?>,
    val fields: Map<String, Field>
)

fun conditionUserWhere(user: ConditionUser, block: ToFilter<ConditionUser, Boolean?>): CapturedCondition {
    var result: CapturedCondition? = null
    user.afterFilter {
        sourceValues = user.toDataMap()
        block(it)
        result = CapturedCondition(sqlExpr, parameterValues.toMap(), parameterFields.toMap())
    }
    return result ?: CapturedCondition(null, emptyMap(), emptyMap())
}

fun conditionParameterValue(actual: CapturedCondition, expr: SqlExpr?): Any? {
    val parameter = expr as? SqlExpr.Parameter ?: return null
    val name = (parameter.parameter as? SqlParameter.Named)?.name ?: return null
    return toDatabaseParameterValue(CompilerTestDataSourceWrapper, actual.fields, name, actual.parameters[name], expandAsList = parameter.expandAsList)
}

fun assertCondition(
    actual: CapturedCondition,
    fieldName: String,
    operator: SqlBinaryOperator,
    value: Any?,
): String? {
    val binary = actual.expr as? SqlExpr.Binary
    val column = binary?.left as? SqlExpr.Column
    val parameter = (binary?.right as? SqlExpr.Parameter)?.parameter as? SqlParameter.Named
    return when {
        binary == null -> "condition was ${actual.expr}"
        column?.columnName != fieldName -> "column was ${column?.columnName}"
        binary.operator != operator -> "operator was ${binary.operator}"
        parameter == null -> "right side was ${binary.right}"
        conditionParameterValue(actual, binary.right) != value ->
            "value was ${conditionParameterValue(actual, binary.right)}"
        else -> null
    }
}

fun box(): String {
    with(Kronos) {
        naming.column = Naming.LINE_HUMP
        naming.table = Naming.LINE_HUMP
    }

    val user = ConditionUser(name = "Ada", age = 36)
    val capturedAge = 36
    val missingAge: Int? = null

    fun checkCondition(
        label: String,
        actual: CapturedCondition,
        fieldName: String,
        operator: SqlBinaryOperator,
        value: Any?,
    ): String? {
        val failure = assertCondition(actual, fieldName, operator, value)
        return if (failure == null) null else "Fail: $label $failure"
    }

    // Reusable callbacks drop missing inputs. The source WHERE callback instead treats
    // null as data. Inspect the generated tree and the independently rendered values.
    fun sourceCondition(query: com.kotlinorm.beans.dsl.KSelectable<*>, expected: List<Any?>): SqlExpr? {
        val task = query.build(CompilerTestDataSourceWrapper)
        val parameters = task.atomicTask.paramMap
        check(parameters.values.toList() == expected) { "Unexpected bindings $parameters" }
        val parsed = task.atomicTask.parsed()
        check(parsed.jdbcParamList.toList() == expected) { "Unexpected JDBC values ${parsed.jdbcParamList.toList()}" }
        check(parsed.jdbcParameterNames == parameters.keys.toList()) { "Slot name mismatch ${parsed.jdbcParameterNames}" }
        return (query.toSqlQuery(CompilerTestDataSourceWrapper) as SqlQuery.Select).where
    }
    check(conditionUserWhere(user) { it.age == missingAge }.expr == null)

    val checks = listOfNotNull(
        checkCondition(
            "equality",
            conditionUserWhere(user) { it.name == "Ada" },
            "name",
            SqlBinaryOperator.Equal,
            "Ada",
        ),
        checkCondition(
            "greater-or-equal",
            conditionUserWhere(user) { it.age >= 18 },
            "age",
            SqlBinaryOperator.GreaterThanEqual,
            18,
        ),
        assertCompiledScalarSlot(sourceCondition(user.where { it.age == capturedAge }, listOf(capturedAge))),
        assertCompiledScalarSlot(
            sourceCondition(user.where { it.age != capturedAge }, listOf(capturedAge)),
            SqlBinaryOperator.NotEqual
        ),
        assertCompiledScalarSlot(
            sourceCondition(user.where { it.age >= capturedAge }, listOf(capturedAge)),
            SqlBinaryOperator.GreaterThanEqual
        ),
        assertCompiledNullScalarSlot(sourceCondition(user.where { it.age == missingAge }, emptyList()), SqlBinaryOperator.Is()),
        assertCompiledNullScalarSlot(
            sourceCondition(user.where { it.age != missingAge }, emptyList()),
            SqlBinaryOperator.Is(withNot = true)
        ),
        assertLike(
            "notLike",
            conditionUserWhere(user) { it.name notLike "%bot%" },
            "name",
            "%bot%",
            withNot = true
        ),
    )

    return checks.firstOrNull() ?: "OK"
}

/** Verify nullable captured equality keeps SQL null-test semantics without a value slot. */
fun assertCompiledNullScalarSlot(actual: SqlExpr?, expectedOperator: SqlBinaryOperator): String? {
    val binary = actual as? SqlExpr.Binary ?: return "compiled null test was ${actual}"
    return when {
        binary.left !is SqlExpr.Column -> "compiled null-test left side was ${binary.left}"
        binary.operator != expectedOperator -> "compiled null-test operator was ${binary.operator}"
        binary.right != SqlExpr.NullLiteral -> "compiled null-test right side was ${binary.right}"
        else -> null
    }
}

/** Verify captured scalar comparison reuses a syntax node while keeping runtime data out of the node. */
fun assertCompiledScalarSlot(
    actual: SqlExpr?,
    expectedOperator: SqlBinaryOperator = SqlBinaryOperator.Equal
): String? {
    val binary = actual as? SqlExpr.Binary ?: return "compiled equality was ${actual}"
    val column = binary.left as? SqlExpr.Column ?: return "compiled left operand was ${binary.left}"
    return checkScalarOperands(binary, column, expectedOperator)
}

/** Inspect the slot only after confirming that the left operand is a column. */
private fun checkScalarOperands(
    binary: SqlExpr.Binary,
    column: SqlExpr.Column,
    expectedOperator: SqlBinaryOperator
): String? {
    val parameter = binary.right as? SqlExpr.Parameter ?: return "compiled right operand was ${binary.right}"
    val slot = parameter.parameter as? SqlParameter.SlotRef
        ?: return "captured equality did not use a slot: ${parameter.parameter}"
    return when {
        column.columnName != "age" -> "compiled field was ${column.columnName}"
        binary.operator != expectedOperator -> "compiled operator was ${binary.operator}"
        !slot.isFirstScalarSlot() -> "invalid compiled slot $slot"
        else -> null
    }
}

private fun SqlParameter.SlotRef.isFirstScalarSlot(): Boolean = callSiteId.isNotBlank() && slotId == 0

fun assertLike(
    label: String,
    actual: CapturedCondition,
    fieldName: String,
    value: Any?,
    withNot: Boolean,
): String? {
    val like = actual.expr as? SqlExpr.Like
    val column = like?.expr as? SqlExpr.Column
    val parameter = (like?.pattern as? SqlExpr.Parameter)?.parameter as? SqlParameter.Named
    val failure = when {
        like == null -> "condition was ${actual.expr}"
        column?.columnName != fieldName -> "column was ${column?.columnName}"
        like.withNot != withNot -> "not was ${like.withNot}"
        parameter == null -> "pattern was ${like.pattern}"
        conditionParameterValue(actual, like.pattern) != value ->
            "value was ${conditionParameterValue(actual, like.pattern)}"
        else -> null
    }
    return if (failure == null) null else "Fail: $label $failure"
}
