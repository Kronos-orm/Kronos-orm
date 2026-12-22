/**
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.kotlinorm.compiler.fir

import com.kotlinorm.compiler.fir.entity.KronosKPojoDiagnosticMessages
import com.kotlinorm.compiler.fir.entity.KronosKPojoDiagnostics
import kotlin.test.Test
import kotlin.test.assertEquals


class KronosKPojoDiagnosticsRendererTest {
    @Test
    fun `generic KPojo diagnostic explains concrete replacement`() {
        val renderer = KronosKPojoDiagnosticMessages.MAP[
            KronosKPojoDiagnostics.GENERIC_KPOJO_NOT_SUPPORTED
        ]

        assertEquals(
            "Generic KPojo declarations are not supported; use a non-generic KPojo with concrete property types",
            renderer?.message
        )
    }

    /** The editor needs an actionable choice when both naming arguments select strategies. */
    @Test
    fun `conflict diagnostic identifies both arguments`() {
        val renderer = KronosKPojoDiagnosticMessages.MAP[KronosKPojoDiagnostics.CONFLICTING_NAMING_STRATEGIES]
        assertEquals("Choose either naming or namingWith on this @Table or @Column", renderer?.message)
    }

    /** A class implementing the contract still needs to be declared as a Kotlin object. */
    @Test
    fun `custom naming diagnostic identifies the singleton contract`() {
        val renderer = KronosKPojoDiagnosticMessages.MAP[KronosKPojoDiagnostics.NAMING_STRATEGY_MUST_BE_OBJECT]
        assertEquals("namingWith requires a Kotlin object implementing KronosNamingStrategy", renderer?.message)
    }
}
