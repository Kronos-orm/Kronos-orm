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

import com.kotlinorm.Kronos
import com.kotlinorm.utils.isRuntimeType
import kotlinx.datetime.number
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.TimeZone
import kotlin.reflect.KType
import kotlin.reflect.typeOf

private data class JdbcTemporalType(
    val nonNull: KType,
    val nullable: KType
)

/**
 * Lazily resolves optional JDBC temporal types once for the active classloader.
 *
 * Core compiler-box runtimes may intentionally omit the `java.sql` module. In
 * that environment this holder becomes `null`, and no JDBC target/source or
 * runtime fallback is considered. The holder is deliberately not initialized
 * at file load time so ordinary java.time codecs remain usable.
 */
private data class JdbcTemporalTypes(
    val date: JdbcTemporalType,
    val time: JdbcTemporalType,
    val timestamp: JdbcTemporalType
)

// Class initialization supplies both deferred linkage and a final, safely published
// value. Ordinary java.time calls must still work on runtimes without java.sql.
private object JdbcTypeHolder {
    val types: JdbcTemporalTypes? = try {
        JdbcTemporalTypes(
            date = JdbcTemporalType(
                typeOf<java.sql.Date>(),
                typeOf<java.sql.Date?>()
            ),
            time = JdbcTemporalType(
                typeOf<java.sql.Time>(),
                typeOf<java.sql.Time?>()
            ),
            timestamp = JdbcTemporalType(
                typeOf<java.sql.Timestamp>(),
                typeOf<java.sql.Timestamp?>()
            )
        )
    } catch (_: LinkageError) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }
}

/**
 * Standard JDBC local values have a direct wall-clock conversion. Keep optional SQL classes behind the
 * same guarded holder as ordinary temporal conversion. Vendor subclasses take the full registry route
 * because their conversion methods can be observable and must never be invoked twice.
 */
internal enum class JdbcLocalReader(private val target: Class<*>) : DatabaseScalarConversion {
    DATE(LocalDate::class.java),
    TIME(LocalTime::class.java),
    TIMESTAMP(LocalDateTime::class.java);

    override val codec: RegistryCodec get() = TemporalValueCodec

    override fun read(value: Any): Any? = if (value.javaClass == target) value else null

    /**
     * Accept only matching driver pairs. The configured zone is validated even for wall-clock values
     * because TemporalValueCodec resolves it before conversion. A text formatter is never needed here.
     */
    override fun normalize(value: Any, timeZone: String?): Any? {
        if (JdbcTypeHolder.types == null) return null
        val source: Class<*> = value.javaClass
        // Dispatch just once. Vendor subclasses must reach the full registry
        // before any zone validation or call to their overridable date methods.
        return when (this) {
            DATE -> {
                if (source !== java.sql.Date::class.java) return null
                validateJdbcLocalZone(timeZone)
                (value as java.sql.Date).localCalendarDate()
            }
            TIME -> {
                if (source !== java.sql.Time::class.java) return null
                validateJdbcLocalZone(timeZone)
                (value as java.sql.Time).toLocalTime()
            }
            TIMESTAMP -> {
                if (source !== java.sql.Timestamp::class.java) return null
                validateJdbcLocalZone(timeZone)
                (value as java.sql.Timestamp).localTimestamp()
            }
        }
    }
}

private const val MILLIS_PER_DAY = 86_400_000L
private const val MILLIS_PER_SECOND = 1_000L

// java.sql uses the hybrid Julian/Gregorian calendar, whereas java.time
// applies Gregorian rules throughout. Keep the historical boundary and JDBC
// infinity sentinels on the JDK conversion path. Bounds leave room for zone shifts.
private const val MODERN_START_MILLIS = -11_676_096_000_000L // 1600-01-01 UTC
private const val MODERN_END_MILLIS = 253_402_300_800_000L // 10000-01-01 UTC

