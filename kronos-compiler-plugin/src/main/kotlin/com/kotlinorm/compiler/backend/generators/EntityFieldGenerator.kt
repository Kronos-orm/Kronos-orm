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

import com.kotlinorm.compiler.backend.symbols.fieldConstructorSymbol
import com.kotlinorm.compiler.backend.symbols.ignoreRulesCompanionSymbol
import com.kotlinorm.compiler.backend.symbols.ignoreRulesFactorySymbol
import com.kotlinorm.compiler.backend.symbols.fieldNamingStrategyGetterSymbol
import com.kotlinorm.compiler.backend.symbols.k2dbFunctionSymbol
import com.kotlinorm.compiler.backend.symbols.kCascadeConstructorSymbol
import com.kotlinorm.compiler.backend.symbols.kColumnTypeSymbol
import com.kotlinorm.compiler.backend.symbols.kronosObjectSymbol
import com.kotlinorm.compiler.backend.symbols.typeOfFunctionSymbol
import com.kotlinorm.compiler.backend.utils.dispatchReceiver
import com.kotlinorm.compiler.backend.utils.findAnnotation
import com.kotlinorm.compiler.backend.utils.isColumnType
import com.kotlinorm.compiler.model.columnTypeForClassifier
import com.kotlinorm.compiler.utils.MappingAnnotations
import com.kotlinorm.compiler.utils.PrimaryKeyTypeClassId
import com.kotlinorm.compiler.utils.CascadeAnnotationFqName
import com.kotlinorm.compiler.utils.ColumnAnnotationFqName
import com.kotlinorm.compiler.utils.ColumnTypeAnnotationFqName
import com.kotlinorm.compiler.utils.DateTimeFormatAnnotationFqName
import com.kotlinorm.compiler.utils.DefaultValueAnnotationFqName
import com.kotlinorm.compiler.utils.ErrorMessages
import com.kotlinorm.compiler.utils.IgnoreAnnotationFqName
import com.kotlinorm.compiler.utils.NonNullAnnotationFqName
import com.kotlinorm.compiler.utils.PrimaryKeyAnnotationFqName
import com.kotlinorm.compiler.utils.SerializeAnnotationFqName
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.ir.builders.IrBuilderWithScope
import org.jetbrains.kotlin.ir.builders.irBoolean
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irGetObject
import org.jetbrains.kotlin.ir.builders.irInt
import org.jetbrains.kotlin.ir.builders.irNull
import org.jetbrains.kotlin.ir.builders.irString
import org.jetbrains.kotlin.ir.builders.irVararg
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrEnumEntry
import org.jetbrains.kotlin.ir.declarations.IrProperty
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrConstructorCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrFunctionAccessExpression
import org.jetbrains.kotlin.ir.expressions.IrGetEnumValue
import org.jetbrains.kotlin.ir.expressions.IrVararg
import org.jetbrains.kotlin.ir.expressions.impl.IrGetEnumValueImpl
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.types.defaultType

/** Core Field constructor slots. The optional kDoc slot before typeInfo retains its default. */
private object FieldParameter {
    const val COLUMN_NAME = 0
    const val NAME = 1
    const val TYPE = 2
    const val PRIMARY_KEY = 3
    const val DATE_FORMAT = 4
    const val TABLE_NAME = 5
    const val CASCADE = 6
    const val K_TYPE = 7
    const val IGNORE_RULES = 8
    const val IS_COLUMN = 9
    const val LENGTH = 10
    const val SCALE = 11
    const val DEFAULT_VALUE = 12
    const val NULLABLE = 13
    const val SERIALIZABLE = 14
    const val TYPE_INFO = 16
}

/** The annotation and the KCascade constructor have the same parameter order and defaults. */
private object CascadeParameter {
    const val PROPERTIES = 0
    const val TARGET_PROPERTIES = 1
    const val ON_DELETE = 2
    const val DEFAULT_VALUE = 3
    const val USAGE = 4
}

