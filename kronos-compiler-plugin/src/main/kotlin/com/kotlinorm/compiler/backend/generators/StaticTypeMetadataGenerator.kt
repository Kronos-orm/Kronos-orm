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

package com.kotlinorm.compiler.backend.generators

import com.kotlinorm.compiler.backend.resolvers.staticClassifierKey
import com.kotlinorm.compiler.backend.resolvers.staticContainerShape
import com.kotlinorm.compiler.backend.resolvers.substitutedDirectSupertypes
import com.kotlinorm.compiler.backend.symbols.staticContainerKindSymbol
import com.kotlinorm.compiler.backend.symbols.staticTypeArgumentClassSymbol
import com.kotlinorm.compiler.backend.symbols.staticTypeArgumentConstructorSymbol
import com.kotlinorm.compiler.backend.symbols.staticTypeInfoClassSymbol
import com.kotlinorm.compiler.backend.symbols.staticTypeInfoConstructorSymbol
import com.kotlinorm.compiler.backend.symbols.staticTypeRefClassSymbol
import com.kotlinorm.compiler.backend.symbols.staticTypeRefConstructorSymbol
import com.kotlinorm.compiler.backend.symbols.staticTypeVarianceSymbol
import com.kotlinorm.compiler.backend.utils.irGeneratedTypeList
import com.kotlinorm.compiler.backend.utils.isKPojoType
import com.kotlinorm.compiler.utils.GeneratedScalarTypeInfoId
import com.kotlinorm.compiler.utils.ScalarDescriptorShape
import com.kotlinorm.compiler.utils.scalarDescriptorShape
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.ir.builders.IrBuilderWithScope
import org.jetbrains.kotlin.ir.builders.irBoolean
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irNull
import org.jetbrains.kotlin.ir.builders.irString
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.impl.IrGetEnumValueImpl
import org.jetbrains.kotlin.ir.symbols.IrClassSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrSimpleType
import org.jetbrains.kotlin.ir.types.IrStarProjection
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.IrTypeArgument
import org.jetbrains.kotlin.ir.types.IrTypeProjection
import org.jetbrains.kotlin.ir.types.SimpleTypeNullability
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.types.defaultType
import org.jetbrains.kotlin.types.Variance

private const val TYPE_INFO_ELEMENT_TYPE_INDEX = 3
private const val TYPE_INFO_KPOJO_INDEX = 4
private const val TYPE_INFO_ENUM_KEY_INDEX = 5
private const val TYPE_INFO_VARIANCES_INDEX = 6
private const val SCALAR_FACTORY_ARITY = 3

/**
 * Builds the common static type descriptor emitted with every generated property Field.
 *
 * For List<User?> the element reference keeps its nullable flag even when User has a shared descriptor.
 * Keys are literals derived from compiler declarations only. No runtime class, Java type,
 * or KType rendering is used in generated metadata.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext, builder: IrBuilderWithScope)
fun buildStaticTypeInfo(type: IrType): IrExpression? {
    val simpleType = type as? IrSimpleType ?: return null
    val typeRef = buildStaticTypeRef(simpleType) ?: return null
    // The backend can see a different parent list than FIR. Verify it independently
    // before sharing any descriptor emitted in a provider or projection initializer.
    val parents = simpleType.substitutedDirectSupertypes()
    return scalarTypeInfo(simpleType, parents) ?: fullTypeInfo(simpleType, typeRef, parents)
}

/** Keep the resolved type reference and substituted parents when the scalar shortcut is unavailable. */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext, builder: IrBuilderWithScope)
private fun fullTypeInfo(simpleType: IrSimpleType, typeRef: IrExpression, parents: List<IrType>): IrExpression? {
    val directSupertypes = parents.map { buildStaticTypeRef(it) ?: return null }
    val shape = simpleType.staticContainerShape()
    val elementType = shape.elementType?.let { buildStaticTypeRef(it) }
    val enumKey = simpleType.classOrNull
        ?.owner
        ?.takeIf { it.kind == ClassKind.ENUM_CLASS }
        ?.staticClassifierKey()
    val declarationVariances = simpleType.classOrNull
        ?.owner
        ?.typeParameters
        ?.map { builder.staticVariance(it.variance) }
        .orEmpty()

    return builder.irCall(staticTypeInfoConstructorSymbol).apply {
        arguments[0] = typeRef
        arguments[1] = irGeneratedTypeList(staticTypeRefClassSymbol.defaultType, directSupertypes)
        arguments[2] = builder.staticEnumValue(staticContainerKindSymbol, shape.entryName)
        arguments[TYPE_INFO_ELEMENT_TYPE_INDEX] = elementType ?: builder.irNull()
        arguments[TYPE_INFO_KPOJO_INDEX] = builder.irBoolean(simpleType.isKPojoType())
        arguments[TYPE_INFO_ENUM_KEY_INDEX] = enumKey?.let(builder::irString) ?: builder.irNull()
        arguments[TYPE_INFO_VARIANCES_INDEX] = irGeneratedTypeList(staticTypeVarianceSymbol.defaultType, declarationVariances)
    }
}

