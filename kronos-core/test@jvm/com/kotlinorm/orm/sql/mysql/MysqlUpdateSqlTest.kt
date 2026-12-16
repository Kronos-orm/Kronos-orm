package com.kotlinorm.orm.sql.mysql

import com.kotlinorm.orm.delete.delete
import com.kotlinorm.orm.insert.insert
import com.kotlinorm.orm.join.join
import com.kotlinorm.orm.select.select
import com.kotlinorm.orm.select.where
import com.kotlinorm.orm.union.union
import com.kotlinorm.orm.union.unionAll
import com.kotlinorm.orm.update.update
import com.kotlinorm.orm.upsert.upsert

import com.kotlinorm.beans.parser.NoneDataSourceWrapper.transact
import com.kotlinorm.testfixtures.entities.Movie
import com.kotlinorm.testfixtures.entities.TestUser
import com.kotlinorm.beans.task.KronosActionTask.Companion.merge
import com.kotlinorm.wrappers.SampleMysqlJdbcWrapper
import com.kotlinorm.testutils.MysqlTestBase
import com.kotlinorm.utils.Extensions.mapperTo
import kotlin.arrayOf
import kotlin.collections.listOf
import kotlin.collections.map
import kotlin.collections.mapOf
import kotlin.collections.toList
import kotlin.collections.toMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.to

class MysqlUpdateSqlTest : MysqlTestBase() {
    private val user = TestUser(1)
    private val testUser = TestUser(1, "test")
    private val testUser1 = TestUser(1, "test", 1)

    @Test
    fun assignmentBindsTheValuePassedToTheSetterOnce() {
        var evaluations = 0
        fun nextName() = "name-${++evaluations}"
        val row = TestUser(7)
        val (_, parameters) = row.update().set { it.username = nextName() }.by { it.id }.build()
        assertEquals(1, evaluations)
        assertEquals("name-1", row.username)
        assertEquals(row.username, parameters["usernameNew"])
    }

    @Test
    fun testUpdateWithSetAndBy() {
        val (sql, paramMap) =
            user.update()
                .set {
                    it.username = "123"
                    it.gender += 10
                    it.gender = 1
                }
                .by { it.id }
                .build()

        assertEquals(
            "UPDATE `tb_user` SET `username` = :usernameNew, `gender` = `gender` + :gender2PlusNew, `update_time` = :updateTimeNew WHERE `id` = :id AND `deleted` = 0",
            sql
        )
        assertEquals(
            mapOf(
                "id" to 1,
                "usernameNew" to "123",
                "gender2PlusNew" to 10,
                "updateTimeNew" to paramMap["updateTimeNew"]
            ), paramMap
        )
        // Update tb_user set username = '123' where id = 1

    }

    @Test
    fun testUpdateWithSetAndByMultiFields() {
        val (sql, paramMap) = testUser.update()
            .set {
                it.username = "123"
                it.gender = 1
            }
            .by { [it.id, it.username] }
            .build()

        assertEquals(
            "UPDATE `tb_user` SET `username` = :usernameNew, `gender` = :genderNew, `update_time` = :updateTimeNew WHERE `id` = :id AND `username` = :username AND `deleted` = 0",
            sql
        )
        assertEquals(
            mapOf(
                "id" to 1,
                "usernameNew" to "123",
                "genderNew" to 1,
                "username" to "test",
                "updateTimeNew" to paramMap["updateTimeNew"]
            ), paramMap
        )
        // Update tb_user set username = '123' where id = 1

    }

    @Test
    fun testUpdateMultiFieldsWithSetAndBy() {
        val (sql, paramMap) = user.update { [it.username, it.gender] }
            .by { it.id }
            .build()
        assertEquals(
            "UPDATE `tb_user` SET `username` = :usernameNew, `gender` = :genderNew, `update_time` = :updateTimeNew WHERE `id` = :id AND `deleted` = 0",
            sql
        )
        assertEquals(
            mapOf(
                "id" to 1,
                "usernameNew" to null,
                "genderNew" to null,
                "updateTimeNew" to paramMap["updateTimeNew"]
            ), paramMap
        )

    }

