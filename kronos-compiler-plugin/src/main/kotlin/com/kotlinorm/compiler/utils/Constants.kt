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

package com.kotlinorm.compiler.utils

import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

private const val MAX_JOIN_SOURCE_ARITY = 16

/**
 * FQN constants for Kronos classes and interfaces
 */

// Core interfaces
val KPojoFqName = FqName("com.kotlinorm.interfaces.KPojo")
val KronosAtomicQueryTaskFqName = FqName("com.kotlinorm.beans.task.KronosAtomicQueryTask")
val KronosQueryTaskFqName = FqName("com.kotlinorm.beans.task.KronosQueryTask")
val SqlExecutorFqName = FqName("com.kotlinorm.database.SqlExecutor")

// DSL classes
val FieldFqName = FqName("com.kotlinorm.beans.dsl.Field")
val IgnoreRulesCompanionId = ClassId.topLevel(FqName("com.kotlinorm.enums.IgnoreRules"))
    .createNestedClassId(Name.identifier("Companion"))
val SourceIdentityScopeFqName = FqName("com.kotlinorm.beans.dsl.SourceIdentityScope")
val KronosFunctionExprFqName = FqName("com.kotlinorm.beans.dsl.KronosFunctionExpr")
val KronosFunctionExpressionsFqName = FqName("com.kotlinorm.functions.KronosFunctionExpressions")
val KCascadeFqName = FqName("com.kotlinorm.beans.dsl.KCascade")
val KTableForSelectFqName = FqName("com.kotlinorm.beans.dsl.KTableForSelect")
val PhysicalSelectionFqName = FqName("com.kotlinorm.beans.dsl.PhysicalSelection")
val KTableForInsertSelectFqName = FqName("com.kotlinorm.beans.dsl.KTableForInsertSelect")
val KTableForSetFqName = FqName("com.kotlinorm.beans.dsl.KTableForSet")
val KTableForConditionFqName = FqName("com.kotlinorm.beans.dsl.KTableForCondition")
val KTableForSortFqName = FqName("com.kotlinorm.beans.dsl.KTableForSort")
val KTableForReferenceFqName = FqName("com.kotlinorm.beans.dsl.KTableForReference")
val KSelectableFqName = FqName("com.kotlinorm.beans.dsl.KSelectable")
val SyntaxExprPackageFqName = FqName("com.kotlinorm.syntax.expr")
val SyntaxSqlExprFqName = FqName("com.kotlinorm.syntax.expr.SqlExpr")
val SyntaxSqlExprColumnFqName = FqName("com.kotlinorm.syntax.expr.SqlExpr.Column")
val SqlWindowFqName = FqName("com.kotlinorm.syntax.expr.SqlWindow")
val SqlOrderingItemFqName = FqName("com.kotlinorm.syntax.order.SqlOrderingItem")
val SqlOrderingFqName = FqName("com.kotlinorm.syntax.order.SqlOrdering")

val PairFqName = FqName("kotlin.Pair")
val StringFqName = FqName("kotlin.String")
val KronosFunctionAnnotationFqName = FqName("com.kotlinorm.annotations.KronosFunction")

val InsertFunctionNames = setOf(Name.identifier("insert"), Name.identifier("insertInto"))
val InsertClauseFqName = FqName("com.kotlinorm.orm.insert.InsertClause")

