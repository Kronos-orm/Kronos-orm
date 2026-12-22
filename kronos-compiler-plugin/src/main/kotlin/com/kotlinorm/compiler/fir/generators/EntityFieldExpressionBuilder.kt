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

@file:OptIn(SymbolInternals::class, UnresolvedExpressionTypeAccess::class, DirectDeclarationsAccess::class)

package com.kotlinorm.compiler.fir.generators

import com.kotlinorm.compiler.fir.resolvers.EntityFieldMetadata
import com.kotlinorm.compiler.fir.resolvers.EntityProperty
import com.kotlinorm.compiler.fir.resolvers.ResolvedEntity
import com.kotlinorm.compiler.fir.resolvers.annotationArrayElements
import com.kotlinorm.compiler.fir.resolvers.constantStrings
import com.kotlinorm.compiler.fir.resolvers.containsLocalEntityClassifier
import com.kotlinorm.compiler.fir.resolvers.hasResolvedArgumentMapping
import com.kotlinorm.compiler.fir.resolvers.resolveEntityField
import com.kotlinorm.compiler.fir.resolvers.resolvedEntityMapping
import com.kotlinorm.compiler.model.MappingAction
import com.kotlinorm.compiler.utils.CascadeAnnotationClassId
import com.kotlinorm.compiler.utils.FieldClassId
import com.kotlinorm.compiler.utils.FieldPolicySymbols
import com.kotlinorm.compiler.utils.IgnoreRulesCompanionId
import com.kotlinorm.compiler.utils.KCascadeClassId
import com.kotlinorm.compiler.utils.KColumnTypeClassId
import com.kotlinorm.compiler.utils.KotlinStdlib
import com.kotlinorm.compiler.utils.MappingAnnotations
import com.kotlinorm.compiler.utils.NamingStrategyMembers
import com.kotlinorm.compiler.utils.PrimaryKeyTypeClassId
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.declarations.DirectDeclarationsAccess
import org.jetbrains.kotlin.fir.declarations.FirNamedFunction
import org.jetbrains.kotlin.fir.declarations.extractEnumValueArgumentInfo
import org.jetbrains.kotlin.fir.declarations.findArgumentByName
import org.jetbrains.kotlin.fir.declarations.getAnnotationByClassId
import org.jetbrains.kotlin.fir.expressions.FirAnnotation
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.expressions.buildResolvedArgumentList
import org.jetbrains.kotlin.fir.expressions.builder.buildArgumentList
import org.jetbrains.kotlin.fir.expressions.builder.buildFunctionCall
import org.jetbrains.kotlin.fir.expressions.builder.buildLiteralExpression
import org.jetbrains.kotlin.fir.expressions.builder.buildVarargArgumentsExpression
import org.jetbrains.kotlin.fir.references.builder.buildResolvedNamedReference
import org.jetbrains.kotlin.fir.resolve.providers.symbolProvider
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirRegularClassSymbol
import org.jetbrains.kotlin.fir.types.ConeKotlinTypeProjectionOut
import org.jetbrains.kotlin.fir.types.coneType
import org.jetbrains.kotlin.fir.types.constructClassLikeType
import org.jetbrains.kotlin.fir.types.constructType
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.types.ConstantValueKind

/**
 * Construct a resolved Field call shared by the column list and field-specific strategies.
 * Unsupported generic, cascade, or metadata shapes return null so the caller
 * can keep the complete backend initializer without silently losing metadata.
 */
internal fun ResolvedEntity.buildEntityFieldExpression(
    property: EntityProperty,
    descriptors: EntityTypeDescriptors?,
): FirExpression? {
    val mapping = property.declaration.resolvedEntityMapping(session) ?: return null
    val field = property.resolveEntityField(session, mapping) ?: return null
    return field.toFieldExpression(this, descriptors)
}

/**
 * Emit the resolved mapping exactly once. Delegated storage belongs to the delegate,
 * so it must never be exposed as the declared property's KType or static descriptor.
 */
internal fun EntityFieldMetadata.toFieldExpression(
    entity: ResolvedEntity,
    descriptors: EntityTypeDescriptors?,
    template: ColumnTemplateNames? = null,
): FirExpression? {
    val session = entity.session
    // The concrete entity owns the naming policy, even for a property declared on a parent.
    val arguments = columnArguments(entity, template) ?: return null
    arguments["tableName"] = if (template?.inheritedTable == true) {
        stringLiteral(entity.owner.classId.shortClassName.asString())
    } else {
        entity.tableNameExpression() ?: return null
    }
    property.getAnnotationByClassId(CascadeAnnotationClassId, session)?.let {
        arguments["cascade"] = it.buildCascade(session) ?: return null
    }
    // Unannotated fields can share Core's immutable empty rules.
    if (ignored.isNotEmpty()) arguments["ignoreRules"] = buildIgnoreRules(session, this) ?: return null
    if (!addStorageMetadata(session, arguments, descriptors, insideHolder = template != null)) return null
    return construct(session, FieldClassId, arguments)
}