    @Test
    fun testUpdateExceptWithSetAndBy() {
        val (sql, paramMap) = testUser.update { it - it.username }
            .by { it.id }
            .build()
        assertEquals(
            "UPDATE `tb_user` SET `id` = :idNew, `score` = :scoreNew, `gender` = :genderNew, `update_time` = :updateTimeNew WHERE `id` = :id AND `deleted` = 0",
            sql
        )
        assertEquals(
            mapOf(
                "idNew" to 1,
                "genderNew" to null,
                "id" to 1,
                "scoreNew" to null,
                "updateTimeNew" to paramMap["updateTimeNew"]
            ), paramMap
        )
        // Update tb_user set username = 'test' where id = 1
    }

    @Test
    fun testUpdateWithSetAndWhere() {
        val (sql, paramMap) = user.update()
            .set { it.gender = 1 }
            .where { it.id == 1 }
            .build()

        assertEquals(
            "UPDATE `tb_user` SET `gender` = :genderNew, `update_time` = :updateTimeNew WHERE `tb_user`.`id` = :id AND `deleted` = 0",
            sql
        )
        assertEquals(mapOf("id" to 1, "genderNew" to 1, "updateTimeNew" to paramMap["updateTimeNew"]), paramMap)
        // Update tb_user set gender = 1 where id = 1
    }

    @Test
    fun testUpdateWhereComparable() {
        val (sql, paramMap) = testUser.update { [it.id, it.username] }
            .where { it.id < 1 && it.id > 0 }.build()

        assertEquals(
            "UPDATE `tb_user` SET `id` = :idNew, `username` = :usernameNew, `update_time` = :updateTimeNew WHERE `tb_user`.`id` < :idMax AND `tb_user`.`id` > :idMin AND `deleted` = 0",
            sql
        )
        assertEquals(
            mapOf(
                "idNew" to 1,
                "usernameNew" to "test",
                "idMin" to 0,
                "idMax" to 1,
                "updateTimeNew" to paramMap["updateTimeNew"]
            ), paramMap
        )
        // Update tb_user set id = 1, username = 1 where id < 1 and id > 0
    }

    @Test
    fun testUpdateWhereNeq() {
        val (sql, paramMap) = testUser.update { [it.id, it.username] }
            .where { it.id.neq }.build()
        assertEquals(
            "UPDATE `tb_user` SET `id` = :idNew, `username` = :usernameNew, `update_time` = :updateTimeNew WHERE `tb_user`.`id` <> :id AND `deleted` = 0",
            sql
        )
        assertEquals(
            mapOf(
                "id" to 1,
                "idNew" to 1,
                "usernameNew" to "test",
                "updateTimeNew" to paramMap["updateTimeNew"]
            ), paramMap
        )
    }

    @Test
    fun testUpdateWhereNotEqual() {
        val (sql, paramMap) = testUser.update { [it.id, it.username] }
            .where { it.id != 1 }.build()
        assertEquals(
            "UPDATE `tb_user` SET `id` = :idNew, `username` = :usernameNew, `update_time` = :updateTimeNew WHERE NOT(`tb_user`.`id` <=> :id) AND `deleted` = 0",
            sql
        )
        assertEquals(
            mapOf(
                "id" to 1,
                "idNew" to 1,
                "usernameNew" to "test",
                "updateTimeNew" to paramMap["updateTimeNew"]
            ), paramMap
        )
    }

    @Test
    fun testUpdateWhereLikeInfix() {
        val (sql, paramMap) = testUser.update { [it.id, it.username] }
            .where { it.username like "%t" }.build()
        assertEquals(
            "UPDATE `tb_user` SET `id` = :idNew, `username` = :usernameNew, `update_time` = :updateTimeNew WHERE `tb_user`.`username` LIKE :username AND `deleted` = 0",
            sql
        )
        assertEquals(
            mapOf(
                "idNew" to 1,
                "usernameNew" to "test",
                "username" to "%t",
                "updateTimeNew" to paramMap["updateTimeNew"]
            ), paramMap
        )
    }

    @Test
    fun testUpdateWhereLikeBracket() {
        val (sql, paramMap) = testUser.update { [it.id, it.username] }
            .where { it.username.like("%t") }.build()
        assertEquals(
            "UPDATE `tb_user` SET `id` = :idNew, `username` = :usernameNew, `update_time` = :updateTimeNew WHERE `tb_user`.`username` LIKE :username AND `deleted` = 0",
            sql
        )
        assertEquals(
            mapOf(
                "idNew" to 1,
                "usernameNew" to "test",
                "username" to "%t",
                "updateTimeNew" to paramMap["updateTimeNew"]
            ), paramMap
        )
    }

