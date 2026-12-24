@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)

package com.kotlinorm.wrappers

import com.kotlinorm.annotations.InternalKronosApi
import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.task.CheckedResultColumns
import com.kotlinorm.beans.task.ProjectionResultColumns
import com.kotlinorm.beans.task.ResultColumnMetadata
import com.kotlinorm.utils.StaticContainerKind
import com.kotlinorm.utils.StaticTypeInfo
import com.kotlinorm.utils.platformClassAssignable
import com.kotlinorm.utils.codec.accepts
import kotlin.reflect.KClass
import kotlin.reflect.KType

/**
 * Only planner-owned immutable labels and Kotlin's empty singleton can be
 * resolved once per cursor. A caller's read-only Map can still be backed by
 * mutable state, so its bindings must be checked at every physical read.
 */
@InternalKronosApi
fun Map<String, ResultColumnMetadata>.hasFixedResultLabels(): Boolean =
    this is CheckedResultColumns || this is FixedResultColumns || this is ProjectionResultColumns ||
        this === emptyMap<String, ResultColumnMetadata>()

/**
 * Finish a projection map before exposing its stable label set to a cursor.
 * A generic Map parameter would also accept mutable user-provided metadata.
 * Own the builder here instead, so a later replace/remove cannot silently
 * invalidate the binding. Fields still retain their normal conversion policy.
 */
internal fun fixedResultColumns(
    build: MutableMap<String, ResultColumnMetadata>.() -> Unit
): Map<String, ResultColumnMetadata> {
    val columns = buildMap(build)
    return if (columns.isEmpty()) emptyMap() else FixedResultColumns(columns)
}

/** Keep ordinary Map equality, hash and iteration order for task copies. */
private class FixedResultColumns(
    private val columns: Map<String, ResultColumnMetadata>
) : AbstractMap<String, ResultColumnMetadata>() {
    override val entries get() = columns.entries
    override fun get(key: String) = columns[key]
    override fun containsKey(key: String) = columns.containsKey(key)
}

/** Only direct Map/MutableMap declarations can describe the rows we materialize. */
@InternalKronosApi
fun KType.mapResultShapeOrNull(typeInfo: StaticTypeInfo? = null): MapResultShape? {
    val declaration = classifier as? KClass<*> ?: return null
    val direct = declaration == Map::class || declaration == MutableMap::class
    if (!direct) {
        val mapSubtype = declaration == HashMap::class || declaration == LinkedHashMap::class ||
            platformClassAssignable(declaration, Map::class) || typeInfo?.containerKind == StaticContainerKind.MAP
        require(!mapSubtype) {
            "Unsupported Map result type $this: row mapping returns LinkedHashMap " +
                "and supports only direct Map or MutableMap declarations"
        }
        return null
    }
    require(arguments.size == 2) { "Map result type must retain both key and value arguments: $this" }
    val key = arguments[0].type
    require(key == null || (key.classifier == String::class && key.arguments.isEmpty())) {
        "Unsupported Map key type $key in $this: row labels require String, String?, or *"
    }
    return MapResultShape(arguments[1].type)
}

/** Replacing a logical target also replaces its descriptor; source-field storage and format policies stay intact. */
@InternalKronosApi
fun ResultColumnMetadata.withTargetType(target: KType, targetTypeInfo: StaticTypeInfo? = null): ResultColumnMetadata =
    forResultLabel(columnLabel, target, targetTypeInfo)

/**
 * Bind label and target in one operation. A cached scalar reader belongs to the
 * exact target and descriptor. Keep it only for identical metadata and stable
 * storage, since a Field subclass may expose a computed serialization policy.
 */
@InternalKronosApi
fun ResultColumnMetadata.forResultLabel(
    label: String?,
    target: KType = type,
    targetTypeInfo: StaticTypeInfo? = null
): ResultColumnMetadata {
    val info = targetTypeInfo ?: typeInfo.takeIf { type === target || type == target }
    if (type === target && typeInfo === info && columnLabel == label &&
        (field == null || field::class == Field::class)
    ) return this
    return copy(type = target, typeInfo = info, columnLabel = label)
}

/** Any/star preserves planned logical metadata; explicit types replace stale descriptors. */
@InternalKronosApi
fun resultColumnForType(target: KType?, declared: ResultColumnMetadata?, label: String, targetTypeInfo: StaticTypeInfo? = null): ResultColumnMetadata? {
    if (target == null || target.isAnyResultType()) return declared?.forResultLabel(label)
    return declared?.forResultLabel(label, target, targetTypeInfo)
        ?: ResultColumnMetadata(target, columnLabel = label, typeInfo = targetTypeInfo)
}

/** Validate broad/raw bounds too: Any disallows NULL, while Any? and * preserve it. */
@InternalKronosApi
fun requireResultValueType(value: Any?, target: KType?, label: String): Any? {
    require(target == null || if (value == null) target.isMarkedNullable else target.accepts(value)) {
        "Result column '$label' is not assignable to $target"
    }
    return value
}

@InternalKronosApi
fun KType.isAnyResultType(): Boolean = classifier == Any::class && arguments.isEmpty()
