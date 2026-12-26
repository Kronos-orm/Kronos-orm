@file:Suppress("TooManyFunctions")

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

import com.kotlinorm.compiler.fir.ide.projectionCallbackText
import com.kotlinorm.compiler.fir.projection.KronosProjectionField
import com.kotlinorm.compiler.fir.projection.KronosProjectionModel
import com.kotlinorm.compiler.fir.projection.KronosProjectionRegistry
import com.kotlinorm.compiler.fir.projection.ProjectionAliasIndex
import com.kotlinorm.compiler.fir.projection.ProjectionReceiverBindings
import com.kotlinorm.compiler.fir.projection.ProjectionSymbols
import com.kotlinorm.compiler.fir.projection.mangleProjectionName
import com.kotlinorm.compiler.fir.projection.nearestJoinSourceLambda
import com.kotlinorm.compiler.fir.projection.projectionReceiverBindings
import com.kotlinorm.compiler.fir.projection.selectSourceType
import com.kotlinorm.compiler.fir.projection.withUniqueProjectionNames
import com.kotlinorm.compiler.fir.utils.ProjectionSourceValueAccessors
import com.kotlinorm.compiler.fir.utils.callable
import com.kotlinorm.compiler.fir.utils.dslBody
import com.kotlinorm.compiler.fir.utils.hasSameClassIdAs
import com.kotlinorm.compiler.fir.utils.isProjectionPair
import com.kotlinorm.compiler.fir.utils.isProjectionSourceValueAccess
import com.kotlinorm.compiler.fir.utils.isProjectionSourceValueParameter
import com.kotlinorm.compiler.fir.utils.joinRows
import com.kotlinorm.compiler.fir.utils.lastExpression
import com.kotlinorm.compiler.fir.utils.projectionItems
import com.kotlinorm.compiler.fir.utils.projectionSourceValueAccessors
import com.kotlinorm.compiler.fir.utils.projectionStatementOrNull
import com.kotlinorm.compiler.fir.utils.resolvedProjectionAccessType
import com.kotlinorm.compiler.fir.utils.selectedTypeArgumentOrNull
import com.kotlinorm.compiler.fir.utils.sourceMinusExcludedProjectionFieldNames
import com.kotlinorm.compiler.fir.utils.projectionAliasValue
import com.kotlinorm.compiler.fir.utils.stringLiteralValue
import com.kotlinorm.compiler.utils.GeneratedContextClassPrefix
import com.kotlinorm.compiler.utils.GeneratedProjectionClassPrefix
import com.kotlinorm.compiler.utils.GeneratedProjectionFieldIdentifierRegex
import com.kotlinorm.compiler.utils.GeneratedProjectionPackageFqName
import com.kotlinorm.compiler.utils.SelectAliasFunctionNameIdentifier
import org.jetbrains.kotlin.KtSourceElement
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.declarations.FirAnonymousFunction
import org.jetbrains.kotlin.fir.declarations.FirResolvePhase
import org.jetbrains.kotlin.fir.declarations.processAllDeclarations
import org.jetbrains.kotlin.fir.expressions.FirAnonymousFunctionExpression
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirStatement
import org.jetbrains.kotlin.fir.expressions.FirThisReceiverExpression
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.extensions.FirExtensionApiInternals
import org.jetbrains.kotlin.fir.references.FirResolvedNamedReference
import org.jetbrains.kotlin.fir.resolve.calls.candidate.CallInfo
import org.jetbrains.kotlin.fir.resolve.toClassSymbol
import org.jetbrains.kotlin.fir.resolve.transformers.FirDummyCompilerLazyDeclarationResolver
import org.jetbrains.kotlin.fir.scopes.impl.declaredMemberScope
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirPropertySymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirRegularClassSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirValueParameterSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirVariableSymbol
import org.jetbrains.kotlin.fir.symbols.lazyDeclarationResolver
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef
import org.jetbrains.kotlin.fir.types.classId
import org.jetbrains.kotlin.fir.types.constructClassType
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.text

/**
 * Infers the visible result fields and the row available to subsequent clauses.
 *
 * ```kotlin
 * User().select { [it.username.alias("login")] }
 * ```
 *
 * Resolved result
 *
 * ```text
 * result  → login: String
 * context → id: Long, username: String, login: String
 * ```
 *
 * Assume User declares only id and username. A later predicate can still use id even though the result
 * exposes only login.
 */