    @Test
    fun testUpdateWhereNotLikeInfix() {
        val (sql, paramMap) = testUser.update { [it.id, it.username] }
            .where { it.username notLike "%t" }.build()
        assertEquals(
            "UPDATE `tb_user` SET `id` = :idNew, `username` = :usernameNew, `update_time` = :updateTimeNew WHERE `tb_user`.`username` NOT LIKE :username AND `deleted` = 0",
            sql
        )
        assertEquals(
            mapOf(
                "idNew" to 1,
                "usernameNew" to "test",
                "username" to "%t",
                "updateTimeNew" to paramMap["updateTimeNew"]
            ), paramMap
        )
    }

    @Test
    fun testUpdateWhereNotLikeBracket() {
        val (sql, paramMap) = testUser.update { [it.id, it.username] }
            .where { it.username.notLike("%t") }.build()
        assertEquals(
            "UPDATE `tb_user` SET `id` = :idNew, `username` = :usernameNew, `update_time` = :updateTimeNew WHERE `tb_user`.`username` NOT LIKE :username AND `deleted` = 0",
            sql
        )
        assertEquals(
            mapOf(
                "idNew" to 1,
                "usernameNew" to "test",
                "username" to "%t",
                "updateTimeNew" to paramMap["updateTimeNew"]
            ), paramMap
        )
    }

    @Test
    fun testUpdateWhereBetweenInfix() {
        val (sql, paramMap) = testUser.update { [it.id, it.username] }
            .where { it.id between (1..2) }.build()
        assertEquals(
            "UPDATE `tb_user` SET `id` = :idNew, `username` = :usernameNew, `update_time` = :updateTimeNew WHERE `tb_user`.`id` BETWEEN 1 AND 2 AND `deleted` = 0",
            sql
        )
        assertEquals(
            mapOf(
                "idNew" to 1,
                "usernameNew" to "test",
                "updateTimeNew" to paramMap["updateTimeNew"]
            ), paramMap
        )
    }

    @Test
    fun testUpdateWhereNotBetweenInfix() {
        val (sql, paramMap) = testUser.update { [it.id, it.username] }
            .where { it.id notBetween (1..2) }.build()
        assertEquals(
            "UPDATE `tb_user` SET `id` = :idNew, `username` = :usernameNew, `update_time` = :updateTimeNew WHERE `tb_user`.`id` NOT BETWEEN 1 AND 2 AND `deleted` = 0",
            sql
        )
        assertEquals(
            mapOf(
                "idNew" to 1,
                "usernameNew" to "test",
                "updateTimeNew" to paramMap["updateTimeNew"]
            ),
            paramMap
        )
    }

    // isNull
    //it.<property>.isNull
    //notNull
    //it.<property>.notNull
    @Test
    fun testUpdateWhereIsNull() {
        val (sql, paramMap) = testUser.update { [it.id, it.username] }
            .where { it.id.isNull }.build()
        assertEquals(
            "UPDATE `tb_user` SET `id` = :idNew, `username` = :usernameNew, `update_time` = :updateTimeNew WHERE `tb_user`.`id` IS NULL AND `deleted` = 0",
            sql
        )
        assertEquals(
            mapOf("idNew" to 1, "usernameNew" to "test", "updateTimeNew" to paramMap["updateTimeNew"]),
            paramMap
        )
    }

