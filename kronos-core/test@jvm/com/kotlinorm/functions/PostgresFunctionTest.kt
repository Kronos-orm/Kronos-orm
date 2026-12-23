package com.kotlinorm.functions

import com.kotlinorm.testfixtures.entities.TestUser
import com.kotlinorm.functions.bundled.exts.MathFunctions.mod
import com.kotlinorm.functions.bundled.exts.MathFunctions.rand
import com.kotlinorm.functions.bundled.exts.MathFunctions.trunc
import com.kotlinorm.functions.bundled.exts.StringFunctions.left
import com.kotlinorm.functions.bundled.exts.StringFunctions.right
import com.kotlinorm.functions.bundled.exts.StringFunctions.substr
import com.kotlinorm.functions.bundled.exts.OrderedSetFunctions.percentileCont
import com.kotlinorm.functions.bundled.exts.PolymerizationFunctions.groupConcat
import com.kotlinorm.functions.bundled.exts.PolymerizationFunctions.count
import kotlin.test.assertTrue
import com.kotlinorm.orm.select.select
import com.kotlinorm.orm.select.where
import com.kotlinorm.orm.upsert.upsert
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.testutils.PostgresTestBase
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * PostgreSQL-specific function tests
 * Tests functions that have different SQL generation for PostgreSQL
 */
class PostgresFunctionTest : PostgresTestBase() {
    data class Record(var x: Long = 0L, var y: String = "", var z: Int? = null) : KPojo
    @Test
    fun filteredProjectionUsesOneSelect() {
        val (sql, params) = Record().select { [it.x, it.y] }.where { it.x == 7L }.build()
        assertEquals(1, Regex("SELECT").findAll(sql).count(), sql)
        assertTrue("WHERE" in sql && "FROM (" !in sql, sql)
        assertEquals(mapOf("x" to 7L), params)
        assertEquals(listOf(2, 3), listOf(1, 2).map { it + 1 })
    }

    data class NullableRow(val a: Int? = null, val b: Int? = null) : KPojo

    @Test
    fun nullableEqualityIsTwoValued() {
        val (sql, _) = NullableRow().select {
            [(it.a == it.b).alias("same"), (if (it.a != it.b) 1 else 0).alias("different")]
        }.where { it.a == it.b }.build()
        assertTrue(sql.contains("IS NOT DISTINCT FROM"), sql)
        assertTrue(sql.contains("IS DISTINCT FROM"), sql)
        val (different, params) = NullableRow().select { it.a }.where { it.a != 1 }.build()
        assertTrue(different.contains("IS DISTINCT FROM"), different)
        assertTrue(1 in params.values)
    }

    @Test
    fun nullableFilterParametersAreValues() {
        val input: Int? = null
        val (equal, _) = NullableRow().where { it.a == input }.build()
        val (different, _) = NullableRow().where { it.a != input }.build()
        assertTrue("IS NULL" in equal, equal)
        assertTrue("IS NOT NULL" in different, different)
    }

    @Test
    fun nullableParameterOnTheLeftRetainsItsBindingAndColumnIdentity() {
        val value: Int? = 7
        val (sql, params) = NullableRow().select { it.b }.where { value != it.a }.build()
        assertTrue("IS DISTINCT FROM :a" in sql, sql)
        assertEquals(mapOf("a" to 7), params)
    }

    @Test
    fun nonNullEqualityKeepsTheIndexedColumnAndOrdinaryOperator() {
        val (sql, params) = Record().select { it.x }.where { it.x == 7L }.build()
        assertTrue("\"x\" = :x" in sql, sql)
        assertEquals(mapOf("x" to 7L), params)
    }

    @Test
    fun upsertSeparatesCurrentAndIncoming() {
        val row = ReadOnlyRow(7, 21, "new")
        val (sql, _) = row.upsert().onConflict { it.id }.update { current, incoming ->
            current.label = incoming.label
            current.age += 1
        }.build()
        assertTrue("EXCLUDED." in sql && " + 1" in sql, sql)
        assertEquals(21, row.age)
    }

    data class ReadOnlyRow(val id: Int = 0, val age: Int = 0, val label: String = "initial") : KPojo

    @Test
    fun updateRecordsCaseWithoutMutatingReadOnlyRow() {
        val row = ReadOnlyRow()
        val (sql, params) = row.where { it.id == 7 }.update {
            it.label = if (it.age >= 18) "adult" else "minor"
        }.build()
        assertTrue("CASE WHEN" in sql && "THEN 'adult' ELSE 'minor' END" in sql, sql)
        assertTrue(7 in params.values, sql)
        assertEquals("initial", row.label)
    }

