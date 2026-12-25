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

import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrProperty
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrSimpleType
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.IrTypeProjection
import org.jetbrains.kotlin.ir.types.classOrNull

internal fun IrProperty.declaredType(): IrType? = getter?.returnType ?: backingField?.type

@OptIn(UnsafeDuringIrConstructionAPI::class)
internal fun IrType.concreteEnumClassOrNull(): IrClass? =
    (this as? IrSimpleType)
        ?.classOrNull
        ?.owner
        ?.takeIf { it.kind == ClassKind.ENUM_CLASS }

/** List<Status?> contributes Status. Star projections and type parameters have no concrete enum. */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal fun IrType.collectConcreteEnumLeaves(target: MutableSet<IrClass>) {
    val simpleType = this as? IrSimpleType ?: return
    simpleType.concreteEnumClassOrNull()?.let(target::add)
    simpleType.arguments
        .filterIsInstance<IrTypeProjection>()
        .forEach { it.type.collectConcreteEnumLeaves(target) }
}
