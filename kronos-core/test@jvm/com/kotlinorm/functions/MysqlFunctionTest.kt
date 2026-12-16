package com.kotlinorm.functions

import com.kotlinorm.Kronos.dataSource
import com.kotlinorm.testfixtures.entities.TestUser
import com.kotlinorm.functions.bundled.exts.MathFunctions.abs
import com.kotlinorm.functions.bundled.exts.MathFunctions.add
import com.kotlinorm.functions.bundled.exts.MathFunctions.ceil
import com.kotlinorm.functions.bundled.exts.MathFunctions.div
import com.kotlinorm.functions.bundled.exts.MathFunctions.exp
import com.kotlinorm.functions.bundled.exts.MathFunctions.floor
import com.kotlinorm.functions.bundled.exts.MathFunctions.greatest
import com.kotlinorm.functions.bundled.exts.MathFunctions.least
import com.kotlinorm.functions.bundled.exts.MathFunctions.ln
import com.kotlinorm.functions.bundled.exts.MathFunctions.log
import com.kotlinorm.functions.bundled.exts.MathFunctions.mod
import com.kotlinorm.functions.bundled.exts.MathFunctions.mul
import com.kotlinorm.functions.bundled.exts.MathFunctions.pi
import com.kotlinorm.functions.bundled.exts.MathFunctions.rand
import com.kotlinorm.functions.bundled.exts.MathFunctions.round
import com.kotlinorm.functions.bundled.exts.MathFunctions.sign
import com.kotlinorm.functions.bundled.exts.MathFunctions.sqrt
import com.kotlinorm.functions.bundled.exts.MathFunctions.sub
import com.kotlinorm.functions.bundled.exts.MathFunctions.trunc
import com.kotlinorm.functions.bundled.exts.PolymerizationFunctions.avg
import com.kotlinorm.functions.bundled.exts.PolymerizationFunctions.count
import com.kotlinorm.functions.bundled.exts.PolymerizationFunctions.max
import com.kotlinorm.functions.bundled.exts.PolymerizationFunctions.min
import com.kotlinorm.functions.bundled.exts.PolymerizationFunctions.sum
import com.kotlinorm.functions.bundled.exts.StringFunctions.concat
import com.kotlinorm.functions.bundled.exts.StringFunctions.join
import com.kotlinorm.functions.bundled.exts.StringFunctions.left
import com.kotlinorm.functions.bundled.exts.StringFunctions.length
import com.kotlinorm.functions.bundled.exts.StringFunctions.lower
import com.kotlinorm.functions.bundled.exts.StringFunctions.ltrim
import com.kotlinorm.functions.bundled.exts.StringFunctions.repeat
import com.kotlinorm.functions.bundled.exts.StringFunctions.replace
import com.kotlinorm.functions.bundled.exts.StringFunctions.reverse
import com.kotlinorm.functions.bundled.exts.StringFunctions.right
import com.kotlinorm.functions.bundled.exts.StringFunctions.rtrim
import com.kotlinorm.functions.bundled.exts.StringFunctions.substr
import com.kotlinorm.functions.bundled.exts.StringFunctions.trim
import com.kotlinorm.functions.bundled.exts.StringFunctions.upper
import com.kotlinorm.orm.select.select
import com.kotlinorm.wrappers.SampleMysqlJdbcWrapper.Companion.sampleMysqlJdbcWrapper
import com.kotlinorm.testutils.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * MySQL function tests - covers all functions in SELECT clause
 */
class MysqlFunctionTest : MysqlTestBase() {

    private val user by lazy { TestUser(1) }

    @Test
    fun testMathFunctionAbs() {
        val (sql, _) = user.select { abs(it.score).alias("abs") }.build()
        assertEquals("SELECT ABS(`score`) AS abs FROM `tb_user` WHERE `deleted` = 0", sql)
    }

    @Test
    fun testMathFunctionCeiling() {
        val (sql, _) = user.select { ceil(it.score).alias("ceil") }.build()
        assertEquals("SELECT CEIL(`score`) AS ceil FROM `tb_user` WHERE `deleted` = 0", sql)
    }

