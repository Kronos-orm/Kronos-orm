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

import com.kotlinorm.annotations.Cascade
import com.kotlinorm.annotations.Column
import com.kotlinorm.annotations.Table
import com.kotlinorm.beans.dsl.KTableForCondition
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.types.ToFilter

@Table("guarded_owner")
data class GuardedOwner(@Column("owner_key") val id: Int = 0) : KPojo

@Table("guarded_issue")
data class GuardedIssue(
    val authorId: Int = 7,
    val editorId: Int = 11,
    @Cascade(["authorId"], ["id"]) val author: GuardedOwner? = null,
    @Cascade(["editorId"], ["id"]) val editor: GuardedOwner? = null
) : KPojo

private val GuardedOwner.computedId: Int get() = id + 1

fun box(): String {
    castedRelation()
    wrongRelation()
    invalidGuard()
    return "OK"
}

/**
 * A checked cast must not force the absent relation at runtime. A safe cast
 * likewise resolves the annotated column on the related entity.
 */
private fun castedRelation() {
    val cast = KTableForCondition<GuardedIssue>()
    val safeCast = KTableForCondition<GuardedIssue>()
    val required: ToFilter<GuardedIssue, Boolean?> = { it.authorId == (it.author as GuardedOwner).id }
    val optional: ToFilter<GuardedIssue, Boolean?> = { it.authorId == (it.author as? GuardedOwner)?.id }
    // Neither callback can obtain the key from an actual relation object.
    required(cast, GuardedIssue())
    optional(safeCast, GuardedIssue())
    for (scope in listOf(cast, safeCast)) {
        val comparison = scope.sqlExpr as SqlExpr.Binary
        check(comparison.operator == SqlBinaryOperator.Equal)
        check((comparison.right as SqlExpr.Column).columnName == "owner_key")
    }
}

/** Guard mismatches must not quietly bind the other relation to an SQL column. */
private fun ordinary(callback: ToFilter<GuardedIssue, Boolean?>): Boolean? {
    val scope = KTableForCondition<GuardedIssue>()
    val row = GuardedIssue(author = GuardedOwner(6), editor = GuardedOwner(7))
    val actual = callback(scope, row)
    check(scope.sqlExpr == null) { scope.sqlExpr.toString() }
    return actual
}

/** Two properties of the same entity type do not denote the same relation path. */
private fun wrongRelation() {
    check(ordinary { it.authorId == if (it.author != null) it.editor!!.id else null } == true)
    check(ordinary { it.authorId == if (it.author != null) it.author!!.computedId else null } == true)
    check(ordinary { it.authorId == it.author?.computedId } == true)
}

/**
 * Only a null check and a null alternative can stand for safe relation access.
 * Retain the callback when equality compares two relations or a branch has effects.
 */
private fun invalidGuard() {
    check(ordinary { it.authorId == if (it.author == it.editor) null else it.editor!!.id } == true)
    check(ordinary { it.authorId == if (it.author == null) -1 else it.author.id } == false)
    var reads = 0
    check(ordinary {
        it.authorId == if (it.author == null) null else {
            // A rewritten relation access would drop the update.
            reads++
            it.author.id
        }
    } == false)
    check(reads == 1)
}