// Select operation and generated projection support
val SelectPackageFqName = FqName("com.kotlinorm.orm.select")
val JoinPackageFqName = FqName("com.kotlinorm.orm.join")
val FilteredQueryFqName = SelectPackageFqName.child(Name.identifier("FilteredQuery"))
val FilteredRowsFqName = SelectPackageFqName.child(Name.identifier("FilteredRows"))
val FilteredRowsClassId = ClassId.topLevel(FilteredRowsFqName)
val SelectFunctionName = Name.identifier("select")
val SelectAliasFunctionName = "alias"
val SelectAliasFunctionNameIdentifier = Name.identifier(SelectAliasFunctionName)
val SelectTakeFunctionName = Name.identifier("take")
val SelectGroupByFunctionName = Name.identifier("groupBy")
val SelectOrderByFunctionName = Name.identifier("orderBy")
val SelectOrderByDescFunctionName = Name.identifier("orderByDesc")
val SelectSortingFunctionNames = setOf(SelectOrderByFunctionName, SelectOrderByDescFunctionName)
val SelectGeneratedProjectionFunctionName = Name.identifier("selectGeneratedProjection")
val SelectGeneratedProjectionCallableId = CallableId(
    SelectPackageFqName,
    null,
    SelectGeneratedProjectionFunctionName
)
val JoinSelectGeneratedProjectionCallableId = CallableId(
    JoinPackageFqName,
    null,
    SelectGeneratedProjectionFunctionName
)
val SelectClauseFqName = FqName("com.kotlinorm.orm.select.SelectClause")
val JoinSourceFqName = FqName("com.kotlinorm.orm.join.JoinSource")
val JoinedSelectQueryFqName = FqName("com.kotlinorm.orm.join.JoinedSelectQuery")
val UnionClauseFqName = FqName("com.kotlinorm.orm.union.UnionClause")
val OffsetPageQueryFqName = FqName("com.kotlinorm.orm.pagination.OffsetPageQuery")
val CursorPageQueryFqName = FqName("com.kotlinorm.orm.pagination.CursorPageQuery")
val GeneratedProjectionPackageFqName = FqName("com.kotlinorm.generated.projection")
val GeneratedFactoryPackageFqName = FqName("com.kotlinorm.generated.factory")
val GeneratedProjectionClassPrefix = "KronosSelectResult_"
val GeneratedContextClassPrefix = "KronosSelectContext_"
val GeneratedProjectionFieldIdentifierRegex = Regex("[A-Za-z_][A-Za-z0-9_]*")
val ToListFunctionName = "toList"
val FirstFunctionName = "first"
val FirstOrNullFunctionName = "firstOrNull"
val FindFunctionName = "find"
val QueryListFunctionName = "queryList"
val QueryOneFunctionName = "queryOne"
val QueryOneOrNullFunctionName = "queryOneOrNull"
val SqlExecutorQueryFunctionNames =
    setOf(QueryListFunctionName, QueryOneFunctionName, QueryOneOrNullFunctionName)
val SelectQueryFunctionNames = setOf(ToListFunctionName, FirstFunctionName, FirstOrNullFunctionName)
val CompareToFunctionName = Name.identifier("compareTo")
val ContainsFunctionName = Name.identifier("contains")
val EqualsFunctionName = Name.identifier("equals")
val SortAscendingFunctionName = Name.identifier("asc")
val SortDescendingFunctionName = Name.identifier("desc")
val WindowPartitionByFunctionName = "partitionBy"
val WithinGroupFunctionName = "withinGroup"
val FilterModifierFunctionName = "filter"
val OverFunctionName = "over"
val SubqueryQuantifierFunctionNames = setOf(
    Name.identifier("any"),
    Name.identifier("some"),
    Name.identifier("all")
)
val KPojoTableNamePropertyName = Name.identifier("__tableName")
val KPojoTableCommentPropertyName = Name.identifier("__tableComment")
// Enums
val KColumnTypeFqName = FqName("com.kotlinorm.enums.KColumnType")

