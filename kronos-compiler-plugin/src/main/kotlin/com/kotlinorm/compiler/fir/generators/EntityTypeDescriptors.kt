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

@file:OptIn(DirectDeclarationsAccess::class, UnresolvedExpressionTypeAccess::class)

package com.kotlinorm.compiler.fir.generators

import com.kotlinorm.compiler.fir.entity.EntityDescriptorKey
import com.kotlinorm.compiler.fir.entity.KronosEntityDeclarationGenerationExtension
import com.kotlinorm.compiler.fir.resolvers.containsLocalEntityClassifier
import com.kotlinorm.compiler.fir.utils.isConcreteRuntimeType
import com.kotlinorm.compiler.fir.utils.registerGenerator
import com.kotlinorm.compiler.fir.utils.runtimeMetadataType
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.descriptors.Visibilities
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.declarations.DirectDeclarationsAccess
import org.jetbrains.kotlin.fir.declarations.FirCallableDeclaration
import org.jetbrains.kotlin.fir.declarations.FirClassLikeDeclaration
import org.jetbrains.kotlin.fir.declarations.FirProperty
import org.jetbrains.kotlin.fir.declarations.FirRegularClass
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.expressions.builder.buildPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.builder.buildThisReceiverExpression
import org.jetbrains.kotlin.fir.extensions.declarationGenerators
import org.jetbrains.kotlin.fir.extensions.extensionService
import org.jetbrains.kotlin.fir.extensions.generatedNestedClassifiers
import org.jetbrains.kotlin.fir.plugin.createMemberProperty
import org.jetbrains.kotlin.fir.plugin.createNestedClass
import org.jetbrains.kotlin.fir.references.builder.buildImplicitThisReference
import org.jetbrains.kotlin.fir.references.builder.buildResolvedNamedReference
import org.jetbrains.kotlin.fir.resolve.bindSymbolToLookupTag
import org.jetbrains.kotlin.fir.symbols.impl.ConeClassLikeLookupTagImpl
import org.jetbrains.kotlin.fir.symbols.impl.LookupTagInternals
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.fir.types.constructType
import org.jetbrains.kotlin.name.ClassIdBasedLocality
import org.jetbrains.kotlin.name.Name

/**
 * Emit the equivalent of a private nested object with one val per distinct field type.
 * For example, two List<Long?> fields read the same descriptor, while List<Long>
 * gets a separate val. The map exists only while checking a single source class.
 *
 * Descriptor initializers contain literals, enum entries and structural type references.
 * They never instantiate another entity or consult its holder, even for recursive
 * cascades. Only scalar KTypes are shared. The private template stores fixed
 * metadata and raw names. Runtime callbacks and mutable columns stay on the instance.
 */
internal class EntityTypeDescriptors(private val owner: FirRegularClass, private val session: FirSession) {
    private val descriptors = linkedMapOf<ConeKotlinType, FirProperty>()
    private val runtimeTypes = linkedMapOf<ConeKotlinType, FirProperty>()
    private var relationFactories: FirProperty? = null
    private var columns: FirProperty? = null
    private val generator = session.extensionService.declarationGenerators
        .filterIsInstance<KronosEntityDeclarationGenerationExtension>().single()
    private val holder by lazy(LazyThreadSafetyMode.NONE) { createHolder() }

    /**
     * JVM reflection can expose array-backed argument lists for parameterized types.
     * Keep those KTypes local to each field, independent of the immutable static graph.
     */
    fun runtimeType(type: ConeKotlinType, insideHolder: Boolean = false): FirExpression? =
        if (type.hasShareableRuntimeType(session)) {
            property(type, runtimeTypes, "kType", insideHolder) { typeOfExpression(session, type) }
        } else {
            typeOfExpression(session, type)
        }

    /** The descriptor retains structural information beyond the runtime KType. */
    fun read(type: ConeKotlinType, insideHolder: Boolean = false): FirExpression? =
        property(type, descriptors, "type", insideHolder) { entityStaticTypeInfo(session, type) }

    /**
     * Never move a local classifier or captured parameter outside its declaration.
     * Deduplicate by the full substituted FIR type, including variance and nested
     * nullability. Use a fresh access expression for each initializer.
     */
    @OptIn(ClassIdBasedLocality::class)
    private fun property(
        type: ConeKotlinType,
        slots: MutableMap<ConeKotlinType, FirProperty>,
        prefix: String,
        insideHolder: Boolean,
        build: () -> FirExpression?
    ): FirExpression? {
        if (owner.symbol.classId.isLocal || owner.status.isInner ||
            !type.isConcreteRuntimeType(session) || type.containsLocalEntityClassifier(session)
        ) return build()

        val property = slots.getOrPut(type) {
            val initializer = build() ?: return null
            holderProperty("$prefix${slots.size}", initializer) ?: return null
        }
        return access(property, insideHolder)
    }

