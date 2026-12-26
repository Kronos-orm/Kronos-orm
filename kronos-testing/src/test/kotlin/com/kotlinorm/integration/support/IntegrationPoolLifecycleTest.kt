package com.kotlinorm.integration.support

import com.kotlinorm.Kronos
import com.kotlinorm.integration.profiles.StandardIntegrationScenarioProfile
import org.apache.commons.dbcp2.BasicDataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

class IntegrationPoolLifecycleTest {
    /** A failed setup can leave a real idle connection even when no test body ran. */
    @Test
    fun failedSetupClosesIdleSessionsAndRestoresThePreviousRoute() {
        val previous = Kronos.dataSource
        val h2 = IntegrationDatabaseEnvironments.h2
        lateinit var pool: BasicDataSource
        val environment = h2.copy(wrapperFactory = { source ->
            pool = source as BasicDataSource
            h2.wrapperFactory(source)
        })
        val suite = object : IntegrationSuiteSupport(environment, StandardIntegrationScenarioProfile) {
            fun setUp() {
                Kronos.dataSource = wrapper
                requireDatabaseAvailable()
                check(pool.numIdle > 0)
                error("Interrupted after the probe")
            }
        }
        try {
            val failure = assertFailsWith<IllegalStateException> { suite.setUp() }
            assertEquals("Interrupted after the probe", failure.message)
        } finally {
            suite.releaseTestDataSource()
        }
        assertTrue(pool.isClosed)
        assertSame(previous, Kronos.dataSource)
    }
}