    @Test
    fun testMathFunctionFloor() {
        val (sql, _) = user.select { floor(it.score).alias("floor") }.build()
        assertEquals("SELECT FLOOR(`score`) AS floor FROM `tb_user` WHERE `deleted` = 0", sql)
    }

    @Test
    fun testMathFunctionExp() {
        val (sql, _) = user.select { exp(it.score).alias("exp") }.build()
        assertEquals("SELECT EXP(`score`) AS exp FROM `tb_user` WHERE `deleted` = 0", sql)
    }

    @Test
    fun testMathFunctionGreatest() {
        val (sql, _) = user.select { greatest(it.score, 100).alias("greatest") }.build()
        assertEquals("SELECT GREATEST(`score`, 100) AS greatest FROM `tb_user` WHERE `deleted` = 0", sql)
    }

    @Test
    fun testMathFunctionLeast() {
        val (sql, _) = user.select { least(it.score, 100).alias("least") }.build()
        assertEquals("SELECT LEAST(`score`, 100) AS least FROM `tb_user` WHERE `deleted` = 0", sql)
    }

    @Test
    fun testMathFunctionLn() {
        val (sql, _) = user.select { ln(it.score).alias("ln") }.build()
        assertEquals("SELECT LN(`score`) AS ln FROM `tb_user` WHERE `deleted` = 0", sql)
    }

    @Test
    fun testMathFunctionLog() {
        val (sql, _) = user.select { log(it.score, 10).alias("log") }.build()
        assertEquals("SELECT LOG(10, `score`) AS log FROM `tb_user` WHERE `deleted` = 0", sql)
    }

    @Test
    fun testMathFunctionMod() {
        val (sql, _) = user.select { (it.score % 2).alias("mod") }.build()
        assertEquals("SELECT (`score` % 2) AS mod FROM `tb_user` WHERE `deleted` = 0", sql)
    }

    @Test
    fun testMathFunctionPi() {
        val (sql, _) = user.select { pi().alias("pi") }.build()
        assertEquals("SELECT PI() AS pi FROM `tb_user` WHERE `deleted` = 0", sql)
    }

    @Test
    fun testMathFunctionRand() {
        val (sql, _) = user.select { rand().alias("rand") }.build()
        assertEquals("SELECT RAND() AS rand FROM `tb_user` WHERE `deleted` = 0", sql)
    }

    @Test
    fun testMathFunctionRound() {
        val (sql, _) = user.select { round(it.score, 2).alias("round") }.build()
        assertEquals("SELECT ROUND(`score`, 2) AS round FROM `tb_user` WHERE `deleted` = 0", sql)
    }

    @Test
    fun testMathFunctionSign() {
        val (sql, _) = user.select { sign(it.score).alias("sign") }.build()
        assertEquals("SELECT SIGN(`score`) AS sign FROM `tb_user` WHERE `deleted` = 0", sql)
    }

    @Test
    fun testMathFunctionSqrt() {
        val (sql, _) = user.select { sqrt(it.score).alias("sqrt") }.build()
        assertEquals("SELECT SQRT(`score`) AS sqrt FROM `tb_user` WHERE `deleted` = 0", sql)
    }

    @Test
    fun testMathFunctiontrunc() {
        dataSource = { sampleMysqlJdbcWrapper }
        val (sql, _) = user.select { trunc(it.score, 2).alias("trunc") }.build()
        assertEquals("SELECT TRUNCATE(`score`, 2) AS trunc FROM `tb_user` WHERE `deleted` = 0", sql)
    }

    @Test
    fun testMathFunctionAdd() {
        val (sql, _) = user.select { (it.score + 10 + 20).alias("add") }.build()
        assertEquals("SELECT ((`score` + 10) + 20) AS add FROM `tb_user` WHERE `deleted` = 0", sql)
    }

    @Test
    fun testMathFunctionSub() {
        val (sql, _) = user.select { (it.score - 10).alias("sub") }.build()
        assertEquals("SELECT (`score` - 10) AS sub FROM `tb_user` WHERE `deleted` = 0", sql)
    }

    @Test
    fun testMathFunctionMul() {
        val (sql, _) = user.select { (it.score * 2).alias("mul") }.build()
        assertEquals("SELECT (`score` * 2) AS mul FROM `tb_user` WHERE `deleted` = 0", sql)
    }