/**
 * Bind SQL column identity, type and dimensions before adding the table-specific
 * arguments. Missing explicit column names use the configured naming strategy.
 */
private fun EntityFieldMetadata.columnArguments(
    entity: ResolvedEntity,
    template: ColumnTemplateNames?,
): MutableMap<String, FirExpression>? {
    val session = entity.session
    val field = this
    val arguments = linkedMapOf<String, FirExpression>()
    // Explicit names win even when the concrete table also specifies a policy.
    val propertyName = property.name.asString()
    arguments["columnName"] = when {
        field.columnName != null -> stringLiteral(field.columnName)
        template?.inheritedColumns?.contains(propertyName) == true -> stringLiteral(propertyName)
        else -> entity.namingExpression(NamingStrategyMembers.field, propertyName, field.columnNaming) ?: return null
    }
    arguments["name"] = stringLiteral(property.name.asString())
    arguments["type"] = enumEntry(session, KColumnTypeClassId, field.columnType) ?: return null
    arguments["primaryKey"] = enumEntry(session, PrimaryKeyTypeClassId, field.primaryKey) ?: return null
    dateFormat?.let { arguments["dateFormat"] = stringLiteral(it) }
    // Zero dimensions use the Field constructor defaults.
    arguments["isColumn"] = booleanLiteral(field.isColumn)
    if (field.length != 0) arguments["length"] = intLiteral(field.length)
    if (field.scale != 0) arguments["scale"] = intLiteral(field.scale)
    field.defaultValue?.let { arguments["defaultValue"] = stringLiteral(it) }
    arguments["nullable"] = booleanLiteral(field.nullable)
    arguments["serializable"] = booleanLiteral(field.serialized)
    return arguments
}

/**
 * Keep delegated properties free of storage metadata. A local class has an
 * exact KType even though it lacks a stable module-level descriptor key.
 */
private fun EntityFieldMetadata.addStorageMetadata(
    session: FirSession,
    arguments: MutableMap<String, FirExpression>,
    descriptors: EntityTypeDescriptors?,
    insideHolder: Boolean,
): Boolean {
    if (property.delegate != null) return true
    arguments["kType"] = descriptors?.runtimeType(valueType, insideHolder) ?: typeOfExpression(session, valueType) ?: return false
    // A local or anonymous entity cannot own a static nested classifier.
    val descriptor = if (descriptors == null) entityStaticTypeInfo(session, valueType) else descriptors.read(valueType, insideHolder)
    if (descriptor == null) return valueType.containsLocalEntityClassifier(session)
    arguments["typeInfo"] = descriptor
    return true
}

/**
 * Keep delegated and computed properties available for SQL metadata even when
 * no field can be assigned directly. Defer the list as a unit if an inherited
 * column or unresolved mapping could change the emitted order or field types.
 */
internal fun ResolvedEntity.buildEntityColumnsExpression(descriptors: EntityTypeDescriptors?): FirExpression? {
    val columns = properties ?: return null
    if (table == null) return null
    // An unresolved property invalidates the entire list. Only ALL actually excludes a field.
    val metadata = ArrayList<EntityFieldMetadata>(columns.size)
    for (property in columns) {
        val mapping = property.declaration.resolvedEntityMapping(session) ?: return null
        // A fully ignored column never needs SQL dimensions or codec metadata.
        if (mapping.ignores(MappingAction.ALL)) continue
        metadata += property.resolveEntityField(session, mapping) ?: return null
    }
    // Only all-static inputs can be placed in the private descriptor object.
    if (descriptors != null) generatedColumnList(metadata, descriptors)?.let { return it }
    val fields = metadata.map { it.toFieldExpression(this, descriptors) ?: return null }
    return listExpression(session, FieldClassId.constructClassLikeType(emptyArray(), false), fields, mutable = true)
}

/**
 * Translate @Cascade into the corresponding KCascade constructor. The two property
 * arrays must be resolved together, and explicit empty arrays must remain distinct
 * from omitted options such as the default list of applicable operations.
 */