@OptIn(
    FirExtensionApiInternals::class,
    UnresolvedExpressionTypeAccess::class,
    SymbolInternals::class
)
internal class ProjectionModelResolver(private val session: FirSession) {
    private val aliases = ProjectionAliasIndex()

    /**
     * Resolve the visible projection and the row context used by subsequent callbacks.
     * Identity selections retain the original entity. For a computed projection, determine
     * the source columns still visible after exclusions before merging the output aliases.
     */
    fun buildProjectionModel(
        callInfo: CallInfo,
        isJoinSelect: Boolean,
    ): KronosProjectionModel? {
        val lambda = callInfo.arguments.lastOrNull() as? FirAnonymousFunctionExpression ?: return null
        val joinLambda = if (isJoinSelect) callInfo.nearestJoinSourceLambda() else null
        val sourceType = callInfo.selectSourceType(lambda.anonymousFunction, joinLambda) ?: return null
        val returned = lambda.anonymousFunction.dslBody?.lastExpression() ?: return null
        val sourceValues = lambda.anonymousFunction.valueParameters.projectionSourceValueAccessors()
        if (returned.isIdentitySourceProjection(sourceType, sourceValues)) return null
        // Alias occurrences belong to this particular callback, even across reused column labels.
        val aliasScopeId = aliases.scopeId(lambda.anonymousFunction.symbol)
        val receiverBindings = projectionReceiverBindings(
            lambda.anonymousFunction,
            sourceType,
            sourceValues,
            joinLambda,
        )
        val fields = readProjectionFields(
            returned,
            sourceType,
            sourceValues,
            receiverBindings,
            aliasScopeId
        ).withUniqueProjectionNames()
        if (fields.isEmpty()) return null

        val sourceFields = effectiveSourceFields(returned, sourceType, sourceValues)
        return createProjectionModel(callInfo, lambda, sourceType, fields, sourceFields)
    }

    /**
     * During lazy resolution both count().alias("n") and rowNumber().over { ... }.alias("n")
     * can initially be represented by the literal "n" with type Any?. Their distinct symbols
     * must exist before either receiver reports its real type. Use the callback text only for
     * this incomplete shape. File locations and session-local scope IDs are not stable inputs.
     */
    private fun unresolvedAliasSource(
        fields: List<KronosProjectionField>,
        lambda: FirAnonymousFunctionExpression,
    ): CharSequence? {
        if (fields.none { it.aliasOccurrence != null && it.type == session.builtinTypes.nullableAnyType.coneType }) return null
        val source = lambda.source ?: lambda.anonymousFunction.source ?: return null
        // The compiler can expose a light tree without PSI. The IDE's Kotlin version
        // exposes a different text accessor, so only the compiler uses the direct API.
        return if (session.lazyDeclarationResolver === FirDummyCompilerLazyDeclarationResolver) {
            source.text
        } else {
            source.projectionCallbackText()
        }
    }

    /**
     * Create a result symbol for materialized rows and a separate context symbol for later clauses.
     * Name both from their visible fields before adding storage details such as cascade keys.
     * The query file owns the classes even when the entity is declared in a dependency.
     */
    private fun createProjectionModel(
        callInfo: CallInfo,
        lambda: FirAnonymousFunctionExpression,
        sourceType: ConeKotlinType,
        fields: List<KronosProjectionField>,
        sourceFields: List<KronosProjectionField>
    ): KronosProjectionModel? {
        val anchor = callInfo.callSite.source ?: lambda.source ?: return null
        val sourceDeclaration = sourceType.toClassSymbol(session)?.fir?.source
        val pendingAlias = unresolvedAliasSource(fields, lambda)
        val resultSuffix = mangleProjectionName(sourceType, fields, pendingAlias)
        val name = Name.identifier("$GeneratedProjectionClassPrefix$resultSuffix")
        // Diagnose a shadowed source name only when it remains visible after exclusions.
        val shadowedSourceNames = shadowedSourceNames(sourceFields, fields)
        val contextFields = mergeContextFields(sourceFields, fields)
        val contextSuffix = mangleProjectionName(sourceType, contextFields, pendingAlias)
        val contextName = Name.identifier("$GeneratedContextClassPrefix$contextSuffix")
        val classId = ClassId(GeneratedProjectionPackageFqName, FqName.topLevel(name), isLocal = false)
        val contextClassId = ClassId(GeneratedProjectionPackageFqName, FqName.topLevel(contextName), isLocal = false)
        val symbol = FirRegularClassSymbol(classId)
        val contextSymbol = FirRegularClassSymbol(contextClassId)
        val storage = ProjectionStorageResolver(session, sourceType)
        return KronosProjectionModel(
            classId = classId,
            name = name,
            symbol = symbol,
            contextClassId = contextClassId,
            contextName = contextName,
            contextSymbol = contextSymbol,
            sourceType = sourceType,
            fields = storage.storage(fields),
            contextFields = storage.storage(contextFields),
            shadowedSourceNames = shadowedSourceNames,
            anchor = anchor,
            sourceDeclaration = sourceDeclaration ?: anchor,
            queryFile = callInfo.containingFile.symbol,
            cascadeKeys = storage.cascadeKeys(fields),
        )
    }