    @Test
    fun testMathFunctionDiv() {
        val (sql, _) = user.select { (it.score / 2).alias("div") }.build()
        assertEquals("SELECT (`score` / 2) AS div FROM `tb_user` WHERE `deleted` = 0", sql)
    }

    @Test
    fun testStringFunctionLength() {
        val (sql, _) = user.select { length(it.username).alias("length") }.build()
        assertEquals("SELECT LENGTH(`username`) AS length FROM `tb_user` WHERE `deleted` = 0", sql)
    }

    @Test
    fun testStringFunctionUpper() {
        val (sql, _) = user.select { upper(it.username).alias("upper") }.build()
        assertEquals("SELECT UPPER(`username`) AS upper FROM `tb_user` WHERE `deleted` = 0", sql)
    }

    @Test
    fun testStringFunctionLower() {
        val (sql, _) = user.select { lower(it.username).alias("lower") }.build()
        assertEquals("SELECT LOWER(`username`) AS lower FROM `tb_user` WHERE `deleted` = 0", sql)
    }

    @Test
    fun testStringFunctionSubstr() {
        val (sql, _) = user.select { substr(it.username, 1, 5).alias("substr") }.build()
        assertEquals("SELECT SUBSTR(`username`, 1, 5) AS substr FROM `tb_user` WHERE `deleted` = 0", sql)
    }

    @Test
    fun testStringFunctionReplace() {
        val (sql, _) = user.select { replace(it.username, "old", "new").alias("replace") }.build()
        assertEquals("SELECT REPLACE(`username`, 'old', 'new') AS replace FROM `tb_user` WHERE `deleted` = 0", sql)
    }

    @Test
    fun testStringFunctionLeft() {
        val (sql, _) = user.select { left(it.username, 5).alias("left") }.build()
        assertEquals("SELECT LEFT(`username`, 5) AS left FROM `tb_user` WHERE `deleted` = 0", sql)
    }

    @Test
    fun testStringFunctionRight() {
        val (sql, _) = user.select { right(it.username, 5).alias("right") }.build()
        assertEquals("SELECT RIGHT(`username`, 5) AS right FROM `tb_user` WHERE `deleted` = 0", sql)
    }

    @Test
    fun testStringFunctionRepeat() {
        val (sql, _) = user.select { repeat(it.username, 3).alias("repeat") }.build()
        assertEquals("SELECT REPEAT(`username`, 3) AS repeat FROM `tb_user` WHERE `deleted` = 0", sql)
    }

    @Test
    fun testStringFunctionReverse() {
        val (sql, _) = user.select { reverse(it.username).alias("reverse") }.build()
        assertEquals("SELECT REVERSE(`username`) AS reverse FROM `tb_user` WHERE `deleted` = 0", sql)
    }

    @Test
    fun testStringFunctionTrim() {
        val (sql, _) = user.select { trim(it.username).alias("trim") }.build()
        assertEquals("SELECT TRIM(`username`) AS trim FROM `tb_user` WHERE `deleted` = 0", sql)
    }

    @Test
    fun testStringFunctionLtrim() {
        val (sql, _) = user.select { ltrim(it.username).alias("ltrim") }.build()
        assertEquals("SELECT LTRIM(`username`) AS ltrim FROM `tb_user` WHERE `deleted` = 0", sql)
    }

    @Test
    fun testStringFunctionRtrim() {
        val (sql, _) = user.select { rtrim(it.username).alias("rtrim") }.build()
        assertEquals("SELECT RTRIM(`username`) AS rtrim FROM `tb_user` WHERE `deleted` = 0", sql)
    }

    @Test
    fun testStringFunctionConcat() {
        val (sql, _) = user.select { concat(it.username, " - ", it.username).alias("concat") }.build()
        assertEquals("SELECT CONCAT(`username`, ' - ', `username`) AS concat FROM `tb_user` WHERE `deleted` = 0", sql)
    }

    @Test
    fun testStringFunctionJoin() {
        val (sql, _) = user.select { join(", ", it.username, it.username).alias("join") }.build()
        assertEquals("SELECT CONCAT_WS(', ', `username`, `username`) AS join FROM `tb_user` WHERE `deleted` = 0", sql)
    }

