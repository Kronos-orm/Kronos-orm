/**
 * Copyright 2022-2025 kronos-orm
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

package com.kotlinorm.cache

import com.kotlinorm.Kronos.primaryKeyStrategy
import com.kotlinorm.beans.config.KronosCommonStrategy
import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.parser.ParsedSql
import com.kotlinorm.enums.PrimaryKeyType
import com.kotlinorm.enums.IgnoreAction
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.utils.LinkedHashSet
import com.kotlinorm.utils.LRUCache
import com.kotlinorm.utils.KTypeKey
import com.kotlinorm.utils.buildRuntimeFieldMap
import com.kotlinorm.utils.createKPojo
import com.kotlinorm.utils.resolvePrimaryKey
import com.kotlinorm.utils.runtimeBind
import com.kotlinorm.utils.runtimeColumns
import com.kotlinorm.utils.runtimeCreateTimeStrategy
import com.kotlinorm.utils.runtimeLogicDeleteStrategy
import com.kotlinorm.utils.runtimeOptimisticLockStrategy
import com.kotlinorm.utils.runtimeUpdateTimeStrategy
import com.kotlinorm.utils.toLinkedSet
import kotlin.reflect.KType

/** Shared by the cache selectors and a single multi-cache metadata lookup. */
internal fun KType.metadataCacheKey(): Any = KTypeKey.metadataKey(this)

private fun <R> kPojoMetadataCache(defaultValue: (KType) -> R?): LRUCache<KType, R> = LRUCache(
    keySelector = { type -> type.metadataCacheKey() },
    defaultValue = defaultValue
)

val fieldsMapCache = kPojoMetadataCache<Map<String, Field>> { type ->
    buildRuntimeFieldMap(kPojoAllFieldsCache[type]!!)
}

val namedSqlCache = LRUCache<String, ParsedSql>()
val kPojoInstanceCache = kPojoMetadataCache<KPojo> { createKPojo(it) }
val kPojoAllFieldsCache = kPojoMetadataCache<LinkedHashSet<Field>> { type ->
    kPojoInstanceCache[type]!!.runtimeColumns().toLinkedSet()
}

val kPojoAllColumnsCache = kPojoMetadataCache<List<Field>> { type ->
    kPojoInstanceCache[type]!!.runtimeColumns().filter { it.isColumn }
}

/** Keep the fields eligible for implicit selection, including relations used by cascade loading. */
val kPojoDefaultSelectFieldsCache = kPojoMetadataCache<List<Field>> { type ->
    kPojoAllFieldsCache[type]!!.filterNot { IgnoreAction.SELECT in it.ignoreRules }
}

/** Cache the SQL portion of the implicit projection separately from cascade fields. */
internal val kPojoDefaultSelectColumnsCache = kPojoMetadataCache<List<Field>> { type ->
    // Keep one private snapshot so later edits to the public list cannot separate
    // the SQL column subset from the declaration order used by the result mapper.
    val fields = kPojoDefaultSelectFieldsCache[type]!!.toList()
    val columns = fields.filter(Field::isColumn)
    when {
        columns.isEmpty() || columns.any { it::class != Field::class } -> columns
        fields.size != columns.size && fields.all { it::class == Field::class } ->
            DefaultSelectColumns(columns, fields)
        else -> DefaultSelectColumns(columns)
    }
}

val kPojoFieldMapCache = kPojoMetadataCache<Map<String, Field>> { type ->
    kPojoInstanceCache[type]!!.runtimeColumns().associateBy { it.name }
}

val kPojoPrimaryKeyCache = kPojoMetadataCache<Field> { type ->
    resolvePrimaryKey(type, kPojoAllColumnsCache[type]!!)
}

val kPojoCreateTimeCache = kPojoMetadataCache<KronosCommonStrategy?> { type ->
    kPojoInstanceCache[type]!!.let { kPojo ->
        kPojo.runtimeCreateTimeStrategy().runtimeBind(kPojo.__tableName, kPojoAllColumnsCache[type]!!)
    }
}

val kPojoUpdateTimeCache = kPojoMetadataCache<KronosCommonStrategy?> { type ->
    kPojoInstanceCache[type]!!.let { kPojo ->
        kPojo.runtimeUpdateTimeStrategy().runtimeBind(kPojo.__tableName, kPojoAllColumnsCache[type]!!)
    }
}

val kPojoLogicDeleteCache = kPojoMetadataCache<KronosCommonStrategy?> { type ->
    kPojoInstanceCache[type]!!.let { kPojo ->
        kPojo.runtimeLogicDeleteStrategy().runtimeBind(kPojo.__tableName, kPojoAllColumnsCache[type]!!)
    }
}

val kPojoOptimisticLockCache = kPojoMetadataCache<KronosCommonStrategy?> { type ->
    kPojoInstanceCache[type]!!.let { kPojo ->
        kPojo.runtimeOptimisticLockStrategy().runtimeBind(kPojo.__tableName, kPojoAllColumnsCache[type]!!)
    }
}

/**
 * SELECT needs only the logical-delete field. The public strategy caches can load
 * custom getters, throw, or evict an older type. Visit them in the same order as
 * full metadata resolution, but never retain write strategies in a query.
 */
internal fun selectLogicDeleteStrategy(type: KType, key: Any): KronosCommonStrategy? {
    kPojoCreateTimeCache.getByCacheKey(type, key)
    kPojoUpdateTimeCache.getByCacheKey(type, key)
    val delete = kPojoLogicDeleteCache.getByCacheKey(type, key)
    kPojoOptimisticLockCache.getByCacheKey(type, key)
    return delete
}