    @Test
    fun testUpdateWhereAndOr() {
        val movie = Movie(
            id = 1,
            name = "testMovie",
            year = 2021,
            director = "testDirector",
            actor = "testActor",
            type = "Comedy",
            country = "America",
            language = "English",
            description = "A test movie",
            poster = "https://test.com/test.jpg",
            video = "https://test.com/test.mp4",
            summary = "This is a test movie",
            tags = "test, testMovie",
            score = 1.5,
            vote = 1,
            favorite = 1
        )

        val (sql, paramMap) = movie.update().where {
            "xxxxxxx".asSql() && it.id.eq && it.name.contains && it.score.between(1..2) && it.tags.eq && it.description.contains &&
                    (it.year in [2021, 2022] || it.vote < 10 || it.favorite == 1) &&
                    it.director.eq && it.actor.eq &&
                    (it.country !in ["China", "Japan"] || it.language.eq ||
                            (it.poster.notNull && it.video.notNull && it.summary.notLike("%test%"))
                            )
        }.build()

        assertEquals(
            "UPDATE `movie` SET `id` = :idNew, `name` = :nameNew, `year` = :yearNew, `director` = :directorNew, `actor` = :actorNew, `type` = :typeNew, `country` = :countryNew, `language` = :languageNew, `description` = :descriptionNew, `poster` = :posterNew, `video` = :videoNew, `summary` = :summaryNew, `tags` = :tagsNew, `score` = :scoreNew, `vote` = :voteNew, `favorite` = :favoriteNew, `update_time` = :updateTimeNew WHERE xxxxxxx AND `movie`.`id` = :id AND `movie`.`name` LIKE :name ESCAPE '\\\\' AND `movie`.`score` BETWEEN 1 AND 2 AND `movie`.`tags` = :tags AND `movie`.`description` LIKE :description ESCAPE '\\\\' AND (`movie`.`year` IN (:yearList) OR `movie`.`vote` < :voteMax OR `movie`.`favorite` = :favorite) AND `movie`.`director` = :director AND `movie`.`actor` = :actor AND (`movie`.`country` NOT IN (:countryList) OR `movie`.`language` = :language OR (`movie`.`poster` IS NOT NULL AND `movie`.`video` IS NOT NULL AND `movie`.`summary` NOT LIKE :summary)) AND `deleted` = 0",
            sql
        )
        val expectedMap = mapOf(
            "id" to 1L,
            "name" to "%testMovie%",
            "tags" to "test, testMovie",
            "description" to "%A test movie%",
            "yearList" to [2021, 2022],
            "voteMax" to 10,
            "favorite" to 1,
            "director" to "testDirector",
            "actor" to "testActor",
            "countryList" to ["China", "Japan"],
            "language" to "English",
            "summary" to "%test%",
            "actorNew" to "testActor",
            "countryNew" to "America",
            "descriptionNew" to "A test movie",
            "directorNew" to "testDirector",
            "favoriteNew" to 1,
            "idNew" to 1L,
            "languageNew" to "English",
            "nameNew" to "testMovie",
            "posterNew" to "https://test.com/test.jpg",
            "scoreNew" to 1.5,
            "summaryNew" to "This is a test movie",
            "tagsNew" to "test, testMovie",
            "typeNew" to "Comedy",
            "videoNew" to "https://test.com/test.mp4",
            "voteNew" to 1,
            "yearNew" to 2021,
            "updateTimeNew" to paramMap["updateTimeNew"]
        )
        assertEquals(
            expectedMap, paramMap
        )
    }

    @Test
    fun testUpdateWhereNotNull() {
        val (sql, paramMap) = testUser.update { [it.id, it.username] }
            .where { it.id.notNull }.build()
        assertEquals(
            "UPDATE `tb_user` SET `id` = :idNew, `username` = :usernameNew, `update_time` = :updateTimeNew WHERE `tb_user`.`id` IS NOT NULL AND `deleted` = 0",
            sql
        )
        assertEquals(
            mapOf("idNew" to 1, "usernameNew" to "test", "updateTimeNew" to paramMap["updateTimeNew"]),
            paramMap
        )
    }

    // in
    //it.<property> in listOf(1,2,3)
    //Iterable类型的contains函数
    //IN
    //
    //listOf(1, 2, 3).contains(it.<property>)
    //
    //
    //notIn
    //it.<property> notIn listOf(1,2,3)
    //Any类型的notIn方法
    @Test
    fun testUpdateWhereIn() {
        val (sql, paramMap, tasks) = testUser.update { [it.id, it.username] }
            .where { it.id in [1, 2, 3] }.build()
        assertEquals(
            "UPDATE `tb_user` SET `id` = :idNew, `username` = :usernameNew, `update_time` = :updateTimeNew WHERE `tb_user`.`id` IN (:idList) AND `deleted` = 0",
            sql
        )
        assertEquals(
            mapOf(
                "idNew" to 1,
                "usernameNew" to "test",
                "idList" to [1, 2, 3],
                "updateTimeNew" to paramMap["updateTimeNew"]
            ), paramMap
        )
        assertEquals(
            "UPDATE `tb_user` SET `id` = ?, `username` = ?, `update_time` = ? WHERE `tb_user`.`id` IN (?, ?, ?) AND `deleted` = 0",
            tasks.single().parsed().jdbcSql
        )
        assertEquals([1, "test", paramMap["updateTimeNew"], 1, 2, 3], tasks.single().parsed().jdbcParamList.toList())
    }

