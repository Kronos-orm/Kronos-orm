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

import com.kotlinorm.compiler.fir.resolvers.EntityCommentResolver
import kotlin.test.Test
import kotlin.test.assertEquals

/** KDoc comes from the compiler snapshot even when the source provider supplies no line mapping. */
class EntityCommentResolverTest {
    @Test
    fun unmappedOffsetsUseTheSourceLineSeparator() {
        for (separator in listOf("\n", "\r", "\r\n")) {
            val source = listOf("class Earlier", "/** Accounts */", "@Table", "class Account").joinToString(separator)
            val resolver = EntityCommentResolver(source)
            assertEquals("Accounts", resolver.commentAt(source.indexOf("class Account")))
            assertEquals("Accounts", resolver.commentAt(source.indexOf("@Table")))
        }
    }

    @Test
    fun mappedLocationsAndDeclarationOnlySnapshotsKeepTheirOwnComments() {
        val source = "/** Orders */\nclass Order\n/** Customers */\nclass Customer"
        val resolver = EntityCommentResolver(source)
        assertEquals("Orders", resolver.commentAt(0))
        assertEquals("Customers", resolver.commentAt(0, mappedLine = 3))
        assertEquals("", EntityCommentResolver("class NoComment").commentAt(0))
    }

    @Test
    fun stalePositionsNeverReadAnAdjacentDeclaration() {
        val source = "/** Orders */\nclass Order"
        val resolver = EntityCommentResolver(source)
        assertEquals("", resolver.commentAt(-1))
        assertEquals("", resolver.commentAt(source.length + 1))
        assertEquals("", resolver.commentAt(0, mappedLine = -1))
        assertEquals("", resolver.commentAt(0, mappedLine = 2))
        assertEquals("", EntityCommentResolver("").commentAt(0))
    }
}
