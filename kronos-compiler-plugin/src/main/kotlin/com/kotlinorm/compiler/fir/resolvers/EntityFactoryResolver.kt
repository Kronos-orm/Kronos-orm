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

package com.kotlinorm.compiler.fir.resolvers

import com.kotlinorm.compiler.fir.utils.isKPojoClass
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.descriptors.Visibilities
import org.jetbrains.kotlin.descriptors.Visibility
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.declarations.FirClass
import org.jetbrains.kotlin.fir.declarations.FirConstructor
import org.jetbrains.kotlin.fir.declarations.FirDeclarationDataKey
import org.jetbrains.kotlin.fir.declarations.FirDeclarationDataRegistry
import org.jetbrains.kotlin.fir.declarations.FirRegularClass
import org.jetbrains.kotlin.fir.declarations.FirResolvePhase
import org.jetbrains.kotlin.fir.resolve.providers.symbolProvider
import org.jetbrains.kotlin.fir.scopes.impl.declaredMemberScope
import org.jetbrains.kotlin.fir.symbols.SymbolInternals

/**
 * Determines which entity constructors a generated provider can invoke without arguments.
 *
 * ```kotlin
 * data class User(val id: Long = 0) : KPojo
 * ```
 *
 * Resolved result
 *
 * ```text
 * User() → eligible for the generated factory
 * ```
 *
 * Visibility of enclosing classes also matters. A local class can capture values, so the backend checks
 * its actual captures.
 */
internal var FirClass.factoryCandidate: Boolean? by FirDeclarationDataRegistry.data(FactoryCandidateKey)
    private set

/** The provider can only name an enum if all enclosing source classes are visible. */
private object EnumVisibilityKey : FirDeclarationDataKey()
internal var FirClass.enumProviderVisibility: Boolean? by FirDeclarationDataRegistry.data(EnumVisibilityKey)
    private set

/** Record the source decision before backend lowering changes declaration visibility. */
internal fun FirRegularClass.captureEnumVisibility(session: FirSession) {
    enumProviderVisibility = isAccessibleFromGeneratedProvider(session)
}

private object FactoryCandidateKey : FirDeclarationDataKey()
private object FactoryConstructorKey : FirDeclarationDataKey()

internal var FirConstructor.factoryCallable: Boolean? by FirDeclarationDataRegistry.data(FactoryConstructorKey)
    private set

internal fun Visibility.isAccessibleFromGeneratedProvider(): Boolean =
    this == Visibilities.Public || this == Visibilities.Internal

private fun FirRegularClass.isConcreteEntityClass(): Boolean =
    classKind == ClassKind.CLASS &&
        status.modality != Modality.ABSTRACT &&
        status.modality != Modality.SEALED &&
        !status.isInner

private fun FirRegularClass.hasFactoryShape(): Boolean = isConcreteEntityClass() && typeParameters.isEmpty()

private fun FirConstructor.acceptsFactoryCall(): Boolean =
    status.visibility.isAccessibleFromGeneratedProvider() && valueParameters.all { it.defaultValue != null }

/** Keep overload eligibility on each declaration so the provider retains its original emission order. */
internal fun FirRegularClass.captureEntityFactory(session: FirSession) {
    val eligible = hasFactoryShape()
    factoryCandidate = when {
        !eligible -> false
        isLocal -> null // Actual captures are checked in IR.
        else -> isAccessibleFromGeneratedProvider(session)
    }
    if (eligible) forEachFactoryConstructor(session) { it.factoryCallable = it.acceptsFactoryCall() }
}

// Cascade and visibility checks may run before the target class checker.
internal fun FirRegularClass.hasGeneratedProviderConstructor(session: FirSession): Boolean {
    var found = false
    forEachFactoryConstructor(session) {
        if (it.factoryCallable ?: it.acceptsFactoryCall()) found = true
    }
    return found
}

/** Query only constructor symbols at STATUS. A factory never needs to resolve ordinary class members. */
@OptIn(SymbolInternals::class)
private fun FirRegularClass.forEachFactoryConstructor(session: FirSession, action: (FirConstructor) -> Unit) {
    val scope = session.declaredMemberScope(this, memberRequiredPhase = FirResolvePhase.STATUS)
    scope.processDeclaredConstructors { action(it.fir) }
}

internal fun FirRegularClass.hasCascadeReferenceFactory(session: FirSession): Boolean =
    requiresGeneratedKPojoFactory(session) && isAccessibleFromGeneratedProvider(session)

internal fun FirRegularClass.isGeneratedProviderKPojoCandidate(session: FirSession): Boolean =
    isConcreteEntityClass() &&
        isKPojoClass(session) &&
        isAccessibleFromGeneratedProvider(session, allowLocalClass = true)

internal fun FirRegularClass.requiresGeneratedKPojoFactory(session: FirSession): Boolean =
    hasFactoryShape() && !isLocal && isKPojoClass(session) && hasGeneratedProviderConstructor(session)

/**
 * Check visibility from the separate declaration that registers generated factories.
 * A public nested entity can still be inaccessible through a private enclosing class,
 * so inspect each owner through the FIR symbol provider. Local classes have a separate
 * path whose callers opt in before the backend validates their actual captures.
 */
@OptIn(SymbolInternals::class)
internal fun FirRegularClass.isAccessibleFromGeneratedProvider(
    session: FirSession,
    allowLocalClass: Boolean = false,
): Boolean {
    if (isLocal) return allowLocalClass
    var current: FirRegularClass? = this
    while (current != null) {
        if (!current.status.visibility.isAccessibleFromGeneratedProvider()) {
            return false
        }
        val outerClassId = current.symbol.classId.outerClassId ?: return true
        current = session.symbolProvider.getClassLikeSymbolByClassId(outerClassId)?.fir as? FirRegularClass
            ?: return false
    }
    return true
}
