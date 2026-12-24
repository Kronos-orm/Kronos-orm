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

package com.kotlinorm.compiler.fir.entity

import com.kotlinorm.compiler.fir.generators.DirectQueryTaskDescriptorChecker
import com.kotlinorm.compiler.fir.generators.generateEntityImplementations
import com.kotlinorm.compiler.fir.resolvers.builtInNamingEntry
import com.kotlinorm.compiler.fir.resolvers.captureEntityFactory
import com.kotlinorm.compiler.fir.resolvers.captureEnumVisibility
import com.kotlinorm.compiler.fir.resolvers.captureEntityMapping
import com.kotlinorm.compiler.fir.resolvers.captureEntityTable
import com.kotlinorm.compiler.fir.resolvers.captureTableComment
import com.kotlinorm.compiler.fir.resolvers.entityMapping
import com.kotlinorm.compiler.fir.resolvers.isAccessibleFromGeneratedProvider
import com.kotlinorm.compiler.fir.resolvers.isGeneratedProviderKPojoCandidate
import com.kotlinorm.compiler.fir.resolvers.namingStrategyArgument
import com.kotlinorm.compiler.fir.resolvers.namingStrategyClass
import com.kotlinorm.compiler.fir.resolvers.requiresGeneratedKPojoFactory
import com.kotlinorm.compiler.fir.utils.callable
import com.kotlinorm.compiler.fir.utils.isKPojoClass
import com.kotlinorm.compiler.model.MappingAction
import com.kotlinorm.compiler.utils.CascadeAnnotationClassId
import com.kotlinorm.compiler.utils.EntityNamingSymbols
import com.kotlinorm.compiler.utils.isTypedResultCall
import com.kotlinorm.compiler.utils.mayBeTypedResultCall
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.diagnostics.DiagnosticReporter
import org.jetbrains.kotlin.diagnostics.reportOn
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.analysis.checkers.MppCheckerKind
import org.jetbrains.kotlin.fir.analysis.checkers.context.CheckerContext
import org.jetbrains.kotlin.fir.analysis.checkers.declaration.DeclarationCheckers
import org.jetbrains.kotlin.fir.analysis.checkers.declaration.FirDeclarationChecker
import org.jetbrains.kotlin.fir.analysis.checkers.declaration.FirPropertyChecker
import org.jetbrains.kotlin.fir.analysis.checkers.declaration.FirRegularClassChecker
import org.jetbrains.kotlin.fir.analysis.checkers.expression.ExpressionCheckers
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirFunctionCallChecker
import org.jetbrains.kotlin.fir.analysis.extensions.FirAdditionalCheckersExtension
import org.jetbrains.kotlin.fir.declarations.FirAnonymousObject
import org.jetbrains.kotlin.fir.declarations.FirClass
import org.jetbrains.kotlin.fir.declarations.FirProperty
import org.jetbrains.kotlin.fir.declarations.FirRegularClass
import org.jetbrains.kotlin.fir.declarations.getAnnotationByClassId
import org.jetbrains.kotlin.fir.declarations.hasAnnotation
import org.jetbrains.kotlin.fir.expressions.FirAnnotation
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.resolve.toClassSymbol
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.fir.types.ConeKotlinTypeProjection
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef
import org.jetbrains.kotlin.fir.types.resolvedType

/**
 * Registers declaration diagnostics for unsupported KPojo shapes.
 */
class KronosKPojoCheckersExtension(session: FirSession) : FirAdditionalCheckersExtension(session) {
    override val declarationCheckers: DeclarationCheckers = object : DeclarationCheckers() {
        override val regularClassCheckers: Set<FirRegularClassChecker> = setOf(
            KronosEntityMetadataChecker,
            KronosInaccessibleKPojoFactoryChecker,
        )
        override val anonymousObjectCheckers: Set<FirDeclarationChecker<FirAnonymousObject>> =
            setOf(KronosAnonymousEntityChecker)
        override val propertyCheckers: Set<FirPropertyChecker> = setOf(KronosEntityPropertyChecker)
    }

    override val expressionCheckers: ExpressionCheckers = object : ExpressionCheckers() {
        override val functionCallCheckers: Set<FirFunctionCallChecker> = setOf(
            KronosTypedResultEnumMetadataChecker,
            DirectQueryTaskDescriptorChecker
        )
    }
}

