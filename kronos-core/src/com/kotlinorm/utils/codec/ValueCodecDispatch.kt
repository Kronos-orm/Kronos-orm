package com.kotlinorm.utils.codec

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.enums.ValueCodecDirection
import com.kotlinorm.enums.ValueCodecOrigin
import com.kotlinorm.interfaces.ValueCodecContext
import com.kotlinorm.utils.GeneratedTypeMetadataSnapshot
import com.kotlinorm.utils.StaticTypeInfo
import com.kotlinorm.utils.isStructurallyAssignableTo
import kotlin.reflect.KClass
import kotlin.reflect.KType

internal interface RegistryCodec {
    /**
     * Human-readable identity included in contextual mapping failures.
     */
    val description: String

    /**
     * Matches one non-null request without changing registry or application state.
     * Matching should include direction, origin, storage and complete target type.
     *
     * @param value non-null request value
     * @param request internal conversion policy and physical target
     * @param context public logical type/direction context
     * @return whether this codec can perform the request's single conversion
     */
    fun supports(value: Any, request: ValueConversionRequest, context: ValueCodecContext): Boolean

    /**
     * Performs the single semantic conversion selected for this request.
     * The registry validates nullability and logical/physical output types.
     *
     * @param value source previously accepted by [supports]
     * @param request internal conversion policy
     * @param context public logical type/direction context
     * @param generatedTypes optional deterministic generated metadata snapshot
     * @return converted logical value or encoded database scalar
     */
    fun convert(
        value: Any,
        request: ValueConversionRequest,
        context: ValueCodecContext,
        generatedTypes: GeneratedTypeMetadataSnapshot?
    ): Any?
}

/**
 * A stateless platform conversion for an exact scalar target. A null result always requests full
 * dispatch, including diagnostics. SQL null is handled separately, before this reader is invoked.
 */
internal fun interface DatabaseScalarReader {
    fun read(value: Any): Any?

    companion object {
        val NONE = DatabaseScalarReader { null }
    }
}

/**
 * A column with a known JDBC representation can normalize it without allocating public codec contexts.
 * [read] accepts exact matches even in strict mode. [normalize] handles only non-strict reads, returning
 * null for unknown input classes so the normal registry can apply vendor or dialect-specific rules.
 */
internal interface DatabaseScalarConversion : DatabaseScalarReader {
    val codec: RegistryCodec
    fun normalize(value: Any, timeZone: String?): Any?
}

/** Return a final physical value only for a proven direct, non-serialized field binding. */
internal expect fun Field.directDatabaseParameter(value: Any, physicalType: KType?): Any?

internal expect fun databaseScalarReader(
    type: KType,
    field: Field?,
    typeInfo: StaticTypeInfo?,
    normalizeIntegerWidth: Boolean
): DatabaseScalarReader

/** Other conversion boundaries may also pass through exact values but cannot normalize JDBC widths. */
internal fun ValueConversionRequest.directDatabaseScalar(value: Any): Any? {
    if (physicalTargetType != null || (sourceType != null && sourceType !== targetType)) return null
    val normalize = direction == ValueCodecDirection.DECODE && origin == ValueCodecOrigin.DATABASE
    return databaseScalarReader(targetType, field, targetTypeInfo, normalize).read(value)
}

internal fun ValueConversionRequest.effectiveTargetType(): KType =
    if (direction == ValueCodecDirection.ENCODE) physicalTargetType ?: targetType else targetType

/**
 * Checks runtime assignability and, for known generic collection/map arguments,
 * validates each contained value against the complete target KType.
 *
 * @param value non-null runtime value to validate
 * @return whether runtime classifier and inspectable generic elements match
 */
internal fun KType.accepts(value: Any): Boolean = acceptsRuntimeValue(value)

/**
 * Combines runtime validation with declared source-to-target assignability.
 *
 * Compiler-generated descriptors carry generic variance and substituted
 * supertypes. When they are unavailable, the existing JVM KType/runtime
 * validation remains available without invoking full-reflection subtype APIs.
 * A missing source type means runtime validation is sufficient.
 *
 * @param value non-null runtime value to validate
 * @param sourceType complete declared source type when available
 * @param sourceTypeInfo compiler-generated metadata for [sourceType], when available
 * @param targetTypeInfo compiler-generated metadata for this target, when available
 * @return whether runtime contents and declared structure are assignable
 */
internal fun KType.accepts(
    value: Any,
    sourceType: KType?,
    sourceTypeInfo: StaticTypeInfo?,
    targetTypeInfo: StaticTypeInfo?
): Boolean {
    if (!acceptsRuntimeValue(value)) return false
    if (sourceType == null || sourceType == this) return true
    return if (sourceTypeInfo != null && targetTypeInfo != null) {
        sourceTypeInfo.isStructurallyAssignableTo(targetTypeInfo)
    } else {
        sourceType.isStructurallyAssignableTo(this)
    }
}

/**
 * Check the runtime classifier before inspecting nested values. Read only the projections each container
 * uses, without allocating a temporary list for every scalar or every element of a nested result.
 */
private fun KType.acceptsRuntimeValue(value: Any?): Boolean {
    if (value == null) return isMarkedNullable
    if ((classifier as? KClass<*>)?.isInstance(value) != true) return false
    val projections = arguments
    return when (value) {
        is Map<*, *> -> {
            // A star projection omits the corresponding constraint, independently for keys and values.
            val keyType = projections.getOrNull(0)?.type
            val valueType = projections.getOrNull(1)?.type
            value.all { (key, element) ->
                (keyType == null || keyType.acceptsRuntimeValue(key)) &&
                    (valueType == null || valueType.acceptsRuntimeValue(element))
            }
        }
        is Iterable<*> -> projections.firstOrNull()?.type?.let { value.all(it::acceptsRuntimeValue) } ?: true
        is Array<*> -> projections.firstOrNull()?.type?.let { value.all(it::acceptsRuntimeValue) } ?: true
        else -> true
    }
}


internal expect val builtInCodecs: List<RegistryCodec>
internal expect val builtInEncodeCoercionCodecs: List<RegistryCodec>
internal expect fun Any.isBindableScalar(): Boolean
