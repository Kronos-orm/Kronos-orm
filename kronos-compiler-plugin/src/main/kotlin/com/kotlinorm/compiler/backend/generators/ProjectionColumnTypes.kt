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

import com.kotlinorm.compiler.backend.symbols.typeOfFunctionSymbol
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.ir.builders.IrBuilderWithScope
import org.jetbrains.kotlin.ir.builders.declarations.buildField
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irExprBody
import org.jetbrains.kotlin.ir.builders.irGetField
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrField
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrSimpleType
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.util.properties
import org.jetbrains.kotlin.name.Name

/**
 * For a JVM projection such as `[it.id, it.parentId]`, emit one private static final
 * descriptor for each distinct field type. The class initializer publishes the graph
 * safely to every constructor. The optional column template owns private seeds
 * and exposes only new lists, never a shared mutable Field or instance data.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal class ProjectionColumnTypes(private val context: IrPluginContext, private val owner: IrClass) {
    private val kotlinTypes = mutableMapOf<IrType, IrField>()
    private val descriptors = mutableMapOf<IrType, IrField>()
    private var columnTemplate: IrField? = null
    private val names = owner.properties.mapTo(mutableSetOf()) { it.name }
    private var nextIndex = 0

    /** Resolve each type within this class only, retaining nullability, variance and type arguments. */
    context(builder: IrBuilderWithScope)
    fun readKotlinType(type: IrType, value: IrExpression): IrExpression =
        builder.irGetField(null, kotlinTypes.getOrPut(type) { newField(value) })

    /** Each use needs its own IR read node, even when several columns have the same descriptor. */
    context(builder: IrBuilderWithScope)
    fun readDescriptor(type: IrType, value: IrExpression): IrExpression =
        builder.irGetField(null, descriptors.getOrPut(type) { newField(value) })

    /** The seeds reference static type fields, so their initializer must follow those fields. */
    context(builder: IrBuilderWithScope)
    fun readTemplate(value: IrExpression): IrExpression {
        check(columnTemplate == null)
        val field = newField(value)
        columnTemplate = field
        return builder.irGetField(null, field)
    }

    /**
     * Keep generated fields out of property enumeration and serialized Kotlin declarations.
     * Only type literals, immutable descriptors and a private column template
     * may enter this path. None require a row receiver or constructor arguments.
     */
    context(builder: IrBuilderWithScope)
    private fun newField(value: IrExpression): IrField {
        // A user can still choose a backtick-escaped alias that resembles a compiler field.
        var candidate: Name
        do {
            candidate = Name.identifier("\$kronosType\$${nextIndex++}")
        } while (!names.add(candidate))
        return context.irFactory.buildField {
            name = candidate
            type = value.type
            visibility = DescriptorVisibilities.PRIVATE
            isFinal = true
            isStatic = true
        }.apply {
            parent = owner
            initializer = builder.irExprBody(value)
        }
    }

    /** Publish after the generator has visited the original declarations to avoid mutating its iterator. */
    fun publish() {
        owner.declarations.addAll(kotlinTypes.values)
        owner.declarations.addAll(descriptors.values)
        columnTemplate?.let { owner.declarations.add(it) }
    }
}

/**
 * Kotlin/JVM typeOf with multiple arguments can expose an array-backed arguments list,
 * even below a single outer argument. Share only concrete argument-free KTypes.
 */
context(_: IrPluginContext, builder: IrBuilderWithScope)
internal fun ProjectionColumnTypes?.kotlinType(type: IrType): IrExpression {
    val value = builder.irCall(typeOfFunctionSymbol).apply { typeArguments[0] = type }
    if (this == null || type !is IrSimpleType) return value
    if (type.classOrNull == null || type.arguments.isNotEmpty()) return value
    return readKotlinType(type, value)
}

/** Every list in the static descriptor is protected, so even generic graphs can be shared. */
context(_: IrPluginContext, _: IrBuilderWithScope)
internal fun ProjectionColumnTypes?.staticInfo(type: IrType): IrExpression? {
    val value = buildStaticTypeInfo(type) ?: return null
    return this?.readDescriptor(type, value) ?: value
}
