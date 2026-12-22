package com.kotlinorm.compiler

import com.kotlinorm.beans.config.NamingStrategy
import com.kotlinorm.compiler.utils.fixedDatabaseName
import org.jetbrains.kotlin.name.Name
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class NamingStrategyParityTest {
    /** INHERIT carries no spelling of its own and cannot be folded independently. */
    @Test
    fun inheritedNamesRequireAParentConvention() {
        val inherit = Name.identifier(NamingStrategy.INHERIT.name)
        assertFailsWith<IllegalStateException> { fixedDatabaseName(inherit, "UserID") }
    }

    /** Compare all concrete conventions, including Unicode input and consecutive capitals. */
    @Test
    fun fixedNamesMatchRuntimeConventions() {
        val samples = listOf("", "  ", "UserID", "URLValue", "Istanbul", "ÅName", "İd", "A_É", "ΣΟΣ", "  raw  ")
        for (strategy in NamingStrategy.entries) {
            if (strategy == NamingStrategy.INHERIT) continue
            val entry = Name.identifier(strategy.name)
            for (input in samples) {
                assertEquals(strategy.k2db(input), fixedDatabaseName(entry, input), "$strategy on '$input'")
            }
        }
    }
}
