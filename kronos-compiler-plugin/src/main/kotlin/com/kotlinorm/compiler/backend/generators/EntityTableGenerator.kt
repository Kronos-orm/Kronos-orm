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
import com.kotlinorm.compiler.backend.utils.isIgnoredForAll
import com.kotlinorm.compiler.backend.utils.valueParameters
import com.kotlinorm.compiler.fir.resolvers.EntityIndex
import com.kotlinorm.compiler.fir.resolvers.entityIndexes
import com.kotlinorm.compiler.fir.resolvers.entityTableName
import com.kotlinorm.compiler.fir.resolvers.resolvedTableComment
import com.kotlinorm.compiler.utils.AnnotationFqNames
import com.kotlinorm.compiler.utils.KTableIndexClassId
import com.kotlinorm.compiler.utils.KotlinStdlib
import com.kotlinorm.compiler.utils.TableAnnotationFqName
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
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrExpressionBody
import org.jetbrains.kotlin.ir.expressions.impl.IrVarargImpl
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
        .map { buildFieldFromProperty(it, metadataClass) }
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

/**
 * Generates: var __tableIndexes: MutableList<KTableIndex> = mutableListOf(KTableIndex(...), ...)
 *
 * Reads @TableIndex annotations from the class and constructs KTableIndex instances.
 * The @TableIndex annotation parameters (name, columns, type, method, concurrently)
 * map directly to the KTableIndex constructor parameters.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext)
fun DeclarationIrBuilder.createTableIndexes(irClass: IrClass): IrExpressionBody {
    val kTableIndexSymbol = context.referenceClass(KTableIndexClassId)
        ?: error("KTableIndex class not found")
    val kTableIndexConstructor = kTableIndexSymbol.constructors.first()
    val listType = kTableIndexSymbol.defaultType

    val indexes = (irClass.metadata as? FirMetadataSource.Class)?.fir?.entityIndexes
        ?: irClass.annotations.filter { it.isAnnotation(AnnotationFqNames.TableIndex) }.map { annotation ->
            EntityIndex(
                annotation.arguments.getOrNull(0).stringValue(),
                annotation.arguments.getOrNull(1).stringArrayValue(),
                annotation.arguments.getOrNull(2).stringValue(),
                annotation.arguments.getOrNull(3).stringValue(),
                annotation.arguments.getOrNull(4).booleanValue(),
            )
        }

    val indexExpressions = indexes.map { (name, columns, type, method, concurrently) ->
        irCall(kTableIndexConstructor).apply {
            arguments[0] = irString(name)
            arguments[1] = irVararg(
                context.irBuiltIns.stringType,
                columns.map { irString(it) }
            )
            arguments[2] = irString(type)
            arguments[3] = irString(method)
            arguments[4] = irBoolean(concurrently)
        }
    }

    return irExprBody(buildMutableListOf(listType, indexExpressions))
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
 * in IR, check the resolved annotation, and use the runtime naming strategy for an unannotated class.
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
        buildTableNamingStrategyCall(irClass.name.asString())
    }
}

/**
 * Generates: Kronos.tableNamingStrategy.k2db(className)
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext)
private fun IrBuilderWithScope.buildTableNamingStrategyCall(className: String): IrExpression {
    val strategyGetter = irCall(tableNamingStrategyGetterSymbol).apply {
        dispatchReceiver = irGetObject(kronosObjectSymbol)
    }
    return irCall(k2dbFunctionSymbol).apply {
        dispatchReceiver = strategyGetter
        arguments[1] = irString(className)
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
