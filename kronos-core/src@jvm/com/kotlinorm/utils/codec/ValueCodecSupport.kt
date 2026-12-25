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

package com.kotlinorm.utils.codec

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.utils.StaticTypeInfo
import com.kotlinorm.utils.isRuntimeType
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import kotlin.jvm.javaObjectType
import kotlin.reflect.KClass
import kotlin.reflect.KType
import kotlin.reflect.typeOf

/**
 * Fixed built-in fallback order used only after all current user registrations.
 * Serialized storage deliberately omits this list.
 */
internal actual val builtInCodecs: List<RegistryCodec> = listOf(
    EnumValueCodec,
    PortableTemporalValueCodec,
    JvmPortableTemporalValueCodec,
    TemporalValueCodec,
    BasicValueCodec
)

/**
 * Built-ins allowed to accept a non-assignable logical input during parameter
 * ENCODE. This exception does not apply to serialized values or DECODE.
 */
internal actual val builtInEncodeCoercionCodecs: List<RegistryCodec> = listOf(
    PortableTemporalValueCodec,
    JvmPortableTemporalValueCodec,
    TemporalValueCodec,
    BasicValueCodec
)

/**
 * Returns whether generated static metadata identifies one concrete enum
 * declaration suitable for name-to-entry decoding.
 *
 * Generated metadata is preferred because it is platform-neutral and carries
 * the stable enum key.
 */
internal fun StaticTypeInfo.isConcreteEnumType(): Boolean = enumKey != null && type.arguments.isEmpty()

/**
 * Returns whether a concrete JVM KType can use the generated enum metadata
 * lookup when no static descriptor accompanies the request.
 *
 * This is intentionally a direct classifier check: it does not traverse a
 * reflective subtype graph or inspect generic arguments.
 */
internal fun KType.isConcreteEnumType(): Boolean = try {
    arguments.isEmpty() && (classifier as? KClass<*>)?.java?.isEnum == true
} catch (_: LinkageError) {
    false
} catch (_: IllegalArgumentException) {
    false
} catch (_: ClassCastException) {
    false
}

/**
 * Rejects logical containers, KPojo values and enum values that JDBC binding
 * must not accept implicitly. Serialized codecs must produce a scalar instead.
 *
 * @return whether this value can cross the database binding boundary directly
 */
internal actual fun Any.isBindableScalar(): Boolean = when (this) {
    is KPojo, is Collection<*>, is Map<*, *>, is Sequence<*>, is Enum<*>, is Unit -> false
    is Array<*>, is BooleanArray, is CharArray, is DoubleArray, is FloatArray,
    is IntArray, is LongArray, is ShortArray -> false
    else -> true
}

private val exactInt = exactScalar<Int>()
private val exactLong = exactScalar<Long>()

/** Each reader is shared across columns. No row, driver, codec or user metadata is captured. */
private val exactScalars = mapOf<KClass<*>, DatabaseScalarReader>(
    String::class to exactScalar<String>(),
    Int::class to exactInt,
    Long::class to exactLong,
    Boolean::class to exactScalar<Boolean>(),
    Double::class to exactScalar<Double>(),
    Float::class to exactScalar<Float>(),
    Short::class to exactScalar<Short>(),
    Byte::class to exactScalar<Byte>(),
    Char::class to exactScalar<Char>(),
    ByteArray::class to exactScalar<ByteArray>()
)

/**
 * A wide entity mixes many logical scalar types at one reader call site. Share a
 * single JVM implementation so the JIT can inline the ordinary class comparison.
 * All supported target classes are final except decimals, for which vendor
 * subclasses must still reach full codec selection.
 */
private class JvmScalarReader(
    val target: Class<*>,
    private val normalizeWidth: Boolean = false
) : DatabaseScalarReader {
    /** A width change is valid only for the corresponding checked JDBC integer target. */
    override fun read(value: Any): Any? {
        if (value.javaClass === target) return value
        if (!normalizeWidth) return null
        return when {
            target === Int::class.javaObjectType && value is Long -> value.toInt().takeIf { it.toLong() == value }
            target === Long::class.javaObjectType && value is Int -> value.toLong()
            else -> null
        }
    }
}

/**
 * Only an already selected built-in reader may certify a direct boxed value.
 * Keep temporal conversions, forwarding types and non-scalar declarations on
 * their normal paths. Decimal subclasses also require their ordinary checks.
 */
internal fun DatabaseScalarReader.jdbcIdentityClass(): Class<*>? = when {
    this is JvmScalarReader -> target
    this === JdbcBooleanReader -> Boolean::class.javaObjectType
    else -> null
}