/**
 * Emit the same lookup as the frontend only for a complete, matching built-in graph.
 * A missing runtime symbol or a platform-specific parent shape keeps the ordinary
 * construction path, including all nested metadata and declaration-site variance.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext, builder: IrBuilderWithScope)
private fun scalarTypeInfo(type: IrSimpleType, parents: List<IrType>): IrExpression? {
    if (!type.isScalarCandidate()) return null
    val key = type.staticClassifierKey() ?: return null
    val shape = scalarDescriptorShape(key, parents, IrType::matchesScalarParent) ?: return null

    val factory = context.referenceFunctions(GeneratedScalarTypeInfoId).singleOrNull() ?: return null
    if (!factory.owner.matchesScalarFactory()) return null
    val nullable = type.nullability == SimpleTypeNullability.MARKED_NULLABLE
    return builder.irCall(factory).apply {
        arguments[0] = builder.irString(key)
        arguments[1] = builder.irBoolean(nullable)
        arguments[2] = builder.irBoolean(shape == ScalarDescriptorShape.SERIALIZABLE)
    }
}

@OptIn(UnsafeDuringIrConstructionAPI::class)
private fun IrSimpleType.isScalarCandidate(): Boolean {
    val owner = classOrNull?.owner ?: return false
    return owner.kind == ClassKind.CLASS && owner.typeParameters.isEmpty() && arguments.isEmpty()
}

/** The runtime factory accepts a classifier key followed by nullability and serialization flags. */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext)
private fun IrSimpleFunction.matchesScalarFactory(): Boolean {
    if (isSuspend || typeParameters.isNotEmpty() || parameters.size != SCALAR_FACTORY_ARITY) return false
    if (parameters.any { it.kind != IrParameterKind.Regular }) return false
    return returnType == staticTypeInfoClassSymbol.defaultType && parameters[0].type == context.irBuiltIns.stringType &&
        parameters[1].type == context.irBuiltIns.booleanType && parameters[2].type == context.irBuiltIns.booleanType
}

/** Check the exact non-null parent and its optional invariant, non-null scalar argument. */
@OptIn(UnsafeDuringIrConstructionAPI::class)
private fun IrType.matchesScalarParent(key: String, argument: String?): Boolean {
    if (this !is IrSimpleType || nullability == SimpleTypeNullability.MARKED_NULLABLE ||
        staticClassifierKey() != key
    ) return false
    if (argument == null) return arguments.isEmpty()
    val projection = arguments.singleOrNull() as? IrTypeProjection ?: return false
    return projection.matchesScalarArgument(argument)
}

@OptIn(UnsafeDuringIrConstructionAPI::class)
private fun IrTypeProjection.matchesScalarArgument(argument: String): Boolean {
    val child = type as? IrSimpleType ?: return false
    return variance == Variance.INVARIANT && child.arguments.isEmpty() &&
        child.nullability != SimpleTypeNullability.MARKED_NULLABLE && child.staticClassifierKey() == argument
}

/**
 * Encode a nested Kotlin type using its stable classifier key, nullability and type arguments. Refuse
 * a descriptor when the classifier or an argument cannot be represented, so the registry never sees a
 * partial type.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext, builder: IrBuilderWithScope)
private fun buildStaticTypeRef(type: IrType): IrExpression? {
    val simpleType = type as? IrSimpleType ?: return null
    val key = simpleType.staticClassifierKey() ?: return null
    val typeArguments = simpleType.arguments.map { argument ->
        buildStaticTypeArgument(argument) ?: return null
    }

    return builder.irCall(staticTypeRefConstructorSymbol).apply {
        this.arguments[0] = builder.irString(key)
        this.arguments[1] = builder.irBoolean(simpleType.nullability == SimpleTypeNullability.MARKED_NULLABLE)
        this.arguments[2] = irGeneratedTypeList(staticTypeArgumentClassSymbol.defaultType, typeArguments)
    }
}

/**
 * Encode a type argument together with its use-site variance, or record a star projection without a
 * child type. Preserve the distinction for runtime lookup of generic metadata.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext, builder: IrBuilderWithScope)
private fun buildStaticTypeArgument(argument: IrTypeArgument): IrExpression? {
    val entryName: String
    val typeRef: IrExpression?
    when (argument) {
        // A star carries no explicit type. Encoding Any? here would change its variance.
        is IrStarProjection -> {
            entryName = "STAR"
            typeRef = null
        }

        is IrTypeProjection -> {
            entryName = when (argument.variance) {
                Variance.INVARIANT -> "INVARIANT"
                Variance.IN_VARIANCE -> "IN"
                Variance.OUT_VARIANCE -> "OUT"
            }
            typeRef = buildStaticTypeRef(argument.type) ?: return null
        }
    }

    return builder.irCall(staticTypeArgumentConstructorSymbol).apply {
        arguments[0] = builder.staticEnumValue(staticTypeVarianceSymbol, entryName)
        if (typeRef != null) arguments[1] = typeRef
    }
}

context(context: IrPluginContext)
private fun IrBuilderWithScope.staticVariance(variance: Variance): IrExpression =
    staticEnumValue(
        staticTypeVarianceSymbol,
        when (variance) {
            Variance.INVARIANT -> "INVARIANT"
            Variance.IN_VARIANCE -> "IN"
            Variance.OUT_VARIANCE -> "OUT"
        }
    )

@OptIn(UnsafeDuringIrConstructionAPI::class)
private fun IrBuilderWithScope.staticEnumValue(
    enumClass: IrClassSymbol,
    entryName: String
): IrExpression {
    val entry = enumClass.owner.declarations
        .filterIsInstance<org.jetbrains.kotlin.ir.declarations.IrEnumEntry>()
        .single { it.name.asString() == entryName }
    return IrGetEnumValueImpl(startOffset, endOffset, enumClass.defaultType, entry.symbol)
}
