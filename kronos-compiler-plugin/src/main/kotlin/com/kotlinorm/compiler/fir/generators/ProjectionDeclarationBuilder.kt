@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")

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

import com.kotlinorm.compiler.fir.ide.ProjectionMemberSources
import com.kotlinorm.compiler.fir.ide.generatedClassSource
import com.kotlinorm.compiler.fir.ide.generatedMemberSources
import com.kotlinorm.compiler.fir.projection.KronosProjectionField
import com.kotlinorm.compiler.fir.projection.KronosProjectionGeneratedDeclarationKey
import com.kotlinorm.compiler.fir.projection.KronosProjectionGeneratedMembers
import com.kotlinorm.compiler.fir.projection.KronosProjectionModel
import com.kotlinorm.compiler.fir.projection.KronosProjectionRegistry
import com.kotlinorm.compiler.fir.projection.ProjectionStorageProperty
import com.kotlinorm.compiler.fir.projection.fieldsFor
import com.kotlinorm.compiler.fir.projection.nameFor
import com.kotlinorm.compiler.fir.utils.KronosCallableStatus
import com.kotlinorm.compiler.fir.utils.KronosClassStatus
import com.kotlinorm.compiler.utils.GeneratedProjectionPackageFqName
import com.kotlinorm.compiler.utils.KPojoClassId
import com.kotlinorm.compiler.utils.SerializeAnnotationClassId
import org.jetbrains.kotlin.KtSourceElement
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.descriptors.EffectiveVisibility
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.descriptors.Visibilities
import org.jetbrains.kotlin.fir.FirImplementationDetail
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.containingClassForStaticMemberAttr
import org.jetbrains.kotlin.fir.correspondingProperty
import org.jetbrains.kotlin.fir.declarations.FirDeclarationOrigin
import org.jetbrains.kotlin.fir.declarations.FirResolvePhase
import org.jetbrains.kotlin.fir.declarations.FirValueParameter
import org.jetbrains.kotlin.fir.declarations.FirValueParameterKind
import org.jetbrains.kotlin.fir.declarations.builder.FirPropertyBuilder
import org.jetbrains.kotlin.fir.declarations.builder.buildPrimaryConstructor
import org.jetbrains.kotlin.fir.declarations.builder.buildProperty
import org.jetbrains.kotlin.fir.declarations.builder.buildRegularClass
import org.jetbrains.kotlin.fir.declarations.builder.buildValueParameter
import org.jetbrains.kotlin.fir.declarations.impl.FirDefaultPropertyBackingField
import org.jetbrains.kotlin.fir.declarations.impl.FirDefaultPropertyGetter
import org.jetbrains.kotlin.fir.declarations.impl.FirDefaultPropertySetter
import org.jetbrains.kotlin.fir.expressions.builder.buildAnnotation
import org.jetbrains.kotlin.fir.expressions.builder.buildAnnotationArgumentMapping
import org.jetbrains.kotlin.fir.expressions.builder.buildLiteralExpression
import org.jetbrains.kotlin.fir.expressions.builder.buildPropertyAccessExpression
import org.jetbrains.kotlin.fir.extensions.ExperimentalTopLevelDeclarationsGenerationApi
import org.jetbrains.kotlin.fir.moduleData
import org.jetbrains.kotlin.fir.references.builder.buildPropertyFromParameterResolvedNamedReference
import org.jetbrains.kotlin.fir.scopes.FirKotlinScopeProvider
import org.jetbrains.kotlin.fir.symbols.impl.ConeClassLikeLookupTagWithFixedSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirConstructorSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirRegularClassSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirRegularPropertySymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirValueParameterSymbol
import org.jetbrains.kotlin.fir.types.constructClassLikeType
import org.jetbrains.kotlin.fir.types.ConeAttributes
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.isMarkedNullable
import org.jetbrains.kotlin.fir.types.builder.buildResolvedTypeRef
import org.jetbrains.kotlin.fir.types.constructClassType
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.types.ConstantValueKind

/**
 * Input: a resolved projection model and its fixed FIR symbol.
 * Output: a class declaration, constructor and properties. Hidden cascade keys have storage
 * but never become constructor arguments, destructuring components or SELECT columns.
 */