    @Test
    fun testCountRows() {
        val (sql, _) = user.select { count().alias("n") }.build()
        assertEquals("SELECT COUNT(*) AS n FROM `tb_user` WHERE `deleted` = 0", sql)
    }

    @Test
    fun testPolymerizationFunctionCount() {
        val (sql, _) = user.select { count(1).alias("count") }.build()
        assertEquals("SELECT COUNT(1) AS count FROM `tb_user` WHERE `deleted` = 0", sql)
    }

    @Test
    fun testPolymerizationFunctionSum() {
        val (sql, _) = user.select { sum(it.score).alias("sum") }.build()
        assertEquals("SELECT SUM(`score`) AS sum FROM `tb_user` WHERE `deleted` = 0", sql)
    }

    @Test
    fun testPolymerizationFunctionAvg() {
        val (sql, _) = user.select { avg(it.score).alias("avg") }.build()
        assertEquals("SELECT AVG(`score`) AS avg FROM `tb_user` WHERE `deleted` = 0", sql)
    }

    @Test
    fun testPolymerizationFunctionMax() {
        val (sql, _) = user.select { max(it.score).alias("max") }.build()
        assertEquals("SELECT MAX(`score`) AS max FROM `tb_user` WHERE `deleted` = 0", sql)
    }

    @Test
    fun testPolymerizationFunctionMin() {
        val (sql, _) = user.select { min(it.score).alias("min") }.build()
        assertEquals("SELECT MIN(`score`) AS min FROM `tb_user` WHERE `deleted` = 0", sql)
    }

    @Test
    fun testComplexFunctionCombination() {
        val (sql, _) = user.select {
            [
                count(1).alias("count"),
                sum(it.score).alias("sum"),
                avg(it.score).alias("avg"),
                max(it.score).alias("max"),
                min(it.score).alias("min")
            ]
        }.where {
            it.score + 10 > it.score - 10 && length(it.username) > 5
        }.build()
        assertEquals("SELECT COUNT(1) AS count, SUM(`score`) AS sum, AVG(`score`) AS avg, MAX(`score`) AS max, MIN(`score`) AS min FROM `tb_user` WHERE (`score` + 10) > (`score` - 10) AND LENGTH(`username`) > :lengthMin AND `deleted` = 0", sql)
    }

    // WHERE clause tests for math functions
    @Test
    fun testMathFunctionsInWhere() {
        val (sql, _) = user.select { it.id }
            .where {
                abs(it.score) > 10 &&
                ceil(it.score) < 100 &&
                floor(it.score) > 0
            }.build()
        assertEquals("SELECT `id` FROM `tb_user` WHERE ABS(`score`) > :absMin AND CEIL(`score`) < :ceilMax AND FLOOR(`score`) > :floorMin AND `deleted` = 0", sql)
    }

    @Test
    fun testArithmeticInWhere() {
        val (sql, _) = user.select { it.id }
            .where {
                it.score + 10 > 100 &&
                it.score - 5 < 50 &&
                it.score * 2 > 100 &&
                it.score / 2 < 50
            }.build()
        assertEquals("SELECT `id` FROM `tb_user` WHERE (`score` + 10) > :addMin AND (`score` - 5) < :subMax AND (`score` * 2) > :mulMin AND (`score` / 2) < :divMax AND `deleted` = 0", sql)
    }

    @Test
    fun testStringFunctionsInWhere() {
        val (sql, _) = user.select { it.id }
            .where {
                length(it.username) > 5
            }.build()
        assertEquals("SELECT `id` FROM `tb_user` WHERE LENGTH(`username`) > :lengthMin AND `deleted` = 0", sql)
    }

    @Test
    fun testCountWithGroupBy() {
        val (sql, _) = user.select { [count(1).alias("count"), it.gender] }
            .groupBy { it.gender }
            .build()
        assertEquals("SELECT COUNT(1) AS count, `gender` FROM `tb_user` WHERE `deleted` = 0 GROUP BY `gender`", sql)
    }