private inline fun <reified T : Any> exactScalar() = JvmScalarReader(T::class.javaObjectType)

/** Strict mode and dialect-specific BIT validation are handled by the caller and the full registry. */
private object JdbcBooleanReader : DatabaseScalarConversion {
    override val codec: RegistryCodec get() = BasicValueCodec
    override fun read(value: Any): Any? = value as? Boolean
    override fun normalize(value: Any, timeZone: String?): Any? = when (value) {
        is Int -> value != 0
        is Long -> value != 0L
        is Byte -> value.toInt() != 0
        is Short -> value.toInt() != 0
        else -> null
    }
}

/** Decimal and temporal identity reads preserve scale, precision and the object's original zone. */
private val jdbcScalars by lazy {
    exactScalars + mapOf<KClass<*>, DatabaseScalarReader>(
        Boolean::class to JdbcBooleanReader,
        BigDecimal::class to exactScalar<BigDecimal>(),
        BigInteger::class to exactScalar<BigInteger>(),
        LocalDate::class to JdbcLocalReader.DATE,
        LocalTime::class to JdbcLocalReader.TIME,
        LocalDateTime::class to JdbcLocalReader.TIMESTAMP,
        Instant::class to exactScalar<Instant>(),
        OffsetDateTime::class to exactScalar<OffsetDateTime>(),
        ZonedDateTime::class to exactScalar<ZonedDateTime>()
    )
}

private val jdbcInt = JvmScalarReader(Int::class.javaObjectType, normalizeWidth = true)
private val jdbcLong = JvmScalarReader(Long::class.javaObjectType, normalizeWidth = true)

/**
 * Choose once for a JDBC result column. Only ordinary runtime types and fields have stable getters.
 * A mismatching descriptor, enum or non-scalar must retain normal codec selection and diagnostics.
 */
internal actual fun databaseScalarReader(
    type: KType,
    field: Field?,
    typeInfo: StaticTypeInfo?,
    normalizeIntegerWidth: Boolean
): DatabaseScalarReader {
    val classifier = type.plainClassifier(field, typeInfo) ?: return DatabaseScalarReader.NONE
    // Only the database-read variant may normalize driver-specific representations.
    if (!normalizeIntegerWidth) return exactScalars[classifier] ?: DatabaseScalarReader.NONE
    val exact = jdbcScalars[classifier] ?: return DatabaseScalarReader.NONE
    // Width conversion uses a static scalar key. Other exact matches need no descriptor lookup.
    if (exact !== exactInt && exact !== exactLong) return exact
    if (typeInfo != null && typeInfo.type.key != classifier.qualifiedName) return exact
    return if (exact === exactInt) jdbcInt else jdbcLong
}

/** Only ordinary fields and non-generic logical targets have stable scalar metadata. */
private fun KType.plainClassifier(field: Field?, info: StaticTypeInfo?): KClass<*>? {
    if (!isRuntimeType() || (field != null && field::class != Field::class)) return null
    if (info?.enumKey != null || arguments.isNotEmpty()) return null
    return classifier as? KClass<*>
}

// JVM class identity avoids constructing reflection wrappers on every parameter. The accepted classes
// are exactly the identity readers above, without any JDBC width or temporal normalization.
private val runtimeTypeImplementation = typeOf<Any>().javaClass
private val directParameterClasses: Map<Class<*>, KClass<*>> by lazy {
    jdbcScalars.keys.associateBy { it.javaObjectType }
}

/** Only a stable, non-generic field declaration can prove an exact JVM scalar binding. */
private fun Field.acceptsDirectParameter(value: Any): Boolean {
    if (javaClass != Field::class.java || serializable || typeInfo?.enumKey != null) return false
    val declared = kType ?: return false
    if (declared.javaClass != runtimeTypeImplementation || declared.arguments.isNotEmpty()) return false
    val expected = directParameterClasses[value.javaClass] ?: return false
    return declared.classifier == expected
}

/**
 * Resolve the dialect's physical target before selecting a direct binding. Exact local timestamps
 * and Booleans have fixed physical conversions. Other temporal shapes, text formatting and mismatched
 * logical inputs need the full registry for conversion and contextual validation.
 */
internal actual fun Field.directDatabaseParameter(value: Any, physicalType: KType?): Any? {
    if (!acceptsDirectParameter(value)) return null
    if (physicalType == null) return value
    if (value is LocalDateTime) return value.jdbcTimestampParameter(physicalType)
    if (value !is Boolean) return null

    // Only the Boolean branch can reach this point. Other physical targets are never guessed.
    return when (physicalType.classifier) {
        Boolean::class -> value
        Int::class -> if (value) 1 else 0
        else -> null
    }
}