// Keep only the platform implementation class. Class.getClassLoader() can
// inspect the caller and security context on every cell. An exact class check
// also excludes application implementations loaded by a platform class loader.
private val platformTimeZoneClass = TimeZone.getTimeZone("UTC").javaClass

/**
 * Read the offset at this instant, including DST. Never retain the JVM default
 * between rows. Application-defined time zones can override calendar behavior,
 * so only platform implementations use the arithmetic conversion.
 */
private inline fun <T> java.util.Date.localMillisOrElse(
    legacy: () -> T,
    modern: (Long) -> T
): T {
    val instant = time
    if (instant < MODERN_START_MILLIS || instant >= MODERN_END_MILLIS) return legacy()
    val zone = TimeZone.getDefault()
    if (zone.javaClass !== platformTimeZoneClass) return legacy()
    return modern(instant + zone.getOffset(instant))
}

/** Resolve the wall date without creating java.util.Date's mutable calendar object. */
private fun java.sql.Date.localCalendarDate(): LocalDate =
    localMillisOrElse({ toLocalDate() }) { LocalDate.ofEpochDay(it.floorDiv(MILLIS_PER_DAY)) }

/** Use floor division before the epoch and retain the Timestamp's full nanosecond part. */
private fun java.sql.Timestamp.localTimestamp(): LocalDateTime =
    localMillisOrElse({ toLocalDateTime() }) {
        LocalDateTime.ofEpochSecond(it.floorDiv(MILLIS_PER_SECOND), nanos, ZoneOffset.UTC)
    }

// One successful validation can serve repeated wall-clock values. Do not hold a
// ZoneId, a default zone or a failed lookup across calls.
@Volatile
private var validatedJdbcZone: String? = null

/**
 * Validate configuration where the JDBC contract uses only local date and
 * time components. Sample the configured ID on every value and publish it
 * only after resolution succeeds. The JVM default can change independently
 * of Kronos, so a null setting must consult it on every conversion.
 */
internal fun validateJdbcLocalZone(timeZone: String?) {
    if (timeZone == null) {
        ZoneId.systemDefault()
    } else if (timeZone != validatedJdbcZone) {
        ZoneId.of(timeZone)
        validatedJdbcZone = timeZone
    }
}

/**
 * Bind an exact LocalDateTime directly when the dialect requests its JDBC wall-clock representation.
 * The caller has already checked the declared type, serialization policy and codec registrations.
 * Only the known platform target is eligible so custom type implementations still go through dispatch.
 * Returning null on a conversion error lets the registry attach its usual codec and parameter details.
 */
internal fun LocalDateTime.jdbcTimestampParameter(target: KType): Any? {
    val jdbc = JdbcTypeHolder.types ?: return null
    if (target.javaClass != jdbc.timestamp.nonNull.javaClass || target != jdbc.timestamp.nonNull) return null
    return try {
        // The regular adapter validates the configured zone even for a local, non-epoch value.
        validateJdbcLocalZone(Kronos.timeZone)
        java.sql.Timestamp.valueOf(this)
    } catch (_: java.time.DateTimeException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }
}

/**
 * Source categories used while normalizing runtime temporal values.
 *
 * JDBC date/time classes precede [UTIL_DATE] during detection because all three
 * extend [java.util.Date] but have different local/instant semantics.
 */
private enum class TemporalRuntimeKind {
    SQL_DATE,
    SQL_TIME,
    SQL_TIMESTAMP,
    UTIL_DATE,
    LOCAL_DATE_TIME,
    LOCAL_DATE,
    LOCAL_TIME,
    JAVA_INSTANT,
    ZONED_DATE_TIME,
    OFFSET_DATE_TIME,
    KOTLIN_INSTANT
}