/** Object expressions own entity metadata but never register a named construction factory. */
private object KronosAnonymousEntityChecker : FirDeclarationChecker<FirAnonymousObject>(MppCheckerKind.Common) {
    context(context: CheckerContext, reporter: DiagnosticReporter)
    override fun check(declaration: FirAnonymousObject) {
        if (!declaration.isKPojoClass(context.session)) return
        declaration.getAnnotationByClassId(EntityNamingSymbols.table, context.session)?.checkNamingArguments()
        declaration.captureTableComment(context.session, context.containingFileSymbol)
        declaration.captureEntityTable(context.session)
        declaration.generateEntityImplementations(context.session)
    }
}

private object KronosEntityMetadataChecker : FirRegularClassChecker(MppCheckerKind.Common) {
    /**
     * Record source visibility and mapping annotations before the platform provider
     * sees lowered declarations. Only concrete entity contracts need a factory check.
     */
    context(context: CheckerContext, reporter: DiagnosticReporter)
    override fun check(declaration: FirRegularClass) {
        // Enum declarations contribute a reader even when only another module queries them.
        if (declaration.classKind == ClassKind.ENUM_CLASS) declaration.captureEnumVisibility(context.session)
        if (!declaration.isKPojoClass(context.session)) return
        declaration.getAnnotationByClassId(EntityNamingSymbols.table, context.session)?.checkNamingArguments()
        declaration.captureTableComment(context.session, context.containingFileSymbol)
        declaration.captureEntityTable(context.session)
        declaration.captureEntityFactory(context.session)
        // Class diagnostics run after source bodies have been resolved in batch compilation.
        // Complete generated members only after the table and factory facts are available.
        if (declaration.typeParameters.isEmpty()) {
            declaration.generateEntityImplementations(context.session)
            return
        }
        reporter.reportOn(declaration.source, KronosKPojoDiagnostics.GENERIC_KPOJO_NOT_SUPPORTED)
    }
}

/**
 * Validate one table or column independently. For example, a column can override
 * an entity convention, but `@Column(naming = Naming.NONE, namingWith = Custom::class)`
 * selects two strategies for the same name. Both explicit defaults mean "unspecified".
 * Kotlin checks the KClass bound. This checker adds the singleton requirement and
 * highlights the class literal without including its named argument label.
 */
context(context: CheckerContext, reporter: DiagnosticReporter)
private fun FirAnnotation.checkNamingArguments() {
    // Unresolved literals already have a Kotlin diagnostic while the user is typing.
    val strategy = namingStrategyClass(context.session) ?: return
    if (strategy.classId == EntityNamingSymbols.contract) return
    val target = namingStrategyArgument()?.source ?: source
    if (strategy.classKind != ClassKind.OBJECT) {
        reporter.reportOn(target, KronosKPojoDiagnostics.NAMING_STRATEGY_MUST_BE_OBJECT)
        return
    }
    // INHERIT lets the explicit custom object take precedence. NONE is a real choice.
    val builtIn = builtInNamingEntry() ?: return
    if (builtIn != EntityNamingSymbols.inherit) {
        reporter.reportOn(target, KronosKPojoDiagnostics.CONFLICTING_NAMING_STRATEGIES)
    }
}

/**
 * Rejects KPojo declarations whose otherwise eligible generated factory would
 * be silently omitted because the module-level provider cannot reference them.
 */
private object KronosInaccessibleKPojoFactoryChecker : FirRegularClassChecker(MppCheckerKind.Common) {
    context(context: CheckerContext, reporter: DiagnosticReporter)
    override fun check(declaration: FirRegularClass) {
        if (!declaration.requiresGeneratedKPojoFactory(context.session)) return
        if (declaration.isAccessibleFromGeneratedProvider(context.session)) return
        reporter.reportOn(declaration.source, KronosKPojoDiagnostics.INACCESSIBLE_KPOJO_FACTORY)
    }
}