private fun FirAnnotation.buildCascade(session: FirSession): FirExpression? {
    if (!hasResolvedArgumentMapping()) return null
    val arguments = linkedMapOf<String, FirExpression>()
    for (name in listOf(MappingAnnotations.cascadeProperties, MappingAnnotations.cascadeTargetProperties)) {
        val values = constantStrings(session, name) ?: return null
        arguments[name.asString()] = stringArray(session, values)
    }
    // Omitted arguments use KCascade's constructor defaults at runtime.
    if (findArgumentByName(FieldPolicySymbols.defaultValue) != null) {
        val values = constantStrings(session, FieldPolicySymbols.defaultValue) ?: return null
        arguments["defaultValue"] = stringArray(session, values)
    }
    findArgumentByName(FieldPolicySymbols.usage)?.let {
        arguments["usage"] = enumArray(session, FieldPolicySymbols.operation, it) ?: return null
    }
    findArgumentByName(FieldPolicySymbols.onDelete)?.let {
        val name = it.extractEnumValueArgumentInfo()?.enumEntryName?.asString() ?: return null
        arguments["onDelete"] = enumEntry(session, FieldPolicySymbols.deleteAction, name) ?: return null
    }
    return construct(session, KCascadeClassId, arguments)
}

/** Build a typed Array<String> expression for annotation string lists. */
internal fun stringArray(session: FirSession, values: List<String>): FirExpression {
    val stringType = session.builtinTypes.stringType.coneType
    return buildVarargArgumentsExpression {
        coneElementTypeOrNull = stringType
        coneTypeOrNull = KotlinStdlib.array.constructClassLikeType(
            arrayOf(ConeKotlinTypeProjectionOut(stringType)), false
        )
        arguments += values.map(::stringLiteral)
    }
}

/** Build a typed enum array from resolved annotation enum constants. */
private fun enumArray(session: FirSession, enumClassId: ClassId, expression: FirExpression): FirExpression? {
    val values = expression.annotationArrayElements() ?: return null
    val enumClass = session.symbolProvider.getClassLikeSymbolByClassId(enumClassId) as? FirRegularClassSymbol
        ?: return null
    val enumType = enumClass.constructType(emptyArray(), false)
    // A missing enum constant invalidates the policy rather than narrowing its operations.
    val entries = values.map { value ->
        val name = value.extractEnumValueArgumentInfo()?.enumEntryName?.asString() ?: return null
        enumEntry(session, enumClassId, name) ?: return null
    }
    return buildVarargArgumentsExpression {
        coneElementTypeOrNull = enumType
        coneTypeOrNull = KotlinStdlib.array.constructClassLikeType(
            arrayOf(ConeKotlinTypeProjectionOut(enumType)), false
        )
        arguments += entries
    }
}

/** Materialize immutable ignore rules through their public annotation factory. */
private fun buildIgnoreRules(session: FirSession, field: EntityFieldMetadata): FirExpression? {
    if (field.ignored.isEmpty()) return null
    val ignoreClass = session.symbolProvider.getClassLikeSymbolByClassId(IgnoreRulesCompanionId)
        as? FirRegularClassSymbol ?: return null
    val factory = ignoreClass.fir.declarations.filterIsInstance<FirNamedFunction>()
        .singleOrNull { it.name.asString() == "fromAnnotation" && it.valueParameters.size == 1 } ?: return null
    val actionClassId = FieldPolicySymbols.ignoreAction
    val actionClass = session.symbolProvider.getClassLikeSymbolByClassId(actionClassId)
        as? FirRegularClassSymbol ?: return null
    // Pass the enum entries in annotation order. Core owns the runtime bit layout.
    val actionType = actionClass.constructType(emptyArray(), false)
    val values = field.ignored.map { enumEntry(session, actionClassId, it) ?: return null }
    val array = buildVarargArgumentsExpression {
        coneElementTypeOrNull = actionType
        coneTypeOrNull = KotlinStdlib.array.constructClassLikeType(
            arrayOf(ConeKotlinTypeProjectionOut(actionType)), false
        )
        arguments += values
    }
    val receiver = objectQualifier(ignoreClass)
    return buildFunctionCall {
        coneTypeOrNull = factory.symbol.resolvedReturnType
        explicitReceiver = receiver
        dispatchReceiver = receiver
        argumentList = buildResolvedArgumentList(
            buildArgumentList { arguments += array },
            linkedMapOf(array to factory.valueParameters.single()),
        )
        calleeReference = buildResolvedNamedReference {
            name = factory.name
            resolvedSymbol = factory.symbol
        }
    }
}

private fun intLiteral(value: Int) =
    buildLiteralExpression(null, ConstantValueKind.Int, value, setType = true)