    /** Reusing the original field under its own name does not hide a different source column. */
    private fun shadowedSourceNames(
        sourceFields: List<KronosProjectionField>,
        fields: List<KronosProjectionField>
    ): Set<Name> {
        val sourceNames = sourceFields.mapTo(linkedSetOf()) { it.name }
        return fields.mapNotNullTo(linkedSetOf()) { field ->
            val unchanged = field.isSourceAlias && field.sourceName == field.name
            field.name.takeIf { !unchanged && it in sourceNames }
        }
    }

    /**
     * Keeps receiverless values with the Source type as `SelectClause<Source, Source, Source>`.
     */
    private fun FirStatement.isIdentitySourceProjection(
        sourceType: ConeKotlinType,
        sourceValues: ProjectionSourceValueAccessors
    ): Boolean {
        val item = projectionItems().singleOrNull() ?: return false
        val propertyAccess = item.projectionStatementOrNull() as? FirPropertyAccessExpression ?: return false
        if (propertyAccess.receiverCandidates().isNotEmpty()) return false
        val accessType = propertyAccess.resolvedProjectionAccessType()
        // A captured source needs a known type. Only the row itself can be inferred without one.
        if (accessType != null) return accessType.hasSameClassIdAs(sourceType)
        return propertyAccess.isProjectionSourceValueParameter(sourceValues)
    }

    private fun FirPropertyAccessExpression.receiverCandidates(): List<FirExpression> =
        listOfNotNull(explicitReceiver, dispatchReceiver, extensionReceiver).distinct()

    private fun FirExpression.isImplicitThisReceiver(): Boolean =
        (projectionStatementOrNull() as? FirThisReceiverExpression)?.isImplicit == true

    /**
     * Reads projection fields from a bare property access, collection literal, or vararg call.
     */
    private fun readProjectionFields(
        expression: FirStatement,
        sourceType: ConeKotlinType,
        sourceValues: ProjectionSourceValueAccessors,
        receiverBindings: ProjectionReceiverBindings,
        aliasScopeId: Long,
    ): List<KronosProjectionField> {
        return expression.projectionItems().flatMap {
            it.toProjectionFields(sourceType, sourceValues, receiverBindings, aliasScopeId)
        }
    }

    /**
     * Converts one select item expression into one or more generated projection fields.
     */
    private fun FirStatement.toProjectionFields(
        sourceType: ConeKotlinType,
        sourceValues: ProjectionSourceValueAccessors,
        receiverBindings: ProjectionReceiverBindings,
        aliasScopeId: Long,
    ): List<KronosProjectionField> {
        val statement = projectionStatementOrNull() ?: return emptyList()

        // Selecting a row expands all mapped fields. A member access contributes just one.
        val propertyAccess = statement as? FirPropertyAccessExpression
        if (propertyAccess != null) {
            if (
                propertyAccess.isProjectionSourceValueAccess(
                    sourceType,
                    sourceValues,
                    propertyAccess.coneTypeOrNull
                )
            ) {
                return readSourceFields(sourceType)
            }
            return listOfNotNull(propertyAccess.toPropertyProjectionField(sourceType, receiverBindings))
        }

        val call = statement as? FirFunctionCall
        if (call != null) {
            call.toSourceMinusProjectionFields(sourceType, sourceValues)?.let { return it }
            return listOfNotNull(
                call.toAliasProjectionField(sourceType, receiverBindings, aliasScopeId)
                    ?: call.toAliasCallProjectionField(aliasScopeId)
            )
        }

        return listOfNotNull(statement.toAliasLiteralProjectionField(aliasScopeId))
    }

