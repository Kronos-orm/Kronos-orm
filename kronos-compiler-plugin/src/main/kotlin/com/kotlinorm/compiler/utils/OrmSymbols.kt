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

import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

internal val WindowScopeClassId = ClassId.topLevel(FqName("com.kotlinorm.beans.dsl.KTableForWindow"))
internal val TotalPageQueryClassId = ClassId.topLevel(FqName("com.kotlinorm.orm.pagination.TotalPageQuery"))
internal val WhereFunctionName = Name.identifier("where")
internal val QualifyFunctionName = Name.identifier("qualify")
internal val HavingFunctionName = Name.identifier("having")
internal val SelectExtensionId = CallableId(SelectPackageFqName, SelectFunctionName)
internal val WhereExtensionId = CallableId(SelectPackageFqName, WhereFunctionName)
internal val UpdateFunctionName = Name.identifier("update")
internal val UnionPackageFqName = UnionClauseClassId.packageFqName
internal val UpdateClauseClassId = ClassId.topLevel(FqName("com.kotlinorm.orm.update.UpdateClause"))
internal val DeleteClauseClassId = ClassId.topLevel(FqName("com.kotlinorm.orm.delete.DeleteClause"))
internal val UpsertClauseClassId = ClassId.topLevel(FqName("com.kotlinorm.orm.upsert.UpsertClause"))
internal val PostgresFunctionsClassId = ClassId.topLevel(FqName("com.kotlinorm.functions.bundled.exts.PostgresFunctions"))

/** A DSL receiver supplies row parameters. A clause owns operations that consume those lambdas. */
internal val DslReceiverClassIds = setOf(
    KTableForConditionClassId, KTableForInsertSelectClassId, KTableForReferenceClassId,
    KTableForSelectClassId, KTableForSetClassId, KTableForSortClassId
)

private val clauseOwners = setOf(
    SelectClauseClassId, JoinedSelectQueryClassId, ConstructorSelectClauseClassId, JoinedConstructorSelectClauseClassId,
    FilteredRowsClassId, FilteredQueryClassId, UnionClauseClassId,
    OffsetPageQueryClassId, CursorPageQueryClassId, TotalPageQueryClassId,
    InsertClauseClassId, UpdateClauseClassId, DeleteClauseClassId, UpsertClauseClassId,
    ClassId.topLevel(FqName("com.kotlinorm.orm.ddl.TableOperation")),
    ClassId.topLevel(FqName("com.kotlinorm.orm.ddl.TableAlteration"))
)

internal fun ClassId.isOrmClause() = this in clauseOwners || isJoinSourceClassId()

private fun FqName.operations(vararg names: String) = names.map { CallableId(this, Name.identifier(it)) }

internal val UnionOperations = UnionPackageFqName.operations("union", "unionAll").toSet()

// Top-level extensions have no owning class. Match their complete IDs so unrelated helpers
// named where or update cannot change the meaning of a reusable KTable callback.
private val extensions = buildSet {
    add(SelectExtensionId)
    add(WhereExtensionId)
    add(CallableId(SelectPackageFqName, QualifyFunctionName))
    addAll(SelectPackageFqName.operations(FindFunctionName, "selectWithType"))
    add(SelectGeneratedProjectionCallableId)
    add(SelectConstructorProjectionCallableId)
    add(JoinSelectConstructorProjectionCallableId)
    add(JoinSelectGeneratedProjectionCallableId)
    addAll(JoinPackageFqName.operations("join"))
    addAll(UnionOperations)
    addAll(InsertClauseClassId.packageFqName.operations("insert"))
    addAll(UpdateClauseClassId.packageFqName.operations("update", "updateWithType"))
    addAll(DeleteClauseClassId.packageFqName.operations("delete", "deleteWithType"))
    addAll(UpsertClauseClassId.packageFqName.operations("upsert", "upsertWithType"))
}

internal fun CallableId.isOrmOperation(): Boolean =
    !isLocal && (classId?.isOrmClause() ?: (this in extensions))

/**
 * Entity.where { ... } can later be used by update or delete. The extension on
 * a derived query shares its callable ID but returns a read-only SelectClause.
 * A direct update/delete clause owns its predicate regardless of result type.
 */
internal fun CallableId.isWriteFilter(result: ClassId?): Boolean =
    callableName == WhereFunctionName && (
        classId == UpdateClauseClassId || classId == DeleteClauseClassId ||
            (this == WhereExtensionId && result == FilteredRowsClassId)
    )

/** Both the companion and class forms of Kronos collection builders can occur in FIR. */
internal val KronosCollectionFactories = listOf("LinkedHashSet", "KStack").flatMap { name ->
    val klass = ClassId.topLevel(FqName("com.kotlinorm.utils.$name"))
    val of = Name.identifier("of")
    listOf(CallableId(klass, of), CallableId(klass.createNestedClassId(Name.identifier("Companion")), of))
}.toSet()

/** Each join adds a row. Only outer joins can make that row or the preceding rows optional. */
internal enum class JoinStep(method: String, val extendsLeft: Boolean = false, val extendsRight: Boolean = false) {
    LEFT("leftJoin", extendsRight = true),
    RIGHT("rightJoin", extendsLeft = true),
    FULL("fullJoin", extendsLeft = true, extendsRight = true),
    INNER("innerJoin"),
    CROSS("crossJoin");

    val methodName = Name.identifier(method)

    companion object {
        val byName = entries.associateBy { it.methodName }
        // A cross join has no ON callback.
        val predicates = byName.keys - CROSS.methodName
    }
}

/** Calls that consume the complete query, allowing cross-clause validation. */
internal val QueryShapeTerminals =
    (SelectQueryFunctionNames + listOf("build", "toMapList", "toMap", "toMapOrNull")).map(Name::identifier)

internal val RowPredicateNames =
    JoinStep.predicates + listOf(WhereFunctionName, QualifyFunctionName, Name.identifier(FindFunctionName), Name.identifier("on"))
internal val SetFunctionName = Name.identifier("set")
internal val DistinctFunctionName = Name.identifier("distinct")
