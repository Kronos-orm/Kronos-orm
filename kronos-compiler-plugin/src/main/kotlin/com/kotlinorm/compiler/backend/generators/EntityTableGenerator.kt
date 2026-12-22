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

package com.kotlinorm.compiler.backend.generators

import com.kotlinorm.compiler.backend.symbols.fieldClassSymbol
import com.kotlinorm.compiler.backend.symbols.k2dbFunctionSymbol
import com.kotlinorm.compiler.backend.symbols.kronosObjectSymbol
import com.kotlinorm.compiler.backend.symbols.tableNamingStrategyGetterSymbol
import com.kotlinorm.compiler.backend.symbols.typeOfFunctionSymbol
import com.kotlinorm.compiler.backend.utils.entityProperties
import com.kotlinorm.compiler.backend.utils.findAnnotation
import com.kotlinorm.compiler.backend.utils.isIgnoredForAll
import com.kotlinorm.compiler.backend.utils.valueParameters
import com.kotlinorm.compiler.fir.resolvers.EntityIndex
import com.kotlinorm.compiler.fir.resolvers.entityIndexes
import com.kotlinorm.compiler.fir.resolvers.entityTableName
import com.kotlinorm.compiler.fir.resolvers.resolvedTableComment
import com.kotlinorm.compiler.utils.AnnotationFqNames
import com.kotlinorm.compiler.utils.EntityNamingSymbols
import com.kotlinorm.compiler.utils.KTableIndexClassId
import com.kotlinorm.compiler.utils.KotlinStdlib
import com.kotlinorm.compiler.utils.TableAnnotationFqName
import com.kotlinorm.compiler.utils.fixedDatabaseName
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.fir.backend.FirMetadataSource
import org.jetbrains.kotlin.ir.builders.IrBuilderWithScope
import org.jetbrains.kotlin.ir.builders.irBoolean
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irExprBody
import org.jetbrains.kotlin.ir.builders.irGetObject
import org.jetbrains.kotlin.ir.builders.irString
import org.jetbrains.kotlin.ir.builders.irVararg
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.expressions.IrClassReference
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrExpressionBody
import org.jetbrains.kotlin.ir.expressions.IrGetEnumValue
import org.jetbrains.kotlin.ir.expressions.impl.IrVarargImpl
import org.jetbrains.kotlin.ir.symbols.IrClassSymbol
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.defaultType
import org.jetbrains.kotlin.ir.types.typeWith
import org.jetbrains.kotlin.ir.util.constructors
import org.jetbrains.kotlin.ir.util.defaultType
import org.jetbrains.kotlin.ir.util.fileOrNull
import org.jetbrains.kotlin.ir.util.isAnnotation
import org.jetbrains.kotlin.ir.util.isVararg

/**
 * Materialize table metadata left unresolved by FIR.
 *
 *     @Table("users") class User(val id: Int) : KPojo
 *     // Generated initializers, omitting optional field metadata
 *     val __tableName = "users"
 *     val __columns = mutableListOf(Field("id", "id"))
 *
 * A projection owns its columns but takes the table identity from the source class.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext)
fun DeclarationIrBuilder.createColumns(irClass: IrClass, metadataClass: IrClass = irClass): IrExpressionBody {
    val fields = irClass.entityProperties
        .filter { !it.isIgnoredForAll() }
        .map { buildFieldFromProperty(it, metadataClass, isProjection = irClass !== metadataClass) }
        .toList()
    return irExprBody(buildMutableListOf(fieldClassSymbol.defaultType, fields))
}

/**
 * Generates: var __tableName: String = "table_name"
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(_: IrPluginContext)
fun DeclarationIrBuilder.createTableName(irClass: IrClass): IrExpressionBody =
    irExprBody(getTableNameExpr(irClass))

/**
 * Generates: var __tableComment: String = "extracted KDoc comment"
 */
context(_: IrPluginContext)
fun DeclarationIrBuilder.createTableComment(irClass: IrClass): IrExpressionBody {
    val declaration = (irClass.metadata as? FirMetadataSource.Class)?.fir
    val file = (irClass.fileOrNull?.metadata as? FirMetadataSource.File)?.fir
    return irExprBody(irString(declaration?.resolvedTableComment(file).orEmpty()))
}

/** @TableIndex and KTableIndex declare the same ordered parameters. */
private object IndexParameter {
    const val NAME = 0
    const val COLUMNS = 1
    const val TYPE = 2
    const val METHOD = 3
    const val CONCURRENTLY = 4
}