    /**
     * Match the subtraction against the actual source row and collect its excluded names. Keep the
     * remaining source fields in order so the generated result model matches the SQL projection.
     */
    private fun FirFunctionCall.toSourceMinusProjectionFields(
        sourceType: ConeKotlinType,
        sourceValues: ProjectionSourceValueAccessors
    ): List<KronosProjectionField>? {
        if (calleeReference.name != ProjectionSymbols.excludeColumns) return null
        val sourceFields = readSourceFields(sourceType)
        val sourceFieldNames = sourceFields.mapTo(linkedSetOf()) { it.name.asString() }
        val excludedNames = sourceMinusExcludedProjectionFieldNames(
            sourceType,
            sourceFieldNames,
            sourceValues
        ) { statement -> statement.resolvedConeType() } ?: return null
        return sourceFields.filterNot { it.name.asString() in excludedNames }
    }

    /**
     * Resolve the field against its own receiver before looking at the query's root row.
     * A JOIN binding recovered before FIR resolves the property is authoritative. If it lacks
     * the field, a same-named root property must not silently take its place.
     */
    private fun FirPropertyAccessExpression.toPropertyProjectionField(
        sourceType: ConeKotlinType,
        receiverBindings: ProjectionReceiverBindings,
    ): KronosProjectionField? {
        val rootClassId = sourceType.classId
        val candidates = receiverCandidates()
        val nullExtended = candidates.filterIsInstance<FirPropertyAccessExpression>().any {
            receiverBindings.bindingOf(it)?.nullExtended == true
        }
        val types = candidates.mapNotNull { it.projectionReceiverType(receiverBindings) }
        val recovered = types.firstOrNull { it.recoveredFromBinding }
        val symbol = callable() as? FirPropertySymbol
        val owner = symbol?.callableId?.classId ?: types.firstNotNullOfOrNull { it.type.classId }
        val name = calleeReference.name
        // An explicit receiver takes precedence over an unresolved same-name source property.
        val property = if (recovered != null) {
            resolveSourceProperty(recovered.type, name) ?: return null
        } else {
            types.firstNotNullOfOrNull { resolveSourceProperty(it.type, name) }
                ?: symbol?.projectionProperty(owner)
                ?: rootProperty(sourceType, name, owner, candidates)
        }
        return projectionField(property, owner, rootClassId, nullExtended)
    }

    /**
     * A resolved property supplies declaration metadata. Otherwise the access itself may
     * still have a type, as with captured local values. Keep the SQL outer-join adjustment
     * separate from Kotlin's declared nullability.
     */
    private fun FirPropertyAccessExpression.projectionField(
        property: ResolvedSourceProperty?,
        owner: ClassId?,
        rootClassId: ClassId?,
        nullExtended: Boolean
    ): KronosProjectionField? {
        val type = property?.type ?: resolvedProjectionAccessType() ?: return null
        val ownerClassId = property?.ownerClassId ?: owner
        // Only a direct alias of the root row is exempt from source-name shadowing.
        return KronosProjectionField(
            name = calleeReference.name,
            type = type.withOuterJoinNullability(nullExtended),
            source = property?.source ?: source,
            sourceClassId = ownerClassId,
            isSourceAlias = ownerClassId == rootClassId,
            signature = "property:${ownerClassId ?: rootClassId}:${calleeReference.name.asString()}"
        )
    }

    /**
     * The lambda may still be unresolved here. FirSelectionTransformer verifies the Kotlin to symbol before lowering.
     */
    private fun FirFunctionCall.isAliasCandidate(): Boolean = when (calleeReference.name) {
        SelectAliasFunctionNameIdentifier -> true
        ProjectionSymbols.pairBuilder.callableName -> calleeReference !is FirResolvedNamedReference || isProjectionPair()
        else -> false
    }

