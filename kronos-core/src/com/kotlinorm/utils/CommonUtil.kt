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

package com.kotlinorm.utils

import com.kotlinorm.Kronos
import com.kotlinorm.annotations.InternalKronosApi
import com.kotlinorm.beans.config.CodecMode
import com.kotlinorm.beans.config.KronosCommonStrategy
import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.parser.NamedParameterUtils
import com.kotlinorm.beans.task.ResultColumnMetadata
import com.kotlinorm.database.SqlManager
import com.kotlinorm.enums.DBType
import com.kotlinorm.enums.KColumnType
import com.kotlinorm.enums.ValueCodecDirection
import com.kotlinorm.enums.ValueCodecOrigin
import com.kotlinorm.enums.ValueStorage
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.interfaces.KronosValueCodecs
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.render.SqlDialect
import com.kotlinorm.utils.codec.DatabaseScalarConversion
import com.kotlinorm.utils.codec.DatabaseScalarReader
import com.kotlinorm.utils.codec.PreparedValue
import com.kotlinorm.utils.codec.PreparedValueKind
import com.kotlinorm.utils.codec.ValueCodecRegistry
import com.kotlinorm.utils.codec.ValueConversionRequest
import com.kotlinorm.utils.codec.directDatabaseParameter
import com.kotlinorm.utils.codec.isTemporalRuntimeValue
import kotlin.reflect.KType
import kotlin.reflect.typeOf


fun KronosCommonStrategy.execute(
    timeStrategy: Boolean = false,
    defaultValue: Any = 0,
    afterExecute: KronosCommonStrategy.(field: Field, value: Any?) -> Unit
) {
    afterExecute(
        field,
        if (timeStrategy) {
            currentStrategyTime()
        } else {
            defaultValue
        }
    )
}

fun <T> Collection<T>.toLinkedSet(): LinkedHashSet<T> = LinkedHashSet(this)


/**
 * getSafeValue
 * 1.类型转换 Any->String,Long->Int, Short->Int, Int->Short, Int->Boolean...
 *
 * 2.日期转换 String->Date, Long->Date, String-> LocalDateTime, Long->LocalDateTime
 *
 * 3.将String使用serialize resolver转为指定类型
 *
 * 4.若columnLabel在map中的值为null，尝试查找columnName在map中的值存入KPojo
 *
 * @param kPojo
 * @param kType
 * @param map
 * @param key
 * @param serializable
 * @return
 */
@Suppress("UNUSED")
fun getSafeValue(
    kPojo: KPojo,
    kType: KType,
    map: Map<String, Any?>,
    key: String,
    serializable: Boolean
): Any? {
    val column = kPojo.resolveRuntimeMetadata().allFields.find { it.name == key }
    val storage = if (column?.serializable == true || (column == null && serializable)) {
        ValueStorage.SERIALIZED
    } else {
        ValueStorage.NONE
    }
    return ValueCodecRegistry.convert(
        ValueConversionRequest(
            value = map[key],
            direction = ValueCodecDirection.DECODE,
            origin = ValueCodecOrigin.MAP,
            targetType = kType,
            field = column,
            storage = storage,
            targetTypeInfo = column?.typeInfo,
            valueName = key
        )
    )
}

/**
 * The single semantic decode boundary for a physical database value.
 *
 * JDBC readers must pass their raw or vendor-normalized value here exactly once
 * for typed results. Untyped `Any`/`Map<String, Any?>` results without metadata
 * deliberately bypass this function and retain the physical JDBC value.
 */
@InternalKronosApi
fun decodeDatabaseValue(
    value: Any?,
    metadata: ResultColumnMetadata,
    dialect: SqlDialect? = null,
    valueName: String? = metadata.columnLabel
): Any? = metadata.decodeColumn(value, dialect, valueName, dbType = null) { metadata.scalarReader() }

/**
 * JDBC supplies a database kind rather than a resolved dialect. Look it up only
 * when a conversion request is needed. An extension can replace the dialect
 * between rows, so never attach the resolved instance to a reusable column.
 * Unregistered drivers continue to use a null dialect in conversions and errors.
 */
@InternalKronosApi
fun decodeJdbcValue(value: Any?, metadata: ResultColumnMetadata, dbType: DBType): Any? =
    metadata.decodeColumn(value, null, metadata.columnLabel, dbType) { metadata.scalarReader() }

