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
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.name.StandardClassIds
import org.jetbrains.kotlin.util.OperatorNameConventions

internal val KTableIndexClassId = ClassId.topLevel(FqName("com.kotlinorm.beans.dsl.KTableIndex"))

/** Names shared by FIR override generation and the backing-field fallback in IR. */
internal object KPojoMembers {
    val get = OperatorNameConventions.GET
    val set = OperatorNameConventions.SET
    val setAt = Name.identifier("__kSetAt")
    val toDataMap = Name.identifier("toDataMap")
    val exportValue = Name.identifier("__kExportValue")
    val fromMapData = Name.identifier("fromMapData")
    val safeFromMapData = Name.identifier("safeFromMapData")
    // Classifiers distinguish KPojo.get(String) from unrelated get(Int) operators.
    // Actual parameter types, including generic arguments, come from the contract.
    val parameterClassIds = mapOf(
        get to listOf(StandardClassIds.String),
        set to listOf(StandardClassIds.String, StandardClassIds.Any),
        setAt to listOf(StandardClassIds.Int, StandardClassIds.String, StandardClassIds.Any),
        toDataMap to emptyList(),
        exportValue to listOf(StandardClassIds.String),
        fromMapData to listOf(StandardClassIds.Map),
        safeFromMapData to listOf(StandardClassIds.Map),
    )
    val methods = parameterClassIds.keys

    val type = Name.identifier("__kType")
    val tableName = KPojoTableNamePropertyName
    val tableComment = KPojoTableCommentPropertyName
    val columns = Name.identifier("__columns")
    val tableIndexes = Name.identifier("__tableIndexes")
    val createTime = Name.identifier("__createTime")
    val updateTime = Name.identifier("__updateTime")
    val logicDelete = Name.identifier("__logicDelete")
    val optimisticLock = Name.identifier("__optimisticLock")
}

/**
 * Each generated strategy reads one entity annotation or the corresponding Kronos default.
 * Both FIR source entities and IR projection classes use this binding, including the
 * differently named @Version annotation for optimistic locking.
 */
internal enum class EntityStrategy(val member: Name, val annotation: FqName, defaultName: String) {
    CREATE_TIME(KPojoMembers.createTime, AnnotationFqNames.CreateTime, "createTimeStrategy"),
    UPDATE_TIME(KPojoMembers.updateTime, AnnotationFqNames.UpdateTime, "updateTimeStrategy"),
    LOGIC_DELETE(KPojoMembers.logicDelete, AnnotationFqNames.LogicDelete, "logicDeleteStrategy"),
    OPTIMISTIC_LOCK(KPojoMembers.optimisticLock, AnnotationFqNames.Version, "optimisticLockStrategy");

    val defaultProperty = Name.identifier(defaultName)

    companion object {
        val byMember = entries.associateBy { it.member }
    }
}

/** Read these configurable naming strategies when the entity is initialized. */
internal object NamingStrategyMembers {
    val table = Name.identifier("table")
    val column = Name.identifier("column")
    val toDatabase = Name.identifier("k2db")
}

/** Storage for KPojo metadata must never become a user column or an entry in toDataMap. */
internal val entityMetadataNames = setOf(
    KPojoMembers.type,
    KPojoMembers.columns,
    KPojoMembers.tableName,
    KPojoMembers.tableComment,
    KPojoMembers.tableIndexes,
) + EntityStrategy.byMember.keys

/** Core enum identifiers needed only when a field opts into cascade or ignore policies. */
internal object FieldPolicySymbols {
    val operation = ClassId.topLevel(FqName("com.kotlinorm.enums.KOperationType"))
    val deleteAction = ClassId.topLevel(FqName("com.kotlinorm.enums.CascadeDeleteAction"))
    val ignoreAction = ClassId.topLevel(FqName("com.kotlinorm.enums.IgnoreAction"))
    val defaultValue = Name.identifier("defaultValue")
    val usage = Name.identifier("usage")
    val onDelete = Name.identifier("onDelete")
}

/** Named arguments are matched against the Core annotation contract after resolution. */
internal object MappingAnnotations {
    val enable = Name.identifier("enable")
    val primaryKeyIdentity = Name.identifier("identity")
    // Order matches the positional parameters of @PrimaryKey.
    val primaryKeyOptions = listOf(
        primaryKeyIdentity to "IDENTITY",
        Name.identifier("uuid") to "UUID",
        Name.identifier("snowflake") to "SNOWFLAKE",
        Name.identifier("custom") to "CUSTOM",
    )
    val cascadeProperties = Name.identifier("properties")
    val cascadeTargetProperties = Name.identifier("targetProperties")

    val table = ClassId.topLevel(AnnotationFqNames.Table)
    val tableIndex = ClassId.topLevel(AnnotationFqNames.TableIndex)
    val name = Name.identifier("name")
    val indexColumns = Name.identifier("columns")
    val indexType = Name.identifier("type")
    val indexMethod = Name.identifier("method")
    val indexConcurrently = Name.identifier("concurrently")
    val ignoreTargets = Name.identifier("targets")
}