    @Test
    fun testUpdateWhereNotIn() {
        val (sql, paramMap) = testUser.update { [it.id, it.username] }
            .where { it.id !in [1, 2, 3] }.build()

        assertEquals(
            "UPDATE `tb_user` SET `id` = :idNew, `username` = :usernameNew, `update_time` = :updateTimeNew WHERE `tb_user`.`id` NOT IN (:idList) AND `deleted` = 0",
            sql
        )
        assertEquals(
            mapOf(
                "idNew" to 1,
                "usernameNew" to "test",
                "idList" to [1, 2, 3],
                "updateTimeNew" to paramMap["updateTimeNew"]
            ), paramMap
        )
    }

    @Test
    fun testUpdateWhereContains() {
        val (sql, paramMap) = testUser.update { [it.id, it.username] }
            .where { [1, 2, 3].contains(it.id) }.build()

        assertEquals(
            "UPDATE `tb_user` SET `id` = :idNew, `username` = :usernameNew, `update_time` = :updateTimeNew WHERE `tb_user`.`id` IN (:idList) AND `deleted` = 0",
            sql
        )
        assertEquals(
            mapOf(
                "idNew" to 1,
                "usernameNew" to "test",
                "idList" to [1, 2, 3],
                "updateTimeNew" to paramMap["updateTimeNew"]
            ), paramMap
        )
    }

    @Test
    fun testAutoWhere() {
        val (sql, paramMap) = testUser.update().set {
            it.username = "ZhangSan"
        }.build()
        assertEquals(
            "UPDATE `tb_user` SET `username` = :usernameNew, `update_time` = :updateTimeNew WHERE `deleted` = 0",
            sql
        )
        assertEquals(
            mapOf(
                "usernameNew" to "ZhangSan",
                "updateTimeNew" to paramMap["updateTimeNew"]
            ), paramMap
        )
    }


    @Test
    fun testUpdateWherestartsWithInfix() {
        val (sql, paramMap) = testUser.update { [it.id, it.username] }
            .where { it.id startsWith "1" }.build()

        assertEquals(
            "UPDATE `tb_user` SET `id` = :idNew, `username` = :usernameNew, `update_time` = :updateTimeNew WHERE `tb_user`.`id` LIKE :id ESCAPE '\\\\' AND `deleted` = 0",
            sql
        )
        assertEquals(
            mapOf(
                "idNew" to 1,
                "usernameNew" to "test",
                "id" to "1%",
                "updateTimeNew" to paramMap["updateTimeNew"]
            ), paramMap
        )
    }

    @Test
    fun testUpdateWhereendsWithInfix() {
        val (sql, paramMap) = testUser.update { [it.id, it.username] }
            .where { it.id endsWith "1" }.build()

        assertEquals(
            "UPDATE `tb_user` SET `id` = :idNew, `username` = :usernameNew, `update_time` = :updateTimeNew WHERE `tb_user`.`id` LIKE :id ESCAPE '\\\\' AND `deleted` = 0",
            sql
        )
        assertEquals(
            mapOf(
                "idNew" to 1,
                "usernameNew" to "test",
                "id" to "%1",
                "updateTimeNew" to paramMap["updateTimeNew"]
            ), paramMap
        )
    }

    @Test
    fun testUpdateWhereStringContains() {
        val (sql, paramMap) = testUser.update { [it.id, it.username] }
            .where { it.username.contains("test") }.build()

        assertEquals(
            "UPDATE `tb_user` SET `id` = :idNew, `username` = :usernameNew, `update_time` = :updateTimeNew WHERE `tb_user`.`username` LIKE :username ESCAPE '\\\\' AND `deleted` = 0",
            sql
        )
        assertEquals(
            mapOf(
                "idNew" to 1,
                "username" to "%test%",
                "usernameNew" to "test",
                "updateTimeNew" to paramMap["updateTimeNew"]
            ), paramMap
        )
    }

