package com.kotlinorm.integration.suites

import com.kotlinorm.beans.task.KronosAtomicBatchTask
import com.kotlinorm.enums.KColumnType
import com.kotlinorm.enums.DBType
import com.kotlinorm.enums.PrimaryKeyType
import com.kotlinorm.integration.fixtures.SchemaSyncShapeV1
import com.kotlinorm.integration.fixtures.SchemaSyncShapeV2
import com.kotlinorm.integration.fixtures.SchemaSyncUserV1
import com.kotlinorm.integration.fixtures.SchemaSyncUserV2
import com.kotlinorm.integration.profiles.IntegrationScenarioProfile
import com.kotlinorm.integration.support.IntegrationDatabaseEnvironment
import com.kotlinorm.integration.support.IntegrationSuiteSupport
import com.kotlinorm.interfaces.KAtomicActionTask
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.orm.ddl.queryTableColumns
import com.kotlinorm.orm.ddl.schema
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

abstract class SchemaSyncRegressionSuite(
    environment: IntegrationDatabaseEnvironment,
    profile: IntegrationScenarioProfile,
) : IntegrationSuiteSupport(environment, profile) {
    @Test
    fun syncTableAddsColumnAfterCustomStringPrimaryKeyAndTimestampColumns() {
        requireDatabaseAvailable()
        configureKronos()

        wrapper.schema {
            dropTable(SchemaSyncUserV1())
            createTable(SchemaSyncUserV1())
        }

        val preview = RecordingWrapper(wrapper)
        val changes = preview.schema.diff(SchemaSyncUserV2())
        assertTrue(changes.toSql().isNotEmpty())
        assertTrue(preview.actions.isEmpty() && preview.batchActions.isEmpty())
        assertTrue(queryTableColumns("kt_schema_sync_user", wrapper).none { it.columnName.equals("age", true) })
        val existing = changes.execute()
        val recordingWrapper = RecordingWrapper(wrapper)
        val existingAfterSecondSync = recordingWrapper.schema.syncTable(SchemaSyncUserV2())

        assertTrue(existing)
        assertTrue(existingAfterSecondSync)
        assertEquals(emptyList(), recordingWrapper.actions)
        assertEquals(emptyList(), recordingWrapper.batchActions)
        val columns = queryTableColumns("kt_schema_sync_user", wrapper)
        val columnNames = columns.map { it.columnName.lowercase() }.toSet()
        val age = columns.single { it.columnName.equals("age", ignoreCase = true) }
        val id = columns.single { it.columnName.equals("id", ignoreCase = true) }

        assertEquals(setOf("id", "name", "description", "age", "create_time", "update_time"), columnNames)
        assertEquals(if (wrapper.dbType == DBType.SQLite) KColumnType.INT else KColumnType.BIGINT, age.type)
        assertEquals(true, age.nullable)
        assertEquals(PrimaryKeyType.NOT, age.primaryKey)
        assertTrue(id.primaryKey != PrimaryKeyType.NOT)
    }

    /**
     * Execute explicit alterations independently of automatic schema synchronization.
     * Reading the catalog between operations catches previews that write early and
     * dialects that accept the SQL but silently map the column to a different type.
     */
    @Test
    fun typedAlterationsChangeOnlyTheRequestedColumns() {
        requireDatabaseAvailable()
        configureKronos()
        wrapper.schema {
            dropTable(SchemaSyncShapeV1())
            createTable(SchemaSyncShapeV1())
        }
        val schema = wrapper.schema
        val drop = schema.alterTable<SchemaSyncShapeV1> { dropColumn(SchemaSyncShapeV1::legacyScore) }
        val add = schema.alterTable<SchemaSyncShapeV1> { addColumn(SchemaSyncShapeV1::legacyScore) }
        assertTrue(drop.toSql().single().contains("DROP COLUMN"))
        assertEquals(KColumnType.INT, shapeColumns()["legacy_score"]?.type)
        assertTrue(drop.execute())
        assertTrue("legacy_score" !in shapeColumns())
        assertTrue(add.execute())
        assertEquals(KColumnType.INT, shapeColumns()["legacy_score"]?.type)

        // SQLite cannot widen an existing column in place. A failed plan must leave the table intact.
        if (wrapper.dbType == DBType.SQLite) {
            assertFailsWith<IllegalArgumentException> {
                schema.alterTable<SchemaSyncShapeV2> { modifyColumn(SchemaSyncShapeV2::mutableScore) }
            }
        } else {
            val widen = schema.alterTable<SchemaSyncShapeV2> { modifyColumn(SchemaSyncShapeV2::mutableScore) }
            assertTrue(widen.execute())
        }
        val columns = shapeColumns()
        assertEquals(setOf("id", "status", "legacy_score", "mutable_score"), columns.keys)
        val expected = if (wrapper.dbType == DBType.SQLite) KColumnType.INT else KColumnType.BIGINT
        assertEquals(expected, columns.getValue("mutable_score").type)
        // V2 changes the status default, but this explicit plan only widens mutableScore.
        assertEquals("'draft'", columns.getValue("status").defaultValue)
    }

    private fun shapeColumns() = queryTableColumns("kt_schema_sync_shape", wrapper)
        .associateBy { it.columnName.lowercase() }

    private class RecordingWrapper(
        private val delegate: KronosDataSourceWrapper
    ) : KronosDataSourceWrapper by delegate {
        val actions = mutableListOf<KAtomicActionTask>()
        val batchActions = mutableListOf<KronosAtomicBatchTask>()

        override fun update(task: KAtomicActionTask): Int {
            actions += task
            return delegate.update(task)
        }

        override fun batchUpdate(task: KronosAtomicBatchTask): IntArray {
            batchActions += task
            return delegate.batchUpdate(task)
        }
    }
}