/**
 * Share a single decode boundary for both forms of dialect lookup. A simple reader
 * can only accept a value or decline it. Keep the exception and normalization paths
 * for temporal and Boolean conversions out of that common call site.
 */
@OptIn(InternalKronosApi::class)
internal inline fun ResultColumnMetadata.decodeColumn(
    value: Any?,
    dialect: SqlDialect?,
    valueName: String?,
    dbType: DBType?,
    resolveReader: (Any) -> DatabaseScalarReader
): Any? {
    // A cached reader may normalize JDBC integer widths. Sample the mode for
    // each value, including reads from the same column on later cursor rows.
    val mode = Kronos.codec.mode
    if (mode.useBuiltIns && value != null && storage == ValueStorage.NONE && !KronosValueCodecs.hasUserCodecs()) {
        // Cursor readers may accept exact physical classes here, after all live policy checks.
        val reader = resolveReader(value)
        // Most cells already have the requested physical type. Only classify the
        // conversion capability after a miss, including on mixed wide projections.
        val decoded = ValueCodecRegistry.readColumn(reader, value, mode) { conversion ->
            normalizeColumn(conversion, value, dialect, valueName, dbType)
        }
        if (decoded != null) return decoded
    }
    // A declined representation still needs the current dialect and label for diagnostics.
    return ValueCodecRegistry.convertAfterScalarCheck(decodeRequest(value, dialect, valueName, dbType), mode)
}

/**
 * The caller already tried the exact reader and checked the mode. Keep normalization
 * and failure context out of that hot path, without invoking the same reader twice.
 */
@OptIn(InternalKronosApi::class)
private fun ResultColumnMetadata.normalizeColumn(
    reader: DatabaseScalarConversion,
    value: Any,
    dialect: SqlDialect?,
    valueName: String?,
    dbType: DBType?
): Any? = ValueCodecRegistry.normalizeColumn(reader, value) {
    decodeRequest(value, dialect, valueName, dbType)
}

/**
 * Use the supplied syntax dialect for pre-resolved calls. JDBC resolves its
 * database kind only when a conversion or its failure needs the complete request.
 * A missing registration preserves the existing null-dialect behavior.
 */
@OptIn(InternalKronosApi::class)
private fun ResultColumnMetadata.decodeRequest(
    value: Any?,
    dialect: SqlDialect?,
    valueName: String?,
    dbType: DBType?
) = ValueConversionRequest(
    value = value,
    direction = ValueCodecDirection.DECODE,
    origin = ValueCodecOrigin.DATABASE,
    targetType = type,
    field = field,
    storage = storage,
    targetTypeInfo = typeInfo,
    // A driver or codec may have changed the registration since the previous row.
    dialect = if (dbType == null) dialect else runCatching { SqlManager.dialectOf(dbType) }.getOrNull(),
    valueName = valueName
)

fun String.trimWhitespace(): String {
    return replace("\\s+".toRegex(), " ").trim()
}

/**
 * Extracts numbers enclosed in parentheses from the input string.
 *
 * The function looks for patterns in the format `(number[,number])` where:
 * - `number` is one or more digits.
 * - The second number (after a comma) is optional.
 *
 * @param input The input string to search for the pattern.
 * @return A `Pair` of integers:
 * - The first integer corresponds to the first number inside the parentheses.
 * - The second integer corresponds to the second number inside the parentheses, or 0 if it is not present.
 * - If no match is found, returns `(0, 0)`.
 */
fun extractNumberInParentheses(input: String): Pair<Int, Int> {
    val regex = Regex("""\s*\(\s*(\d+)\s*(?:,\s*(\d+)\s*)?\)\s*""") // Regular expression to match the pattern.
    val matchResult = regex.find(input) // Finds the first match in the input string.

    if (matchResult != null) {
        val (length, scale) = matchResult.destructured // Extracts matched groups.
        return Pair(length.toInt(), scale.toIntOrNull() ?: 0) // Converts to integers and handles optional second number.
    }
    return Pair(0, 0) // Returns default values if no match is found.
}

fun referencedParameterNames(sql: String): Set<String> =
    NamedParameterUtils.parseSqlStatement(sql).parameterNames.toSet()

