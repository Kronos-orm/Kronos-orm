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

import com.kotlinorm.compiler.fir.utils.registerGenerator
import com.kotlinorm.compiler.fir.entity.KronosEntityDeclarationGenerationExtension
import com.kotlinorm.compiler.fir.utils.isConcreteRuntimeType
import com.kotlinorm.compiler.fir.resolvers.containsLocalEntityClassifier
import org.jetbrains.kotlin.GeneratedDeclarationKey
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
import org.jetbrains.kotlin.fir.extensions.declarationGenerators
import org.jetbrains.kotlin.fir.extensions.extensionService
import org.jetbrains.kotlin.fir.extensions.generatedNestedClassifiers
import org.jetbrains.kotlin.fir.plugin.createDefaultPrivateConstructor
import org.jetbrains.kotlin.fir.plugin.createMemberProperty
import org.jetbrains.kotlin.fir.plugin.createNestedClass
import org.jetbrains.kotlin.fir.references.builder.buildResolvedNamedReference
import org.jetbrains.kotlin.fir.resolve.bindSymbolToLookupTag
import org.jetbrains.kotlin.fir.symbols.impl.ConeClassLikeLookupTagImpl
import org.jetbrains.kotlin.fir.symbols.impl.LookupTagInternals
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.name.ClassIdBasedLocality
import org.jetbrains.kotlin.name.Name

private object DescriptorKey : GeneratedDeclarationKey()

/**
 * Emit the equivalent of a private nested object with one val per distinct field type.
 * For example, two List<Long?> fields read the same descriptor, while List<Long>
 * gets a separate val. The map exists only while checking a single source class.
 *
 * Descriptor initializers contain literals, enum entries and structural type references.
 * They never instantiate another entity or consult its holder, even for recursive
 * cascades. KTypes are also immutable. Naming calls, strategies and mutable columns stay on the instance.
 */
internal class EntityTypeDescriptors(private val owner: FirRegularClass, private val session: FirSession) {
    private val descriptors = linkedMapOf<ConeKotlinType, FirProperty>()
    private val runtimeTypes = linkedMapOf<ConeKotlinType, FirProperty>()
    private val generator = session.extensionService.declarationGenerators
        .filterIsInstance<KronosEntityDeclarationGenerationExtension>().single()
    private val holder by lazy(LazyThreadSafetyMode.NONE) { createHolder() }

    /** A shared KType avoids materializing the same reflective type for every column of every row. */
    fun runtimeType(type: ConeKotlinType): FirExpression? =
        property(type, runtimeTypes, "kType") { typeOfExpression(session, type) }

    /** The descriptor retains structural information beyond the runtime KType. */
    fun read(type: ConeKotlinType): FirExpression? =
        property(type, descriptors, "type") { entityStaticTypeInfo(session, type) }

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
        build: () -> FirExpression?
    ): FirExpression? {
        if (owner.symbol.classId.isLocal || owner.status.isInner ||
            !type.isConcreteRuntimeType(session) || type.containsLocalEntityClassifier(session)
        ) return build()

        val property = slots.getOrPut(type) {
            val initializer = build() ?: return null
            // Only the enclosing object is private. Its owner can read the val directly.
            generator.createMemberProperty(
                holder.symbol, DescriptorKey, Name.identifier("$prefix${slots.size}"),
                initializer.coneTypeOrNull ?: return null, isVal = true, hasBackingField = true
            ) {
                modality = Modality.FINAL
            }.also { it.replaceInitializer(initializer) }
        }
        return access(property)
    }

    /** The ordinary object receiver lets JVM and Native choose their own singleton initialization. */
    private fun access(property: FirProperty): FirExpression {
        val receiver = objectQualifier(holder.symbol)
        return buildPropertyAccessExpression {
            coneTypeOrNull = property.symbol.resolvedReturnType
            explicitReceiver = receiver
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
        val declaration = generator.createNestedClass(owner.symbol, availableName(), DescriptorKey, ClassKind.OBJECT) {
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

    /** Attach a complete FIR subtree once. Empty models produce no extra declaration. */
    fun publish() {
        if (descriptors.isEmpty() && runtimeTypes.isEmpty()) return
        val constructor = generator.createDefaultPrivateConstructor(holder.symbol, DescriptorKey)
        holder.replaceDeclarations(listOf(constructor) + runtimeTypes.values + descriptors.values)
        owner.replaceDeclarations(owner.declarations + holder)
    }
}