// Annotations
val TableAnnotationFqName = FqName("com.kotlinorm.annotations.Table")
val ColumnAnnotationFqName = FqName("com.kotlinorm.annotations.Column")
val ColumnTypeAnnotationFqName = FqName("com.kotlinorm.annotations.ColumnType")
val IgnoreAnnotationFqName = FqName("com.kotlinorm.annotations.Ignore")
val PrimaryKeyAnnotationFqName = FqName("com.kotlinorm.annotations.PrimaryKey")
val CascadeAnnotationFqName = FqName("com.kotlinorm.annotations.Cascade")
val DateTimeFormatAnnotationFqName = FqName("com.kotlinorm.annotations.DateTimeFormat")
val DefaultValueAnnotationFqName = FqName("com.kotlinorm.annotations.Default")
val NonNullAnnotationFqName = FqName("com.kotlinorm.annotations.NonNull")
val SerializeAnnotationFqName = FqName("com.kotlinorm.annotations.Serialize")
val UnsafeProjectionOverrideAnnotationFqName = FqName("com.kotlinorm.annotations.UnsafeProjectionOverride")
val KronosCommonStrategyFqName = FqName("com.kotlinorm.beans.config.KronosCommonStrategy")
val KronosObjectFqName = FqName("com.kotlinorm.Kronos")
val GeneratedTypeProviderFqName = FqName("com.kotlinorm.utils.GeneratedTypeProvider")
private val KronosUtilsPackage = FqName("com.kotlinorm.utils")
internal val KPojoConstructionPlanId = ClassId.topLevel(KronosUtilsPackage.child(Name.identifier("KPojoConstructionPlan")))
internal val GeneratedColumnTemplateId = ClassId.topLevel(KronosUtilsPackage.child(Name.identifier("GeneratedColumnTemplate")))
internal val NewColumnsName = Name.identifier("newColumns")
internal val NewColumnsWithRelationsName = Name.identifier("newColumnsWithRelations")
internal val NewColumnsFromRelationsName = Name.identifier("newColumnsFromRelations")
internal val GeneratedRelationTypesId = ClassId.topLevel(KronosUtilsPackage.child(Name.identifier("GeneratedRelationTypes")))
internal val GeneratedRelationTypeId = CallableId(KronosUtilsPackage, Name.identifier("generatedRelationType"))
internal val AppendGeneratedEntityFieldId = CallableId(KronosUtilsPackage, Name.identifier("appendGeneratedEntityField"))
internal val GeneratedEntitySnapshotId = CallableId(KronosUtilsPackage, Name.identifier("generatedEntitySnapshot"))
internal val GeneratedEntityMapId = CallableId(KronosUtilsPackage, Name.identifier("generatedEntityMap"))
internal val GeneratedTypeListId = CallableId(KronosUtilsPackage, Name.identifier("generatedTypeList"))
internal val GeneratedScalarTypeInfoId = CallableId(KronosUtilsPackage, Name.identifier("generatedScalarTypeInfo"))
internal val GetSafeValueId = CallableId(KronosUtilsPackage, Name.identifier("getSafeValue"))
/** Entity, destination KType, input map, property key and serialization flag. */
internal const val GET_SAFE_VALUE_PARAMETER_COUNT = 5
val InitializeMetadataId = CallableId(KronosUtilsPackage, Name.identifier("initializeKronosMetadata"))
val GeneratedRegistryClassId = ClassId.topLevel(FqName("com.kotlinorm.utils.GeneratedTypeMetadataRegistry"))

/** The build plugin declares one aggregate next to each Native module entry. */
internal fun FqName.nativeDependencyAggregate() = FqName(asString() + "Dependencies")

val GeneratedTypeRegistrarFqName = FqName("com.kotlinorm.utils.GeneratedTypeRegistrar")
val KPojoFactoryFqName = FqName("com.kotlinorm.utils.KPojoFactory")
val EnumFactoryFqName = FqName("com.kotlinorm.utils.EnumFactory")
val StaticTypeInfoFqName = FqName("com.kotlinorm.utils.StaticTypeInfo")
val StaticTypeRefFqName = FqName("com.kotlinorm.utils.StaticTypeRef")
val StaticTypeArgumentFqName = FqName("com.kotlinorm.utils.StaticTypeArgument")
val StaticTypeVarianceFqName = FqName("com.kotlinorm.utils.StaticTypeVariance")
val StaticContainerKindFqName = FqName("com.kotlinorm.utils.StaticContainerKind")
val StaticTypeMetadataRegistryFqName = FqName("com.kotlinorm.utils.StaticTypeMetadataRegistry")

// Annotation FqNames grouped for class transformer
object AnnotationFqNames {
    val Table = TableAnnotationFqName
    val Column = ColumnAnnotationFqName
    val ColumnType = ColumnTypeAnnotationFqName
    val Ignore = IgnoreAnnotationFqName
    val PrimaryKey = PrimaryKeyAnnotationFqName
    val Cascade = CascadeAnnotationFqName
    val DateTimeFormat = DateTimeFormatAnnotationFqName
    val Default = DefaultValueAnnotationFqName
    val NonNull = NonNullAnnotationFqName
    val Serialize = SerializeAnnotationFqName
    val CreateTime = FqName("com.kotlinorm.annotations.CreateTime")
    val UpdateTime = FqName("com.kotlinorm.annotations.UpdateTime")
    val LogicDelete = FqName("com.kotlinorm.annotations.LogicDelete")
    val Version = FqName("com.kotlinorm.annotations.Version")
    val TableIndex = FqName("com.kotlinorm.annotations.TableIndex")
}

/**
 * ClassId constants for class references
 */

// Core interfaces
val KPojoClassId = ClassId.topLevel(KPojoFqName)
val KronosAtomicQueryTaskClassId = ClassId.topLevel(KronosAtomicQueryTaskFqName)
val StaticTypeInfoClassId = ClassId.topLevel(StaticTypeInfoFqName)
val StaticTypeRefClassId = ClassId.topLevel(StaticTypeRefFqName)
val StaticTypeArgumentClassId = ClassId.topLevel(StaticTypeArgumentFqName)
val StaticTypeVarianceClassId = ClassId.topLevel(StaticTypeVarianceFqName)
val StaticContainerKindClassId = ClassId.topLevel(StaticContainerKindFqName)
val StaticTypeMetadataRegistryClassId = ClassId.topLevel(StaticTypeMetadataRegistryFqName)

