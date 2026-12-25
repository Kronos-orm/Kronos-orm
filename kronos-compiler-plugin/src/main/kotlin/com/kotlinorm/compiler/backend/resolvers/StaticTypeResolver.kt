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

package com.kotlinorm.compiler.backend.resolvers

import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrTypeParameter
import org.jetbrains.kotlin.ir.declarations.IrTypeParametersContainer
import org.jetbrains.kotlin.ir.symbols.IrClassSymbol
import org.jetbrains.kotlin.ir.symbols.IrTypeParameterSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.AbstractIrTypeSubstitutor
import org.jetbrains.kotlin.ir.types.IrSimpleType
import org.jetbrains.kotlin.ir.types.IrStarProjection
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.IrTypeProjection
import org.jetbrains.kotlin.ir.types.SimpleTypeNullability
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.superTypes
import org.jetbrains.kotlin.types.Variance

private const val ARRAY_TYPE_KEY = "kotlin.Array"
private const val ITERABLE_TYPE_KEY = "kotlin.collections.Iterable"
private const val MAP_TYPE_KEY = "kotlin.collections.Map"

internal data class StaticContainerShape(
    val entryName: String,
    val elementType: IrType? = null
)

/**
 * Collects the complete, statically describable type graph reachable from [roots].
 *
 * For example, List<User?> contributes the list, User and substituted supertypes such as Collection<User?>.
 * Every edge uses the source type's substituted direct supertypes. Types without a
 * stable compiler declaration key are intentionally omitted instead of embedding
 * source offsets or runtime-derived identities in generated code.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext)
fun collectStaticTypeMetadataTypes(roots: Iterable<IrType>): List<IrSimpleType> {
    val collected = linkedMapOf<String, IrSimpleType>()

    fun collect(type: IrType) {
        val simpleType = type as? IrSimpleType ?: return
        val signature = simpleType.staticReferenceSignature(normalizeRootNullability = true) ?: return
        if (collected.putIfAbsent(signature, simpleType) != null) return

        simpleType.arguments.forEach { argument ->
            (argument as? IrTypeProjection)?.type?.let(::collect)
        }
        simpleType.substitutedDirectSupertypes().forEach(::collect)
    }

    roots.forEach(::collect)
    return collected.entries.sortedBy { it.key }.map { it.value }
}

@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext)
internal fun IrSimpleType.substitutedDirectSupertypes(): List<IrType> {
    val substitutor = AbstractIrTypeSubstitutor.forType(this)
    return classifier.superTypes().map(substitutor::substitute)
}

/**
 * Classify containers from their resolved type. Primitive arrays have a fixed element type; generic
 * arrays and iterable supertypes carry a substituted type argument. Map takes precedence over the
 * iterable case.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext)
internal fun IrSimpleType.staticContainerShape(): StaticContainerShape {
    val classSymbol = classOrNull
    val primitiveElement = classSymbol?.let { symbol ->
        context.irBuiltIns.primitiveArrayElementTypes[symbol]
            ?: context.irBuiltIns.unsignedArraysElementTypes[symbol]
    }
    if (primitiveElement != null) {
        return StaticContainerShape("PRIMITIVE_ARRAY", primitiveElement)
    }
    if (classSymbol?.owner?.fqNameWhenAvailable?.asString() == ARRAY_TYPE_KEY) {
        return StaticContainerShape("ARRAY", typeArgumentOrNull(0))
    }

    // Recognize indirect container implementations after applying their type arguments.
    findSubstitutedSupertype(MAP_TYPE_KEY)?.let {
        return StaticContainerShape("MAP")
    }
    findSubstitutedSupertype(ITERABLE_TYPE_KEY)?.let { iterableType ->
        return StaticContainerShape("ITERABLE", iterableType.typeArgumentOrNull(0))
    }
    return StaticContainerShape("NONE")
}

private fun IrSimpleType.typeArgumentOrNull(index: Int): IrType? =
    (arguments.getOrNull(index) as? IrTypeProjection)?.type

/**
 * Look for an instantiated supertype by classifier key. Substitute the current type arguments before
 * following each inheritance edge, and avoid repeated visits in diamond hierarchies.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
private fun IrSimpleType.findSubstitutedSupertype(targetKey: String): IrSimpleType? {
    val visited = mutableSetOf<IrClassSymbol>()

    /**
     * Match the current instantiated type before walking its parents. Reuse its type substitution for
     * each parent so the matching supertype retains the arguments from the original type.
     */
    fun visit(current: IrSimpleType): IrSimpleType? {
        val classSymbol = current.classOrNull ?: return null
        if (classSymbol.owner.fqNameWhenAvailable?.asString() == targetKey) return current
        if (!visited.add(classSymbol)) return null

        val substitutor = AbstractIrTypeSubstitutor.forType(current)
        return classSymbol.superTypes()
            .asSequence()
            .mapNotNull { substitutor.substitute(it) as? IrSimpleType }
            .mapNotNull(::visit)
            .firstOrNull()
    }

    return visit(this)
}

@OptIn(UnsafeDuringIrConstructionAPI::class)
internal fun IrSimpleType.staticClassifierKey(): String? = when (val classifier = classifier) {
    is IrClassSymbol -> classifier.owner.staticClassifierKey()
    is IrTypeParameterSymbol -> classifier.owner.staticTypeParameterKey()
    else -> null
}

@OptIn(UnsafeDuringIrConstructionAPI::class)
internal fun IrClass.staticClassifierKey(): String? = fqNameWhenAvailable?.asString()

@OptIn(UnsafeDuringIrConstructionAPI::class)
private fun IrTypeParameter.staticTypeParameterKey(): String? {
    val owner = parent
    val ownerKey = when (owner) {
        is IrClass -> owner.fqNameWhenAvailable?.asString()
        is IrFunction -> owner.fqNameWhenAvailable?.asString()
        else -> null
    } ?: return null
    val index = (owner as? IrTypeParametersContainer)?.typeParameters?.indexOf(this) ?: return null
    return "type-parameter:$ownerKey:${name.asString()}:$index"
}

/**
 * Encode a stable key for a type with nested argument variance and nullability. Key lengths delimit
 * classifiers, and root nullability can be normalized independently of nested nullability.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
private fun IrSimpleType.staticReferenceSignature(normalizeRootNullability: Boolean = false): String? {
    val key = staticClassifierKey() ?: return null
    return buildString {
        append(key.length)
        append(':')
        append(key)
        append(
            if (!normalizeRootNullability && nullability == SimpleTypeNullability.MARKED_NULLABLE) '?' else '!'
        )
        append('<')
        this@staticReferenceSignature.arguments.forEachIndexed { index, argument ->
            if (index > 0) append(',')
            when (argument) {
                is IrStarProjection -> append('*')
                is IrTypeProjection -> {
                    append(
                        when (argument.variance) {
                            Variance.INVARIANT -> '='
                            Variance.IN_VARIANCE -> '-'
                            Variance.OUT_VARIANCE -> '+'
                        }
                    )
                    // Only the root can ignore nullability. List<T> and List<T?> must remain distinct.
                    val nestedSignature = (argument.type as? IrSimpleType)
                        ?.staticReferenceSignature()
                        ?: return null
                    append(nestedSignature)
                }
            }
        }
        append('>')
    }
}
