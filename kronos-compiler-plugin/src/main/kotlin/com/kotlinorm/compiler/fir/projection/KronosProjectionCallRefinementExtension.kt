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

package com.kotlinorm.compiler.fir.projection

import com.kotlinorm.compiler.fir.dsl.FirRuntimeCalls
import com.kotlinorm.compiler.fir.generators.acceptsResultDescriptor
import com.kotlinorm.compiler.fir.generators.attachResultDescriptor
import com.kotlinorm.compiler.fir.resolvers.ProjectionModelResolver
import com.kotlinorm.compiler.fir.transformers.FirSqlTransformer
import com.kotlinorm.compiler.fir.utils.ScalarQueryTerminal
import com.kotlinorm.compiler.fir.utils.callbackCandidates
import com.kotlinorm.compiler.fir.utils.receiverClassId
import com.kotlinorm.compiler.fir.utils.scalarQueryTerminal
import com.kotlinorm.compiler.fir.utils.selectedTypeArgumentOrNull
import com.kotlinorm.compiler.utils.FirstFunctionName
import com.kotlinorm.compiler.utils.FirstOrNullFunctionName
import com.kotlinorm.compiler.utils.JoinedSelectQueryClassId
import com.kotlinorm.compiler.utils.KTableForSelectClassId
import com.kotlinorm.compiler.utils.KotlinStdlib
import com.kotlinorm.compiler.utils.SelectClauseClassId
import com.kotlinorm.compiler.utils.SelectQueryFunctionNames
import com.kotlinorm.compiler.utils.ToListFunctionName
import com.kotlinorm.compiler.utils.isJoinSourceClassId
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.declarations.FirDeclarationOrigin
import org.jetbrains.kotlin.fir.declarations.builder.buildNamedFunctionCopy
import org.jetbrains.kotlin.fir.expressions.FirAnonymousFunctionExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.extensions.FirExtensionApiInternals
import org.jetbrains.kotlin.fir.extensions.FirFunctionCallRefinementExtension
import org.jetbrains.kotlin.fir.originalForSubstitutionOverrideAttr
import org.jetbrains.kotlin.fir.references.FirResolvedNamedReference
import org.jetbrains.kotlin.fir.references.builder.buildResolvedNamedReference
import org.jetbrains.kotlin.fir.resolve.calls.candidate.CallInfo
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.ConeClassLikeLookupTagWithFixedSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirRegularClassSymbol
import org.jetbrains.kotlin.fir.types.ConeAttributes
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.constructClassType
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef
import org.jetbrains.kotlin.fir.types.builder.buildResolvedTypeRef
import org.jetbrains.kotlin.fir.types.constructClassLikeType
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.name.StandardClassIds




/**
 * Refines bare select and query calls to compiler-generated projection result types.
 */
