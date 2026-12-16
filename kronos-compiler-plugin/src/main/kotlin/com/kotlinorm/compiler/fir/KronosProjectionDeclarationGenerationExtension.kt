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

package com.kotlinorm.compiler.fir

import com.kotlinorm.compiler.fir.ide.generatedNavigationFile
import com.kotlinorm.compiler.fir.ide.hasProjectionNavigationHost
import com.kotlinorm.compiler.utils.GeneratedProjectionPackageFqName
import com.kotlinorm.compiler.utils.KPojoClassId
import org.jetbrains.kotlin.GeneratedDeclarationKey
import org.jetbrains.kotlin.KtSourceElement
import org.jetbrains.kotlin.KtFakeSourceElementKind
import org.jetbrains.kotlin.KtPsiSourceElement
import org.jetbrains.kotlin.KtRealPsiSourceElement
import org.jetbrains.kotlin.fakeElement
import org.jetbrains.kotlin.descriptors.EffectiveVisibility
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.descriptors.Visibilities
import org.jetbrains.kotlin.fir.containingClassForStaticMemberAttr
import org.jetbrains.kotlin.fir.correspondingProperty
import org.jetbrains.kotlin.fir.FirImplementationDetail
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.moduleData
import org.jetbrains.kotlin.fir.ownerGenerator
import org.jetbrains.kotlin.fir.declarations.FirConstructor
import org.jetbrains.kotlin.fir.declarations.FirDeclarationOrigin
import org.jetbrains.kotlin.fir.declarations.FirProperty
import org.jetbrains.kotlin.fir.declarations.FirResolvePhase
import org.jetbrains.kotlin.fir.declarations.FirValueParameter
import org.jetbrains.kotlin.fir.declarations.FirValueParameterKind
import org.jetbrains.kotlin.fir.declarations.builder.buildPrimaryConstructor
import org.jetbrains.kotlin.fir.declarations.builder.buildProperty
import org.jetbrains.kotlin.fir.declarations.builder.buildRegularClass
import org.jetbrains.kotlin.fir.declarations.builder.buildValueParameter
import org.jetbrains.kotlin.fir.declarations.impl.FirResolvedDeclarationStatusImpl
import org.jetbrains.kotlin.fir.expressions.builder.buildLiteralExpression
import org.jetbrains.kotlin.fir.expressions.builder.buildPropertyAccessExpression
import org.jetbrains.kotlin.fir.extensions.ExperimentalTopLevelDeclarationsGenerationApi
import org.jetbrains.kotlin.fir.extensions.FirDeclarationGenerationExtension
import org.jetbrains.kotlin.fir.extensions.MemberGenerationContext
import org.jetbrains.kotlin.fir.references.builder.buildPropertyFromParameterResolvedNamedReference
import org.jetbrains.kotlin.fir.scopes.FirKotlinScopeProvider
import org.jetbrains.kotlin.fir.renderer.ConeTypeRendererForReadability
import org.jetbrains.kotlin.fir.renderer.ConeFullyQualifiedIdRenderer
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.fir.symbols.impl.FirClassSymbol
import org.jetbrains.kotlin.fir.symbols.impl.ConeClassLikeLookupTagImpl
import org.jetbrains.kotlin.fir.symbols.impl.ConeClassLikeLookupTagWithFixedSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirClassLikeSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirPropertySymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirRegularClassSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirRegularPropertySymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirConstructorSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirValueParameterSymbol
import org.jetbrains.kotlin.fir.types.ConeAttributes
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.fir.types.ConeTypeProjection
import org.jetbrains.kotlin.fir.types.builder.buildResolvedTypeRef
import org.jetbrains.kotlin.fir.types.impl.ConeClassLikeTypeImpl
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.SpecialNames
import org.jetbrains.kotlin.types.ConstantValueKind

/**
 * Generates FIR declarations for compiler-created select projection classes.
 */
