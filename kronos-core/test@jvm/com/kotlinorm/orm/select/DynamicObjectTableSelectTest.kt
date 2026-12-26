package com.kotlinorm.orm.select

import com.kotlinorm.Kronos
import com.kotlinorm.annotations.Ignore
import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.enums.IgnoreAction
import com.kotlinorm.enums.PrimaryKeyType
import com.kotlinorm.functions.compiledProjectField
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.utils.buildRuntimeFieldMap
import com.kotlinorm.utils.resolveRuntimeFields
import com.kotlinorm.utils.resolveRuntimeMetadata
import com.kotlinorm.wrappers.SampleMysqlJdbcWrapper
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals

class DynamicObjectTableSelectTest {

    @Test
    fun `case folded aliases prefer the last matching column without hiding property names`() {
        val first = Field("user_id", "userId")
        val last = Field("USER_ID", "alternate")
        val aliases = buildRuntimeFieldMap(listOf(first, last))
        assertEquals(first, aliases["userId"])
        assertEquals(last, aliases["USER_ID"])
        assertEquals(last, aliases["user_id"])
    }

    /**
     * A dynamic row may be routed again after its first query. Both marker types
     * must read instance columns and preserve the previous snapshot's table name.
     */
    @Test
    fun `dynamic object table builds select from instance metadata without KClass cache`() {
        var columnReads = 0
        val temp = object : KPojo {
            @Ignore([IgnoreAction.ALL])
            override var __kType = typeOf<KPojo>()
            @Ignore([IgnoreAction.ALL])
            override var __tableName = "tmp_runtime_user"
            @Ignore([IgnoreAction.ALL])
            override var __tableComment = ""
            @Ignore([IgnoreAction.ALL])
            override var __columns = mutableListOf(
                Field("id", "id", primaryKey = PrimaryKeyType.DEFAULT, nullable = false),
                Field("name", "name")
            )
                get() {
                    columnReads++
                    return field
                }
            @Ignore([IgnoreAction.ALL])
            override var __tableIndexes = mutableListOf<com.kotlinorm.beans.dsl.KTableIndex>()
            @Ignore([IgnoreAction.ALL])
            override var __createTime = Kronos.createTimeStrategy
            @Ignore([IgnoreAction.ALL])
            override var __updateTime = Kronos.updateTimeStrategy
            @Ignore([IgnoreAction.ALL])
            override var __logicDelete = Kronos.logicDeleteStrategy
            @Ignore([IgnoreAction.ALL])
            override var __optimisticLock = Kronos.optimisticLockStrategy

            var id: Int? = 6
            var name: String? = null
        }

        val task = temp
            .select { it.name }
            .where { it.id == 6 }
            .build(SampleMysqlJdbcWrapper.sampleMysqlJdbcWrapper)
            .atomicTask

        assertEquals(
            "SELECT `name` FROM `tmp_runtime_user` WHERE `tmp_runtime_user`.`id` = :id",
            task.sql
        )
        assertEquals(mapOf("id" to 6), task.paramMap)

        // A routed source must resolve live columns just as often in both recorders.
        // Replaying metadata after discovering that routing is needed would add a getter call.
        val row: KPojo = temp
        columnReads = 0
        val direct = row.selectGeneratedProjection<KPojo, KPojo, KPojo>("name", physicalColumn("name", "name"))
        val directReads = columnReads
        columnReads = 0
        val record: com.kotlinorm.beans.dsl.KTableForSelect<KPojo>.(KPojo) -> Any? = {
            compiledProjectField(this, it, "name", "dynamic_read")
        }
        val callback = row.select(record)
        assertEquals(directReads, columnReads)
        columnReads = 0
        val static = row.selectGeneratedProjection<KPojo, KPojo, KPojo>("name", physicalColumn("name", "old_name"))
        assertEquals(directReads, columnReads)
        assertEquals(callback.toSqlQuery(), direct.toSqlQuery())
        assertEquals(callback.toSqlQuery(), static.toSqlQuery())

        // Reuse the same object so a stale cache entry cannot hide behind a new identity.
        val original = temp.resolveRuntimeMetadata()
        temp.__kType = typeOf<KPojo?>()
        temp.__tableName = "tmp_next_user"
        val routed = temp.resolveRuntimeMetadata()
        val cascadeFields = temp.resolveRuntimeFields(temp.__kType, temp.__tableName)
        assertEquals(listOf("tmp_next_user", "tmp_next_user"), cascadeFields.map { it.tableName })
        assertEquals("tmp_next_user", routed.fieldMap.getValue("NAME").tableName)
        assertEquals("tmp_runtime_user", original.fieldMap.getValue("NAME").tableName)
    }
}
