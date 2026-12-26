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
import com.kotlinorm.compiler.backend.utils.entityProperties
import com.kotlinorm.compiler.backend.utils.isIgnoredForAll
import com.kotlinorm.compiler.backend.utils.valueParameters
import com.kotlinorm.compiler.fir.resolvers.EntityIndex
import com.kotlinorm.compiler.fir.resolvers.entityIndexes
import com.kotlinorm.compiler.fir.resolvers.resolvedTableComment
import com.kotlinorm.compiler.utils.AnnotationFqNames
import com.kotlinorm.compiler.utils.KTableIndexClassId
import com.kotlinorm.compiler.utils.KotlinStdlib
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.fir.backend.FirMetadataSource
import org.jetbrains.kotlin.ir.builders.IrBuilderWithScope
import org.jetbrains.kotlin.ir.builders.irBoolean
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irExprBody
import org.jetbrains.kotlin.ir.builders.irString
import org.jetbrains.kotlin.ir.builders.irVararg
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrProperty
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
import org.jetbrains.kotlin.name.Name

/**
 * Materialize table metadata left unresolved by FIR.
 *
 *     @Table("users") class User(val id: Int) : KPojo
 *     // Generated initializers, omitting optional field metadata
 *     val __tableName = "users"
 *     val __columns = mutableListOf(Field("id", "id"))
 *
 * A projection owns its columns but takes the table identity from the source class.
 * Build the same complete list for both paths. A simple JVM projection keeps it
 * private as template input and allocates only a deferred list per new instance.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext)
internal fun DeclarationIrBuilder.createColumns(
    irClass: IrClass,
    metadataClass: IrClass,
    projectionTypes: ProjectionColumnTypes?,
    sourceColumns: Set<Name>
): IrExpressionBody {
    // Inspect the complete storage list, including hidden hydration keys, before selecting a path.
    val properties = irClass.entityProperties.filterNot { it.isIgnoredForAll() }.toList()
    val projection = if (irClass === metadataClass) null else {
        ProjectionColumns(projectionTypes, projectionTypes?.let { projectionTemplate(metadataClass, properties) })
    }
    // Use the same naming precedence as the source. Only literal results may be
    // copied into a context. Never replay namingWith or a global strategy here.
    val source = if (sourceColumns.isEmpty()) emptyMap() else metadataClass.entityProperties
        .filter { it.name in sourceColumns }.associateBy { it.name }
    val fields = properties.map { property ->
        val original = source[property.name]?.columnDeclaration()
        val fixed = original?.let { getColumnNameExpr(metadataClass, it) as? IrConst }
        buildFieldFromProperty(property, metadataClass, projection, fixed)
    }
    val columns = buildMutableListOf(fieldClassSymbol.defaultType, fields)
    return irExprBody(projection?.newColumns(columns) ?: columns)
}

/** Inherited columns use their declaration's annotations and the concrete table's naming rule. */
@OptIn(UnsafeDuringIrConstructionAPI::class)
private tailrec fun IrProperty.columnDeclaration(): IrProperty? {
    if (!isFakeOverride) return this
    val original = overriddenSymbols.singleOrNull()?.owner ?: return null
    return original.columnDeclaration()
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
internal fun DeclarationIrBuilder.createKTypeProperty(
    irClass: IrClass,
    projectionTypes: ProjectionColumnTypes?
): IrExpressionBody = irExprBody(projectionTypes.kotlinType(irClass.defaultType))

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