    //  val Comparable<*>?.like get() = true
    //    val Comparable<*>?.notLike get() = true
    //    val Comparable<*>?.startsWith get() = true
    //    val Comparable<*>?.endsWith get() = true
    @Test
    fun testUpdateWhereLike() {
        val (sql, paramMap) = testUser.update { [it.id, it.username] }
            .where { it.username.like }.build()
        assertEquals(
            "UPDATE `tb_user` SET `id` = :idNew, `username` = :usernameNew, `update_time` = :updateTimeNew WHERE `tb_user`.`username` LIKE :username AND `deleted` = 0",
            sql
        )
        assertEquals(
            mapOf(
                "idNew" to 1,
                "usernameNew" to "test",
                "username" to "test",
                "updateTimeNew" to paramMap["updateTimeNew"]
            ), paramMap
        )
    }

    @Test
    fun testUpdateWhereNotLike() {
        val (sql, paramMap) = testUser.update { [it.id, it.username] }
            .where { it.username.notLike }.build()
        assertEquals(
            "UPDATE `tb_user` SET `id` = :idNew, `username` = :usernameNew, `update_time` = :updateTimeNew WHERE `tb_user`.`username` NOT LIKE :username AND `deleted` = 0",
            sql
        )
        assertEquals(
            mapOf(
                "idNew" to 1,
                "usernameNew" to "test",
                "username" to "test",
                "updateTimeNew" to paramMap["updateTimeNew"]
            ), paramMap
        )
    }

    @Test
    fun testUpdateWherestartsWith() {
        val (sql, paramMap) = testUser.update { [it.id, it.username] }
            .where { it.username.startsWith }.build()
        assertEquals(
            "UPDATE `tb_user` SET `id` = :idNew, `username` = :usernameNew, `update_time` = :updateTimeNew WHERE `tb_user`.`username` LIKE :username ESCAPE '\\\\' AND `deleted` = 0",
            sql
        )
        assertEquals(
            mapOf(
                "idNew" to 1,
                "usernameNew" to "test",
                "username" to "test%",
                "updateTimeNew" to paramMap["updateTimeNew"]
            ), paramMap
        )
    }

    @Test
    fun testUpdateWhereendsWith() {
        val (sql, paramMap) = testUser.update { [it.id, it.username] }
            .where { it.username.endsWith }.build()
        assertEquals(
            "UPDATE `tb_user` SET `id` = :idNew, `username` = :usernameNew, `update_time` = :updateTimeNew WHERE `tb_user`.`username` LIKE :username ESCAPE '\\\\' AND `deleted` = 0",
            sql
        )
        assertEquals(
            mapOf(
                "idNew" to 1,
                "usernameNew" to "test",
                "username" to "%test",
                "updateTimeNew" to paramMap["updateTimeNew"]
            ), paramMap
        )
    }

    //     val Comparable<*>?.lt get() = true
    //    val Comparable<*>?.gt get() = true
    //    val Comparable<*>?.le get() = true
    //    val Comparable<*>?.ge get() = true
    @Test
    fun testUpdateWhereLt() {
        val (sql, paramMap) = testUser.update { [it.id, it.username] }
            .where { it.id.lt }.build()
        assertEquals(
            "UPDATE `tb_user` SET `id` = :idNew, `username` = :usernameNew, `update_time` = :updateTimeNew WHERE `tb_user`.`id` < :idMax AND `deleted` = 0",
            sql
        )
        assertEquals(
            mapOf(
                "idNew" to 1,
                "usernameNew" to "test",
                "idMax" to 1,
                "updateTimeNew" to paramMap["updateTimeNew"]
            ), paramMap
        )
    }

    @Test
    fun testUpdateWhereGt() {
        val (sql, paramMap) = testUser.update { [it.id, it.username] }
            .where { it.id.gt }.build()
        assertEquals(
            "UPDATE `tb_user` SET `id` = :idNew, `username` = :usernameNew, `update_time` = :updateTimeNew WHERE `tb_user`.`id` > :idMin AND `deleted` = 0",
            sql
        )
        assertEquals(
            mapOf(
                "idNew" to 1,
                "usernameNew" to "test",
                "idMin" to 1,
                "updateTimeNew" to paramMap["updateTimeNew"]
            ), paramMap
        )
    }

