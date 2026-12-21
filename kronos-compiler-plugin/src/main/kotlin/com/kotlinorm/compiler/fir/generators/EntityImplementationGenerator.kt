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

package com.kotlinorm.compiler.fir.generators

import com.kotlinorm.compiler.fir.entity.KronosEntityKey
import com.kotlinorm.compiler.fir.resolvers.ResolvedEntity
import com.kotlinorm.compiler.fir.utils.canOwnEntityMembers
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.declarations.FirDeclarationOrigin
import org.jetbrains.kotlin.fir.declarations.FirNamedFunction
import org.jetbrains.kotlin.fir.declarations.FirProperty
import org.jetbrains.kotlin.fir.declarations.FirRegularClass
import org.jetbrains.kotlin.fir.extensions.generatedMembers
import org.jetbrains.kotlin.fir.resolve.transformers.FirDummyCompilerLazyDeclarationResolver
import org.jetbrains.kotlin.fir.symbols.lazyDeclarationResolver

/**
 * Complete the plugin's own declarations during the compiler's resolved class check.
 * For example, a property declared as val age = 18 now has an Int return type and
 * a backing field, even if name lookup requested __columns before body resolution.
 *
 * The IDE can run diagnostics on partially resolved declarations concurrently.
 * It needs signatures only. Never force a member scope or write bodies in that session.
 * Missing inputs leave just the affected member available to backend generation.
 */
internal fun FirRegularClass.generateEntityImplementations(session: FirSession) {
    if (session.lazyDeclarationResolver !== FirDummyCompilerLazyDeclarationResolver) return
    if (!canOwnEntityMembers() || typeParameters.isNotEmpty()) return

    // Use Kotlin's generated member scope, which owns the symbols FIR2IR will consume.
    // Source overrides, inherited members and declarations from other plugins are immutable here.
    val entity = ResolvedEntity(this, session)
    for (member in generatedMembers(session)) {
        if ((member.origin as? FirDeclarationOrigin.Plugin)?.key !== KronosEntityKey) continue
        when (member) {
            is FirNamedFunction -> if (member.body == null) {
                entity.entityMethodBody(member)?.let(member::replaceBody)
            }
            is FirProperty -> if (member.initializer == null) {
                entity.entityInitializer(member)?.let(member::replaceInitializer)
            }
            else -> Unit
        }
    }
}