/**
 * Materialize the resolved indexes in declaration order. The FIR list is authoritative even
 * when empty. Only declarations without that list need to read @TableIndex from IR.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext)
fun DeclarationIrBuilder.createTableIndexes(irClass: IrClass): IrExpressionBody {
    val indexClass = context.referenceClass(KTableIndexClassId) ?: error("KTableIndex class not found")
    val constructor = indexClass.constructors.first()
    val indexes = (irClass.metadata as? FirMetadataSource.Class)?.fir?.entityIndexes ?: irClass.readTableIndexes()

    // Copy each column into a new vararg so no expression is shared with the annotation.
    val expressions = indexes.map { index ->
        irCall(constructor).apply {
            arguments[IndexParameter.NAME] = irString(index.name)
            arguments[IndexParameter.COLUMNS] = irVararg(context.irBuiltIns.stringType, index.columns.map { irString(it) })
            arguments[IndexParameter.TYPE] = irString(index.type)
            arguments[IndexParameter.METHOD] = irString(index.method)
            arguments[IndexParameter.CONCURRENTLY] = irBoolean(index.concurrently)
        }
    }
    return irExprBody(buildMutableListOf(indexClass.defaultType, expressions))
}

/** Read annotation constants from IR-only classes using the annotation's defaults for omitted options. */
@OptIn(UnsafeDuringIrConstructionAPI::class)
private fun IrClass.readTableIndexes(): List<EntityIndex> =
    annotations.filter { it.isAnnotation(AnnotationFqNames.TableIndex) }.map { annotation ->
        EntityIndex(
            name = annotation.arguments.getOrNull(IndexParameter.NAME).stringValue(),
            columns = annotation.arguments.getOrNull(IndexParameter.COLUMNS).stringArrayValue(),
            type = annotation.arguments.getOrNull(IndexParameter.TYPE).stringValue(),
            method = annotation.arguments.getOrNull(IndexParameter.METHOD).stringValue(),
            concurrently = annotation.arguments.getOrNull(IndexParameter.CONCURRENTLY).booleanValue(),
        )
    }

/**
 * Generates the concrete `typeOf<DeclaredClass>()` initializer for `KPojo.__kType`.
 *
 * The type argument is the transformed class itself, preserving nullability and generic
 * arguments known to the compiler. No runtime class lookup or reflection fallback is emitted.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext)
fun DeclarationIrBuilder.createKTypeProperty(irClass: IrClass): IrExpressionBody =
    irExprBody(irCall(typeOfFunctionSymbol).apply { typeArguments[0] = irClass.defaultType })

/**
 * Read the source-resolved table name from FIR when it is available. For declarations represented only
 * in IR, check the explicit table before applying the entity convention or the global table strategy.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext)
internal fun IrBuilderWithScope.getTableNameExpr(irClass: IrClass): IrExpression {
    (irClass.metadata as? FirMetadataSource.Class)?.fir?.entityTableName?.name?.let { return irString(it) }
    val tableAnnotation = irClass.annotations.firstOrNull {
        it.isAnnotation(TableAnnotationFqName)
    }
    return if (tableAnnotation != null) {
        tableAnnotation.arguments[0].stringValueOrNull()?.let { irString(it) }
            ?: error("@Table name for ${irClass.name.asString()} is not a string constant")
    } else {
        entityDatabaseName(irClass, irClass.name.asString()) { tableNamingStrategyGetterSymbol }
    }
}

/**
 * Complete only metadata left to IR, such as the source table of a generated projection.
 * Fold built-in conventions into literals, including when the source is a binary dependency.
 * Object strategies may read application state, so emit a call through KronosNamingStrategy.
 * Resolve the global getter lazily to avoid looking it up for either explicit convention.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(_: IrPluginContext)
internal fun IrBuilderWithScope.entityDatabaseName(
    owner: IrClass,
    input: String,
    globalGetter: () -> IrSimpleFunctionSymbol
): IrExpression {
    owner.findAnnotation(EntityNamingSymbols.naming.asSingleFqName())?.let { annotation ->
        val entry = annotation.arguments.single() as IrGetEnumValue
        return irString(fixedDatabaseName(entry.symbol.owner.name, input))
    }

    // Use the resolved class literal directly. Looking up an object by name loses local symbols.
    val custom = owner.findAnnotation(EntityNamingSymbols.namingWith.asSingleFqName())
    val strategy = if (custom != null) {
        val reference = custom.arguments.single() as IrClassReference
        irGetObject(reference.symbol as IrClassSymbol)
    } else {
        irCall(globalGetter()).apply { arguments[0] = irGetObject(kronosObjectSymbol) }
    }
    return irCall(k2dbFunctionSymbol).apply {
        arguments[0] = strategy
        arguments[1] = irString(input)
    }
}

/**
 * Build a typed mutable list for entity metadata. Select the vararg overload because the list elements
 * are already available as generated expressions and must keep declaration order.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext)
private fun IrBuilderWithScope.buildMutableListOf(
    elementType: org.jetbrains.kotlin.ir.types.IrType,
    elements: List<IrExpression>
): IrExpression {
    val mutableListOfFunctions = context.referenceFunctions(KotlinStdlib.mutableListOf)
    val mutableListOfSymbol = mutableListOfFunctions.first {
        it.owner.parameters.valueParameters.singleOrNull()?.isVararg == true
    }
    return irCall(mutableListOfSymbol).apply {
        type = context.irBuiltIns.mutableListClass.typeWith(elementType)
        typeArguments[0] = elementType
        arguments[0] = irVararg(elementType, elements)
    }
}

private fun IrExpression?.stringValueOrNull(): String? = (this as? IrConst)?.value as? String

private fun IrExpression?.stringValue(default: String = ""): String = stringValueOrNull() ?: default

private fun IrExpression?.booleanValue(default: Boolean = false): Boolean = (this as? IrConst)?.value as? Boolean ?: default

private fun IrExpression?.stringArrayValue(): List<String> {
    val vararg = this as? IrVarargImpl ?: return emptyList()
    return vararg.elements.filterIsInstance<IrConst>().map { it.value as String }
}