/** Cache both complete KTypes per target. Keep optional java.sql classes inside their own guarded holder. */
private val temporalTargets by lazy {
    buildMap<KType, TemporalTargetKind> {
        registerTarget<LocalDateTime>(TemporalTargetKind.LOCAL_DATE_TIME)
        registerTarget<LocalDate>(TemporalTargetKind.LOCAL_DATE)
        registerTarget<LocalTime>(TemporalTargetKind.LOCAL_TIME)
        registerTarget<Instant>(TemporalTargetKind.JAVA_INSTANT)
        registerTarget<ZonedDateTime>(TemporalTargetKind.ZONED_DATE_TIME)
        registerTarget<OffsetDateTime>(TemporalTargetKind.OFFSET_DATE_TIME)
        registerTarget<kotlin.time.Instant>(TemporalTargetKind.KOTLIN_INSTANT)
        registerTarget<java.util.Date>(TemporalTargetKind.UTIL_DATE)
        registerTarget<Long>(TemporalTargetKind.LONG)
        registerTarget<String>(TemporalTargetKind.STRING)
    }
}

private inline fun <reified T> MutableMap<KType, TemporalTargetKind>.registerTarget(kind: TemporalTargetKind) {
    put(typeOf<T>(), kind)
    put(typeOf<T?>(), kind)
}

/**
 * Resolves the conversion target from the complete [KType].
 *
 * Known targets are matched directly against complete nullable/non-null KTypes;
 * no classifier-name extraction drives dispatch. Unsupported or synthetic
 * KTypes are never broadened to one of their supertypes, preserving generic and
 * annotated type distinctions.
 *
 * @receiver complete logical or physical target type
 * @return a supported exact target kind, or `null` when the codec cannot create
 * an assignable value for this type
 */
internal fun KType.temporalTargetKind(): TemporalTargetKind? {
    val jdbcTypes = JdbcTypeHolder.types
    // Synthetic KTypes may implement equality without a usable hash code. Preserve their ordered comparisons.
    val standard = if (isRuntimeType()) temporalTargets[this] else temporalTargets.entries.firstOrNull { this == it.key }?.value
    return standard ?: when {
        jdbcTypes?.date?.matches(this) == true -> TemporalTargetKind.SQL_DATE
        jdbcTypes?.time?.matches(this) == true -> TemporalTargetKind.SQL_TIME
        jdbcTypes?.timestamp?.matches(this) == true -> TemporalTargetKind.SQL_TIMESTAMP
        else -> null
    }
}

private fun JdbcTemporalType.matches(type: KType): Boolean =
    type == nonNull || type == nullable

/**
 * Converts a temporal value to the exact classifier represented by [targetType].
 *
 * Target dispatch uses complete KType exact conditions, so nullable targets
 * retain the same conversion semantics without erasing generic/type information.
 * Source values are recognized from their physical JVM type. JDBC values are
 * checked only after the optional JDBC holder has loaded successfully.
 * The lazy formatter is evaluated only for text parsing/formatting, so an
 * irrelevant invalid `dateFormat` cannot break native or epoch conversion.
 *
 * @param value non-null source selected by the registry
 * @param targetType complete logical or physical target KType
 * @param zoneId zone used when crossing between instant and local representations
 * @param formatter lazily validated formatter used only at a text boundary
 * @return one value assignable to the exact supported target classifier
 * @throws IllegalStateException when [targetType] is not an exact supported target
 */