@OptIn(FirImplementationDetail::class, ExperimentalTopLevelDeclarationsGenerationApi::class)
internal object ProjectionDeclarationBuilder {
    /**
     * Build the class shell for a refined query result or its clause context.
     * The model already contains the resolved field types and source anchors, so
     * the shell starts at body resolution and shares the fixed symbol held by refinement.
     * The KPojo supertype exposes the common entity operations during lookup.
     */
    fun buildProjectionClass(
        session: FirSession,
        symbol: FirRegularClassSymbol,
        model: KronosProjectionModel,
        classId: ClassId
    ) = buildRegularClass {
        source = model.generatedClassSource(session, classId)
        resolvePhase = FirResolvePhase.BODY_RESOLVE
        moduleData = session.moduleData
        origin = projectionOrigin()
        scopeProvider = FirKotlinScopeProvider()
        status = KronosClassStatus(Visibilities.Public, Modality.FINAL, EffectiveVisibility.Public).apply {
            isData = true
        }
        classKind = ClassKind.CLASS
        name = model.nameFor(classId)
        // Reuse the symbol returned by call refinement so type and declaration identity agree.
        this.symbol = symbol
        superTypeRefs += buildResolvedTypeRef {
            coneType = KPojoClassId.constructClassLikeType(emptyArray(), false)
        }
    }

    /**
     * Build the constructor and properties that share this projection's model.
     * For a reselect, trace aliases through the upstream projection to the original
     * table so later consumers can recover the physical field and its storage rules.
     * Hidden storage gets a property without a constructor parameter or public member.
     */
    fun buildMembers(
        session: FirSession,
        classSymbol: FirRegularClassSymbol,
        model: KronosProjectionModel,
    ): KronosProjectionGeneratedMembers {
        // The constructor and properties must navigate to the same generated declaration.
        val sources = model.generatedMemberSources(session, classSymbol.classId)
        val primaryConstructor = buildProjectionPrimaryConstructor(session, classSymbol, model, sources)
        val parameters = primaryConstructor.valueParameters.associateBy { it.name }
        // A reselect inherits its original table even if a caller reads its result before
        // the upstream select is visited by the backend.
        val sourceId = (model.sourceType as? ConeClassLikeType)?.lookupTag?.classId
        val upstream = sourceId?.let { KronosProjectionRegistry.generatedMembers(session, it) }
        val tableId = upstream?.tableId ?: sourceId
        // A derived table exposes upstream output labels, even when the original entity
        // maps the corresponding Kotlin property to a different physical column.
        val baseContext = classSymbol.classId == model.contextClassId && upstream == null &&
            sourceId != null && sourceId.packageFqName != GeneratedProjectionPackageFqName
        // Cascade keys have real storage, but must never participate in source lookup,
        // constructor arguments, destructuring, or SQL projection arity.
        val storage = model.storageFields(classSymbol.classId).map { field ->
            val parameter = parameters[field.name]
            val property = buildProjectionProperty(
                session, classSymbol, field, parameter, sources.fields[field.name]
            )
            val sourceName = when {
                !field.isSourceAlias -> null
                upstream == null -> field.sourceName
                else -> upstream.storageByName[field.sourceName]?.sourceName
            }
            ProjectionStorageProperty(property, sourceName, sourceColumn = baseContext && field.sourceMember)
        }
        return KronosProjectionGeneratedMembers(primaryConstructor, storage, sourceId, tableId, model.queryFile)
    }

    /**
     * Describe the visible constructor parameters for Kotlin callers. Only nullable parameters
     * have defaults. The factory's empty allocation is a separate backend constructor.
     */
    private fun buildProjectionPrimaryConstructor(
        session: FirSession,
        classSymbol: FirRegularClassSymbol,
        model: KronosProjectionModel,
        sources: ProjectionMemberSources
    ) = buildPrimaryConstructor {
        source = sources.constructorSource
        resolvePhase = FirResolvePhase.BODY_RESOLVE
        moduleData = session.moduleData
        origin = projectionOrigin()
        status = projectionStatus()
        isLocal = false
        returnTypeRef = buildResolvedTypeRef {
            coneType = ConeClassLikeLookupTagWithFixedSymbol(classSymbol.classId, classSymbol)
                .constructClassType(emptyArray(), false, ConeAttributes.Empty)
        }
        symbol = FirConstructorSymbol(classSymbol.classId)
        // Hidden relation keys have storage but no public constructor parameter.
        valueParameters += model.fieldsFor(classSymbol.classId).map { field ->
            buildProjectionConstructorParameter(
                session, symbol, field, sources.fields[field.name]
            )
        }
    }.apply {
        containingClassForStaticMemberAttr = ConeClassLikeLookupTagWithFixedSymbol(classSymbol.classId, classSymbol)
    }