/**
 * Build the metadata for one IR-backed property, shared by the columns list and field strategies.
 * A projected field can belong to a different source table, so prefer the supplied table expression
 * and then the metadata owner before looking up the property's declaring class.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext, builder: IrBuilderWithScope)
fun buildFieldFromProperty(
    irProperty: IrProperty,
    metadataClass: IrClass? = null,
    tableNameExpr: IrExpression? = null
): IrExpression {
    val propertyName = irProperty.name.asString()
    val propertyType = irProperty.backingField?.type ?: context.irBuiltIns.anyNType
    val key = irProperty.findAnnotation(PrimaryKeyAnnotationFqName)
    val table = tableNameExpr ?: irProperty.resolveTableName(metadataClass)
    return builder.irCall(fieldConstructorSymbol).apply {
        // Resolve the physical name once. Only unmapped names use the runtime strategy.
        arguments[FieldParameter.COLUMN_NAME] = irProperty.findAnnotation(ColumnAnnotationFqName)
            .stringArg(0)?.let { builder.irString(it) } ?: buildNamingStrategyCall(propertyName)
        arguments[FieldParameter.NAME] = builder.irString(propertyName)
        arguments[FieldParameter.TABLE_NAME] = table
        arguments[FieldParameter.PRIMARY_KEY] = buildPrimaryKeyType(key)
        arguments[FieldParameter.NULLABLE] = builder.irBoolean(
            key == null && irProperty.findAnnotation(NonNullAnnotationFqName) == null
        )
        bindColumnDefinition(irProperty, propertyType)
        bindPropertyStorage(irProperty, propertyType)
    }
}

/** Read the source table for projections and the declaring table for ordinary entity properties. */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext, builder: IrBuilderWithScope)
private fun IrProperty.resolveTableName(metadataClass: IrClass?): IrExpression {
    val owner = metadataClass ?: parent as? IrClass
        ?: error(ErrorMessages.cannotFindClassForProperty(name.asString(), null))
    return builder.getTableNameExpr(owner)
}

