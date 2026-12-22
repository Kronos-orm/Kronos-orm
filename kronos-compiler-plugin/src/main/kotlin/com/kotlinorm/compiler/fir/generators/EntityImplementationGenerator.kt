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

import com.kotlinorm.compiler.fir.entity.KronosEntityDeclarationGenerationExtension
import com.kotlinorm.compiler.fir.entity.KronosEntityKey
import com.kotlinorm.compiler.fir.resolvers.ResolvedEntity
import com.kotlinorm.compiler.fir.utils.canOwnEntityMembers
import com.kotlinorm.compiler.fir.utils.isKPojoLikeType
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.declarations.DirectDeclarationsAccess
import org.jetbrains.kotlin.fir.declarations.FirAnonymousObject
import org.jetbrains.kotlin.fir.declarations.FirCallableDeclaration
import org.jetbrains.kotlin.fir.declarations.FirDeclarationOrigin
import org.jetbrains.kotlin.fir.declarations.FirNamedFunction
import org.jetbrains.kotlin.fir.declarations.FirProperty
import org.jetbrains.kotlin.fir.declarations.FirRegularClass
import org.jetbrains.kotlin.fir.declarations.utils.delegateFields
import org.jetbrains.kotlin.fir.extensions.declarationGenerators
import org.jetbrains.kotlin.fir.extensions.extensionService
import org.jetbrains.kotlin.fir.extensions.generatedMembers
import org.jetbrains.kotlin.fir.resolve.transformers.FirDummyCompilerLazyDeclarationResolver
import org.jetbrains.kotlin.fir.symbols.lazyDeclarationResolver
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef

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
        entity.completeMember(member)
    }
}

/**
 * Kotlin's generatedMembers extension only visits FirRegularClass. An object
 * expression such as object : KPojo { var id = 1 } owns a FirAnonymousObject
 * instead. Publish fully implemented declarations directly on that object
 * before FIR2IR visits its members. A delegated implementation owns its methods.
 */
@OptIn(DirectDeclarationsAccess::class)
internal fun FirAnonymousObject.generateEntityImplementations(session: FirSession) {
    if (session.lazyDeclarationResolver !== FirDummyCompilerLazyDeclarationResolver) return
    if (!canOwnEntityMembers() || delegatesEntityContract(session)) return
    val members = session.extensionService.declarationGenerators
        .filterIsInstance<KronosEntityDeclarationGenerationExtension>().singleOrNull()
        ?.anonymousMembers(this) ?: return
    // Do not expose partially generated declarations to Kotlin's subsequent checks.
    val entity = ResolvedEntity(this, session)
    if (members.isNotEmpty() && members.all(entity::completeMember)) {
        replaceDeclarations(declarations + members)
    }
}

/**
 * Delegating KPojo supplies its own contract, but an unrelated delegated interface
 * must not force a source entity back through backend generation. Leave unresolved
 * delegates alone until their actual contract is known.
 */
@OptIn(DirectDeclarationsAccess::class)
private fun FirAnonymousObject.delegatesEntityContract(session: FirSession): Boolean =
    delegateFields.any { field ->
        val type = (field.returnTypeRef as? FirResolvedTypeRef)?.coneType
        type == null || type.isKPojoLikeType(session)
    }

/**
 * Fill only unimplemented members. A named class already owns the declaration,
 * whereas an anonymous object can still discard an incomplete group safely.
 */
private fun ResolvedEntity.completeMember(member: FirCallableDeclaration): Boolean =
    when (member) {
        is FirNamedFunction -> member.body != null ||
            entityMethodBody(member)?.also(member::replaceBody) != null
        is FirProperty -> member.initializer != null ||
            entityInitializer(member)?.also(member::replaceInitializer) != null
        else -> false
    }