fun Map<String, Field>.fieldForParameter(parameterName: String): Field? {
    this[parameterName]?.let { return it }
    return fieldForNormalizedParameter(parameterName.substringBefore('@'))
}

/** Keep the second lookup even if the first spelling was already normalized. A Map can compute values. */
internal fun Map<String, Field>.fieldForNormalizedParameter(normalizedName: String): Field? {
    this[normalizedName]?.let { return it }
    conditionParameterSuffixes.forEach { suffix ->
        if (normalizedName.endsWith(suffix)) {
            this[normalizedName.removeSuffix(suffix)]?.let { return it }
        }
    }
    if (normalizedName.startsWith(CURSOR_PARAMETER_PREFIX)) {
        this[normalizedName.removePrefix(CURSOR_PARAMETER_PREFIX)]?.let { return it }
    }
    return null
}

private val conditionParameterSuffixes = arrayOf("List", "Min", "Max")
private const val CURSOR_PARAMETER_PREFIX = "cursor_"

const val DEFAULT_LIKE_ESCAPE: Char = '\\'

fun escapeLikeLiteral(value: String, escape: Char = DEFAULT_LIKE_ESCAPE): String =
    buildString(value.length) {
        value.forEach { char ->
            if (char == escape || char == '%' || char == '_') {
                append(escape)
            }
            append(char)
        }
    }

/**
 * Resolve one field for the entire binding. Snapshot a collection before calling user
 * codecs so a callback can safely mutate the source. Elements still observe policy
 * changes individually, including registrations made by an earlier element.
 */
fun toDatabaseParameterValue(
    wrapper: KronosDataSourceWrapper,
    fieldsMap: Map<String, Field>,
    parameterName: String,
    value: Any?,
    explicitParameterFields: Map<String, Field> = emptyMap(),
    expandAsList: Boolean = false,
    batchIndex: Int? = null,
    explicitSourceType: KType? = null,
    explicitSourceTypeInfo: StaticTypeInfo? = null,
    explicitElementSourceType: KType? = null,
    explicitElementSourceTypeInfo: StaticTypeInfo? = null
): Any? {
    val field = explicitParameterFields[parameterName] ?: fieldsMap.fieldForParameter(parameterName)
    return convertDatabaseValue(
        wrapper, field, parameterName, value, expandAsList, batchIndex, explicitSourceType,
        explicitSourceTypeInfo, explicitElementSourceType, explicitElementSourceTypeInfo
    )
}

/**
 * Convert a binding whose column is already resolved. Compiled slots carry the actual
 * field, while named parameters still resolve through the caller's field maps above.
 * A collection uses its element metadata and a scalar uses its own declared type.
 */
internal fun convertDatabaseValue(
    wrapper: KronosDataSourceWrapper,
    field: Field?,
    parameterName: String,
    value: Any?,
    expandAsList: Boolean,
    batchIndex: Int?,
    explicitSourceType: KType?,
    explicitSourceTypeInfo: StaticTypeInfo?,
    explicitElementSourceType: KType?,
    explicitElementSourceTypeInfo: StaticTypeInfo?
): Any? {
    if (expandAsList) return convertParameterList(
        wrapper, field, parameterName, value, batchIndex, explicitElementSourceType, explicitElementSourceTypeInfo
    )
    if (field == null) return prepareRawSqlParameterValue(value, parameterName, batchIndex, elementIndex = -1)
    return field.prepareDatabaseValue(
        wrapper, value, parameterName, batchIndex, elementIndex = -1,
        explicitSourceType = explicitSourceType, explicitSourceTypeInfo = explicitSourceTypeInfo, elementIdentity = null
    )
}

/**
 * Isolate expansion from ordinary scalar binding. Snapshot even a single-use
 * input before invoking callbacks, then reuse that private buffer for output.
 * Only the declaration is stable across iterations. A preceding conversion
 * can change either the dialect or the registered codecs.
 */
private fun convertParameterList(
    wrapper: KronosDataSourceWrapper, field: Field?, parameterName: String, value: Any?,
    batchIndex: Int?, sourceType: KType?, sourceInfo: StaticTypeInfo?
): List<Any?> {
    val values = value.databaseListSnapshot()
    val identity = if (values.size > 1) field?.parameterIdentityReader() else null
    for (index in values.indices) {
        val element = values[index]
        val converted = if (field == null) {
            prepareRawSqlParameterValue(element, parameterName, batchIndex, index)
        } else {
            field.prepareDatabaseValue(wrapper, element, parameterName, batchIndex, index, sourceType, sourceInfo, identity)
        }
        if (converted !== element) values[index] = converted
    }
    return values
}

