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

@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)

import com.kotlinorm.Kronos
import com.kotlinorm.annotations.Serialize
import com.kotlinorm.annotations.Table
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.NamingStrategy
import com.kotlinorm.orm.select.SelectClause
import com.kotlinorm.orm.select.select
import com.kotlinorm.utils.StaticTypeInfo
import com.kotlinorm.utils.StaticTypeRef
import com.kotlinorm.utils.initializeKronosMetadata
import kotlin.reflect.KType
import kotlin.reflect.typeOf

object ProjectionNaming : NamingStrategy {
    var prefix = "first_"
    override fun k2db(name: String) = prefix + name
    override fun db2k(name: String) = name.removePrefix(prefix)
}

@Table(namingWith = ProjectionNaming::class)
class ProjectionInput(
    var id: Long? = null,
    var parentId: Long? = null,
    var revision: Long = 0,
    @Serialize var payload: Map<String, List<Long?>> = emptyMap(),
    var hidden: String = ""
) : KPojo

/** Resolve the generated result through the public generic signature, like a consumer module. */
private inline fun <reified R : KPojo> SelectClause<*, R, *>.resultType() = typeOf<R>()

private inline fun <reified C : KPojo> SelectClause<*, *, C>.contextType() = typeOf<C>()

/** Descend through the entire type graph, including every substituted parent. */
private fun StaticTypeRef.checkReadOnly() {
    check(arguments !is MutableList<*>)
    for (argument in arguments) argument.type?.checkReadOnly()
}

private fun StaticTypeInfo.checkReadOnly() {
    check(directSupertypes !is MutableList<*>)
    check(declarationVariances !is MutableList<*>)
    directSupertypes.forEach { it.checkReadOnly() }
    type.checkReadOnly()
    elementType?.checkReadOnly()
}

/**
 * Repeated scalar types share one declaration. Root nullability and nested generic
 * arguments survive descriptor reuse, and every list in the shared graph is read-only.
 */
private fun checkDescriptors(first: KPojo, next: KPojo) {
    val columns = first.__columns.associateBy { it.name }
    val id = columns.getValue("id")
    val parent = columns.getValue("parentId")
    check(id.kType == typeOf<Long?>() && id.kType === parent.kType)
    check(checkNotNull(id.typeInfo) === parent.typeInfo)
    check(!checkNotNull(columns.getValue("revision").typeInfo).type.nullable)
    val payload = columns.getValue("payload")
    check(payload.kType == typeOf<Map<String, List<Long?>>>())

    // Reconstructing the row must not recreate any of the immutable descriptors.
    check(first.__kType === next.__kType)
    for (field in next.__columns) {
        val previous = columns.getValue(field.name)
        check(field !== previous)
        check(checkNotNull(field.typeInfo) === previous.typeInfo)
        checkNotNull(field.typeInfo).checkReadOnly()
    }
}

/**
 * Exercise the provider factories directly so the result and callback context
 * are checked separately. Mutable storage and table names remain per-instance.
 */
private fun checkFactory(type: KType, context: Boolean) {
    ProjectionNaming.prefix = "first_"
    val first = Kronos.createKPojo(type)
    ProjectionNaming.prefix = "next_"
    val next = Kronos.createKPojo(type)
    checkDescriptors(first, next)
    check(first.__tableName == "first_ProjectionInput")
    check(next.__tableName == "next_ProjectionInput")
    check(next.__columns.any { it.name == "hidden" } == context)

    // Changing the first instance must not change either the next row or its column list.
    first["id"] = 9L
    first.__columns.first().name = "changed"
    first.__columns.clear()
    check(next["id"] == null)
    check(next.__columns.single { it.name == "id" }.columnName == "id")
}

fun box(): String {
    initializeKronosMetadata()
    val query = ProjectionInput().select { [it.id, it.parentId, it.revision, it.payload] }
    checkFactory(query.resultType(), context = false)
    checkFactory(query.contextType(), context = true)
    return "OK"
}