@OptIn(FirImplementationDetail::class, ExperimentalTopLevelDeclarationsGenerationApi::class)
class KronosProjectionDeclarationGenerationExtension(
    session: FirSession
) : FirDeclarationGenerationExtension(session) {
    init {
        KronosProjectionRegistry.registerDeclarationGenerator(session, this)
    }

    /**
     * Projection classes are created on demand from the call-refinement registry.
     */
    override fun getTopLevelClassIds(): Set<ClassId> =
        KronosProjectionRegistry.allTopLevelClassIds(session)

    /**
     * Makes the generated projection package visible to top-level class lookup and backend output.
     */
    override fun hasPackage(packageFqName: FqName): Boolean =
        packageFqName == GeneratedProjectionPackageFqName || super.hasPackage(packageFqName)

    /**
     * Resolves a generated top-level projection class from registry state.
     */
    override fun generateTopLevelClassLikeDeclaration(classId: ClassId): FirClassLikeSymbol<*>? {
        val model = KronosProjectionRegistry.find(session, classId) ?: return null
        val symbol = model.symbolFor(classId)
        if (symbol.isBound) return symbol
        val fir = buildProjectionClass(session, symbol, model, classId)
        fir.ownerGenerator = this
        symbol.bind(fir)
        return symbol
    }

    /**
     * Exposes generated projection field names to FIR member scope lookup.
     */
    override fun getCallableNamesForClass(
        classSymbol: FirClassSymbol<*>,
        context: MemberGenerationContext
    ): Set<Name> {
        val model = KronosProjectionRegistry.find(session, classSymbol.classId) ?: return emptySet()
        return model.fieldsFor(classSymbol.classId).mapTo(mutableSetOf(SpecialNames.INIT)) { it.name }
    }

    /**
     * Generates projection field symbols when FIR asks for members of the synthetic class.
     */
    override fun generateProperties(
        callableId: CallableId,
        context: MemberGenerationContext?
    ): List<FirPropertySymbol> {
        val classSymbol = context?.owner as? FirRegularClassSymbol ?: return emptyList()
        val model = KronosProjectionRegistry.find(session, classSymbol.classId) ?: return emptyList()
        return projectionMembers(session, classSymbol, model).properties
            .filter { it.name == callableId.callableName }
            .map { it.symbol }
    }

    /**
     * Exposes the primary constructor of the generated data class to FIR scopes.
     */
    override fun generateConstructors(context: MemberGenerationContext): List<FirConstructorSymbol> {
        val classSymbol = context.owner as? FirRegularClassSymbol ?: return emptyList()
        val model = KronosProjectionRegistry.find(session, classSymbol.classId) ?: return emptyList()
        return listOf(projectionMembers(session, classSymbol, model).constructor.symbol)
    }

    companion object {
        /**
         * Binds the projection class early so refined call return types can reference a concrete FIR symbol.
         */
        fun ensureProjectionClassBound(
            session: FirSession,
            model: KronosProjectionModel
        ) {
            val symbol = model.symbol
            if (symbol.isBound) return
            val generator = KronosProjectionRegistry.declarationGenerator(session)
                ?: error("Kronos projection declaration generator is not registered for this FIR session")
            val fir = buildProjectionClass(session, symbol, model, model.classId)
            fir.ownerGenerator = generator
            symbol.bind(fir)
        }

        /**
         * Binds the generated Context class early so SelectClause's third type argument resolves in FIR.
         */
        fun ensureContextClassBound(
            session: FirSession,
            model: KronosProjectionModel
        ) {
            val symbol = model.contextSymbol
            if (symbol.isBound) return
            val generator = KronosProjectionRegistry.declarationGenerator(session)
                ?: error("Kronos projection declaration generator is not registered for this FIR session")
            val fir = buildProjectionClass(session, symbol, model, model.contextClassId)
            fir.ownerGenerator = generator
            symbol.bind(fir)
        }

        /**
         * Builds the synthetic projection class and attaches generated projection fields directly to it.
         */
        fun buildProjectionClass(
            session: FirSession,
            symbol: FirRegularClassSymbol,
            model: KronosProjectionModel,
            classId: ClassId
        ) = buildRegularClass {
            source = model.generatedClassSource(classId)
            resolvePhase = FirResolvePhase.BODY_RESOLVE
            moduleData = session.moduleData
            origin = projectionOriginForIde()
            scopeProvider = FirKotlinScopeProvider()
            status = projectionStatus().apply {
                isData = true
            }
            classKind = ClassKind.CLASS
            name = model.nameFor(classId)
            this.symbol = symbol
            superTypeRefs += buildResolvedTypeRef {
                coneType = ConeClassLikeTypeImpl(
                    ConeClassLikeLookupTagImpl(KPojoClassId),
                    ConeTypeProjection.EMPTY_ARRAY,
                    false,
                    ConeAttributes.Empty
                )
            }
        }

        /**
         * Returns generated constructor and property declarations for a projection class.
         */
        fun projectionMembers(
            session: FirSession,
            classSymbol: FirRegularClassSymbol,
            model: KronosProjectionModel
        ): KronosProjectionGeneratedMembers = KronosProjectionRegistry.memberCache(session).computeIfAbsent(classSymbol) {
            val primaryConstructor = buildProjectionPrimaryConstructor(session, classSymbol, model)
            val sources = model.generatedMemberSources(classSymbol.classId)
            val properties = model.fieldsFor(classSymbol.classId).map { field ->
                val parameter = primaryConstructor.valueParameters.single { it.name == field.name }
                buildProjectionProperty(session, classSymbol, field.name, field.type, parameter, sources[field.name])
            }
            KronosProjectionGeneratedMembers(primaryConstructor, properties)
        }

        /**
         * Builds a primary constructor whose parameters all default to null, giving KPojo a no-arg path.
         */
        private fun buildProjectionPrimaryConstructor(
            session: FirSession,
            classSymbol: FirRegularClassSymbol,
            model: KronosProjectionModel
        ) = buildPrimaryConstructor {
            source = model.generatedDeclarationSource()
            resolvePhase = FirResolvePhase.BODY_RESOLVE
            moduleData = session.moduleData
            origin = projectionOriginForIde()
            status = projectionStatus()
            isLocal = false
            returnTypeRef = buildResolvedTypeRef {
                coneType = ConeClassLikeTypeImpl(
                    ConeClassLikeLookupTagWithFixedSymbol(classSymbol.classId, classSymbol),
                    ConeTypeProjection.EMPTY_ARRAY,
                    false,
                    ConeAttributes.Empty
                )
            }
            symbol = FirConstructorSymbol(classSymbol.classId)
            valueParameters += model.fieldsFor(classSymbol.classId).map { field ->
                buildProjectionConstructorParameter(
                    session, symbol, field, model.generatedMemberAnchor(field, classSymbol.classId)
                )
            }
        }.apply {
            containingClassForStaticMemberAttr = ConeClassLikeLookupTagWithFixedSymbol(classSymbol.classId, classSymbol)
        }

        /**
         * Builds one constructor parameter with a null default value for the generated data class.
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
            origin = projectionOriginForIde()
            returnTypeRef = buildResolvedTypeRef { coneType = field.type }
            this.name = field.name
            this.symbol = FirValueParameterSymbol()
            containingDeclarationSymbol = constructorSymbol
            valueParameterKind = FirValueParameterKind.Regular
            defaultValue = buildLiteralExpression(
                source = null,
                kind = ConstantValueKind.Null,
                value = null,
                setType = true
            ).apply {
                replaceConeTypeOrNull(session.builtinTypes.nullableNothingType.coneType)
            }
        }

        /**
         * Builds one public mutable field on the generated projection class.
         */
        fun buildProjectionProperty(
            session: FirSession,
            classSymbol: FirRegularClassSymbol,
            name: Name,
            type: ConeKotlinType,
            constructorParameter: FirValueParameter?,
            declarationSource: KtSourceElement?,
        ) = buildProperty {
            source = declarationSource
            resolvePhase = FirResolvePhase.BODY_RESOLVE
            moduleData = session.moduleData
            origin = projectionOriginForIde()
            this.isLocal = false
            status = projectionStatus()
            this.dispatchReceiverType = ConeClassLikeTypeImpl(
                ConeClassLikeLookupTagWithFixedSymbol(classSymbol.classId, classSymbol),
                ConeTypeProjection.EMPTY_ARRAY,
                false,
                ConeAttributes.Empty
            )
            this.name = name
            this.symbol = FirRegularPropertySymbol(CallableId(classSymbol.classId, name))
            returnTypeRef = buildResolvedTypeRef { coneType = type }
            initializer = if (constructorParameter != null) {
                buildPropertyAccessExpression {
                    source = null
                    coneTypeOrNull = type
                    calleeReference = buildPropertyFromParameterResolvedNamedReference {
                        source = null
                        this.name = name
                        resolvedSymbol = constructorParameter.symbol
                    }
                }
            } else {
                null
            }
            isVar = true
        }.apply {
            if (constructorParameter != null) {
                constructorParameter.correspondingProperty = this
            }
        }

        /**
         * Marks projection declarations as compiler-plugin generated.
         */
        private fun projectionOrigin(): FirDeclarationOrigin =
            FirDeclarationOrigin.Plugin(KronosProjectionGeneratedDeclarationKey)

        private fun projectionOriginForIde(): FirDeclarationOrigin =
            projectionOrigin()

        /**
         * Creates the public final status shared by generated projection declarations.
         */
        private fun projectionStatus(): FirResolvedDeclarationStatusImpl {
            return FirResolvedDeclarationStatusImpl(
                Visibilities.Public,
                Modality.FINAL,
                EffectiveVisibility.Public
            )
        }
    }
}

