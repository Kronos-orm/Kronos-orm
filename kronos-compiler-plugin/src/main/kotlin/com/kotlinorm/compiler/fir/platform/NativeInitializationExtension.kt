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

package com.kotlinorm.compiler.fir.platform

import com.kotlinorm.compiler.utils.GeneratedRegistryClassId
import com.kotlinorm.compiler.utils.InitializeMetadataId
import com.kotlinorm.compiler.utils.nativeDependencyAggregate
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.expressions.buildResolvedArgumentList
import org.jetbrains.kotlin.fir.expressions.builder.buildFunctionCall
import org.jetbrains.kotlin.fir.extensions.FirExtensionApiInternals
import org.jetbrains.kotlin.fir.extensions.FirFunctionCallRefinementExtension
import org.jetbrains.kotlin.fir.references.builder.buildResolvedNamedReference
import org.jetbrains.kotlin.fir.resolve.calls.candidate.CallInfo
import org.jetbrains.kotlin.fir.resolve.providers.symbolProvider
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirRegularClassSymbol
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef
import org.jetbrains.kotlin.fir.types.classId
import org.jetbrains.kotlin.fir.types.isMarkedNullable
import org.jetbrains.kotlin.fir.types.isUnit
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

/**
 * Bind a direct initializeKronosMetadata() call to registerAppDependencies() when
 * the configured Native entry is registerApp. The source skeleton owns the default
 * registry argument and the target linker supplies platform-specific dependencies.
 */
@OptIn(FirExtensionApiInternals::class, SymbolInternals::class, UnresolvedExpressionTypeAccess::class)
internal class NativeInitializationExtension(
    session: FirSession,
    entry: FqName,
) : FirFunctionCallRefinementExtension(session) {
    private val aggregate = entry.nativeDependencyAggregate()

    /** Leave overloads, extension receivers and indirect Kotlin references alone. */
    override fun intercept(callInfo: CallInfo, symbol: FirNamedFunctionSymbol): CallReturnType? {
        if (symbol.callableId != InitializeMetadataId || symbol.fir.receiverParameter != null ||
            symbol.fir.valueParameters.isNotEmpty() || callInfo.arguments.isNotEmpty()
        ) return null
        return (symbol.fir.returnTypeRef as? FirResolvedTypeRef)?.let { CallReturnType(it) }
    }

    /**
     * Resolve the aggregate in the current compilation. Check the entire callable shape
     * before replacing the callee so a same-named overload cannot capture initialization.
     * Keep the call position for diagnostics and let Kotlin supply the default registry.
     */
    override fun transform(call: FirFunctionCall, originalSymbol: FirNamedFunctionSymbol): FirFunctionCall {
        val candidates = session.symbolProvider.getTopLevelFunctionSymbols(aggregate.parent(), aggregate.shortName())
        val target = candidates.singleOrNull { it.isRegistryEntry() }
            ?: error("Missing generated Native dependency entry '$aggregate'; apply the Kronos Gradle plugin.")
        // No explicit arguments means the source skeleton retains control of registry selection.
        return buildFunctionCall {
            source = call.source
            coneTypeOrNull = target.resolvedReturnType
            argumentList = buildResolvedArgumentList(call.argumentList, linkedMapOf())
            calleeReference = buildResolvedNamedReference {
                source = call.calleeReference.source
                name = target.name
                resolvedSymbol = target
            }
        }
    }

    /** Reject unrelated overloads before looking at the default registry parameter. */
    private fun FirNamedFunctionSymbol.isRegistryEntry(): Boolean {
        if (!fir.origin.fromSource || fir.status.isSuspend || fir.receiverParameter != null) return false
        if (typeParameterSymbols.isNotEmpty() || !resolvedReturnType.isUnit) return false
        val parameter = fir.valueParameters.singleOrNull() ?: return false
        return parameter.defaultValue != null && parameter.symbol.resolvedReturnType.isRegistryType()
    }

    /** Only a non-null registry can be passed to every generated provider. */
    private fun ConeKotlinType.isRegistryType(): Boolean {
        return !isMarkedNullable && classId == GeneratedRegistryClassId
    }

    override fun ownsSymbol(symbol: FirRegularClassSymbol) = false
    override fun anchorElement(symbol: FirRegularClassSymbol) = error("Native initialization declares no classes")
    override fun restoreSymbol(call: FirFunctionCall, name: Name): FirRegularClassSymbol? = null
}