fun toDatabaseValue(
    wrapper: KronosDataSourceWrapper,
    field: Field,
    value: Any?
): Any? = field.prepareDatabaseValue(wrapper, value, field.name.ifBlank { field.columnName }, null)

/**
 * Bind a field once, regardless of whether it came from a single statement, batch or cascade.
 * Preserve the declared field and source metadata for callbacks. Ready values have already been
 * encoded, while strategy temporals still need their physical target and optional date format.
 */
private fun Field.prepareDatabaseValue(
    wrapper: KronosDataSourceWrapper,
    value: Any?,
    valueName: String,
    batchIndex: Int?,
    elementIndex: Int = -1,
    explicitSourceType: KType? = null,
    explicitSourceTypeInfo: StaticTypeInfo? = null,
    elementIdentity: DatabaseScalarReader? = null
): Any? {
    val preparedValue = value as? PreparedValue
    val actualValue = if (preparedValue == null) value else preparedValue.value
    val kind = preparedValue?.kind
    val targetType = logicalParameterType(wrapper, actualValue, kind) ?: return null
    val physicalTargetType = physicalParameterType(wrapper, actualValue, kind)

    // A ready parameter's absent source metadata is intentional. Only pending conversions inherit the field.
    val ready = preparedValue?.takeIf { it.kind == PreparedValueKind.READY_DATABASE_VALUE }
    val sourceType = if (ready != null) ready.sourceType
    else preparedValue?.sourceType ?: explicitSourceType ?: kType
    val targetInfo = typeInfo
    val sourceInfo = if (ready != null) ready.sourceTypeInfo
    else preparedValue?.sourceTypeInfo ?: explicitSourceTypeInfo ?: typeInfo
    val dialect = wrapper.sqlDialect

    // Resolve the wrapper policy before sampling registrations. Custom wrappers may change that registry.
    val mode = Kronos.codec.mode
    if (preparedValue == null) {
        tryDirectParameter(actualValue, targetType, physicalTargetType, mode, elementIdentity) { return it }
    }
    val request = ValueConversionRequest(
        value = actualValue,
        direction = ValueCodecDirection.ENCODE,
        origin = ValueCodecOrigin.PARAMETER,
        targetType = targetType,
        sourceType = sourceType,
        field = this,
        physicalTargetType = physicalTargetType,
        targetTypeInfo = targetInfo,
        sourceTypeInfo = sourceInfo,
        dialect = dialect,
        dateFormat = preparedValue?.dateFormat,
        batchIndex = batchIndex,
        valueName = valueName.indexedName(elementIndex)
    )
    return if (ready != null) ValueCodecRegistry.acceptPrepared(request) else ValueCodecRegistry.convertAfterScalarCheck(request, mode)
}

/**
 * A nullable declaration can accept SQL NULL directly. Calling [accept] distinguishes
 * that result from a declined conversion without allocating a wrapper for each value.
 * Leave custom field policies and all failures to the full conversion request.
 */
private inline fun Field.tryDirectParameter(
    value: Any?,
    target: KType,
    physical: KType?,
    mode: CodecMode,
    elementIdentity: DatabaseScalarReader?,
    accept: (Any?) -> Unit
) {
    if (value == null) {
        if (acceptsNullParameter(target)) accept(null)
        return
    }
    if (!mode.useBuiltIns || KronosValueCodecs.hasUserCodecs()) return
    // An explicit physical target takes precedence over the logical identity reader.
    if (physical == null) {
        val identity = elementIdentity ?: parameterIdentityReader()
        identity.read(value)?.let { return accept(it) }
    }
    directDatabaseParameter(value, physical)?.let { accept(it) }
}

/** A custom field or a symbolic type still needs the registered conversion policy for nulls. */
private fun Field.acceptsNullParameter(target: KType): Boolean =
    this::class == Field::class && target.isRuntimeType() && target.isMarkedNullable