/**
 * Apply SQL annotations independently of Kotlin storage. An omitted length, scale or default
 * must remain an omitted constructor argument so that Core owns the default values.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext, builder: IrBuilderWithScope)
private fun IrFunctionAccessExpression.bindColumnDefinition(property: IrProperty, propertyType: IrType) {
    val column = property.findAnnotation(ColumnTypeAnnotationFqName)
    // Only infer the SQL type when the annotation has no explicit enum value.
    arguments[FieldParameter.TYPE] = cloneEnumValue(column.arg(0)) {
        buildKColumnTypeEnum(columnTypeForClassifier(propertyType.classFqName?.asString()))
    }
    arguments[FieldParameter.LENGTH] = column.intArg(1)?.let { builder.irInt(it) }
    arguments[FieldParameter.SCALE] = column.intArg(2)?.let { builder.irInt(it) }
    arguments[FieldParameter.DEFAULT_VALUE] = property.findAnnotation(DefaultValueAnnotationFqName)
        .stringArg(0)?.let { builder.irString(it) }
    arguments[FieldParameter.DATE_FORMAT] = property.findAnnotation(DateTimeFormatAnnotationFqName)
        .stringArg(0)?.let { builder.irString(it) }
    arguments[FieldParameter.IS_COLUMN] = builder.irBoolean(property.isColumnType())
}

/**
 * Attach the mapper's policy and storage type. A delegated property's backing field stores
 * the delegate itself, so exposing that type to the codec would decode the wrong object.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext, builder: IrBuilderWithScope)
private fun IrFunctionAccessExpression.bindPropertyStorage(property: IrProperty, propertyType: IrType) {
    arguments[FieldParameter.SERIALIZABLE] = builder.irBoolean(property.findAnnotation(SerializeAnnotationFqName) != null)
    arguments[FieldParameter.CASCADE] = buildCascade(property.findAnnotation(CascadeAnnotationFqName))
    // Unannotated properties share the immutable Core default.
    property.findAnnotation(IgnoreAnnotationFqName)?.let { annotation ->
        arguments[FieldParameter.IGNORE_RULES] = builder.irCall(ignoreRulesFactorySymbol).apply {
            dispatchReceiver = builder.irGetObject(ignoreRulesCompanionSymbol)
            arguments[1] = cloneEnumVararg(annotation.arg(0)) ?: builder.irNull()
        }
    }
    if (property.isDelegated) {
        arguments[FieldParameter.K_TYPE] = builder.irNull()
        return
    }
    arguments[FieldParameter.K_TYPE] = builder.irCall(typeOfFunctionSymbol).apply { typeArguments[0] = propertyType }
    arguments[FieldParameter.TYPE_INFO] = buildStaticTypeInfo(propertyType)
}

/**
 * Copy @Cascade arguments into a fresh KCascade expression without reparenting annotation nodes.
 * A missing argument uses the matching constructor default, including the full usage list.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext, builder: IrBuilderWithScope)
private fun buildCascade(annotation: IrConstructorCall?): IrExpression {
    if (annotation == null) return builder.irNull()
    return builder.irCall(kCascadeConstructorSymbol).apply {
        arguments[CascadeParameter.PROPERTIES] = cloneStringVararg(annotation.arg(CascadeParameter.PROPERTIES))
        arguments[CascadeParameter.TARGET_PROPERTIES] = cloneStringVararg(annotation.arg(CascadeParameter.TARGET_PROPERTIES))
        arguments[CascadeParameter.ON_DELETE] = cloneEnumValue(annotation.arg(CascadeParameter.ON_DELETE)) { null }
        arguments[CascadeParameter.DEFAULT_VALUE] = cloneStringVararg(annotation.arg(CascadeParameter.DEFAULT_VALUE))
        arguments[CascadeParameter.USAGE] = cloneEnumVararg(annotation.arg(CascadeParameter.USAGE))
    }
}

private fun IrConstructorCall?.arg(index: Int): IrExpression? =
    this?.arguments?.getOrNull(index)

private fun IrConstructorCall?.stringArg(index: Int): String? =
    arg(index)?.stringValueOrNull()

private fun IrConstructorCall?.intArg(index: Int): Int? =
    arg(index)?.intValueOrNull()

/**
 * Generates: Kronos.fieldNamingStrategy.k2db(propertyName)
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext, builder: IrBuilderWithScope)
private fun buildNamingStrategyCall(propertyName: String): IrExpression {
    val strategyGetter = builder.irCall(fieldNamingStrategyGetterSymbol).apply {
        dispatchReceiver = builder.irGetObject(kronosObjectSymbol)
    }
    return builder.irCall(k2dbFunctionSymbol).apply {
        dispatchReceiver = strategyGetter
        arguments[1] = builder.irString(propertyName)
    }
}

/**
 * Resolve an inferred column type against the enum from the active Core dependency.
 * Use its IR symbol so the generated field points to the same enum as the entity's module.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext, builder: IrBuilderWithScope)
private fun buildKColumnTypeEnum(columnTypeName: String): IrExpression {
    val kColumnTypeEnumSymbol = kColumnTypeSymbol
    val kColumnTypeEnum = kColumnTypeEnumSymbol.owner
    // Search only enum entries, excluding generated methods and the companion object.
    val enumEntry = kColumnTypeEnum.declarations
        .filterIsInstance<IrEnumEntry>()
        .first { it.name.asString() == columnTypeName }
    return IrGetEnumValueImpl(
        builder.startOffset, builder.endOffset,
        kColumnTypeEnumSymbol.defaultType,
        enumEntry.symbol
    )
}

/**
 * Resolve the Core key strategy. An absent annotation means a regular property, while a bare
 * `@PrimaryKey` uses DEFAULT. Explicit flags follow the order defined by the annotation.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext, builder: IrBuilderWithScope)
private fun buildPrimaryKeyType(primaryKeyAnnotation: IrConstructorCall?): IrExpression {
    val primaryKeyTypeSymbol = context.referenceClass(PrimaryKeyTypeClassId) ?: error("PrimaryKeyType not found")
    val entries = primaryKeyTypeSymbol.owner.declarations
        .filterIsInstance<IrEnumEntry>()

    val entryName = if (primaryKeyAnnotation == null) {
        "NOT"
    } else {
        // Only literal true selects an option. Omitted arguments retain their false defaults.
        val enabledIndex = primaryKeyAnnotation.arguments
            .indexOfFirst { it is IrConst && it.value == true }
        when {
            enabledIndex < 0 -> "DEFAULT"
            else -> MappingAnnotations.primaryKeyOptions[enabledIndex].second
        }
    }

    val entry = entries.first { it.name.asString() == entryName }
    return IrGetEnumValueImpl(
        builder.startOffset, builder.endOffset,
        primaryKeyTypeSymbol.defaultType,
        entry.symbol
    )
}

@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext, builder: IrBuilderWithScope)
private fun cloneEnumValue(expression: IrExpression?, fallback: () -> IrExpression?): IrExpression? {
    val enumValue = expression as? IrGetEnumValue ?: return fallback()
    return IrGetEnumValueImpl(
        builder.startOffset,
        builder.endOffset,
        enumValue.type,
        enumValue.symbol
    )
}

@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext, builder: IrBuilderWithScope)
private fun cloneStringVararg(expression: IrExpression?): IrExpression? {
    val vararg = expression as? IrVararg ?: return null
    return builder.irVararg(
        vararg.varargElementType,
        vararg.elements.mapNotNull { element ->
            (element as? IrConst)?.value?.toString()?.let { builder.irString(it) }
        }
    )
}

@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext, builder: IrBuilderWithScope)
private fun cloneEnumVararg(expression: IrExpression?): IrExpression? {
    val vararg = expression as? IrVararg ?: return null
    return builder.irVararg(
        vararg.varargElementType,
        vararg.elements.mapNotNull { element ->
            cloneEnumValue(element as? IrExpression) { null }
        }
    )
}

private fun IrExpression?.stringValueOrNull(): String? = (this as? IrConst)?.value as? String

private fun IrExpression?.intValueOrNull(): Int? {
    return (this as? IrConst)?.value as? Int
}