internal fun convertTemporalValue(
    value: Any,
    targetType: KType,
    zoneId: ZoneId,
    formatter: Lazy<DateTimeFormatter>
): Any = when (targetType.temporalTargetKind() ?: error("Unsupported temporal target $targetType")) {
    TemporalTargetKind.LOCAL_DATE_TIME -> value.toLocalDateTime(zoneId, formatter)
    TemporalTargetKind.LOCAL_DATE -> value.toLocalDate(zoneId, formatter)
    TemporalTargetKind.LOCAL_TIME -> value.toLocalTime(zoneId, formatter)
    TemporalTargetKind.JAVA_INSTANT -> value.toJavaInstant(zoneId, formatter)
    TemporalTargetKind.ZONED_DATE_TIME -> value.toZonedDateTime(zoneId, formatter)
    TemporalTargetKind.OFFSET_DATE_TIME -> value.toZonedDateTime(zoneId, formatter).toOffsetDateTime()
    TemporalTargetKind.UTIL_DATE -> java.util.Date.from(value.toJavaInstant(zoneId, formatter))
    TemporalTargetKind.SQL_DATE -> java.sql.Date.valueOf(value.toLocalDate(zoneId, formatter))
    TemporalTargetKind.SQL_TIME -> java.sql.Time.valueOf(value.toLocalTime(zoneId, formatter))
    TemporalTargetKind.SQL_TIMESTAMP -> value.toSqlTimestamp(zoneId, formatter)
    TemporalTargetKind.KOTLIN_INSTANT -> value.toJavaInstant(zoneId, formatter).toKotlinInstantPreservingNanos()
    TemporalTargetKind.LONG -> value.toJavaInstant(zoneId, formatter).toEpochMilli()
    TemporalTargetKind.STRING -> formatter.value.format(value.toLocalDateTime(zoneId, formatter))
}

/**
 * Classifies a runtime temporal source using explicit JVM type checks.
 *
 * This recognizes driver/custom subclasses of JDBC and `java.util.Date`
 * classes without turning target matching into broad supertype construction.
 * JDBC classes are checked before `java.util.Date` to retain their distinct
 * date-only, time-only and timestamp behavior.
 *
 * @receiver non-null source value
 * @return the nearest supported temporal category, or `null` for a non-temporal value
 */
private fun Any.temporalRuntimeKind(): TemporalRuntimeKind? {
    return when {
        this is LocalDateTime -> TemporalRuntimeKind.LOCAL_DATE_TIME
        this is LocalDate -> TemporalRuntimeKind.LOCAL_DATE
        this is LocalTime -> TemporalRuntimeKind.LOCAL_TIME
        this is Instant -> TemporalRuntimeKind.JAVA_INSTANT
        this is ZonedDateTime -> TemporalRuntimeKind.ZONED_DATE_TIME
        this is OffsetDateTime -> TemporalRuntimeKind.OFFSET_DATE_TIME
        this is kotlin.time.Instant -> TemporalRuntimeKind.KOTLIN_INSTANT
        this is java.util.Date -> optionalJdbcRuntimeKind() ?: TemporalRuntimeKind.UTIL_DATE
        else -> null
    }
}

private fun Any.optionalJdbcRuntimeKind(): TemporalRuntimeKind? {
    if (JdbcTypeHolder.types == null) return null
    return when (this) {
        is java.sql.Timestamp -> TemporalRuntimeKind.SQL_TIMESTAMP
        is java.sql.Date -> TemporalRuntimeKind.SQL_DATE
        is java.sql.Time -> TemporalRuntimeKind.SQL_TIME
        else -> null
    }
}

internal actual fun Any.isTemporalRuntimeValue(): Boolean = isPortableTemporalRuntimeValue() || temporalRuntimeKind() != null

/**
 * Determines temporal-source status from the physical runtime value.
 *
 * The declared source type is retained in the API for the conversion context,
 * but a temporal route is chosen only for an actual temporal value.
 * @param value non-null runtime source
 * @return whether the source should enter temporal conversion
 */
internal fun KType?.isTemporalSource(value: Any): Boolean {
    return value.isTemporalRuntimeValue()
}