@OptIn(
    FirExtensionApiInternals::class,
    UnresolvedExpressionTypeAccess::class,
    SymbolInternals::class
)
class KronosProjectionCallRefinementExtension(
    session: FirSession
) : FirFunctionCallRefinementExtension(session) {
    private val sqlTransformer = FirSqlTransformer(FirRuntimeCalls(session))
    private val projections = ProjectionModelResolver(session)
    private val queryReturnTypeByName = mapOf<String, (KronosProjectionModel) -> ConeKotlinType?>(
        ToListFunctionName to { model -> listType(model) },
        FirstFunctionName to { model -> projectionType(model, isNullable = false) },
        FirstOrNullFunctionName to { model -> projectionType(model, isNullable = true) }
    )

    /**
     * Refine generated projection types after the callback fields are known. Calls that only
     * need SQL body rewriting keep their resolved return type. For an invocation that can select
     * among callbacks, all candidates must agree on the type before changing the call.
     */
    override fun intercept(
        callInfo: CallInfo,
        symbol: FirNamedFunctionSymbol
    ): CallReturnType? {
        if (symbol.isCallbackInvoke()) return callbackReturnType(callInfo)
        if (sqlTransformer.hasStoredCallbackArgument(symbol.callableId, callInfo.explicitReceiver, callInfo.arguments)) {
            return (symbol.fir.returnTypeRef as? FirResolvedTypeRef)?.let { CallReturnType(it) }
        }
        projections.recordAliasedExpressionType(callInfo, symbol)
        bindProjectionRows(callInfo, symbol)

        scalarFirstOrNullType(callInfo, symbol)?.let { type ->
            return CallReturnType(buildResolvedTypeRef {
                source = callInfo.callSite.source
                coneType = type
            })
        }

        // Typed terminals retain their declared result. Only their omitted metadata changes.
        if (symbol.acceptsResultDescriptor()) {
            return (symbol.fir.returnTypeRef as? FirResolvedTypeRef)?.let { CallReturnType(it) }
        }

        if (isQueryCall(symbol, callInfo)) {
            val model = queryProjectionModel(callInfo) ?: return null
            val typeRef = buildResolvedTypeRef {
                source = callInfo.callSite.source
                coneType = refineQueryReturnType(symbol, model) ?: return null
            }
            return CallReturnType(typeRef)
        }

        return selectOrCallbackType(callInfo, symbol)
    }

    /** A shared invoke may select among several local DSL lambdas. Require a common result type. */
    private fun callbackReturnType(callInfo: CallInfo): CallReturnType? {
        val callbacks = callInfo.explicitReceiver?.callbackCandidates().orEmpty()
        if (callbacks.isEmpty() || callbacks.any { !sqlTransformer.accepts(it.lambda) }) return null
        val returnTypes = callbacks.map { it.lambda.returnTypeRef as? FirResolvedTypeRef ?: return null }
        val result = returnTypes.first()
        if (returnTypes.any { it.coneType != result.coneType }) return null
        return CallReturnType(result)
    }

    /** Bind ON predicates before null extension and post-join clauses after it. */
    private fun bindProjectionRows(callInfo: CallInfo, symbol: FirNamedFunctionSymbol) {
        val isJoinProjection = symbol.callableId.isProjectionEntryPoint() && isJoinSelectCall(callInfo, symbol)
        val isJoinPredicate = symbol.callableId.isJoinPredicate()
        if (isJoinPredicate || isJoinProjection || symbol.callableId in ProjectionSymbols.postJoinCallbacks) {
            callInfo.bindJoinRows(onPredicate = isJoinPredicate)
        }
    }

    /**
     * Ordinary callbacks retain their declared type. A projection publishes both its
     * result and context classes before exposing the refined return type to later calls.
     */
    private fun selectOrCallbackType(callInfo: CallInfo, symbol: FirNamedFunctionSymbol): CallReturnType? {
        val model = if (isBareSelectCall(symbol, callInfo)) {
            projections.buildProjectionModel(callInfo, isJoinSelectCall(callInfo, symbol))
        } else null
        if (model == null) return sqlTransformer.returnType(symbol, callInfo.arguments)?.let { CallReturnType(it) }
        // Bind both symbols before a downstream callback requests either generated shape.
        KronosProjectionRegistry.register(session, model)
        KronosProjectionDeclarationGenerationExtension.ensureProjectionClassBound(session, model)
        KronosProjectionDeclarationGenerationExtension.ensureContextClassBound(session, model)
        val typeRef = buildResolvedTypeRef {
            source = callInfo.callSite.source
            coneType = selectReturnType(callInfo, symbol, model.sourceType, model)
        }

        return CallReturnType(typeRef)
    }

    /** Resolve a one-column Kronos firstOrNull call as a nullable scalar in a projection. */
    private fun scalarFirstOrNullType(callInfo: CallInfo, symbol: FirNamedFunctionSymbol): ConeKotlinType? {
        val terminal = symbol.callableId.scalarQueryTerminal(callInfo.arguments.size) ?: return null
        if (terminal == ScalarQueryTerminal.FIRST) return null
        val inProjection = callInfo.containingDeclarations
            .filterIsInstance<org.jetbrains.kotlin.fir.declarations.FirAnonymousFunction>()
            .any { it.receiverClassId() == KTableForSelectClassId }
        if (!inProjection) return null
        val model = queryProjectionModel(callInfo) ?: return null
        val fieldType = model.fields.singleOrNull()?.type as? ConeClassLikeType ?: return null
        return if (fieldType.isMarkedNullable) fieldType else fieldType.lookupTag.constructClassType(
            fieldType.typeArguments,
            true,
            fieldType.attributes
        )
    }

    /**
     * Checks whether this call is a bare select lambda we can project.
     */
    private fun isBareSelectCall(symbol: FirNamedFunctionSymbol, callInfo: CallInfo): Boolean =
        symbol.callableId.isProjectionEntryPoint() &&
            callInfo.typeArguments.isEmpty() &&
            callInfo.arguments.singleOrNull() is FirAnonymousFunctionExpression

    private fun isJoinSelectCall(callInfo: CallInfo, symbol: FirNamedFunctionSymbol): Boolean {
        val receiverType = callInfo.explicitReceiver?.coneTypeOrNull as? ConeClassLikeType
        return receiverType?.lookupTag?.classId?.isJoinSourceClassId() == true ||
            symbol.callableId.classId?.isJoinSourceClassId() == true
    }

    /**
     * Checks whether this is a query call on a generated projection receiver.
     */
    private fun isQueryCall(symbol: FirNamedFunctionSymbol, callInfo: CallInfo): Boolean {
        val callableId = symbol.callableId
        if (callableId.callableName.asString() !in SelectQueryFunctionNames) return false
        // Only direct SELECT and JOIN results need this refinement. Pagination stages
        // retain their declared PageResult or CursorResult container around Selected.
        if (callableId.classId != SelectClauseClassId && callableId.classId != JoinedSelectQueryClassId) return false
        // A KronosRow mapper infers R from its lambda even without explicit type arguments.
        // Only a terminal returning the receiver's Selected type needs projection refinement.
        if (symbol.typeParameterSymbols.isNotEmpty() || callInfo.typeArguments.isNotEmpty()) return false
        return callInfo.explicitReceiver?.coneTypeOrNull != null
    }

    /**
     * Reads the generated projection model back from the SelectClause receiver.
     */
    private fun queryProjectionModel(callInfo: CallInfo): KronosProjectionModel? {
        val receiverType = callInfo.explicitReceiver?.coneTypeOrNull as? ConeClassLikeType ?: return null
        val projectionType = receiverType.selectedTypeArgumentOrNull(selectFromIndex = 1) as? ConeClassLikeType
            ?: return null
        return KronosProjectionRegistry.find(session, projectionType.lookupTag.classId)
    }

    /**
     * Preserves the refined signature for IDE analysis while allowing FIR-to-IR
     * conversion to unwrap the call to the declaration that owns its generic parameters.
     */
    override fun transform(
        call: FirFunctionCall,
        originalSymbol: FirNamedFunctionSymbol
    ): FirFunctionCall {
        val reference = call.calleeReference as? FirResolvedNamedReference ?: return call
        // Only a completed call distinguishes constructors from same-named Kotlin factories.
        session.constructorProjectionCall(call, originalSymbol, sqlTransformer)?.let { return it }
        if (originalSymbol.acceptsResultDescriptor()) {
            call.attachResultDescriptor(session, originalSymbol)
        }
        if (originalSymbol.isCallbackInvoke() || originalSymbol.callableId == KotlinStdlib.to) {
            (call.dispatchReceiver ?: call.explicitReceiver)?.callbackCandidates()?.forEach {
                sqlTransformer.rewrite(it.lambda)
            }
        }
        if (!originalSymbol.isCallbackInvoke()) sqlTransformer.rewrite(call, originalSymbol)
        val refined = reference.resolvedSymbol as? FirNamedFunctionSymbol ?: return call
        session.generatedProjectionCall(call, originalSymbol, refined)?.let { return it }
        // Retain the original callable identity for FIR2IR while exposing the refined return type.
        val signature = buildNamedFunctionCopy(refined.fir) {
            origin = FirDeclarationOrigin.SubstitutionOverride.CallSite
            symbol = FirNamedFunctionSymbol(originalSymbol.callableId)
        }.apply {
            originalForSubstitutionOverrideAttr = originalSymbol.fir
        }
        call.replaceCalleeReference(buildResolvedNamedReference {
            source = reference.source
            name = reference.name
            resolvedSymbol = signature.symbol
            resolvedSymbolOrigin = reference.resolvedSymbolOrigin
        })
        return call
    }

    override fun ownsSymbol(symbol: FirRegularClassSymbol): Boolean = false

    /**
     * This extension does not synthesize local classes; projection classes are top-level generated declarations.
     */
    override fun anchorElement(symbol: FirRegularClassSymbol) =
        error("Kronos projection call refinement no longer owns local symbols: $symbol")

    /**
     * Local symbol restoration is unused because projection classes are generated through FIR declaration generation.
     */
    override fun restoreSymbol(call: FirFunctionCall, name: Name): FirRegularClassSymbol? {
        return null
    }

    /**
     * Rewrites query return types to the generated projection class or list of it.
     */
    private fun refineQueryReturnType(symbol: FirNamedFunctionSymbol, model: KronosProjectionModel): ConeKotlinType? {
        return queryReturnTypeByName[symbol.callableId.callableName.asString()]?.invoke(model)
    }

    /**
     * Maps the refined projection class back to the original query-layer type.
     */
    private fun selectReturnType(
        callInfo: CallInfo,
        symbol: FirNamedFunctionSymbol,
        sourceType: ConeKotlinType,
        model: KronosProjectionModel
    ): ConeClassLikeType {
        val owner = if (isJoinSelectCall(callInfo, symbol)) JoinedSelectQueryClassId else SelectClauseClassId
        return owner.constructClassLikeType(
            arrayOf(sourceType, projectionType(model, isNullable = false), contextType(model, isNullable = false)),
            false
        )
    }

    /** Keep the generated symbol so local projections need no package lookup. */
    private fun projectionType(model: KronosProjectionModel, isNullable: Boolean): ConeClassLikeType =
        ConeClassLikeLookupTagWithFixedSymbol(model.classId, model.symbol)
            .constructClassType(emptyArray(), isNullable, ConeAttributes.Empty)

    /** Bind the sorting scope to the context generated for this exact projection. */
    private fun contextType(model: KronosProjectionModel, isNullable: Boolean): ConeClassLikeType =
        ConeClassLikeLookupTagWithFixedSymbol(model.contextClassId, model.contextSymbol)
            .constructClassType(emptyArray(), isNullable, ConeAttributes.Empty)

    /** Wrap the projection type in List for toList(). */
    private fun listType(model: KronosProjectionModel): ConeClassLikeType =
        StandardClassIds.List.constructClassLikeType(arrayOf(projectionType(model, isNullable = false)), false)
}

private fun FirNamedFunctionSymbol.isCallbackInvoke(): Boolean =
    callableId == ProjectionSymbols.invokeRowCallback