    @Test
    fun testUpdateWhereLe() {
        val (sql, paramMap) = testUser.update { [it.id, it.username] }
            .where { it.id.le }.build()
        assertEquals(
            "UPDATE `tb_user` SET `id` = :idNew, `username` = :usernameNew, `update_time` = :updateTimeNew WHERE `tb_user`.`id` <= :idMax AND `deleted` = 0",
            sql
        )
        assertEquals(
            mapOf(
                "idNew" to 1,
                "usernameNew" to "test",
                "idMax" to 1,
                "updateTimeNew" to paramMap["updateTimeNew"]
            ), paramMap
        )
    }

    @Test
    fun testUpdateWhereGe() {
        val (sql, paramMap) = testUser.update { [it.id, it.username] }
            .where { it.id.ge }.build()

        assertEquals(
            "UPDATE `tb_user` SET `id` = :idNew, `username` = :usernameNew, `update_time` = :updateTimeNew WHERE `tb_user`.`id` >= :idMin AND `deleted` = 0",
            sql
        )
        assertEquals(
            mapOf(
                "idNew" to 1,
                "usernameNew" to "test",
                "idMin" to 1,
                "updateTimeNew" to paramMap["updateTimeNew"]
            ), paramMap
        )
    }

    @Test
    fun testUpdateExceptWithSet() {
        val (sql, paramMap) = testUser.update { it - it.username }
            .set { it.id = 1 }
            .by { it.id }
            .build()
        assertEquals(
            "UPDATE `tb_user` SET `score` = :scoreNew, `gender` = :genderNew, `id` = :idNew, `update_time` = :updateTimeNew WHERE `id` = :id AND `deleted` = 0",
            sql
        )
        assertEquals(
            mapOf(
                "idNew" to 1,
                "genderNew" to null,
                "id" to 1,
                "scoreNew" to null,
                "updateTimeNew" to paramMap["updateTimeNew"]
            ), paramMap
        )
        // Update tb_user set username = 'test' where id = 1
    }

    @Test
    fun testUpdateWhereNull() {
        val (sql, paramMap) = testUser.update()
            .set { it.id = 1 }
            .where { it.gender.eq.takeIf(testUser.gender != null) }
            .build()
        assertEquals("UPDATE `tb_user` SET `id` = :idNew, `update_time` = :updateTimeNew WHERE `deleted` = 0", sql)
        assertEquals(mapOf("idNew" to 1, "updateTimeNew" to paramMap["updateTimeNew"]), paramMap)
        assertEquals(testUser.mapperTo(), testUser)
    }

    @Test
    fun testUpdateWithoutWhereDoesNotUsePojoValues() {
        val (sql, paramMap) = testUser.update()
            .set { it.gender = 2 }
            .build()

        assertEquals(
            "UPDATE `tb_user` SET `gender` = :genderNew, `update_time` = :updateTimeNew WHERE `deleted` = 0",
            sql
        )
        assertEquals(mapOf("genderNew" to 2, "updateTimeNew" to paramMap["updateTimeNew"]), paramMap)
    }

    @Test
    fun testUpdateWhereNoNull() {
        val (sql, paramMap) = testUser1.update()
            .set { it.id = 1 }
            .where { it.gender.eq.takeIf(false) }
            .build()
        assertEquals(
            "UPDATE `tb_user` SET `id` = :idNew, `update_time` = :updateTimeNew WHERE `deleted` = 0",
            sql
        )
        assertEquals(mapOf("idNew" to 1, "updateTimeNew" to paramMap["updateTimeNew"]), paramMap)
        // Update tb_user set username = 'test' where id = 1
    }

    @Test
    fun testBatchUpdateBy() {
        val (sql, _, list) = arrayOf(user, testUser).map { row ->
            row.update { it.username }.by { it.id }.build()
        }.merge()
        assertEquals(
            "UPDATE `tb_user` SET `username` = :usernameNew, `update_time` = :updateTimeNew WHERE `id` = :id AND `deleted` = 0",
            sql
        )
        assertEquals(
            arrayOf(
                mapOf(
                    "usernameNew" to null, "id" to 1, "updateTimeNew" to (list[0].paramMap["updateTimeNew"] ?: "")
                ),
                mapOf(
                    "usernameNew" to "test", "id" to 1, "updateTimeNew" to (list[1].paramMap["updateTimeNew"] ?: "")
                )
            ).toList(), list.map { it.paramMap }
        )
    }

