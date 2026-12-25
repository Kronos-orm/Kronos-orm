package com.kotlinorm.integration.support

import com.kotlinorm.Kronos
import com.kotlinorm.beans.config.CodecMode
import com.kotlinorm.beans.config.Naming
import com.kotlinorm.enums.DBType
import com.kotlinorm.integration.fixtures.IntegrationTableState
import com.kotlinorm.integration.fixtures.IntegrationUserRecord
import com.kotlinorm.integration.profiles.IntegrationScenarioProfile
import kotlin.test.AfterTest
import kotlin.test.assertEquals

abstract class IntegrationSuiteSupport(
    protected val environment: IntegrationDatabaseEnvironment,
    protected val profile: IntegrationScenarioProfile,
) {
    private val previousDataSource = Kronos.dataSource
    private val pool = environment.createDataSource()
    protected val wrapper by lazy { environment.wrapperFactory(pool) }

    // Each test owns a pool. Returning a JDBC connection to it leaves the physical
    // session open, including after a failed setup or a decorated wrapper.
    @AfterTest
    fun releaseTestDataSource() {
        Kronos.dataSource = previousDataSource
        pool.close()
    }

    protected fun recreateTables() {
        requireDatabaseAvailable()
        configureKronos()
        profile.dropTables()
        profile.syncTables()
        profile.truncateTables(restartIdentity = restartIdentity)
        assertEquals(IntegrationTableState(users = true, orders = true, archives = true), profile.tableState())
        assertEquals(0, profile.countUsers())
        assertEquals(0, profile.countOrders())
        assertEquals(0, profile.countArchives())
    }

    protected fun requireDatabaseAvailable() {
        check(environment.enabled) {
            "${environment.displayName} integration environment is disabled"
        }
        try {
            wrapper.verifyConnection(environment.probeSql)
        } catch (error: Throwable) {
            throw AssertionError(
                "${environment.displayName} integration database is not reachable: ${error.message}",
                error,
            )
        }
    }

    protected fun configureKronos() {
        with(Kronos) {
            naming.column = Naming.LINE_HUMP
            naming.table = Naming.LINE_HUMP
            createTimeStrategy.enabled = false
            updateTimeStrategy.enabled = false
            logicDeleteStrategy.enabled = false
            optimisticLockStrategy.enabled = false
            codec.mode = CodecMode.AUTO
            dataSource = wrapper
        }
    }

    protected fun executeUpsert(record: IntegrationUserRecord) {
        profile.upsertUser(record)
    }

    protected val restartIdentity: Boolean = true

    protected fun quote(identifier: String): String =
        when (wrapper.dbType) {
            DBType.Mysql -> "`$identifier`"
            DBType.Mssql -> "[$identifier]"
            DBType.Oracle,
            DBType.DM8 -> "\"${identifier.uppercase()}\""
            DBType.Postgres,
            DBType.SQLite,
            DBType.H2 -> "\"$identifier\""
            else -> identifier
        }

    protected fun table(identifier: String): String = quote(identifier)

    protected fun Map<String, Any?>.value(label: String): Any? =
        this[label] ?: this[label.uppercase()] ?: this[label.lowercase()]
}
