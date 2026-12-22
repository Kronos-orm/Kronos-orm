package com.kotlinorm.compiler

import com.kotlinorm.beans.config.NamingStrategy
import com.kotlinorm.compiler.utils.fixedDatabaseName
import org.jetbrains.kotlin.name.Name
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class NamingStrategyParityTest {
    /** Exercise every enum entry so a new runtime strategy cannot silently skip compiler support. */
    @Test
    fun fixedNamesMatchRuntimeConventions() {
        val samples = listOf("", "  ", "UserID", "URLValue", "Istanbul", "ÅName", "İd", "A_É", "ΣΟΣ", "  raw  ")
        for (strategy in NamingStrategy.entries) {
            val entry = Name.identifier(strategy.name)
            for (input in samples) {
                assertEquals(strategy.k2db(input), fixedDatabaseName(entry, input), "$strategy on '$input'")
            }
        }
    }
}
