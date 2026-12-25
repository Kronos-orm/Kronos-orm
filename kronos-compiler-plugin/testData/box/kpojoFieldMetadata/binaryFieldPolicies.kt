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

// MODULE: library
// FILE: library.kt
package policies.library

import com.kotlinorm.annotations.Column
import com.kotlinorm.annotations.Ignore
import com.kotlinorm.annotations.Version

interface AuditTag<T> {
    @Column("audit_tag")
    val tag: T? get() = null
}

interface LeftTag<T> : AuditTag<T>
interface RightTag<T> : AuditTag<T>

open class AuditBase<T> {
    @Version
    @Column("audit_revision")
    protected var revision: T? = null

    @Ignore
    var transientValue: String? = null

    internal var internalOnly: Int = 0
    private var privateOnly: String = ""

    @Column("original_label")
    open val label: String = "base"
}

// MODULE: main(library)
// FILE: main.kt
package policies.consumer

import com.kotlinorm.annotations.Column
import com.kotlinorm.annotations.Table
import com.kotlinorm.annotations.Version
import com.kotlinorm.interfaces.KPojo
import kotlin.reflect.typeOf
import policies.library.AuditBase
import policies.library.LeftTag
import policies.library.RightTag

class SharedTag : LeftTag<Long>, RightTag<Long>, KPojo

@Table("active_rows")
class ActiveRow : AuditBase<Long>(), KPojo {
    @Column("display_label")
    override val label: String = "active"
    internal val localOnly: Int = 7
}

@Version(false)
class DisabledRow : AuditBase<Long>(), KPojo

class LocalVersion : AuditBase<Long>(), KPojo {
    @Version(false)
    var localRevision: Int? = null
}

/**
 * A binary parent exposes protected and public properties, while a consuming
 * module cannot inherit its internal or private fields as SQL columns.
 * The local override must retain its own column annotation.
 */
private fun verifyInheritedFields(row: ActiveRow) {
    val columns = row.__columns
    check(columns.map { it.name } == listOf("label", "localOnly", "revision"))
    check(columns.single { it.name == "label" }.columnName == "display_label")
    val revision = columns.single { it.name == "revision" }
    // Apply the consumer's type argument and table even to a binary field.
    check(revision.kType == typeOf<Long?>())
    check(revision.columnName == "audit_revision")
    check(revision.tableName == "active_rows")
    val descriptor = checkNotNull(revision.typeInfo)
    check(descriptor === row.__optimisticLock.field.typeInfo)
    check(descriptor === ActiveRow().__columns.single { it.name == "revision" }.typeInfo)
}

/**
 * Class disable, local property disable and inherited enable have different
 * field identities. A disabled property retains its mapping, while class
 * disable must not bind to any field from the dependency.
 */
fun box(): String {
    // Two paths to the same generic declaration contribute exactly one substituted column.
    val tag = SharedTag().__columns.single()
    check(tag.columnName == "audit_tag")
    check(tag.kType == typeOf<Long?>())

    val row = ActiveRow()
    verifyInheritedFields(row)
    val inherited = row.__optimisticLock
    check(inherited.enabled)
    check(inherited.field.kType == typeOf<Long?>())
    check(inherited.field.columnName == "audit_revision")

    // Neither disable path may be replaced by the enabled parent annotation.
    val disabled = DisabledRow().__optimisticLock
    check(!disabled.enabled)
    check(disabled.field.name.isEmpty())
    val local = LocalVersion().__optimisticLock
    check(!local.enabled)
    check(local.field.name == "localRevision")
    check(local.field.kType == typeOf<Int?>())
    return "OK"
}