    @Test
    fun testSumWithGroupBy() {
        val (sql, _) = user.select { [sum(it.score).alias("sum"), it.gender] }
            .groupBy { it.gender }
            .build()
        assertEquals("SELECT SUM(`score`) AS sum, `gender` FROM `tb_user` WHERE `deleted` = 0 GROUP BY `gender`", sql)
    }

    @Test
    fun testAvgWithGroupBy() {
        val (sql, _) = user.select { [avg(it.score).alias("avg"), it.gender] }
            .groupBy { it.gender }
            .build()
        assertEquals("SELECT AVG(`score`) AS avg, `gender` FROM `tb_user` WHERE `deleted` = 0 GROUP BY `gender`", sql)
    }

    @Test
    fun testMaxWithGroupBy() {
        val (sql, _) = user.select { [max(it.score).alias("max"), it.gender] }
            .groupBy { it.gender }
            .build()
        assertEquals("SELECT MAX(`score`) AS max, `gender` FROM `tb_user` WHERE `deleted` = 0 GROUP BY `gender`", sql)
    }

    @Test
    fun testMinWithGroupBy() {
        val (sql, _) = user.select { [min(it.score).alias("min"), it.gender] }
            .groupBy { it.gender }
            .build()
        assertEquals("SELECT MIN(`score`) AS min, `gender` FROM `tb_user` WHERE `deleted` = 0 GROUP BY `gender`", sql)
    }

    @Test
    fun testCountWithHaving() {
        val (sql, _) = user.select { [count(1).alias("count"), it.gender] }
            .groupBy { it.gender }
            .having { count(1) > 5 }
            .build()
        assertEquals("SELECT COUNT(1) AS count, `gender` FROM `tb_user` WHERE `deleted` = 0 GROUP BY `gender` HAVING COUNT(1) > :countMin", sql)
    }

    @Test
    fun testSumWithHaving() {
        val (sql, _) = user.select { [sum(it.score).alias("sum"), it.gender] }
            .groupBy { it.gender }
            .having { sum(it.score) > 100 }
            .build()
        assertEquals("SELECT SUM(`score`) AS sum, `gender` FROM `tb_user` WHERE `deleted` = 0 GROUP BY `gender` HAVING SUM(`score`) > :sumMin", sql)
    }

    @Test
    fun testAvgWithHaving() {
        val (sql, _) = user.select { [avg(it.score).alias("avg"), it.gender] }
            .groupBy { it.gender }
            .having { avg(it.score) > 50 }
            .build()
        assertEquals("SELECT AVG(`score`) AS avg, `gender` FROM `tb_user` WHERE `deleted` = 0 GROUP BY `gender` HAVING AVG(`score`) > :avgMin", sql)
    }

    @Test
    fun testMaxWithHaving() {
        val (sql, _) = user.select { [max(it.score).alias("max"), it.gender] }
            .groupBy { it.gender }
            .having { max(it.score) > 90 }
            .build()
        assertEquals("SELECT MAX(`score`) AS max, `gender` FROM `tb_user` WHERE `deleted` = 0 GROUP BY `gender` HAVING MAX(`score`) > :maxMin", sql)
    }

    @Test
    fun testMinWithHaving() {
        val (sql, _) = user.select { [min(it.score).alias("min"), it.gender] }
            .groupBy { it.gender }
            .having { min(it.score) < 10 }
            .build()
        assertEquals("SELECT MIN(`score`) AS min, `gender` FROM `tb_user` WHERE `deleted` = 0 GROUP BY `gender` HAVING MIN(`score`) < :minMax", sql)
    }

    @Test
    fun testMultipleAggregationsWithGroupByAndHaving() {
        val (sql, _) = user.select {
            [count(1).alias("count"), sum(it.score).alias("sum"), avg(it.score).alias("avg"), it.gender]
        }
            .groupBy { it.gender }
            .having { count(1) > 5 && avg(it.score) > 50 }
            .build()
        assertEquals("SELECT COUNT(1) AS count, SUM(`score`) AS sum, AVG(`score`) AS avg, `gender` FROM `tb_user` WHERE `deleted` = 0 GROUP BY `gender` HAVING COUNT(1) > :countMin AND AVG(`score`) > :avgMin", sql)
    }
}
