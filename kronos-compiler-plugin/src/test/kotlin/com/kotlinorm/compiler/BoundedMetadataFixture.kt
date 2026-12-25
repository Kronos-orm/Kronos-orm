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

@file:OptIn(UnresolvedExpressionTypeAccess::class, SymbolInternals::class)

package com.kotlinorm.compiler

import com.kotlinorm.compiler.fir.generators.entityStaticTypeInfo
import org.jetbrains.kotlin.diagnostics.DiagnosticReporter
import org.jetbrains.kotlin.fir.FirFunctionTarget
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.analysis.checkers.MppCheckerKind
import org.jetbrains.kotlin.fir.analysis.checkers.context.CheckerContext
import org.jetbrains.kotlin.fir.analysis.checkers.declaration.DeclarationCheckers
import org.jetbrains.kotlin.fir.analysis.checkers.declaration.FirRegularClassChecker
import org.jetbrains.kotlin.fir.analysis.extensions.FirAdditionalCheckersExtension
import org.jetbrains.kotlin.fir.declarations.FirResolvePhase
import org.jetbrains.kotlin.fir.declarations.processAllDeclarations
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol
import org.jetbrains.kotlin.fir.declarations.FirRegularClass
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.expressions.builder.buildBlock
import org.jetbrains.kotlin.fir.expressions.builder.buildReturnExpression
import org.jetbrains.kotlin.fir.extensions.FirExtensionRegistrar
import org.jetbrains.kotlin.fir.types.coneType

/** Install the descriptor probe for the boundedMetadata fixture only. */
internal class BoundedMetadataRegistrar : FirExtensionRegistrar() {
    override fun ExtensionRegistrarContext.configurePlugin() {
        +::BoundedMetadataExtension
    }
}

private class BoundedMetadataExtension(session: FirSession) : FirAdditionalCheckersExtension(session) {
    override val declarationCheckers = object : DeclarationCheckers() {
        override val regularClassCheckers: Set<FirRegularClassChecker> = setOf(BoundedMetadataChecker)
    }
}

private object BoundedMetadataChecker : FirRegularClassChecker(MppCheckerKind.Common) {
    /**
     * Exercise the same FIR descriptor builder used by concrete entities, before a generic
     * ancestor's parameters have been substituted. The fixture is an ordinary class, so the
     * public restriction on generic KPojo declarations remains independently testable.
     */
    context(context: CheckerContext, reporter: DiagnosticReporter)
    override fun check(declaration: FirRegularClass) {
        if (declaration.name.asString() != "BoundedMetadata") return
        declaration.symbol.processAllDeclarations(context.session, FirResolvePhase.STATUS) { symbol ->
            val method = (symbol as? FirNamedFunctionSymbol)?.fir ?: return@processAllDeclarations
            val parameter = method.valueParameters.single().returnTypeRef.coneType
            val descriptor = requireNotNull(entityStaticTypeInfo(context.session, parameter))
            // A missing rewrite executes the fixture's error stub and fails the runtime box.
            method.replaceBody(buildBlock {
                coneTypeOrNull = method.returnTypeRef.coneType
                statements += buildReturnExpression {
                    target = FirFunctionTarget(method.name.asString(), false).also { it.bind(method) }
                    result = descriptor
                }
            })
        }
    }
}