private fun Any.toLocalDateTime(zoneId: ZoneId, formatter: Lazy<DateTimeFormatter>): LocalDateTime {
    val runtimeKind = temporalRuntimeKind()
    return when {
        this is LocalDateTime -> this
        this is LocalDate -> atStartOfDay()
        this is LocalTime -> LocalDate.ofEpochDay(0).atTime(this)
        runtimeKind == TemporalRuntimeKind.SQL_TIMESTAMP -> (this as java.sql.Timestamp).toLocalDateTime()
        runtimeKind == TemporalRuntimeKind.SQL_DATE -> (this as java.sql.Date).toLocalDate().atStartOfDay()
        runtimeKind == TemporalRuntimeKind.SQL_TIME ->
            LocalDate.ofEpochDay(0).atTime((this as java.sql.Time).toLocalTime())
        this is ZonedDateTime -> withZoneSameInstant(zoneId).toLocalDateTime()
        this is OffsetDateTime -> atZoneSameInstant(zoneId).toLocalDateTime()
        this is Instant -> LocalDateTime.ofInstant(this, zoneId)
        this is kotlin.time.Instant -> LocalDateTime.ofInstant(toJavaInstantPreservingNanos(), zoneId)
        this is java.util.Date -> LocalDateTime.ofInstant(toInstant(), zoneId)
        this is Number -> LocalDateTime.ofInstant(Instant.ofEpochMilli(toLong()), zoneId)
        this is String -> parseLocalDateTime(this, formatter.value, zoneId)
        else -> parseLocalDateTime(toString(), formatter.value, zoneId)
    }
}

private fun Any.toLocalDate(zoneId: ZoneId, formatter: Lazy<DateTimeFormatter>): LocalDate {
    val runtimeKind = temporalRuntimeKind()
    return when {
        this is LocalDate -> this
        this is LocalDateTime -> toLocalDate()
        runtimeKind == TemporalRuntimeKind.SQL_DATE -> (this as java.sql.Date).toLocalDate()
        this is String -> parseLocalDate(this, formatter.value, zoneId)
        else -> toLocalDateTime(zoneId, formatter).toLocalDate()
    }
}

private fun Any.toLocalTime(zoneId: ZoneId, formatter: Lazy<DateTimeFormatter>): LocalTime {
    val runtimeKind = temporalRuntimeKind()
    return when {
        this is LocalTime -> this
        this is LocalDateTime -> toLocalTime()
        runtimeKind == TemporalRuntimeKind.SQL_TIME -> (this as java.sql.Time).toLocalTime()
        this is String -> parseLocalTime(this, formatter.value, zoneId)
        else -> toLocalDateTime(zoneId, formatter).toLocalTime()
    }
}

/** Epoch-bearing values retain their instant; local SQL types and text retain JDBC wall-clock binding. */
private fun Any.toSqlTimestamp(zoneId: ZoneId, formatter: Lazy<DateTimeFormatter>): java.sql.Timestamp =
    if (hasEpochTemporalRepresentation()) java.sql.Timestamp.from(toJavaInstant(zoneId, formatter))
    else java.sql.Timestamp.valueOf(toLocalDateTime(zoneId, formatter))

private fun Any.hasEpochTemporalRepresentation(): Boolean = this is Number || when (temporalRuntimeKind()) {
    TemporalRuntimeKind.SQL_TIMESTAMP, TemporalRuntimeKind.UTIL_DATE, TemporalRuntimeKind.JAVA_INSTANT,
    TemporalRuntimeKind.ZONED_DATE_TIME, TemporalRuntimeKind.OFFSET_DATE_TIME, TemporalRuntimeKind.KOTLIN_INSTANT -> true
    TemporalRuntimeKind.SQL_DATE, TemporalRuntimeKind.SQL_TIME, TemporalRuntimeKind.LOCAL_DATE,
    TemporalRuntimeKind.LOCAL_TIME, TemporalRuntimeKind.LOCAL_DATE_TIME, null -> false
}