/** Untyped null parameters need no conversion. Temporal strategies can infer a target from the SQL column. */
private fun Field.logicalParameterType(
    wrapper: KronosDataSourceWrapper,
    value: Any?,
    kind: PreparedValueKind?
): KType? = kType ?: when {
    kind == PreparedValueKind.STRATEGY_TEMPORAL -> currentTemporalTargetKType(wrapper)
    value == null -> null
    else -> typeOf<Any>()
}

/** A ready value already has its physical representation. Text strategies retain their formatting policy. */
private fun Field.physicalParameterType(
    wrapper: KronosDataSourceWrapper,
    value: Any?,
    kind: PreparedValueKind?
): KType? {
    if (kind == PreparedValueKind.READY_DATABASE_VALUE) return null
    return databaseTargetKType(wrapper, value).takeUnless {
        kind == PreparedValueKind.STRATEGY_TEMPORAL && storesTextValue()
    }
}

@PublishedApi
internal fun prepareRawSqlParameters(
    parameters: Map<String, Any?>,
    batchIndex: Int? = null
): Map<String, Any?> = parameters.mapValues { (name, value) ->
    prepareRawSqlParameterValue(value, name, batchIndex)
}

/** A list index is part of the diagnostic name and is independent of the batch row. */
private fun String.indexedName(index: Int): String = if (index < 0) this else "$this[$index]"

/**
 * Keep raw parameters unchanged unless a prepared value, enum, or nested container
 * needs conversion. Defer building indexed names until a codec can observe them.
 */
private fun prepareRawSqlParameterValue(
    value: Any?,
    valueName: String,
    batchIndex: Int?,
    elementIndex: Int = -1
): Any? = when (value) {
    is PreparedValue -> {
        val actualValue = value.value
        if (actualValue == null) {
            null
        } else if (value.kind == PreparedValueKind.READY_DATABASE_VALUE) {
            val targetType = value.sourceType ?: typeOf<Any>()
            ValueCodecRegistry.acceptPrepared(
                ValueConversionRequest(
                    value = actualValue,
                    direction = ValueCodecDirection.ENCODE,
                    origin = ValueCodecOrigin.PARAMETER,
                    targetType = targetType,
                    sourceType = value.sourceType,
                    targetTypeInfo = value.sourceTypeInfo,
                    sourceTypeInfo = value.sourceTypeInfo,
                    dateFormat = value.dateFormat,
                    batchIndex = batchIndex,
                    valueName = valueName.indexedName(elementIndex)
                )
            )
        } else {
            val targetType = value.sourceType ?: typeOf<Any>()
            ValueCodecRegistry.convert(
                ValueConversionRequest(
                    value = actualValue,
                    direction = ValueCodecDirection.ENCODE,
                    origin = ValueCodecOrigin.PARAMETER,
                    targetType = targetType,
                    sourceType = value.sourceType,
                    targetTypeInfo = value.sourceTypeInfo,
                    sourceTypeInfo = value.sourceTypeInfo,
                    dateFormat = value.dateFormat,
                    batchIndex = batchIndex,
                    valueName = valueName.indexedName(elementIndex)
                )
            )
        }
    }
    is Enum<*> -> ValueCodecRegistry.convert(
        ValueConversionRequest(
            value = value,
            direction = ValueCodecDirection.ENCODE,
            origin = ValueCodecOrigin.PARAMETER,
            targetType = typeOf<Any>(),
            batchIndex = batchIndex,
            valueName = valueName.indexedName(elementIndex)
        )
    )
    is Iterable<*> -> {
        val name = valueName.indexedName(elementIndex)
        value.mapIndexed { index, element -> prepareRawSqlParameterValue(element, name, batchIndex, index) }
    }
    is Array<*> -> {
        val name = valueName.indexedName(elementIndex)
        Array<Any?>(value.size) { index -> prepareRawSqlParameterValue(value[index], name, batchIndex, index) }
    }
    else -> value
}