    /** Store factories once in the private holder. Their reflective results stay on the entity. */
    fun relationFactories(initializer: FirExpression): FirExpression? {
        val property = holderProperty("relationTypes", initializer) ?: return null
        relationFactories = property
        return access(property, insideHolder = false)
    }

    /** The template is initialized after every KType and descriptor it references. */
    fun columnTemplate(initializer: FirExpression): FirExpression? {
        val property = holderProperty("columns", initializer) ?: return null
        columns = property
        return access(property, insideHolder = false)
    }

    /** The enclosing object is private. Its owner can read the final property directly. */
    private fun holderProperty(name: String, initializer: FirExpression): FirProperty? =
        initializer.coneTypeOrNull?.let { type ->
            generator.createMemberProperty(
                holder.symbol, EntityDescriptorKey, Name.identifier(name),
                type, isVal = true, hasBackingField = true
            ) {
                modality = Modality.FINAL
            }.also { it.replaceInitializer(initializer) }
        }

    /**
     * A template initializer runs while its singleton is being constructed.
     * Use this for earlier properties to avoid recursively requesting the object
     * from JVM or Native singleton initialization.
     */
    private fun access(property: FirProperty, insideHolder: Boolean): FirExpression {
        val receiver = if (insideHolder) {
            buildThisReceiverExpression {
                isImplicit = true
                coneTypeOrNull = holder.symbol.constructType(emptyArray(), false)
                calleeReference = buildImplicitThisReference { boundSymbol = holder.symbol }
            }
        } else {
            objectQualifier(holder.symbol)
        }
        return buildPropertyAccessExpression {
            coneTypeOrNull = property.symbol.resolvedReturnType
            if (!insideHolder) explicitReceiver = receiver
            dispatchReceiver = receiver
            calleeReference = buildResolvedNamedReference {
                name = property.name
                resolvedSymbol = property.symbol
            }
        }
    }

    /**
     * A class checker runs after member lookup. Bind the new nested class to its
     * own lookup tag for this FIR session so FIR2IR can resolve the receiver
     * without asking a previously cached scope to rediscover a private symbol.
     */
    @OptIn(LookupTagInternals::class)
    private fun createHolder(): FirRegularClass {
        val declaration = generator.createNestedClass(owner.symbol, availableName(), EntityDescriptorKey, ClassKind.OBJECT) {
            visibility = Visibilities.Private
            modality = Modality.FINAL
        }
        // The checker attaches this object directly, bypassing the normal nested-class
        // lookup that records its generator. FIR consults it when opening static scopes.
        declaration.registerGenerator(generator)
        // Generated receiver types and the constructor use this exact class symbol.
        val tag = declaration.symbol.toLookupTag() as? ConeClassLikeLookupTagImpl
        tag?.bindSymbolToLookupTag(session, declaration.symbol)
        return declaration
    }

    /**
     * Reserve source names, including enum entries and property names, plus nested
     * classifiers from other plugins. Never hide a user's existing nested object.
     */
    private fun availableName(): Name {
        val nested = owner.declarations.filterIsInstance<FirClassLikeDeclaration>() +
            owner.generatedNestedClassifiers(session)
        val names = nested.mapTo(mutableSetOf()) { it.symbol.classId.shortClassName }
        // An object occupies the value namespace as well as the classifier namespace.
        owner.declarations.filterIsInstance<FirCallableDeclaration>().mapNotNullTo(names) { it.symbol.callableId?.callableName }
        val base = "KronosColumnTypes"
        var candidate = Name.identifier(base)
        var suffix = 0
        while (candidate in names) candidate = Name.identifier(base + ++suffix)
        return candidate
    }

    /**
     * Attach just the initialized properties. The registered declaration generator
     * supplies the private constructor through Kotlin's generated member scope.
     * Attaching another constructor here would give the two FIR2IR phases different symbols.
     */
    fun publish() {
        if (descriptors.isEmpty() && runtimeTypes.isEmpty() && columns == null) return
        holder.replaceDeclarations(runtimeTypes.values + descriptors.values + listOfNotNull(relationFactories, columns))
        owner.replaceDeclarations(owner.declarations + holder)
    }
}

/** Expand aliases before deciding whether a reflective argument list could be shared. */
internal fun ConeKotlinType.hasShareableRuntimeType(session: FirSession): Boolean =
    runtimeMetadataType(session).typeArguments.isEmpty()