private fun Any.toJavaInstant(zoneId: ZoneId, formatter: Lazy<DateTimeFormatter>): Instant {
    val runtimeKind = temporalRuntimeKind()
    return when {
        this is Instant -> this
        this is kotlin.time.Instant -> toJavaInstantPreservingNanos()
        this is ZonedDateTime -> toInstant()
        this is OffsetDateTime -> toInstant()
        runtimeKind == TemporalRuntimeKind.SQL_TIMESTAMP -> (this as java.sql.Timestamp).toInstant()
        runtimeKind == TemporalRuntimeKind.SQL_DATE ->
            (this as java.sql.Date).toLocalDate().atStartOfDay(zoneId).toInstant()
        runtimeKind == TemporalRuntimeKind.SQL_TIME ->
            LocalDate.ofEpochDay(0).atTime((this as java.sql.Time).toLocalTime()).atZone(zoneId).toInstant()
        this is java.util.Date -> toInstant()
        this is Number -> Instant.ofEpochMilli(toLong())
        this is String -> parseInstant(this, zoneId, formatter.value)
        else -> toLocalDateTime(zoneId, formatter).atZone(zoneId).toInstant()
    }
}

private fun Any.toZonedDateTime(zoneId: ZoneId, formatter: Lazy<DateTimeFormatter>): ZonedDateTime {
    val runtimeKind = temporalRuntimeKind()
    return when {
        this is ZonedDateTime -> withZoneSameInstant(zoneId)
        this is OffsetDateTime -> atZoneSameInstant(zoneId)
        this is Instant -> atZone(zoneId)
        this is kotlin.time.Instant -> toJavaInstantPreservingNanos().atZone(zoneId)
        runtimeKind == TemporalRuntimeKind.SQL_TIMESTAMP -> (this as java.sql.Timestamp).toInstant().atZone(zoneId)
        runtimeKind == TemporalRuntimeKind.SQL_DATE ->
            (this as java.sql.Date).toLocalDate().atStartOfDay(zoneId)
        runtimeKind == TemporalRuntimeKind.SQL_TIME ->
            LocalDate.ofEpochDay(0).atTime((this as java.sql.Time).toLocalTime()).atZone(zoneId)
        this is java.util.Date -> toInstant().atZone(zoneId)
        this is Number -> Instant.ofEpochMilli(toLong()).atZone(zoneId)
        this is String -> parseZonedDateTime(this, zoneId, formatter.value)
        else -> toLocalDateTime(zoneId, formatter).atZone(zoneId)
    }
}

private fun parseLocalDateTime(text: String, formatter: DateTimeFormatter, zoneId: ZoneId): LocalDateTime =
    try {
        LocalDateTime.parse(text, formatter)
    } catch (_: DateTimeParseException) {
        try {
            LocalDateTime.parse(text)
        } catch (_: DateTimeParseException) {
            parseZonedDateTime(text, zoneId, formatter).toLocalDateTime()
        }
    }

private fun parseLocalDate(text: String, formatter: DateTimeFormatter, zoneId: ZoneId): LocalDate =
    try {
        LocalDate.parse(text, formatter)
    } catch (_: DateTimeParseException) {
        try {
            LocalDate.parse(text)
        } catch (_: DateTimeParseException) {
            parseLocalDateTime(text, formatter, zoneId).toLocalDate()
        }
    }

private fun parseLocalTime(text: String, formatter: DateTimeFormatter, zoneId: ZoneId): LocalTime =
    try {
        LocalTime.parse(text, formatter)
    } catch (_: DateTimeParseException) {
        try {
            LocalTime.parse(text)
        } catch (_: DateTimeParseException) {
            parseLocalDateTime(text, formatter, zoneId).toLocalTime()
        }
    }

/** One formatter-first instant pipeline, shared by Instant, ZonedDateTime and OffsetDateTime targets. */
private fun parseInstant(text: String, zoneId: ZoneId, formatter: DateTimeFormatter): Instant =
    parseZonedDateTime(text, zoneId, formatter).toInstant()