    /**
     * Build a projected field with the requested alias while retaining the original field's
     * type and source identity. The alias location supports diagnostics and navigation. The
     * occurrence distinguishes separate aliases written in the same projection scope.
     */
    private fun FirFunctionCall.toAliasProjectionField(
        sourceType: ConeKotlinType,
        receiverBindings: ProjectionReceiverBindings,
        aliasScopeId: Long,
    ): KronosProjectionField? {
        if (!isAliasCandidate()) return null
        val alias = argumentList.arguments.singleOrNull()?.projectionAliasValue() ?: return null
        val sourceField = firstAliasProjectionField(sourceType, receiverBindings) ?: return null
        return sourceField.copy(
            name = Name.identifier(alias),
            source = source ?: sourceField.source,
            sourceName = sourceField.name,
            requestedName = Name.identifier(alias),
            signature = "${sourceField.signature}:alias:$alias",
            aliasOccurrence = aliases.occurrence(aliasScopeId, source),
        )
    }

    /** An unresolved access without an explicit receiver may still name a column on the root row. */
    private fun rootProperty(
        sourceType: ConeKotlinType,
        name: Name,
        owner: ClassId?,
        candidates: List<FirExpression>
    ): ResolvedSourceProperty? {
        if (owner == sourceType.classId || (owner == null && candidates.all { it.isImplicitThisReceiver() })) {
            return resolveSourceProperty(sourceType, name)
        }
        return null
    }

    /**
     * Recover the underlying column for an alias from its resolved receiver. Use the
     * callback's row bindings to keep the source identity and outer-join nullability.
     */
    private fun FirFunctionCall.firstAliasProjectionField(
        sourceType: ConeKotlinType,
        receiverBindings: ProjectionReceiverBindings,
    ): KronosProjectionField? {
        // The value argument is the label itself. A local label must not replace the
        // receiver's SQL type with String when the receiver is a computed expression.
        val receivers = listOfNotNull(explicitReceiver, extensionReceiver, dispatchReceiver)
        for (receiver in receivers) {
            val access = receiver.projectionStatementOrNull() as? FirPropertyAccessExpression
            val field = access?.toPropertyProjectionField(sourceType, receiverBindings)
            if (field != null) return field
        }
        return null
    }

    /**
     * Converts an `alias("alias")` call into a projection field when FIR has erased the call receiver.
     */
    private fun FirFunctionCall.toAliasCallProjectionField(aliasScopeId: Long): KronosProjectionField? {
        if (!isAliasCandidate()) return null
        val alias = argumentList.arguments.singleOrNull()?.projectionAliasValue() ?: return null
        if (!GeneratedProjectionFieldIdentifierRegex.matches(alias)) return null
        // Reuse the same source occurrence when recording the generated declaration.
        val occurrence = aliases.occurrence(aliasScopeId, source)
        val type = aliasValueType()
            ?: aliases.lookup(alias, occurrence)
            ?: session.builtinTypes.nullableAnyType.coneType
        return KronosProjectionField(
            name = Name.identifier(alias),
            type = type,
            source = source,
            sourceName = Name.identifier(alias),
            signature = "alias:$alias",
            aliasOccurrence = occurrence,
        )
    }

    /** A scalar query contributes the selected column's type, not its query wrapper. */
    private fun FirFunctionCall.aliasValueType(): ConeKotlinType? {
        val receiver = (extensionReceiver ?: dispatchReceiver)?.resolvedConeType()
        return (receiver as? ConeClassLikeType)?.scalarSelectProjectionFieldType()
            ?: receiver
            ?: (resolvedConeType() as? ConeClassLikeType)?.scalarSelectProjectionFieldType()
    }

    private fun FirStatement.resolvedConeType(): ConeKotlinType? {
        return when (val statement = projectionStatementOrNull()) {
            is FirPropertyAccessExpression -> statement.resolvedProjectionAccessType()
            is FirExpression -> statement.coneTypeOrNull
            else -> null
        }
    }

