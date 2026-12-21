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

package com.kotlinorm.compiler.backend.utils

import com.kotlinorm.compiler.fir.resolvers.entityMapping
import com.kotlinorm.compiler.model.EntityPropertyMapping
import com.kotlinorm.compiler.model.MappingAction
import com.kotlinorm.compiler.utils.CascadeAnnotationFqName
import com.kotlinorm.compiler.utils.IgnoreAnnotationFqName
import com.kotlinorm.compiler.utils.SerializeAnnotationFqName
import com.kotlinorm.compiler.utils.entityMetadataNames
import org.jetbrains.kotlin.fir.backend.FirMetadataSource
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrProperty
import org.jetbrains.kotlin.ir.expressions.IrConstructorCall
import org.jetbrains.kotlin.ir.expressions.IrGetEnumValue
import org.jetbrains.kotlin.ir.expressions.IrVararg
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.util.hasAnnotation
import org.jetbrains.kotlin.ir.util.isAnnotation
import org.jetbrains.kotlin.ir.util.properties

/** A KPojo with val id exposes id here. Its generated __columns must never describe itself. */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal val IrClass.entityProperties get() = properties.filterNot { it.name in entityMetadataNames }

/**
 * Hydration can write a val after construction without exposing a Kotlin setter.
 * Only the physical field may change. A delegate stores a different object, and
 * inherited fields must be handled by their declaring class.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal fun IrProperty.prepareHydrationStorage(owner: IrClass) {
    if (isDelegated || isConst) return
    val storage = backingField ?: return
    if (storage.parent === owner && !storage.isStatic) storage.isFinal = false
}

/** Binary dependencies lack FIR attributes, so read their annotations into compact rules from IR. */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal fun IrProperty.propertyMapping(): EntityPropertyMapping {
    (metadata as? FirMetadataSource.Property)?.fir?.entityMapping?.let { return it }
    val ignore = annotations.find { it.isAnnotation(IgnoreAnnotationFqName) }
    return EntityPropertyMapping(
        ignored = ignore?.ignoredActions().orEmpty(),
        serialized = hasAnnotation(SerializeAnnotationFqName),
        cascade = hasAnnotation(CascadeAnnotationFqName),
    )
}

/** Omission means ALL. An explicitly empty vararg leaves every operation enabled. */
@OptIn(UnsafeDuringIrConstructionAPI::class)
private fun IrConstructorCall.ignoredActions(): Set<String> {
    val targets = arguments[0] ?: return setOf(MappingAction.ALL.name)
    return (targets as? IrVararg)?.elements.orEmpty().filterIsInstance<IrGetEnumValue>()
        .mapTo(mutableSetOf()) { it.symbol.owner.name.asString() }
}

/** Omit completely ignored properties from table and provider generation. */
fun IrProperty.isIgnoredForAll(): Boolean = propertyMapping().ignores(MappingAction.ALL)

/** Keep write-only values out of the exported map without changing their SQL metadata. */
fun IrProperty.isIgnoredForToMap(): Boolean = propertyMapping().ignores(MappingAction.TO_MAP)

/** Preserve the existing property value when incoming maps cannot assign to it. */
fun IrProperty.isIgnoredForFromMap(): Boolean = propertyMapping().ignores(MappingAction.FROM_MAP)

/** Serialized fields use a codec, so generated readers need the serialization flag. */
internal fun IrProperty.isSerialized(): Boolean = propertyMapping().serialized
