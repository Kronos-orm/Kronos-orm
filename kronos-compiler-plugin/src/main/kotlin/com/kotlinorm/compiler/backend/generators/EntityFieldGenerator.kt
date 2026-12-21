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

@file:Suppress("DEPRECATION", "TooManyFunctions")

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
import org.jetbrains.kotlin.ir.expressions.IrGetEnumValue
import org.jetbrains.kotlin.ir.expressions.IrVararg
import org.jetbrains.kotlin.ir.expressions.impl.IrGetEnumValueImpl
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.defaultType
import org.jetbrains.kotlin.ir.util.isAnnotation
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.name.FqName

/**
 * Builds a Field IR from an IrProperty
 *
 * This is the core function that constructs a Field IR node from property metadata.
 * It reads annotations and property type to determine field characteristics.
 *
 * @param irProperty The property to build field from
 * @return Field IR expression
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext, builder: IrBuilderWithScope)
fun buildFieldFromProperty(
    irProperty: IrProperty,
    metadataClass: IrClass? = null,
    tableNameExpr: IrExpression? = null
): IrExpression {
    val propertyName = irProperty.name.asString()

    // Get property type
    val propertyType = irProperty.backingField?.type ?: context.irBuiltIns.anyNType

    // Map type to KColumnType
    val columnTypeName = columnTypeForClassifier(propertyType.classFqName?.asString())

    // Check @Column annotation for custom column name
    val columnAnnotation = irProperty.annotation(ColumnAnnotationFqName)

    // columnName: @Column("custom") or Kronos.fieldNamingStrategy.k2db(propertyName)
    val columnNameExpr: IrExpression = columnAnnotation.stringArg(0)?.let { builder.irString(it) }
        ?: buildNamingStrategyCall(propertyName)

    // Check @ColumnType annotation
    val columnTypeAnnotation = irProperty.annotation(ColumnTypeAnnotationFqName)
    val columnTypeExpr = cloneEnumValue(columnTypeAnnotation.arg(0)) {
        buildKColumnTypeEnum(columnTypeName)
    }
    val columnLengthExpr = columnTypeAnnotation.intArg(1)?.let { builder.irInt(it) }
    val columnScaleExpr = columnTypeAnnotation.intArg(2)?.let { builder.irInt(it) }

    // Check @PrimaryKey annotation
    val primaryKeyAnnotation = irProperty.annotation(PrimaryKeyAnnotationFqName)
    val primaryKeyExpr = buildPrimaryKeyType(primaryKeyAnnotation)

    // Check @DateTimeFormat annotation
    val dateTimeFormatAnnotation = irProperty.annotation(DateTimeFormatAnnotationFqName)
    val dateFormatExpr = dateTimeFormatAnnotation.stringArg(0)?.let { builder.irString(it) }

    // Table name
    val parent = irProperty.parent as? IrClass
    val tableNameOwner = metadataClass ?: parent
    val resolvedTableNameExpr = tableNameExpr ?: builder.getTableNameExpr(
        tableNameOwner ?: error(ErrorMessages.cannotFindClassForProperty(propertyName, null))
    )

    // Check @Default annotation
    val defaultValueAnnotation = irProperty.annotation(DefaultValueAnnotationFqName)
    val defaultValueExpr = defaultValueAnnotation.stringArg(0)?.let { builder.irString(it) }

    // Check @NonNull annotation
    val nonNullAnnotation = irProperty.annotation(NonNullAnnotationFqName)
    val nullable = nonNullAnnotation == null && primaryKeyAnnotation == null

    // Check @Serialize annotation
    val serializeAnnotation = irProperty.annotation(SerializeAnnotationFqName)
    val serializable = serializeAnnotation != null

    // Check @Cascade annotation
    val cascadeAnnotation = irProperty.annotation(CascadeAnnotationFqName)

    // Check @Ignore annotation
    val ignoreAnnotation = irProperty.annotation(IgnoreAnnotationFqName)

    // Cascade-related fields keep the same column-name extraction rules as generated KPojo metadata.
    val cascadeExpr: IrExpression = if (cascadeAnnotation != null) {
        builder.irCall(kCascadeConstructorSymbol).apply {
            arguments[0] = cloneStringVararg(cascadeAnnotation.arg(0))
            arguments[1] = cloneStringVararg(cascadeAnnotation.arg(1))
            arguments[2] = cloneEnumValue(cascadeAnnotation.arg(2)) { null }
            arguments[3] = cloneStringVararg(cascadeAnnotation.arg(3))
            arguments[4] = cloneEnumVararg(cascadeAnnotation.arg(4))
        }
    } else {
        builder.irNull()
    }

    val kTypeExpr: IrExpression = if (irProperty.isDelegated) {
        builder.irNull()
    } else {
        builder.irCall(typeOfFunctionSymbol).apply {
            typeArguments[0] = propertyType
        }
    }
    val typeInfoExpr = if (irProperty.isDelegated) null else buildStaticTypeInfo(propertyType)

    // Unannotated fields share the constructor default. @Ignore alone is excluded from entity metadata.
    val ignoreRules = ignoreAnnotation?.let { annotation ->
        builder.irCall(ignoreRulesFactorySymbol).apply {
            dispatchReceiver = builder.irGetObject(ignoreRulesCompanionSymbol)
            arguments[1] = cloneEnumVararg(annotation.arg(0)) ?: builder.irNull()
        }
    }

    val isColumn = irProperty.isColumnType()

    // Build Field constructor call with all parameters
    return builder.irCall(fieldConstructorSymbol).apply {
        arguments[0] = columnNameExpr                          // columnName
        arguments[1] = builder.irString(propertyName)          // name
        arguments[2] = columnTypeExpr                          // type
        arguments[3] = primaryKeyExpr                          // primaryKey
        arguments[4] = dateFormatExpr                          // dateFormat
        arguments[5] = resolvedTableNameExpr                   // tableName
        arguments[6] = cascadeExpr                             // cascade
        arguments[7] = kTypeExpr                               // kType
        if (ignoreRules != null) arguments[8] = ignoreRules
        arguments[9] = builder.irBoolean(isColumn)             // isColumn
        if (columnLengthExpr != null) arguments[10] = columnLengthExpr  // length
        if (columnScaleExpr != null) arguments[11] = columnScaleExpr    // scale
        arguments[12] = defaultValueExpr                       // defaultValue
        arguments[13] = builder.irBoolean(nullable)            // nullable
        arguments[14] = builder.irBoolean(serializable)        // serializable
        if (typeInfoExpr != null) arguments[16] = typeInfoExpr // typeInfo
    }
}

@OptIn(UnsafeDuringIrConstructionAPI::class)
private fun IrProperty.annotation(fqName: FqName): IrConstructorCall? =
    annotations.firstOrNull { it.isAnnotation(fqName) }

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
 * Builds a KColumnType enum value expression
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext, builder: IrBuilderWithScope)
private fun buildKColumnTypeEnum(columnTypeName: String): IrExpression {
    val kColumnTypeEnumSymbol = kColumnTypeSymbol
    val kColumnTypeEnum = kColumnTypeEnumSymbol.owner
    val enumEntry = kColumnTypeEnum.declarations
        .filterIsInstance<org.jetbrains.kotlin.ir.declarations.IrEnumEntry>()
        .first { it.name.asString() == columnTypeName }
    return IrGetEnumValueImpl(
        builder.startOffset, builder.endOffset,
        kColumnTypeEnumSymbol.defaultType,
        enumEntry.symbol
    )
}

/**
 * Builds a PrimaryKeyType enum value from @PrimaryKey annotation
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext, builder: IrBuilderWithScope)
private fun buildPrimaryKeyType(primaryKeyAnnotation: IrConstructorCall?): IrExpression {
    val primaryKeyTypeSymbol = context.referenceClass(PrimaryKeyTypeClassId) ?: error("PrimaryKeyType not found")
    val entries = primaryKeyTypeSymbol.owner.declarations
        .filterIsInstance<org.jetbrains.kotlin.ir.declarations.IrEnumEntry>()

    val entryName = if (primaryKeyAnnotation == null) {
        "NOT"
    } else {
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
