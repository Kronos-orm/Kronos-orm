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

// Verifies generated and derived projection fields retain source @Serialize metadata.

import com.kotlinorm.Kronos
import com.kotlinorm.annotations.Serialize
import com.kotlinorm.annotations.Table
import com.kotlinorm.beans.config.Naming
import com.kotlinorm.beans.task.KronosAtomicBatchTask
import com.kotlinorm.beans.task.TransactionScope
import com.kotlinorm.enums.DBType
import com.kotlinorm.enums.TransactionIsolation
import com.kotlinorm.interfaces.KAtomicActionTask
import com.kotlinorm.interfaces.KAtomicQueryTask
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.orm.join.join
import com.kotlinorm.orm.select.select
import kotlin.reflect.KType

@Table("tb_serialized_projection_metadata")
data class SerializedProjectionMetadataUser(
    var id: Int? = null,
    @Serialize
    var tags: List<String?>? = null,
) : KPojo

data class SerializedProjectionMetadataOrder(
    var userId: Int? = null,
    @Serialize var tags: List<String?>? = null,
) : KPojo

class SerializedProjectionMetadataWrapper : KronosDataSourceWrapper {
    override val url: String = "jdbc:serialized-projection-metadata"
    override val userName: String = ""
    override val dbType: DBType = DBType.Mysql
    val mappedTypes = mutableListOf<KType>()

    @Suppress("UNCHECKED_CAST")
    override fun toList(task: KAtomicQueryTask): List<Any?> {
        mappedTypes += task.targetType
        return emptyList()
    }

    override fun first(task: KAtomicQueryTask): Any? = null

    override fun update(task: KAtomicActionTask): Int = 0

    override fun batchUpdate(task: KronosAtomicBatchTask): IntArray = intArrayOf()

    override fun <T> transact(
        isolation: TransactionIsolation?,
        timeout: Int?,
        block: TransactionScope.() -> T
    ): T = TransactionScope().block()
}

fun box(): String {
    with(Kronos) {
        naming.column = Naming.LINE_HUMP
        naming.table = Naming.LINE_HUMP
    }

    val projected = SerializedProjectionMetadataUser().select { [it.id, it.tags] }
    val aliased = SerializedProjectionMetadataUser().select { [it.id, it.tags.alias("labels")] }
    val derived = aliased.select { it.labels.alias("tags") }
    val joined = SerializedProjectionMetadataUser().join(SerializedProjectionMetadataOrder()) { user, order ->
        innerJoin { user.id == order.userId }
            .select { [order.tags.alias("joinedTags"), order.userId.alias("tags")] }
    }
    val wrapper = SerializedProjectionMetadataWrapper()

    projected.toList(wrapper)
    aliased.toList(wrapper)
    derived.toList(wrapper)
    joined.toList(wrapper)
    projected.select().toList(wrapper)

    val projectedField = wrapper.mappedTypes[0].projectionField("tags")
    val aliasedField = wrapper.mappedTypes[1].projectionField("labels")
    val derivedField = wrapper.mappedTypes[2].projectionField("tags")

    return when {
        !projectedField.serializable -> "Fail: projected tags serializable was false"
        !aliasedField.serializable -> "Fail: aliased labels serializable was false"
        !derivedField.serializable -> "Fail: derived tags serializable was false"
        !wrapper.mappedTypes[3].projectionField("joinedTags").serializable -> "Fail: missing JOIN serializer"
        wrapper.mappedTypes[3].projectionField("tags").serializable -> "Fail: serializer leaked from root"
        !wrapper.mappedTypes[4].projectionField("tags").serializable -> "Fail: derived identity serializer"
        else -> "OK"
    }
}

fun KType.projectionField(name: String) =
    Kronos.createKPojo(this).__columns.single { it.name == name }
