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

import com.kotlinorm.compiler.backend.symbols.columnNamingGetterSymbol
import com.kotlinorm.compiler.backend.symbols.k2dbFunctionSymbol
import com.kotlinorm.compiler.backend.symbols.kronosObjectSymbol
import com.kotlinorm.compiler.backend.symbols.namingConfigGetterSymbol
import com.kotlinorm.compiler.backend.symbols.tableNamingGetterSymbol
import com.kotlinorm.compiler.backend.utils.findAnnotation
import com.kotlinorm.compiler.fir.resolvers.entityTableName
import com.kotlinorm.compiler.utils.EntityNamingSymbols
import com.kotlinorm.compiler.utils.MappingAnnotations
import com.kotlinorm.compiler.utils.fixedDatabaseName
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.fir.backend.FirMetadataSource
import org.jetbrains.kotlin.ir.builders.IrBuilderWithScope
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irGetObject
import org.jetbrains.kotlin.ir.builders.irString
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrProperty
import org.jetbrains.kotlin.ir.expressions.IrClassReference
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrConstructorCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrGetEnumValue
import org.jetbrains.kotlin.ir.symbols.IrClassSymbol
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.name.Name

/** A projection uses the source table, including a binary entity with no source FIR attributes. */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(_: IrPluginContext)
internal fun IrBuilderWithScope.getTableNameExpr(owner: IrClass): IrExpression =
    configuredTableName(owner) ?: globalName(tableNamingGetterSymbol, owner.name.asString())

/** A missing rule defers to the global strategy. Only literal expressions can enter static column seeds. */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(_: IrPluginContext)
internal fun IrBuilderWithScope.configuredTableName(owner: IrClass): IrExpression? {
    val resolved = (owner.metadata as? FirMetadataSource.Class)?.fir?.entityTableName?.name
    if (!resolved.isNullOrEmpty()) return irString(resolved)
    val table = owner.findAnnotation(EntityNamingSymbols.table.asSingleFqName())
    return table.explicitName()?.let { irString(it) } ?: configuredName(table, owner.name.asString())
}

/** An inherited column keeps its own override, then uses the concrete entity's table convention. */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(_: IrPluginContext)
internal fun IrBuilderWithScope.getColumnNameExpr(owner: IrClass, property: IrProperty): IrExpression {
    val column = property.findAnnotation(EntityNamingSymbols.column.asSingleFqName())
    val input = property.name.asString()
    return column.explicitName()?.let { irString(it) }
        ?: configuredName(column, input)
        ?: configuredName(owner.findAnnotation(EntityNamingSymbols.table.asSingleFqName()), input)
        ?: globalName(columnNamingGetterSymbol, input)
}

/** Default arguments may be missing in source IR or materialized in a binary annotation. */
@OptIn(UnsafeDuringIrConstructionAPI::class)
private fun IrConstructorCall.argument(name: Name): IrExpression? {
    val index = symbol.owner.parameters.indexOfFirst { it.name == name }
    return arguments.getOrNull(index)
}

/** Empty names only configure a convention. Preserve every nonempty literal verbatim. */
private fun IrConstructorCall?.explicitName(): String? =
    ((this?.argument(MappingAnnotations.name) as? IrConst)?.value as? String)?.takeIf { it.isNotEmpty() }

/**
 * Interpret a single @Table or @Column. INHERIT and the strategy interface literal
 * both mean that the caller should continue to the next level of the naming hierarchy.
 * Resolve built-ins during compilation and defer stateful singleton calls to construction.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(_: IrPluginContext)
private fun IrBuilderWithScope.configuredName(mapping: IrConstructorCall?, input: String): IrExpression? {
    if (mapping == null) return null
    val builtIn = mapping.argument(EntityNamingSymbols.naming) as? IrGetEnumValue
    val strategy = builtIn?.symbol?.owner?.name
    if (strategy != null && strategy != EntityNamingSymbols.inherit) {
        return irString(fixedDatabaseName(strategy, input))
    }

    // Keep the actual object symbol, including nested strategies from compiled dependencies.
    val custom = mapping.argument(EntityNamingSymbols.namingWith) as? IrClassReference ?: return null
    if (custom.classType.classFqName == EntityNamingSymbols.contract.asSingleFqName()) return null
    return callNamingStrategy(irGetObject(custom.symbol as IrClassSymbol), input)
}

/** Unconfigured entities read the corresponding mutable Kronos strategy at construction time. */
context(_: IrPluginContext)
private fun IrBuilderWithScope.globalName(getter: IrSimpleFunctionSymbol, input: String): IrExpression {
    val naming = irCall(namingConfigGetterSymbol).apply { arguments[0] = irGetObject(kronosObjectSymbol) }
    val strategy = irCall(getter).apply { arguments[0] = naming }
    return callNamingStrategy(strategy, input)
}

/** Emit strategy.k2db(input) through the interface shared by global and entity-specific strategies. */
context(_: IrPluginContext)
private fun IrBuilderWithScope.callNamingStrategy(strategy: IrExpression, input: String): IrExpression =
    irCall(k2dbFunctionSymbol).apply {
        arguments[0] = strategy
        arguments[1] = irString(input)
    }