/** Own a random-access snapshot even for primitive arrays and single-pass iterable sources. */
private fun Any?.databaseListSnapshot(): MutableList<Any?> = when (this) {
    is Collection<*> -> ArrayList<Any?>(this)
    is Iterable<*> -> toCollection(ArrayList<Any?>())
    is Array<*> -> toCollection(ArrayList<Any?>(size))
    is BooleanArray -> toCollection(ArrayList<Any?>(size))
    is ByteArray -> toCollection(ArrayList<Any?>(size))
    is CharArray -> toCollection(ArrayList<Any?>(size))
    is DoubleArray -> toCollection(ArrayList<Any?>(size))
    is FloatArray -> toCollection(ArrayList<Any?>(size))
    is IntArray -> toCollection(ArrayList<Any?>(size))
    is LongArray -> toCollection(ArrayList<Any?>(size))
    is ShortArray -> toCollection(ArrayList<Any?>(size))
    else -> error("Expanded SQL parameter requires an iterable or array value")
}

private fun Field.currentTemporalTargetKType(wrapper: KronosDataSourceWrapper): KType =
    databaseTargetKType(wrapper)
        ?: kType
        ?: when (type) {
            KColumnType.BIGINT -> typeOf<Long>()
            KColumnType.DATE -> platformTemporalTarget(KColumnType.DATE)
            KColumnType.TIME -> platformTemporalTarget(KColumnType.TIME)
            KColumnType.DATETIME,
            KColumnType.TIMESTAMP -> platformTemporalTarget(KColumnType.DATETIME)
            else -> typeOf<String>()
        }

/**
 * Preserve the dialect's timestamp and Boolean binding policy before considering direct scalar binding.
 * Resolve the current wrapper on each invocation because batch entries may use a dynamic dialect.
 */
private fun Field.databaseTargetKType(wrapper: KronosDataSourceWrapper, value: Any? = null): KType? {
    val dialect = wrapper.sqlDialect
    return when {
        type == KColumnType.TIMESTAMP && dialect.timestampParametersAsSqlTimestamp ->
            platformTemporalTarget(KColumnType.TIMESTAMP)

        type == KColumnType.DATETIME && dialect.datetimeParametersAsSqlTimestamp ->
            platformTemporalTarget(KColumnType.TIMESTAMP)

        // Only temporal inputs should consult text storage. Custom Field getters can be observable.
        value.isTemporalParameter() && storesTextValue() ->
            textParameterType

        value is Boolean && acceptsNativeBoolean(wrapper) ->
            booleanParameterType

        value is Boolean && storesBooleanValue() ->
            integerParameterType

        else -> null
    }
}

private val textParameterType = typeOf<String>()
private val booleanParameterType = typeOf<Boolean>()
private val integerParameterType = typeOf<Int>()

/** Common scalar parameters cannot be dates. Avoid the platform temporal hierarchy for these inputs. */
private fun Any?.isTemporalParameter(): Boolean = when (this) {
    null, is Number, is String, is Boolean, is ByteArray -> false
    else -> isTemporalRuntimeValue()
}

/** Classify text storage without constructing a set for each temporal value. */
private fun Field.storesTextValue(): Boolean = when (type) {
    KColumnType.CHAR, KColumnType.VARCHAR, KColumnType.TEXT, KColumnType.LONGTEXT,
    KColumnType.CLOB, KColumnType.NVARCHAR, KColumnType.NCHAR, KColumnType.NCLOB,
    KColumnType.MEDIUMTEXT -> true
    else -> false
}

private fun Field.acceptsNativeBoolean(wrapper: KronosDataSourceWrapper): Boolean =
    wrapper.sqlDialect.nativeBooleanValues && storesBooleanValue()

/** Plain Boolean declarations ignore outer nullability. Forwarding types retain structural validation. */
private fun Field.storesBooleanValue(): Boolean {
    if (type == KColumnType.BIT) return true
    val declared = kType ?: return false
    if (declared.isRuntimeType()) return declared.classifier == Boolean::class && declared.arguments.isEmpty()
    return KTypeKey.from(declared, ignoreTopLevelNullability = true) == KTypeKey.from(booleanParameterType)
}

fun toDatabaseBooleanValue(
    wrapper: KronosDataSourceWrapper,
    field: Field,
    boolean: Boolean
): Any {
    return if (field.acceptsNativeBoolean(wrapper)) boolean else if (boolean) 1 else 0
}

fun databaseBooleanLiteral(
    wrapper: KronosDataSourceWrapper,
    field: Field,
    boolean: Boolean
): SqlExpr = if (field.acceptsNativeBoolean(wrapper)) {
    SqlExpr.BooleanLiteral(boolean)
} else {
    SqlExpr.NumberLiteral(if (boolean) "1" else "0")
}