    @Test
    fun testBatchUpdateExceptBy() {
        val (sql, _, list) = arrayOf(user, testUser).map { row ->
            row.update { it - it.username }.by { it.id }.build()
        }.merge()
        assertEquals(
            "UPDATE `tb_user` SET `id` = :idNew, `score` = :scoreNew, `gender` = :genderNew, `update_time` = :updateTimeNew WHERE `id` = :id AND `deleted` = 0",
            sql
        )
        assertEquals(
            arrayOf(
                mapOf(
                    "id" to 1,
                    "idNew" to 1,
                    "scoreNew" to null,
                    "genderNew" to null,
                    "updateTimeNew" to (list[0].paramMap["updateTimeNew"] ?: "")
                ),
                mapOf(
                    "id" to 1,
                    "idNew" to 1,
                    "scoreNew" to null,
                    "genderNew" to null,
                    "updateTimeNew" to (list[1].paramMap["updateTimeNew"] ?: "")
                )
            ).toList(), list.map { it.paramMap }
        )
    }

    @Test
    fun testBatchUpdateWhere() {
        val (sql, _, list) = arrayOf(user, testUser).map { row ->
            row.update().set { it.gender = 2 }.where { it.id.eq }.build()
        }.merge()
        assertEquals(
            "UPDATE `tb_user` SET `gender` = :genderNew, `update_time` = :updateTimeNew WHERE `tb_user`.`id` = :id AND `deleted` = 0",
            sql
        )
        assertEquals(
            arrayOf(
                mapOf(
                    "genderNew" to 2, "id" to 1, "updateTimeNew" to (list[0].paramMap
                        .get("updateTimeNew") ?: "")
                ),
                mapOf(
                    "genderNew" to 2, "id" to 1, "updateTimeNew" to (list[1].paramMap
                        .get("updateTimeNew") ?: "")
                )
            ).toList(), list.map { it.paramMap.toMap() }
        )
    }

    @Test
    fun testBatchUpdateIterWhere() {
        val (sql, _, list) = [user, testUser].map { row ->
            row.update { it - it.username }.where { it.id.eq }.build()
        }.merge()
        assertEquals(
            "UPDATE `tb_user` SET `id` = :idNew, `score` = :scoreNew, `gender` = :genderNew, `update_time` = :updateTimeNew WHERE `tb_user`.`id` = :id AND `deleted` = 0",
            sql
        )
        assertEquals(
            arrayOf(
                mapOf(
                    "id" to 1,
                    "idNew" to 1,
                    "scoreNew" to null,
                    "genderNew" to null,
                    "updateTimeNew" to (list[0].paramMap["updateTimeNew"] ?: "")
                ),
                mapOf(
                    "id" to 1,
                    "idNew" to 1,
                    "scoreNew" to null,
                    "genderNew" to null,
                    "updateTimeNew" to (list[1].paramMap["updateTimeNew"] ?: "")
                )
            ).toList(), list.map { it.paramMap }
        )
    }

    @Test
    fun testBatchUpdateExceptIterWhere() {
        val (sql, _, list) = [user, testUser].map { row ->
            row.update { it - it.id }.where { it.id.eq }.build()
        }.merge()
        assertEquals(
            "UPDATE `tb_user` SET `username` = :usernameNew, `score` = :scoreNew, `gender` = :genderNew, `update_time` = :updateTimeNew WHERE `tb_user`.`id` = :id AND `deleted` = 0",
            sql
        )
        assertEquals(
            arrayOf(
                mapOf(
                    "genderNew" to null,
                    "id" to 1,
                    "scoreNew" to null,
                    "usernameNew" to null,
                    "updateTimeNew" to (list[0].paramMap["updateTimeNew"] ?: "")
                ),
                mapOf(
                    "genderNew" to null,
                    "id" to 1,
                    "scoreNew" to null,
                    "usernameNew" to "test",
                    "updateTimeNew" to (list[1].paramMap["updateTimeNew"] ?: "")
                )
            ).toList(), list.map { it.paramMap }
        )

    }
}
