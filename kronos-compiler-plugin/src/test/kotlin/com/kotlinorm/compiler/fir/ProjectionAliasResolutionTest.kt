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

import com.kotlinorm.compiler.fir.projection.ProjectionAliasIndex
import com.kotlinorm.compiler.fir.projection.ProjectionAliasOccurrence
import com.kotlinorm.compiler.fir.projection.ProjectionReceiverBinding
import com.kotlinorm.compiler.fir.projection.ProjectionReceiverBindings
import org.jetbrains.kotlin.fir.expressions.builder.buildPropertyAccessExpression
import org.jetbrains.kotlin.fir.references.builder.buildResolvedNamedReference
import org.jetbrains.kotlin.fir.references.builder.buildSimpleNamedReference
import org.jetbrains.kotlin.fir.symbols.FirBasedSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirRegularPropertySymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirValueParameterSymbol
import org.jetbrains.kotlin.fir.types.constructClassLikeType
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.name.StandardClassIds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

class ProjectionAliasResolutionTest {
    private val rank = StandardClassIds.Int.constructClassLikeType(emptyArray(), true)
    private val total = StandardClassIds.Long.constructClassLikeType(emptyArray(), true)
    private val label = "metric"
    private val row = Name.identifier("row")

    @Test
    fun `missing and adjacent aliases stay isolated`() {
        val aliases = ProjectionAliasIndex()
        val call = ProjectionAliasOccurrence(1, 10, 20)
        aliases.record(label, call, total)
        assertNull(aliases.lookup(label, aliases.occurrence(1, null)))
        assertNull(aliases.lookup("other", call))
        assertNull(aliases.lookup(label, call.copy(scopeId = 2)))
        assertNull(aliases.lookup(label, ProjectionAliasOccurrence(1, 0, 10)))
        assertNull(aliases.lookup(label, ProjectionAliasOccurrence(1, 20, 25)))
    }

    /** Correcting a provisional receiver must preserve the type recorded for an outer expression. */
    @Test
    fun `an inner alias wins even when its enclosing call resolves last`() {
        val aliases = ProjectionAliasIndex()
        val inner = ProjectionAliasOccurrence(1, 20, 40)
        val outer = ProjectionAliasOccurrence(1, 0, 80)
        aliases.record(label, inner, rank)
        aliases.record(label, outer, total)
        assertEquals(rank, aliases.lookup(label, inner.copy(startOffset = 25)))
        assertEquals(total, aliases.lookup(label, outer.copy(endOffset = 20)))
        aliases.record(label, inner, total)
        assertEquals(total, aliases.lookup(label, inner))
    }

    /**
     * Simulate a nested projection with the same row name as the outer JOIN source.
     * Syntax alone selects the closer scope until FIR resolves a particular parameter.
     * A bound reference must never match an unrelated same-named parameter.
     */
    @Test
    fun `unresolved row names prefer the nearest lambda while resolved references follow their symbol`() {
        val captured = ProjectionReceiverBinding(row, FirValueParameterSymbol(), total, null, 1)
        val local = ProjectionReceiverBinding(row, FirValueParameterSymbol(), rank, null, 0, nullExtended = true)
        val bindings = ProjectionReceiverBindings(listOf(captured, local))
        // No resolved symbol yet, so the inner binding takes precedence.
        val access = buildPropertyAccessExpression {
            calleeReference = buildSimpleNamedReference { name = row }
        }
        assertSame(local, bindings.bindingOf(access))
        assertEquals(rank, bindings.typeOf(access))
        assertSame(captured, bindings.bindingOf(resolved(requireNotNull(captured.symbol))))
        assertNull(bindings.typeOf(resolved(FirValueParameterSymbol())))
    }

    /**
     * Only unresolved receiver names may use lexical lookup. Once FIR resolves a
     * property with the same name, the projection parameter no longer owns the access.
     */
    @Test
    fun `a property shadowing the row parameter does not inherit its projection`() {
        val local = ProjectionReceiverBinding(row, FirValueParameterSymbol(), rank, null, 0)
        val bindings = ProjectionReceiverBindings(listOf(local))
        val unrelated = buildPropertyAccessExpression {
            calleeReference = buildSimpleNamedReference { name = Name.identifier("other") }
        }
        assertNull(bindings.bindingOf(unrelated))
        val property = FirRegularPropertySymbol(CallableId(FqName("example"), row))
        assertNull(bindings.bindingOf(resolved(property)))
    }

    private fun resolved(symbol: FirBasedSymbol<*>) = buildPropertyAccessExpression {
        calleeReference = buildResolvedNamedReference {
            name = row
            resolvedSymbol = symbol
        }
    }
}
