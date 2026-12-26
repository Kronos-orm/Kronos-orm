// FILE: sharedPage.kt
@file:kotlin.jvm.JvmName("PageQueries")
@file:kotlin.jvm.JvmMultifileClass

import com.kotlinorm.compiler.support.CompilerTestDataSourceWrapper
import com.kotlinorm.orm.select.select

/** A shared JVM facade cannot own query fields. Both the projection and page must retain the ordinary path. */
fun sharedPage(row: BoundaryProduct, key: Int) =
    row.select { it.code }.where { it.id == key }.skip(3).take(6).build(CompilerTestDataSourceWrapper).atomicTask

// FILE: boundary.kt
import com.kotlinorm.annotations.Column
import com.kotlinorm.annotations.KronosFunction
import com.kotlinorm.annotations.Table
import com.kotlinorm.compiler.support.CompilerTestDataSourceWrapper
import com.kotlinorm.functions.SqlScalarScope
import com.kotlinorm.functions.bundled.exts.MathFunctions.pi
import com.kotlinorm.functions.bundled.exts.MathFunctions.rand
import com.kotlinorm.functions.bundled.exts.PolymerizationFunctions.count
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.select
import com.kotlinorm.syntax.expr.SqlBuiltinFunction
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.table.SqlTable

@Table("boundary_product")
data class BoundaryProduct(
    var id: Int = 0,
    @Column("stock_code") var code: String = "",
    @Column("库存") var stock: Int = 0
) : KPojo

private val db = CompilerTestDataSourceWrapper

@KronosFunction("session_number")
fun SqlScalarScope.sessionNumber(): Long? = null

private fun SqlQuery.item() = (this as SqlQuery.Select).select.single() as SqlSelectItem.Expr

private fun page(row: BoundaryProduct, key: Int) =
    row.select { it.code }.where { it.id == key }.skip(3).take(6).build(db).atomicTask

/** Read the actual shared nodes, including the closed list used for a standalone function. */
private fun staticItems(): List<SqlSelectItem.Expr> {
    val type = BoundaryProduct::class.java
    val holder = Class.forName("\$KronosSql\$BoundaryProduct", true, type.classLoader)
    return holder.declaredFields.mapNotNull { field ->
        field.isAccessible = true
        val value = field.get(null)
        when {
            value is SqlSelectItem.Expr -> value
            field.type.name == "com.kotlinorm.beans.dsl.PhysicalSelection" -> {
                val items = field.type.getMethod("getItems").invoke(value) as List<*>
                items.single() as SqlSelectItem.Expr
            }
            else -> null
        }
    }
}

/** Compare rendered SQL, live inputs and column identity with the non-lowered equivalent. */
private fun routedColumn(row: BoundaryProduct, items: List<SqlSelectItem.Expr>) {
    val field = row.__columns.single { it.name == "code" }
    val original = requireNotNull(page(row, 5).statement).item()
    check(items.any { it === original })
    check(original.alias == "code" && (original.expr as SqlExpr.Column).columnName == "stock_code")
    for ((key, name) in listOf(8 to "other_code", 13 to "stock_code")) {
        field.columnName = name
        val planned = page(row, key)
        val ordinary = sharedPage(row, key)
        check(planned.sql == ordinary.sql && planned.sql.endsWith("LIMIT 6 OFFSET 3"))
        check(planned.parsed().jdbcParamList.toList() == listOf(key))
        check(ordinary.parsed().jdbcParamList.toList() == listOf(key))
        val item = requireNotNull(planned.statement).item()
        check(item.metadata?.outputName == "code" && (item.expr as SqlExpr.Column).columnName == name)
        check((item === original) == (name == "stock_code"))
    }
    check((original.expr as SqlExpr.Column).columnName == "stock_code")
}

/** The compiler may share the immutable invocation, never a result of RAND or a user function. */
private fun functionSelections(row: BoundaryProduct, items: List<SqlSelectItem.Expr>) {
    val examples = listOf(
        row.select { count().alias("quantity") }.toSqlQuery(db).item() to SqlBuiltinFunction.Count,
        row.select { pi().alias("circle") }.toSqlQuery(db).item() to SqlBuiltinFunction.Pi,
        row.select { rand().alias("sample") }.toSqlQuery(db).item() to SqlBuiltinFunction.Random
    )
    check(examples.map { it.first.alias } == listOf("quantity", "circle", "sample"))
    for ((item, expected) in examples) {
        val function = item.expr as SqlExpr.Function
        check(function.builtinFunction == expected && function.args.isEmpty())
        check(items.any { it === item })
    }
    val custom = row.select { sessionNumber().alias("sessionId") }.toSqlQuery(db).item()
    check(custom.alias == "sessionId" && (custom.expr as SqlExpr.Function).name.last == "session_number")
    check(items.none { it === custom })
}

/** A non-ASCII physical identifier needs live resolution, and an outer SELECT reads its own labels. */
private fun scopedColumns(row: BoundaryProduct, items: List<SqlSelectItem.Expr>) {
    val stock = row.select { it.stock }.toSqlQuery(db).item()
    check((stock.expr as SqlExpr.Column).columnName == "库存" && stock.alias == "stock")
    check(items.none { it === stock })

    val source = row.select { [it.code.alias("sku"), it.id] }
    val derived = source.select { it.sku }.toSqlQuery(db) as SqlQuery.Select
    val inner = (derived.from.single() as SqlTable.Subquery).query as SqlQuery.Select
    val projected = inner.select.first() as SqlSelectItem.Expr
    check(projected.alias == "sku" && (projected.expr as SqlExpr.Column).columnName == "stock_code")
    val outer = derived.item().expr as SqlExpr.Column
    check(outer.columnName == "sku" && outer.tableName == "q")
}

fun box(): String {
    val row = BoundaryProduct()
    val items = staticItems()
    routedColumn(row, items)
    functionSelections(row, items)
    scopedColumns(row, items)
    return "OK"
}