@OptIn(SymbolInternals::class)
private object KronosEntityPropertyChecker : FirPropertyChecker(MppCheckerKind.Common) {
    /**
     * Check the column naming arguments before deciding whether an enum reader can be generated.
     * Classify the owning KPojo first, then check the enum's visibility from the
     * module provider. Serialized, cascaded and fully ignored properties use other paths.
     */
    context(context: CheckerContext, reporter: DiagnosticReporter)
    override fun check(declaration: FirProperty) {
        val owner = declaration.dispatchReceiverType
            ?.toClassSymbol(context.session)
            ?.fir as? FirClass
            ?: return
        if (!owner.isKPojoClass(context.session)) return
        declaration.getAnnotationByClassId(EntityNamingSymbols.column, context.session)?.checkNamingArguments()
        // Anonymous objects can own named columns but do not have a generated registration provider.
        if (owner !is FirRegularClass) return
        // Other metadata consumers also need the resolved mapping for non-enum fields.
        declaration.captureEntityMapping(context.session)
        if (declaration.requiresInaccessibleEnum(owner, context.session)) {
            reporter.reportOn(declaration.source, KronosKPojoDiagnostics.INACCESSIBLE_ENUM_METADATA)
        }
    }

    /** Only a provider that must register a scalar enum can violate that enum's visibility. */
    private fun FirProperty.requiresInaccessibleEnum(owner: FirRegularClass, session: FirSession): Boolean {
        if (!requiresScalarEnumMetadata(session)) return false
        if (!owner.isGeneratedProviderKPojoCandidate(session)) return false
        val type = (returnTypeRef as? FirResolvedTypeRef)?.coneType as? ConeClassLikeType ?: return false
        val enumClass = type.toClassSymbol(session)?.fir as? FirRegularClass ?: return false
        return enumClass.classKind == ClassKind.ENUM_CLASS && !enumClass.isAccessibleFromGeneratedProvider(session)
    }
}

private object KronosTypedResultEnumMetadataChecker : FirFunctionCallChecker(MppCheckerKind.Common) {
    /**
     * For example, `query<List<Status>>()` needs a reader for the enum inside the list.
     * Inspect only the recognized Core terminals, then walk the resolved result's
     * concrete type arguments to detect a reader the module provider could not access.
     */
    context(context: CheckerContext, reporter: DiagnosticReporter)
    override fun check(expression: FirFunctionCall) {
        // Only the Core query terminals require a generated enum reader.
        val id = expression.callable()?.callableId ?: return
        if (!id.callableName.mayBeTypedResultCall() || !id.asSingleFqName().isTypedResultCall()) return
        val resultType = runCatching { expression.resolvedType }.getOrNull() ?: return
        val enumClasses = linkedSetOf<FirRegularClass>()
        resultType.collectConcreteEnumLeaves(context.session, enumClasses)
        val hasInaccessibleEnum = enumClasses.any { enumClass ->
            !enumClass.isAccessibleFromGeneratedProvider(context.session)
        }
        if (!hasInaccessibleEnum) return
        reporter.reportOn(expression.source, KronosKPojoDiagnostics.INACCESSIBLE_ENUM_METADATA)
    }
}

/** Only scalar enum columns need a generated reader. Serialized values use their codec. */
private fun FirProperty.requiresScalarEnumMetadata(session: FirSession): Boolean =
    entityMapping?.serialized != true &&
        !hasAnnotation(CascadeAnnotationClassId, session) &&
        entityMapping?.ignores(MappingAction.ALL) != true

/**
 * Collect enum classes from the result and its concrete nested type arguments.
 * A star projection or type parameter does not identify a class the generated
 * provider can register. A set ensures repeated uses of the same enum are checked once.
 */
@OptIn(SymbolInternals::class)
private fun ConeKotlinType.collectConcreteEnumLeaves(
    session: FirSession,
    target: MutableSet<FirRegularClass>,
) {
    val classLikeType = this as? ConeClassLikeType ?: return
    (classLikeType.toClassSymbol(session)?.fir as? FirRegularClass)
        ?.takeIf { it.classKind == ClassKind.ENUM_CLASS }
        ?.let(target::add)
    classLikeType.typeArguments
        .filterIsInstance<ConeKotlinTypeProjection>()
        .forEach { projection -> projection.type.collectConcreteEnumLeaves(session, target) }
}
