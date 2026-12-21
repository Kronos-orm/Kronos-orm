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

@file:Suppress("DEPRECATION")

package com.kotlinorm.compiler.backend.utils

import com.kotlinorm.compiler.utils.entityMetadataNames
import com.kotlinorm.compiler.backend.symbols.kPojoClassSymbol
import com.kotlinorm.compiler.utils.GeneratedProjectionPackageFqName
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.ir.declarations.IrProperty
import org.jetbrains.kotlin.ir.symbols.IrClassSymbol
import org.jetbrains.kotlin.ir.symbols.IrClassifierSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrSimpleType
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.IrTypeProjection
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.util.superTypes


/**
 * Checks whether this type's classifier graph contains [target].
 *
 * The traversal records visited classifier symbols so recursive bounds cannot create a cycle.
 *
 * @receiver the IR type whose classifier and supertypes are inspected
 * @param target the class symbol to find in the type graph
 * @return true when this type is [target] or reaches it through its supertypes
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext)
fun IrType.isTypeOrSubtypeOf(target: IrClassSymbol): Boolean {
    val visited = mutableSetOf<IrClassifierSymbol>()

    fun IrType.matchesInTypeGraph(): Boolean {
        val classifier = (this as? IrSimpleType)?.classifier ?: return false
        if (classifier == target) return true
        if (!visited.add(classifier)) return false
        return superTypes().any { it.matchesInTypeGraph() }
    }

    return matchesInTypeGraph()
}

/**
 * Checks if this type is a KPojo type
 *
 * @return true if this type is or implements KPojo interface
 */
context(context: IrPluginContext)
fun IrType.isKPojoType(): Boolean {
    return isTypeOrSubtypeOf(kPojoClassSymbol)
}

/** Returns whether properties of this type represent SQL source fields in a DSL lambda. */
context(context: IrPluginContext)
fun IrType.isKronosSqlSourceType(): Boolean {
    return isKPojoType() || classFqName?.parent() == GeneratedProjectionPackageFqName
}

/**
 * Gets the first type argument of this type (for generic types like List<T>)
 *
 * @return the first type argument, or null if not available
 */
fun IrType.firstTypeArgument(): IrType? {
    val simpleType = this as? IrSimpleType ?: return null
    val projection = simpleType.arguments.firstOrNull() as? IrTypeProjection ?: return null
    return projection.type
}

/** Read computed property types from getters when no backing field exists, as FIR does. */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext)
fun IrProperty.isColumnType(): Boolean {
    if (name in entityMetadataNames) return false
    val type = getter?.returnType ?: backingField?.type ?: return false
    return propertyMapping().isColumn(type.representsKPojoRelation())
}

/** Match the single element that Core can load from an array or iterable, excluding other wrappers. */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext)
private fun IrType.representsKPojoRelation(): Boolean {
    if (isKPojoType()) return true
    val type = this as? IrSimpleType ?: return false
    val element = (type.arguments.singleOrNull() as? IrTypeProjection)?.type ?: return false
    val container = type.classifier == context.irBuiltIns.arrayClass ||
        type.isTypeOrSubtypeOf(context.irBuiltIns.iterableClass)
    return container && element.isKPojoType()
}