private fun parseZonedDateTime(text: String, zoneId: ZoneId, formatter: DateTimeFormatter): ZonedDateTime =
    try {
        val parsed = formatter.parse(text)
        if (parsed.isSupported(java.time.temporal.ChronoField.INSTANT_SECONDS)) {
            Instant.from(parsed).atZone(zoneId)
        } else {
            LocalDateTime.from(parsed).atZone(zoneId)
        }
    } catch (_: java.time.DateTimeException) {
        try {
            ZonedDateTime.parse(text).withZoneSameInstant(zoneId)
        } catch (_: DateTimeParseException) {
            try {
                OffsetDateTime.parse(text).atZoneSameInstant(zoneId)
            } catch (_: DateTimeParseException) {
                try {
                    Instant.parse(text).atZone(zoneId)
                } catch (_: DateTimeParseException) {
                    LocalDateTime.parse(text).atZone(zoneId)
                }
            }
        }
    }

private fun kotlin.time.Instant.toJavaInstantPreservingNanos(): Instant =
    Instant.ofEpochSecond(epochSeconds, nanosecondsOfSecond.toLong())

private fun Instant.toKotlinInstantPreservingNanos(): kotlin.time.Instant =
    kotlin.time.Instant.fromEpochSeconds(epochSecond, nano)

/** Optional JDBC classes are selected through the guarded runtime classifier before any SQL cast. */
internal fun Any.isJavaTemporalRepresentation(): Boolean = temporalRuntimeKind() != null && this !is kotlin.time.Instant

internal fun Any.toPortableJvmTemporal(preserveInstant: Boolean = false): Any = when (temporalRuntimeKind()) {
    TemporalRuntimeKind.SQL_DATE -> (this as java.sql.Date).toLocalDate().toPortableDate()
    TemporalRuntimeKind.SQL_TIME -> (this as java.sql.Time).toLocalTime().toPortableTime()
    TemporalRuntimeKind.SQL_TIMESTAMP -> if (preserveInstant) {
        (this as java.sql.Timestamp).toInstant().toKotlinInstantPreservingNanos()
    } else {
        (this as java.sql.Timestamp).toLocalDateTime().toPortableDateTime()
    }
    TemporalRuntimeKind.LOCAL_DATE -> (this as LocalDate).toPortableDate()
    TemporalRuntimeKind.LOCAL_TIME -> (this as LocalTime).toPortableTime()
    TemporalRuntimeKind.LOCAL_DATE_TIME -> (this as LocalDateTime).toPortableDateTime()
    TemporalRuntimeKind.JAVA_INSTANT -> (this as Instant).toKotlinInstantPreservingNanos()
    TemporalRuntimeKind.OFFSET_DATE_TIME -> (this as OffsetDateTime).toInstant().toKotlinInstantPreservingNanos()
    TemporalRuntimeKind.ZONED_DATE_TIME -> (this as ZonedDateTime).toInstant().toKotlinInstantPreservingNanos()
    TemporalRuntimeKind.UTIL_DATE -> (this as java.util.Date).toInstant().toKotlinInstantPreservingNanos()
    TemporalRuntimeKind.KOTLIN_INSTANT -> this
    null -> error("Unsupported Java temporal source ${this::class}")
}

internal fun Any.toJvmTemporalRepresentation(): Any = when (this) {
    is kotlin.time.Instant -> toJavaInstantPreservingNanos()
    is kotlinx.datetime.LocalDate -> LocalDate.of(year, month.number, day)
    is kotlinx.datetime.LocalTime -> LocalTime.of(hour, minute, second, nanosecond)
    is kotlinx.datetime.LocalDateTime -> LocalDateTime.of(year, month.number, day, hour, minute, second, nanosecond)
    else -> error("Unsupported portable temporal source ${this::class}")
}

private fun LocalDate.toPortableDate() = kotlinx.datetime.LocalDate(year, monthValue, dayOfMonth)
private fun LocalTime.toPortableTime() = kotlinx.datetime.LocalTime(hour, minute, second, nano)
private fun LocalDateTime.toPortableDateTime() = kotlinx.datetime.LocalDateTime(year, monthValue, dayOfMonth, hour, minute, second, nano)