    /**
     * Builds one constructor parameter for the generated data class.
     * Nullable fields may use a null default. Non-null fields must keep a required
     * constructor argument so FIR does not publish an invalid null default.
     */
    private fun buildProjectionConstructorParameter(
        session: FirSession,
        constructorSymbol: FirConstructorSymbol,
        field: KronosProjectionField,
        fallbackSource: KtSourceElement?,
    ) = buildValueParameter {
        source = fallbackSource
        resolvePhase = FirResolvePhase.BODY_RESOLVE
        moduleData = session.moduleData
        origin = projectionOrigin()
        returnTypeRef = buildResolvedTypeRef { coneType = field.type }
        this.name = field.name
        this.symbol = FirValueParameterSymbol()
        containingDeclarationSymbol = constructorSymbol
        valueParameterKind = FirValueParameterKind.Regular
        // Kotlin types a null default as Nothing?, independently of the parameter type.
        defaultValue = if ((field.type as? ConeClassLikeType)?.isMarkedNullable == true) {
            buildLiteralExpression(
                source = null,
                kind = ConstantValueKind.Null,
                value = null,
                setType = true
            ).apply {
                replaceConeTypeOrNull(session.builtinTypes.nullableNothingType.coneType)
            }
        } else {
            null
        }
    }

    /**
     * Create a mutable property linked to its constructor parameter when visible. Carry the
     * serialization marker on the property itself so FIR consumers of a reselected alias
     * and the backend see the same storage contract, including for hidden cascade keys.
     */
    private fun buildProjectionProperty(
        session: FirSession,
        classSymbol: FirRegularClassSymbol,
        field: KronosProjectionField,
        constructorParameter: FirValueParameter?,
        declarationSource: KtSourceElement?,
    ) = buildProperty {
        source = declarationSource
        resolvePhase = FirResolvePhase.BODY_RESOLVE
        moduleData = session.moduleData
        origin = projectionOrigin()
        this.isLocal = false
        // Hydration-only cascade keys must remain private in published binary metadata too.
        status = projectionStatus(hidden = constructorParameter == null)
        this.dispatchReceiverType = ConeClassLikeLookupTagWithFixedSymbol(classSymbol.classId, classSymbol)
            .constructClassType(emptyArray(), false, ConeAttributes.Empty)
        this.name = field.name
        this.symbol = FirRegularPropertySymbol(CallableId(classSymbol.classId, field.name))
        returnTypeRef = buildResolvedTypeRef { coneType = field.type }
        // This marker has no arguments. Its resolved class ID survives projection renaming.
        if (field.serialized) {
            annotations += buildAnnotation {
                annotationTypeRef = buildResolvedTypeRef {
                    coneType = SerializeAnnotationClassId.constructClassLikeType(emptyArray(), false)
                }
                argumentMapping = buildAnnotationArgumentMapping {}
            }
        }
        initializer = if (constructorParameter != null) {
            buildPropertyAccessExpression {
                source = null
                coneTypeOrNull = field.type
                calleeReference = buildPropertyFromParameterResolvedNamedReference {
                    source = null
                    this.name = field.name
                    resolvedSymbol = constructorParameter.symbol
                }
            }
        } else {
            null
        }
        installProjectionStorage()
    }.apply {
        if (constructorParameter != null) {
            constructorParameter.correspondingProperty = this
        }
    }

    /**
     * Give projected aliases the same default accessors as a Kotlin var. The caller supplies
     * the fixed receiver symbol and navigation source, which a class-ID lookup cannot recover
     * for projections discovered during body resolution. Hidden cascade keys also need storage.
     */
    private fun FirPropertyBuilder.installProjectionStorage() {
        isVar = true
        // All three declarations must point at this property, even for aliases with identical types.
        backingField = FirDefaultPropertyBackingField(
            moduleData, origin, source, mutableListOf(), returnTypeRef, isVar, symbol, status, FirResolvePhase.BODY_RESOLVE
        )
        getter = FirDefaultPropertyGetter(
            source, moduleData, origin, returnTypeRef, symbol, status, resolvePhase = FirResolvePhase.BODY_RESOLVE
        )
        setter = FirDefaultPropertySetter(
            source, moduleData, origin, returnTypeRef, symbol, status, resolvePhase = FirResolvePhase.BODY_RESOLVE
        )
    }

    /**
     * Marks projection declarations as compiler-plugin generated.
     */
    private fun projectionOrigin(): FirDeclarationOrigin =
        FirDeclarationOrigin.Plugin(KronosProjectionGeneratedDeclarationKey)

    /**
     * Only cascade keys without a constructor parameter are private to the projection.
     */
    private fun projectionStatus(hidden: Boolean = false): KronosCallableStatus {
        return KronosCallableStatus(
            if (hidden) Visibilities.Private else Visibilities.Public,
            Modality.FINAL,
            if (hidden) EffectiveVisibility.PrivateInClass else EffectiveVisibility.Public
        )
    }
}