    @Test
    fun filteredWritesKeepThePredicate() {
        val rows = Record().where { it.x == 7L }
        val (update, updateParams) = rows.update { it.y = "done" }.build()
        val (delete, deleteParams) = rows.delete().build()
        for ((sql, params) in listOf(update to updateParams, delete to deleteParams)) {
            assertTrue(sql.contains("WHERE"), sql)
            assertTrue(7L in params.values, sql)
        }
    }

    @Test
    fun projectionAliasSpellingsAgree() {
        val (sql, _) = Record().select {
            [it.x to "ID", it.y alias "label", (it.z ?: 0) to "amount"]
        }.build()
        assertTrue(sql.contains("""AS "ID""""), sql)
        assertTrue(sql.contains("""AS "label""""), sql)
        assertTrue(sql.contains("""COALESCE("z", 0) AS "amount""""), sql)
        assertEquals(1, mapOf("a" to 1)["a"])
    }

    @Test
    fun closedRangesKeepBothBounds() {
        val min = 1L
        val max = 5L
        val (positive, params) = Record().select { it.x }.where { it.y == "abc" && it.x in 1L..5L }.build()
        assertTrue(positive.contains("BETWEEN 1 AND 5"), positive)
        assertTrue("abc" in params.values)
        val (sql, _) = Record().select().where { it.x !in min..max }.build()
        assertTrue(sql.contains("NOT BETWEEN 1 AND 5"), sql)
    }

    private val user by lazy { TestUser(1) }

    @Test
    fun testAggregateModifiers() {
        val (sql, params) = user.select {
            count().filter { it.id == 7 }.over { orderBy(it.id) }.alias("n")
        }.build()
        assertTrue(sql.contains("COUNT(*) FILTER (WHERE ") && sql.contains(") OVER (ORDER BY "), sql)
        assertTrue(7 in params.values)
        val (ranked, _) = user.select { it.id }.orderBy {
            count().over { orderBy(it.id) }.desc()
        }.build()
        assertTrue(ranked.contains("ORDER BY COUNT(*) OVER (ORDER BY ") && ranked.endsWith(" DESC"), ranked)
        val (ordered, _) = user.select {
            groupConcat(it.username).orderBy(it.id.desc()).alias("names")
        }.build()
        assertTrue(ordered.contains("STRING_AGG(") && ordered.contains("ORDER BY \"id\" DESC"), ordered)
        val (median, _) = user.select {
            percentileCont(0.5).withinGroup(it.score).alias("median")
        }.build()
        assertTrue(median.contains("PERCENTILE_CONT(0.5) WITHIN GROUP (ORDER BY "), median)
    }

    /**
     * An explicit direction on each expression must render the same SQL as the
     * descending default with one ascending override, both in aggregates and windows.
     */
    @Test
    fun descendingModifiersRespectAscendingOverrides() {
        val (explicit, _) = user.select {
            groupConcat(it.username).orderBy(it.id.desc(), it.score.asc()).alias("names")
        }.build()
        val (descending, _) = user.select {
            groupConcat(it.username).orderByDesc(it.id, it.score.asc()).alias("names")
        }.build()
        assertEquals(explicit, descending)

        // Window ordering belongs to OVER, independent of the query's top-level order.
        val (orderedWindow, _) = user.select {
            count().over { orderBy(it.id.desc(), it.score.asc()) }.alias("n")
        }.build()
        val (window, _) = user.select {
            count().over { orderByDesc(it.id, it.score.asc()) }.alias("n")
        }.build()
        assertTrue(window.contains("OVER (ORDER BY ") && window.contains(" DESC, ") && window.contains(" ASC)"), window)
        assertEquals(orderedWindow, window)
    }

    @Test
    fun conditionalProjectionAndFilter() {
        val (sql, params) = user.select {
            [
                (if (it.id >= 18) "adult" else "minor").alias("category"),
                (when {
                    it.id == null -> "missing"
                    it.id < 18 -> "young"
                    else -> "older"
                }).alias("label"),
                (it.username?.lowercase() ?: "guest").alias("display")
            ]
        }.where { (it.username?.lowercase() ?: "guest") == "ada" }.build()
        assertTrue(sql.contains("CASE WHEN") && sql.contains("THEN 'adult' ELSE 'minor' END"), sql)
        assertTrue(sql.contains("THEN 'missing' WHEN") && sql.contains("THEN 'young'"), sql)
        assertTrue(sql.contains("""COALESCE(LOWER("username"), 'guest') AS "display""""), sql)
        assertTrue(sql.contains("""WHERE COALESCE(LOWER("username"), 'guest')"""), sql)
        assertTrue("ada" in params.values)
    }

    @Test
    fun runtimeFallbackIsLazy() {
        var calls = 0
        fun fallback(): String { calls++; return "fallback" }
        val provided: String? = "ada"
        val (_, params) = user.select { it.id }.where { it.username == (provided ?: fallback()) }.build()
        assertEquals(0, calls)
        assertTrue("ada" in params.values)
    }

    // Math functions with PostgreSQL-specific behavior
    @Test
    fun testRandInSelect() {
        val (sql, _) = user.select { rand().alias("rand") }.build()
        assertEquals("""SELECT RANDOM() AS "rand" FROM "tb_user" WHERE "deleted" = FALSE""", sql)
    }

    @Test
    fun testRandInWhere() {
        val (sql, _) = user.select { it.id }.where { rand() > 0.5 }.build()
        assertEquals("""SELECT "id" FROM "tb_user" WHERE RANDOM() > :randMin AND "deleted" = FALSE""", sql)
    }

    @Test
    fun testModInSelect() {
        val (sql, _) = user.select { (it.score % 2).alias("mod") }.build()
        assertEquals("""SELECT ("score" % 2) AS "mod" FROM "tb_user" WHERE "deleted" = FALSE""", sql)
    }

    @Test
    fun testModInWhere() {
        val (sql, _) = user.select { it.id }.where { it.score % 2 == 0 }.build()
        assertEquals("""SELECT "id" FROM "tb_user" WHERE ("score" % 2) = :mod AND "deleted" = FALSE""", sql)
    }

    @Test
    fun testTruncInSelect() {
        val (sql, _) = user.select { trunc(it.score, 2).alias("trunc") }.build()
        assertEquals("""SELECT TRUNC("score", 2) AS "trunc" FROM "tb_user" WHERE "deleted" = FALSE""", sql)
    }

    @Test
    fun testTruncInWhere() {
        val (sql, _) = user.select { it.id }.where { trunc(it.score, 0) > 50 }.build()
        assertEquals("""SELECT "id" FROM "tb_user" WHERE TRUNC("score", 0) > :truncMin AND "deleted" = FALSE""", sql)
    }

    // String functions with PostgreSQL-specific behavior
    @Test
    fun testSubstrInSelect() {
        val (sql, _) = user.select { substr(it.username, 1, 5).alias("substr") }.build()
        assertEquals("""SELECT SUBSTRING("username" FROM 1 FOR 5) AS "substr" FROM "tb_user" WHERE "deleted" = FALSE""", sql)
    }

    @Test
    fun testSubstrInWhere() {
        val (sql, _) = user.select { it.id }.where { substr(it.username, 1, 3) == "adm" }.build()
        assertEquals("""SELECT "id" FROM "tb_user" WHERE SUBSTRING("username" FROM 1 FOR 3) = :substr AND "deleted" = FALSE""", sql)
    }

    @Test
    fun testLeftInSelect() {
        val (sql, _) = user.select { left(it.username, 5).alias("left") }.build()
        assertEquals("""SELECT LEFT("username", 5) AS "left" FROM "tb_user" WHERE "deleted" = FALSE""", sql)
    }

    @Test
    fun testLeftInWhere() {
        val (sql, _) = user.select { it.id }.where { left(it.username, 3) == "adm" }.build()
        assertEquals("""SELECT "id" FROM "tb_user" WHERE LEFT("username", 3) = :left AND "deleted" = FALSE""", sql)
    }

    @Test
    fun testRightInSelect() {
        val (sql, _) = user.select { right(it.username, 5).alias("right") }.build()
        assertEquals("""SELECT RIGHT("username", 5) AS "right" FROM "tb_user" WHERE "deleted" = FALSE""", sql)
    }

    @Test
    fun testRightInWhere() {
        val (sql, _) = user.select { it.id }.where { right(it.username, 3) == "min" }.build()
        assertEquals("""SELECT "id" FROM "tb_user" WHERE RIGHT("username", 3) = :right AND "deleted" = FALSE""", sql)
    }
}