data class KronosProjectionGeneratedMembers(
    val constructor: FirConstructor,
    val properties: List<FirProperty>,
)

/**
 * Marks FIR declarations synthesized for generated select projection classes.
 */
object KronosProjectionGeneratedDeclarationKey : GeneratedDeclarationKey()

private fun KronosProjectionModel.fieldsFor(classId: ClassId): List<KronosProjectionField> =
    if (classId == contextClassId) contextFields else fields

private fun KronosProjectionModel.nameFor(classId: ClassId): Name =
    if (classId == contextClassId) contextName else name

private fun KronosProjectionModel.symbolFor(classId: ClassId): FirRegularClassSymbol =
    if (classId == contextClassId) contextSymbol else symbol

private fun KronosProjectionModel.generatedDeclarationSource(): KtSourceElement? =
    sourceDeclaration.fakeElement(KtFakeSourceElementKind.PluginGenerated.Custom(classId))

private fun KronosProjectionModel.generatedClassSource(ownerClassId: ClassId): KtSourceElement? =
    if (hasProjectionNavigationHost()) {
        generatedNavigationClass(ownerClassId)?.declarationSource() ?: generatedDeclarationSource()
    } else {
        generatedDeclarationSource()
    }

/** Supplies stock editor navigation and documentation with a readable generated declaration. */
private fun KronosProjectionModel.generatedNavigationClass(ownerClassId: ClassId): KtClass? {
    val fields = fieldsFor(ownerClassId)
    val original = anchor as? KtPsiSourceElement ?: return null
    val text = buildString {
        appendLine("// IDE view of ${ownerClassId.asSingleFqName().asString()}; not a compiled source file.")
        appendLine("package ${ownerClassId.packageFqName.asString()}.navigation")
        appendLine("class ${nameFor(ownerClassId).asString()} {")
        fields.forEach { field ->
            val owner = field.sourceClassId?.asFqNameString()
            if (owner != null) {
                val origin = "$owner.${field.sourceName.asString()}".replace("*/", "* /").replace("/*", "/ *")
                appendLine("    /** Source: `$origin` */")
            }
            appendLine("    var `${field.name.asString()}`: ${field.type.declarationTypeText()}")
            appendLine("        get() = error(\"Compiler-generated projection\")")
            appendLine("        set(value) {}")
        }
        appendLine("}")
    }
    val file = original.generatedNavigationFile(
        "${nameFor(ownerClassId).asString()}.kt", text, ownerClassId == contextClassId,
        ownerClassId.asSingleFqName().asString()
    )
    return file.declarations.single() as KtClass
}

private fun KronosProjectionModel.generatedMemberSources(ownerClassId: ClassId): Map<Name, KtSourceElement?> {
    val declaration = generatedNavigationClass(ownerClassId)
    if (declaration == null) return fieldsFor(ownerClassId).associate { field ->
        field.name to generatedMemberAnchor(field, ownerClassId)
    }
    return declaration.getProperties().associate { property ->
        property.nameAsName!! to property.declarationSource()
    }
}

private fun KronosProjectionModel.generatedMemberAnchor(
    field: KronosProjectionField,
    ownerClassId: ClassId,
): KtSourceElement? =
    (field.source ?: anchor).fakeElement(KtFakeSourceElementKind.PluginGenerated.Custom(ownerClassId to field.name))

private fun ConeKotlinType.declarationTypeText(): String = StringBuilder().also { result ->
    ConeTypeRendererForReadability(result, idRendererCreator = ::ConeFullyQualifiedIdRenderer).render(this)
}.toString()

private fun KtElement.declarationSource(): KtSourceElement =
    KtRealPsiSourceElement::class.java.constructors.single { it.parameterCount == 1 }
        .newInstance(this) as KtSourceElement