    /**
     * Prefer the resolved property access type. If FIR omitted that type for an implicit receiver, use
     * the matching callback binding and mark the distinction for callers.
     */
    private fun FirStatement.projectionReceiverType(
        receiverBindings: ProjectionReceiverBindings
    ): ProjectionReceiverType? {
        val access = projectionStatementOrNull() as? FirPropertyAccessExpression ?: return null
        access.resolvedProjectionAccessType()?.let {
            return ProjectionReceiverType(it, recoveredFromBinding = false)
        }
        if (!access.receiverCandidates().all { it.isImplicitThisReceiver() }) return null
        return receiverBindings.typeOf(access)?.let { type ->
            ProjectionReceiverType(type, recoveredFromBinding = true)
        }
    }

    /**
     * FIR can later expose `alias("alias")` inside a collection literal as only the
     * alias literal, without the original receiver. Record the resolved receiver
     * type while resolving the actual call so the outer projection can still be typed.
     */
    fun recordAliasedExpressionType(callInfo: CallInfo, symbol: FirNamedFunctionSymbol) {
        val alias = callInfo.projectionAlias(symbol) ?: return
        val receiverType = callInfo.explicitReceiver?.coneTypeOrNull ?: return
        val scope = callInfo.containingDeclarations.asReversed()
            .filterIsInstance<FirAnonymousFunction>()
            .firstOrNull()
            ?: return
        // Alias resolution runs after model registration. A Kotlin property still has its
        // declared type at this point, even if its row can be absent in the SQL result.
        val owner = (callInfo.explicitReceiver as? FirPropertyAccessExpression)?.explicitReceiver
        val aliasType = (receiverType as? ConeClassLikeType)?.scalarSelectProjectionFieldType()
            ?: receiverType.withOuterJoinNullability(scope.isNullExtendedOwner(owner))
        val occurrence = aliases.occurrence(aliases.scopeId(scope.symbol), callInfo.callSite.source) ?: return
        aliases.record(alias, occurrence, aliasType)
        KronosProjectionRegistry.refineAliasFieldType(session, alias, occurrence, aliasType)
    }

    /** Keep ordinary Kotlin pairs out of the alias index unless the label is a Kotlin identifier. */
    private fun CallInfo.projectionAlias(symbol: FirNamedFunctionSymbol): String? {
        val id = symbol.callableId
        if (id.callableName != SelectAliasFunctionNameIdentifier && id != ProjectionSymbols.pairBuilder) return null
        return arguments.singleOrNull()?.projectionAliasValue()?.takeIf(GeneratedProjectionFieldIdentifierRegex::matches)
    }

    private fun ConeKotlinType.withOuterJoinNullability(optional: Boolean): ConeKotlinType =
        if (optional && this is ConeClassLikeType && !isMarkedNullable) {
            lookupTag.constructClassType(typeArguments, true, attributes)
        } else this

    private fun FirAnonymousFunction.isNullExtendedOwner(owner: FirExpression?): Boolean {
        val rows = joinRows ?: return false
        val symbol = (owner as? FirPropertyAccessExpression)?.callable() as? FirValueParameterSymbol ?: return false
        return rows.sources.indexOf(symbol) in rows.optional ||
            (0 in rows.optional && valueParameters.singleOrNull()?.symbol == symbol)
    }

    /**
     * Converts a resolved alias literal from `alias()` into a projection field when FIR loses the receiver call.
     */
    private fun FirStatement.toAliasLiteralProjectionField(aliasScopeId: Long): KronosProjectionField? {
        val alias = stringLiteralValue() ?: return null
        if (!GeneratedProjectionFieldIdentifierRegex.matches(alias)) return null
        // An earlier resolution of the receiver may already have recorded its type.
        // Use it before naming the class, even when only the literal survives in FIR.
        val occurrence = aliases.occurrence(aliasScopeId, source)
        return KronosProjectionField(
            name = Name.identifier(alias),
            type = aliases.lookup(alias, occurrence) ?: session.builtinTypes.nullableAnyType.coneType,
            source = source,
            sourceName = Name.identifier(alias),
            signature = "aliasLiteral:$alias",
            aliasOccurrence = occurrence,
        )
    }