// DSL classes
val FieldClassId = ClassId.topLevel(FieldFqName)
val SourceIdentityScopeClassId = ClassId.topLevel(SourceIdentityScopeFqName)
val KronosFunctionExprClassId = ClassId.topLevel(KronosFunctionExprFqName)
val KronosFunctionExpressionsClassId = ClassId.topLevel(KronosFunctionExpressionsFqName)
val KCascadeClassId = ClassId.topLevel(KCascadeFqName)
val KTableForSelectClassId = ClassId.topLevel(KTableForSelectFqName)
val KTableForInsertSelectClassId = ClassId.topLevel(KTableForInsertSelectFqName)
val KTableForSetClassId = ClassId.topLevel(KTableForSetFqName)
val KTableForConditionClassId = ClassId.topLevel(KTableForConditionFqName)
val KTableForSortClassId = ClassId.topLevel(KTableForSortFqName)
val KTableForReferenceClassId = ClassId.topLevel(KTableForReferenceFqName)
val KSelectableClassId = ClassId.topLevel(KSelectableFqName)
val InsertClauseClassId = ClassId.topLevel(InsertClauseFqName)
val SyntaxSqlExprClassId = ClassId.topLevel(SyntaxSqlExprFqName)
val SyntaxSqlExprColumnClassId = ClassId(SyntaxExprPackageFqName, FqName("SqlExpr.Column"), isLocal = false)
val SqlWindowClassId = ClassId.topLevel(SqlWindowFqName)
val SqlOrderingItemClassId = ClassId.topLevel(SqlOrderingItemFqName)
val SqlOrderingClassId = ClassId.topLevel(SqlOrderingFqName)

// Kotlin standard library
val PairClassId = ClassId.topLevel(PairFqName)
val StringClassId = ClassId.topLevel(StringFqName)

// Enums
val KColumnTypeClassId = ClassId.topLevel(KColumnTypeFqName)
val PrimaryKeyTypeClassId = ClassId.topLevel(FqName("com.kotlinorm.enums.PrimaryKeyType"))

// Annotation class ids
val CascadeAnnotationClassId = ClassId.topLevel(CascadeAnnotationFqName)
val IgnoreAnnotationClassId = ClassId.topLevel(IgnoreAnnotationFqName)
val PrimaryKeyAnnotationClassId = ClassId.topLevel(PrimaryKeyAnnotationFqName)
val KotlinxTransientClassId = ClassId.topLevel(FqName("kotlinx.serialization.Transient"))
val SerializeAnnotationClassId = ClassId.topLevel(SerializeAnnotationFqName)
val UnsafeProjectionOverrideAnnotationClassId = ClassId.topLevel(UnsafeProjectionOverrideAnnotationFqName)

// Config
val KronosCommonStrategyClassId = ClassId.topLevel(KronosCommonStrategyFqName)
val KronosObjectClassId = ClassId.topLevel(KronosObjectFqName)

// Select operation and generated projection support
val SelectClauseClassId = ClassId.topLevel(SelectClauseFqName)
val JoinSourceClassId = ClassId.topLevel(JoinSourceFqName)
val JoinedSelectQueryClassId = ClassId.topLevel(JoinedSelectQueryFqName)
val UnionClauseClassId = ClassId.topLevel(UnionClauseFqName)
val OffsetPageQueryClassId = ClassId.topLevel(OffsetPageQueryFqName)
val CursorPageQueryClassId = ClassId.topLevel(CursorPageQueryFqName)
val FilteredQueryClassId = ClassId.topLevel(FilteredQueryFqName)
val SelectableQueryClassIds = setOf(
    KSelectableClassId, SelectClauseClassId, JoinedSelectQueryClassId, UnionClauseClassId,
    OffsetPageQueryClassId, CursorPageQueryClassId, FilteredRowsClassId, FilteredQueryClassId
)

/** Only classes emitted by the join generator are row sources. Reject padded or signed arities. */
private val joinSourceClassIds = buildSet {
    add(JoinSourceClassId)
    for (arity in 2..MAX_JOIN_SOURCE_ARITY) add(ClassId.topLevel(FqName("$JoinSourceFqName$arity")))
}

fun ClassId.isJoinSourceClassId(): Boolean = this in joinSourceClassIds