    /**
     * Resolves the original DTO property type from the source receiver.
     */
    private fun resolveSourceProperty(sourceType: ConeKotlinType, name: Name): ResolvedSourceProperty? {
        val classSymbol = sourceType.toClassSymbol(session) ?: return null
        val scope = session.declaredMemberScope(classSymbol.fir, memberRequiredPhase = FirResolvePhase.STATUS)
        var result: ResolvedSourceProperty? = null
        scope.processPropertiesByName(name) { propertySymbol: FirVariableSymbol<*> ->
            propertySymbol.projectionProperty(classSymbol.classId)?.let { result = it }
        }
        return result
    }

    /** Use the declaration as a navigation anchor only once FIR can also supply its type. */
    private fun FirVariableSymbol<*>.projectionProperty(owner: ClassId?): ResolvedSourceProperty? {
        val type = (fir.returnTypeRef as? FirResolvedTypeRef)?.coneType ?: return null
        return ResolvedSourceProperty(owner, type, fir.source)
    }

    private data class ResolvedSourceProperty(
        val ownerClassId: ClassId?,
        val type: ConeKotlinType,
        val source: KtSourceElement?,
    )

    private data class ProjectionReceiverType(
        val type: ConeKotlinType,
        val recoveredFromBinding: Boolean,
    )

    /**
     * Builds the post-select Context shape: all source properties plus selected projection fields.
     */
    private fun mergeContextFields(
        sourceFields: List<KronosProjectionField>,
        selectedFields: List<KronosProjectionField>
    ): List<KronosProjectionField> {
        val result = linkedMapOf<Name, KronosProjectionField>()
        sourceFields.forEach { field -> result[field.name] = field }
        selectedFields.forEach { field -> result[field.name] = field }
        return result.values.toList()
    }

    /**
     * Applies all top-level source-minus exclusions before selected fields are merged into Context.
     */
    private fun effectiveSourceFields(
        expression: FirStatement,
        sourceType: ConeKotlinType,
        sourceValues: ProjectionSourceValueAccessors
    ): List<KronosProjectionField> {
        val sourceFields = readSourceFields(sourceType)
        val sourceNames = sourceFields.mapTo(linkedSetOf()) { it.name.asString() }
        val excluded = expression.projectionItems().asSequence()
            .mapNotNull { it.projectionStatementOrNull() as? FirFunctionCall }
            .filter { it.calleeReference.name == ProjectionSymbols.excludeColumns }
            .flatMap { minus ->
                minus.sourceMinusExcludedProjectionFieldNames(
                    sourceType,
                    sourceNames,
                    sourceValues
                ) { statement -> statement.resolvedConeType() }?.asSequence().orEmpty()
            }
            .toSet()
        return sourceFields.filterNot { it.name.asString() in excluded }
    }

    /**
     * Reads source KPojo properties as Context fields so post-select clauses can still filter source columns.
     */
    private fun readSourceFields(sourceType: ConeKotlinType): List<KronosProjectionField> {
        val classSymbol = sourceType.toClassSymbol(session) ?: return emptyList()
        val fields = mutableListOf<KronosProjectionField>()
        classSymbol.processAllDeclarations(session, FirResolvePhase.STATUS) { symbol ->
            val property = (symbol as? FirPropertySymbol)?.fir ?: return@processAllDeclarations
            if (!property.isKronosColumn(session)) return@processAllDeclarations
            val name = property.name
            val type = (property.returnTypeRef as? FirResolvedTypeRef)?.coneType ?: return@processAllDeclarations
            fields += KronosProjectionField(
                name = name,
                type = type,
                source = property.source,
                sourceName = name,
                sourceClassId = classSymbol.classId,
                isSourceAlias = true,
                // This signature already distinguishes source entries from explicit projections
                // (property:owner:name). Keep that distinction when materializing the context.
                sourceMember = true,
                signature = "property:${name.asString()}"
            )
        }
        return fields
    }

    /**
     * If the alias receiver is a SelectClause, use its generated Selected type. For scalar
     * subqueries the Selected projection must contain exactly one field, so that field is
     * the alias type used by later Context clauses.
     */
    private fun ConeClassLikeType.scalarSelectProjectionFieldType(): ConeKotlinType? {
        val selectedType = selectedTypeArgumentOrNull(selectFromIndex = 1) as? ConeClassLikeType ?: return null
        val model = KronosProjectionRegistry.find(session, selectedType.lookupTag.classId)
        return model?.fields?.singleOrNull()?.type
    }
}
