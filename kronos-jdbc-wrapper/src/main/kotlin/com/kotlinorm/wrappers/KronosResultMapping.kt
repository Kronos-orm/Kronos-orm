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

@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)

package com.kotlinorm.wrappers

import com.kotlinorm.Kronos
import com.kotlinorm.beans.UnsupportedTypeException
import com.kotlinorm.beans.task.KronosAtomicQueryTask
import com.kotlinorm.beans.task.ResultColumnMetadata
import com.kotlinorm.cache.fieldsMapCache
import com.kotlinorm.exceptions.InvalidKPojoFactoryResult
import com.kotlinorm.interfaces.KAtomicQueryTask
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.KronosRow
import com.kotlinorm.interfaces.KronosRowFirstResult
import com.kotlinorm.interfaces.ValueCodec
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.limit.SqlFetchMode
import com.kotlinorm.syntax.limit.SqlFetchUnit
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.utils.JdbcColumnDecoder
import com.kotlinorm.utils.KPojoConstructionPlan
import com.kotlinorm.utils.decodeJdbcValue
import com.kotlinorm.utils.isKPojoType
import java.io.InputStream
import java.io.Reader
import java.sql.Blob
import java.sql.Clob
import java.sql.ResultSet
import java.sql.SQLXML
import java.sql.Types
import kotlin.reflect.KClass
import kotlin.reflect.KType
import kotlin.reflect.typeOf

/**
 * Result of a physical JDBC reader. [Handled] may intentionally carry `null`;
 * [NotHandled] asks the registry to continue with the next reader or JDBC fallback.
 */
sealed interface KronosPhysicalReadResult {
    /**
     * Signals that this reader did not handle the physical column.
     * The registry continues with the next reader or JDBC fallback.
     */
    data object NotHandled : KronosPhysicalReadResult

    /**
     * Signals that the reader handled the column.
     *
     * @property value raw physical value; null explicitly represents SQL `NULL`
     * and must not be confused with [NotHandled]
     */
    data class Handled(val value: Any?) : KronosPhysicalReadResult
}

/**
 * Intercepts one JDBC result column before `ResultSet.getObject(position)` is called.
 *
 * Readers are ordered by registration priority and must inspect only physical JDBC
 * metadata or vendor state. Logical target conversion belongs to [ValueCodec].
 */
fun interface KronosPhysicalValueReader {
    /**
     * Reads one physical column before the default JDBC `getObject` path.
     *
     * Implementations must match only JDBC metadata/vendor state and return
     * [KronosPhysicalReadResult.NotHandled] to continue. A handled value is
     * decoded through ValueCodec later exactly once for typed results.
     *
     * @param resultSet active result set positioned on the current row
     * @param position one-based JDBC column position
     * @param context physical statement and database context
     * @return [KronosPhysicalReadResult.Handled] with the physical value, including SQL `NULL`,
     * or [KronosPhysicalReadResult.NotHandled] to continue reader selection
     */
    fun read(resultSet: ResultSet, position: Int, context: KronosStatementContext): KronosPhysicalReadResult
}

/**
 * Normalizes one non-null vendor object after the normal JDBC object has been obtained.
 *
 * Vendor readers are tried in priority order and the first non-null result wins. Returning
 * `null` always declines; unlike [KronosPhysicalValueReader], this contract cannot represent
 * a handled null. Logical target conversion remains exclusively in [ValueCodec] and is
 * performed once for typed results.
 */
fun interface KronosVendorValueReader {
    /**
     * Normalizes one non-null vendor object without applying logical target conversion.
     *
     * @param resultSet active result set positioned on the current row
     * @param position one-based JDBC column position
     * @param value non-null value returned by the driver
     * @param context physical statement and database context
     * @return normalized physical value, or `null` when this reader declines
     */
    fun read(resultSet: ResultSet, position: Int, value: Any, context: KronosStatementContext): Any?
}

/**
 * Ordered physical JDBC readers followed by vendor-object normalization.
 *
 * Physical readers run first; [KronosPhysicalReadResult.Handled] stops selection even when
 * carrying null. Otherwise `ResultSet.getObject` is called, vendor readers are tried, and
 * standard LOB/XML values are materialized. This registry never receives a logical result
 * target. Values returned here remain raw database values and typed callers decode them once
 * through [ValueCodec].
 */
class KronosColumnMapperRegistry private constructor(
    @Volatile private var state: Readers
) {
    /**
     * Registration publishes both ordered chains together. Compute getter
     * eligibility once per change. Snapshots share only these immutable reader
     * definitions, allowing callbacks to replace readers on their own handle.
     */
    private class Readers(
        val physical: Array<KronosPhysicalValueReader>,
        val vendor: Array<KronosVendorValueReader>
    ) {
        val standardVendor = vendor === defaultVendorReaders || vendor === postgresVendorReaders
        val typedGetters = physical === defaultPhysicalReaders && standardVendor
    }

    /**
     * Creates an empty physical reader registry; readers can then be registered
     * with explicit prepend/append priority.
     */
    constructor() : this(Readers(emptyArray(), emptyArray()))

    /**
     * Registers a physical reader without changing existing reader instances.
     *
     * @param reader reader to add
     * @param prepend true to give this reader priority over existing readers
     */
    @Synchronized
    fun register(reader: KronosPhysicalValueReader, prepend: Boolean = true) {
        val current = state
        val physical = if (prepend) arrayOf(reader) + current.physical else current.physical + reader
        state = Readers(physical, current.vendor)
    }

    /**
     * Registers a vendor normalizer without changing existing reader instances.
     *
     * @param reader normalizer to add
     * @param prepend true to give this normalizer priority over existing readers
     */
    @Synchronized
    fun registerVendorReader(reader: KronosVendorValueReader, prepend: Boolean = true) {
        val current = state
        val vendor = if (prepend) arrayOf(reader) + current.vendor else current.vendor + reader
        state = Readers(current.physical, vendor)
    }

    /**
     * Install the PostgreSQL plugin ahead of the current readers. Keep both plugin
     * and fallback calls when PGobject.getValue() declines with null. Only these
     * built-ins can prove that plain JDBC scalars will always be declined.
     */
    @Synchronized
    internal fun registerPostgresReader() {
        val current = state
        val vendor = when {
            current.vendor.isEmpty() -> defaultVendorReaders
            current.vendor === defaultVendorReaders -> postgresVendorReaders
            else -> arrayOf(postgresObjectReader) + current.vendor
        }
        state = Readers(current.physical, vendor)
    }

    /**
     * Reads one raw physical value without applying logical target conversion.
     *
     * Physical readers run before the driver fallback. [KronosPhysicalReadResult.Handled]
     * stops physical reader iteration even when its value is null. After `getObject`, the
     * first vendor reader returning non-null wins; if all decline, built-in LOB/XML
     * materialization is applied.
     *
     * @param resultSet active result set positioned on the current row
     * @param position one-based JDBC column position
     * @param context physical statement and database context
     * @return raw or vendor-normalized JDBC value, including null
     */
    fun readJdbcValue(resultSet: ResultSet, position: Int, context: KronosStatementContext): Any? =
        readJdbcValue(resultSet, position, context, null)

    /**
     * A multi-row cursor can remember the exact plain runtime class last seen at a
     * position. Only the built-in classifiers are bypassed on a match. Driver reads,
     * reader registration checks and logical conversion remain live for each cell.
     * The array belongs to one result set and never holds values or driver subclasses.
     */
    internal fun readJdbcValue(
        resultSet: ResultSet,
        position: Int,
        context: KronosStatementContext,
        plainTypes: Array<Class<*>?>?
    ): Any? {
        // Only Oracle and DM8 use the built-in numeric reader. A registration on
        // either side of it replaces the array and always restores full dispatch.
        val physical = state.physical
        if (physical !== defaultPhysicalReaders || context.isOracleFamily) {
            val result = readPhysical(physical, resultSet, position, context)
            if (result is KronosPhysicalReadResult.Handled) return result.value
        }
        val value = resultSet.getObject(position) ?: return null
        // A driver callback may register a vendor reader. Sample that array after getObject.
        val readers = state
        if (readers.standardVendor) {
            if (plainTypes != null && plainTypes[position - 1] === value.javaClass) return value
            if (value.isPlainJdbcValue()) {
                if (plainTypes != null) plainTypes[position - 1] = value.javaClass
                return value
            }
        }
        return normalizeVendorValue(readers.vendor, resultSet, position, value, context)
    }

    /** Custom readers may supply all values without driver type metadata. */
    internal fun canBindPhysicalGetter(): Boolean = state.typedGetters

    /**
     * String and byte[] are final JDBC reference types whose getters represent
     * NULL directly. The scalar cursor binds the choice once. A new physical
     * reader applies on the next read, a new vendor reader on this very value.
     */
    internal fun readReferenceScalar(
        resultSet: ResultSet,
        context: KronosStatementContext,
        text: Boolean
    ): Any? {
        if (!state.typedGetters) return readJdbcValue(resultSet, 1, context)
        val value: Any = (if (text) resultSet.getString(1) else resultSet.getBytes(1)) ?: return null
        val readers = state
        return if (readers.standardVendor) value else normalizeVendorValue(readers.vendor, resultSet, 1, value, context)
    }

    /**
     * A custom registration may inspect the unmodified object or the ResultSet.
     * Preserve that contract by using ordinary dispatch whenever one is installed.
     * A driver hook may register another vendor reader during the getter itself,
     * so the post-read snapshot must still precede any plain-value shortcut.
     */
    internal fun readPhysicalValue(
        resultSet: ResultSet,
        position: Int,
        context: KronosStatementContext,
        getter: JdbcPhysicalGetter
    ): Any? {
        if (!state.typedGetters) return readJdbcValue(resultSet, position, context)
        val value = getter.read(resultSet, position) ?: return null
        val readers = state
        // A final primitive wrapper, String or byte array cannot carry a LOB.
        // Temporal subclasses and unplanned types may still need normalization.
        val plainClass = getter.plainClass
        if (readers.standardVendor &&
            (plainClass == null || plainClass === value.javaClass || value.isPlainJdbcValue())
        ) return value
        return normalizeVendorValue(readers.vendor, resultSet, position, value, context)
    }

    /** Keep the ordered extension loop off the ordinary scalar path. A handled null ends dispatch. */
    private fun readPhysical(
        readers: Array<KronosPhysicalValueReader>,
        resultSet: ResultSet,
        position: Int,
        context: KronosStatementContext
    ): KronosPhysicalReadResult {
        for (reader in readers) {
            val result = reader.read(resultSet, position, context)
            if (result is KronosPhysicalReadResult.Handled) return result
        }
        return KronosPhysicalReadResult.NotHandled
    }

    /**
     * Only non-plain values or custom registrations need this path. Run the captured
     * reader chain before materializing LOBs, so a reader can consume a stream itself.
     * Stream lifetime and exception handling remain local to the physical read.
     */
    private fun normalizeVendorValue(
        readers: Array<KronosVendorValueReader>,
        resultSet: ResultSet,
        position: Int,
        value: Any,
        context: KronosStatementContext
    ): Any? {
        for (reader in readers) {
            reader.read(resultSet, position, value, context)?.let { return it }
        }
        // Only unhandled values reach built-in LOB and XML normalization.
        return when (value) {
            is Clob -> value.characterStream.use(Reader::readText)
            is Blob -> value.binaryStream.use(InputStream::readBytes)
            is SQLXML -> value.string
            else -> value
        }
    }

    /**
     * Copies current physical and vendor reader order into an independently
     * mutable registry. Registration replaces an array, so snapshots can share both arrays.
     */
    fun copy(): KronosColumnMapperRegistry = KronosColumnMapperRegistry(state)

    /**
     * Both registries must still share the same built-in readers. Every registration
     * replaces the state, including changes between the two PostgreSQL reader orders.
     * A custom reader can retain its context, so its settings must always be private.
     */
    internal fun sharesBuiltInReaders(other: KronosColumnMapperRegistry): Boolean {
        val readers = state
        return readers === other.state && readers.physical === defaultPhysicalReaders && readers.standardVendor
    }

    companion object {
        /**
         * Creates a registry with low-priority built-in readers.
         *
         * Oracle/DM8 numeric columns use `getBigDecimal` before `getObject`; PostgreSQL
         * `PGobject` values are unwrapped afterwards. User registrations prepend by default
         * and therefore override both built-ins.
         *
         * @return a new independently mutable registry
         */
        fun defaults(): KronosColumnMapperRegistry =
            KronosColumnMapperRegistry(defaultReaders)

        // The arrays are immutable after publication. Registration replaces the receiving registry's array.
        private val defaultPhysicalReaders = arrayOf(KronosPhysicalValueReader { resultSet, position, context ->
            if (context.isOracleNumberColumn(resultSet, position)) {
                KronosPhysicalReadResult.Handled(resultSet.getBigDecimal(position))
            } else {
                KronosPhysicalReadResult.NotHandled
            }
        })

        private val postgresObjectReader = KronosVendorValueReader { _, _, value, _ ->
            if (value.javaClass.name == "org.postgresql.util.PGobject") {
                value.javaClass.methods.firstOrNull { it.name == "getValue" && it.parameterCount == 0 }
                    ?.invoke(value)
            } else null
        }

        private val defaultVendorReaders = arrayOf(postgresObjectReader)
        private val postgresVendorReaders = arrayOf(postgresObjectReader) + defaultVendorReaders
        private val defaultReaders = Readers(defaultPhysicalReaders, defaultVendorReaders)
    }
}

/** Check extensible driver types by exact class. Subclasses can also implement LOB interfaces. */
private fun Any.isPlainJdbcValue(): Boolean = when (this) {
    is String, is Int, is Long, is Boolean, is ByteArray, is Double, is Float, is Short, is Byte -> true
    is java.time.LocalDateTime, is java.time.LocalDate, is java.time.LocalTime -> true
    else -> javaClass === java.math.BigDecimal::class.java || javaClass === java.sql.Timestamp::class.java ||
        javaClass === java.sql.Date::class.java || javaClass === java.sql.Time::class.java
}

private fun KronosStatementContext.isOracleNumberColumn(resultSet: ResultSet, position: Int): Boolean {
    if (!isOracleFamily) return false
    val metaData = resultSet.metaData
    val jdbcType = runCatching { metaData.getColumnType(position) }.getOrNull()
    val typeName = runCatching { metaData.getColumnTypeName(position) }.getOrNull()
    return jdbcType == Types.NUMERIC ||
        jdbcType == Types.DECIMAL ||
        typeName.equals("NUMBER", ignoreCase = true)
}

/**
 * Maps JDBC rows according to a query's complete [KType] and planned column metadata.
 *
 * Mapping selects exactly one mode: string-keyed map, KPojo, or scalar. Physical values are
 * read through [KronosColumnMapperRegistry]; every typed value is then decoded exactly once.
 * Untyped `Map<String, Any?>` values stay raw unless explicit column metadata is available.
 * Scalar mapping reads the first column, and KPojo mapping ignores labels with no matching field.
 */
internal object KronosResultMappers {
    /**
     * Maps all rows using the task's logical target and result-column metadata.
     *
     * @param resultSet active result set before the first row
     * @param task query execution contract
     * @param context statement and physical-reader context
     * @return mapped rows in result-set order
     */
    fun toList(
        resultSet: ResultSet,
        task: KAtomicQueryTask,
        context: KronosStatementContext
    ): List<Any?> {
        // Do not probe arbitrary task implementations for optional planner metadata.
        val statement = (task as? KronosAtomicQueryTask)?.statement
        return toList(resultSet, task.targetType, task.resultColumns, context, statement = statement)
    }

    /**
     * Read a scalar or entity without a result list or a multi-row construction plan.
     * Resolve declarations before advancing, but wait for an actual row before resolving
     * JDBC labels or invoking the factory. Maps retain their own duplicate-label checks.
     */
    fun first(
        resultSet: ResultSet,
        task: KAtomicQueryTask,
        context: KronosStatementContext
    ): Any? {
        val type = task.targetType
        val declared = task.resultColumns
        return type.mapByTarget(
            map = { shape -> firstMap(resultSet, context, shape, declared) },
            entity = { firstEntity(resultSet, context, type, declared) },
            scalar = { exact -> firstScalar(resultSet, context, type, declared, exact) }
        )
    }

    /** Keep Map allocation and entity construction out of the scalar cursor method. */
    private fun firstScalar(
        resultSet: ResultSet,
        context: KronosStatementContext,
        type: KType,
        declared: Map<String, ResultColumnMetadata>,
        exact: Class<*>?
    ): Any? = firstValue(resultSet, context) { row ->
        resultSet.withScalarColumn(type, declared, exact) { label, metadata, _ ->
            val raw = row.readValue(resultSet, 1, context)
            decodeResult(raw, metadata, context, exact, type, label)
        }
    }

    private fun firstMap(
        resultSet: ResultSet,
        context: KronosStatementContext,
        shape: MapResultShape,
        declared: Map<String, ResultColumnMetadata>
    ): Map<String, Any?>? {
        val bound = shape.validationBound()
        return firstValue(resultSet, context) { row ->
            val columns = resultSet.metaData.mapColumns(shape, declared)
            val values = LinkedHashMap<String, Any?>(mapCapacity(columns.size))
            row.readInitialMap(resultSet, context, columns, values, bound)
            values
        }
    }

    private fun firstEntity(
        resultSet: ResultSet,
        context: KronosStatementContext,
        type: KType,
        declared: Map<String, ResultColumnMetadata>
    ): KPojo? {
        val columns = fieldsMapCache[type] ?: throw UnsupportedTypeException("Cannot find fields in $type")
        return firstValue(resultSet, context) { row ->
            // The single-use factory still validates overrides and the returned type.
            val entity = Kronos.createKPojo(type)
            row.assignFields(entity, resultSet, resultSet.metaData.entityColumns(columns, declared), context)
            entity
        }
    }

    /**
     * Advance at most once and count a successful SQL NULL as a returned row.
     * A callback can wrap its own nullable result in Present, which keeps an
     * absent row distinguishable without allocating a one-element list.
     */
    private inline fun <T> firstValue(
        resultSet: ResultSet,
        context: KronosStatementContext,
        decode: (RowReadState) -> T
    ): T? {
        // Only Oracle and DM8 can require prefetch before resolving labels.
        val longColumns = if (context.isOracleFamily) oracleLongColumns(resultSet, context) else null
        if (!resultSet.next()) {
            context.returnedRows = 0
            return null
        }
        val value = decode(if (longColumns == null) ordinaryRow else rowState(resultSet, context, longColumns))
        context.returnedRows = 1
        return value
    }

    /** Collect mapped values and reserve capacity only when the query returns a row. */
    fun <T> toList(
        resultSet: ResultSet,
        task: KAtomicQueryTask,
        context: KronosStatementContext,
        mapper: (KronosRow) -> T
    ): List<T> {
        val rows = ArrayList<T>()
        mapRows(resultSet, task, context, mapper, rows)
        return rows
    }

    /** Reduce in cursor order. This user callback must never receive a reusable constructor view. */
    fun <A> foldRows(
        resultSet: ResultSet,
        task: KAtomicQueryTask,
        context: KronosStatementContext,
        initial: A,
        operation: (A, KronosRow) -> A
    ): A {
        var result = initial
        val reduce: (KronosRow) -> Unit = { row -> result = operation(result, row) }
        mapRows(resultSet, task, context, reduce, null)
        return result
    }

    /**
     * A materialized list and a reduction use the same cursor loop. The latter
     * consumes values in its callback and needs no output buffer. Resolve JDBC
     * labels and mapper eligibility only after an actual row and LONG prefetch.
     */
    private fun <T> mapRows(
        resultSet: ResultSet,
        task: KAtomicQueryTask,
        context: KronosStatementContext,
        mapper: (KronosRow) -> T,
        rows: ArrayList<T>?
    ) {
        val longColumns = oracleLongColumns(resultSet, context)
        var count = 0
        if (resultSet.next()) {
            var state = rowState(resultSet, context, longColumns)
            val cursor = JdbcMapperCursor(resultSet, context, mapper = mapper)
            val prefetch = longColumns.isNotEmpty()
            // A standard task owns the map reference but not the mutable field
            // policies. A custom task can replace the map on every row.
            val planned = task as? KronosAtomicQueryTask
            val declared = planned?.resultColumns
            if (rows != null) estimatedRows(planned?.statement)?.let(rows::ensureCapacity)
            do {
                val value = cursor.map(count++, state, declared ?: task.resultColumns, mapper)
                rows?.add(value)
                if (!resultSet.next()) break
                if (prefetch) state = rowState(resultSet, context, longColumns)
            } while (true)
        }
        context.returnedRows = count
    }

    /** Maps at most the first active JDBC row and preserves whether that row existed. */
    fun <T> first(
        resultSet: ResultSet,
        task: KAtomicQueryTask,
        context: KronosStatementContext,
        mapper: (KronosRow) -> T
    ): KronosRowFirstResult<T> = firstValue(resultSet, context) { state ->
        val cursor = JdbcMapperCursor(resultSet, context, singleRow = true, mapper = mapper)
        val value = cursor.map(0, state, task.resultColumns, mapper)
        KronosRowFirstResult.Present(value)
    } ?: KronosRowFirstResult.Empty

    /**
     * Maps all rows without planner-provided column metadata.
     *
     * @param resultSet active result set before the first row
     * @param targetType complete logical result type
     * @param context statement and physical-reader context
     * @return mapped rows in result-set order
     */
    fun toList(
        resultSet: ResultSet,
        targetType: KType,
        context: KronosStatementContext
    ): List<Any?> = toList(resultSet, targetType, emptyMap(), context)

    /** A list query reads the entire cursor. SQL row estimates are only allocation hints. */
    private fun toList(
        resultSet: ResultSet,
        targetType: KType,
        resultColumns: Map<String, ResultColumnMetadata>,
        context: KronosStatementContext,
        statement: SqlQuery? = null
    ): List<Any?> = targetType.mapByTarget(
        map = { shape -> toMapList(resultSet, shape, context, resultColumns, statement) },
        entity = { toKPojoList(resultSet, targetType, context, resultColumns, statement = statement) },
        scalar = { exact -> scalarRows(resultSet, targetType, context, resultColumns, Int.MAX_VALUE, exact, statement) }
    )

    /**
     * Resolve the same mapping for both terminal operations. An ordinary class can dispatch
     * directly and reuse its boxed class for scalar validation. Generic, forwarding and Map
     * declarations still need the full type and key/value checks before any cursor advance.
     */
    private inline fun <T> KType.mapByTarget(
        map: (MapResultShape) -> T,
        entity: () -> T,
        scalar: (Class<*>?) -> T
    ): T {
        val exact = exactResultClass()
        val isEntity = if (exact != null && !Map::class.java.isAssignableFrom(exact)) {
            KPojo::class.java.isAssignableFrom(exact)
        } else {
            // Reject unsupported map subclasses before any row or metadata access.
            directMapMappingOrNull()?.let { return map(it) }
            classifierClass() ?: error("Unsupported query result type: $this")
            isKPojoType()
        }
        return if (isEntity) entity() else scalar(exact)
    }

    /**
     * Maps rows to direct Map results while enforcing their requested value KType.
     *
     * Both execution adapters use [MapResultShape] to retain complete value bounds,
     * replace stale metadata and preserve raw Any/star values without running codecs.
     * Each row owns a concrete LinkedHashMap, including all mutable collection views.
     * Validate the first row's labels as values arrive, after decoding and before type checks.
     */
    private fun toMapList(
        resultSet: ResultSet,
        shape: MapResultShape,
        context: KronosStatementContext,
        resultColumns: Map<String, ResultColumnMetadata>,
        statement: SqlQuery?
    ): List<Map<String, Any?>> {
        val bound = shape.validationBound()
        val longColumns = oracleLongColumns(resultSet, context)
        val rows = ArrayList<Map<String, Any?>>()
        if (resultSet.next()) {
            // Preserve LONG prefetch before label lookup, including for the first row.
            val first = rowState(resultSet, context, longColumns)
            val driver = resultSet.metaData
            val columns = driver.mapColumns(shape, resultColumns)
            val capacity = mapCapacity(columns.size)
            val initial = LinkedHashMap<String, Any?>(capacity)
            first.readInitialMap(resultSet, context, columns, initial, bound)
            rows.add(initial)

            // A nullable Any or star bound needs no runtime type check.
            // Planned descriptors still govern decoding for each field.
            if (resultSet.next()) {
                estimatedRows(statement)?.let(rows::ensureCapacity)
                if (bound == null && longColumns.isEmpty()) {
                    val physical = columns.physicalMapColumns(driver, context)
                    rows.appendUnboundedMaps(resultSet, context, columns, capacity, physical)
                } else {
                    // Typed values and Oracle LONG overrides retain their checks.
                    do {
                        val row = rowState(resultSet, context, longColumns)
                        val values = LinkedHashMap<String, Any?>(capacity)
                        row.readNextMap(resultSet, context, columns, values, bound)
                        rows.add(values)
                    } while (resultSet.next())
                }
            }
        }
        context.returnedRows = rows.size
        return rows
    }

    /**
     * The first row already validated unique labels. Reuse the same physical layout for
     * the remaining rows, retaining a fresh map and current logical codecs on every read.
     * Raw or mixed maps always keep the generic JDBC representation.
     */
    private fun ArrayList<Map<String, Any?>>.appendUnboundedMaps(
        resultSet: ResultSet,
        context: KronosStatementContext,
        columns: Array<JdbcReadColumn>,
        capacity: Int,
        physical: Array<JdbcPhysicalColumn>?
    ) {
        if (physical != null) {
            do {
                val values = LinkedHashMap<String, Any?>(capacity)
                for (column in physical) values[column.label] = column.read(resultSet, context)
                add(values)
            } while (resultSet.next())
            return
        }

        // Only the built-in readers can reuse an observed ordinary class across rows.
        val readers = context.config.columnMappers
        val plainTypes = arrayOfNulls<Class<*>>(columns.size)
        do {
            val values = LinkedHashMap<String, Any?>(capacity)
            for (column in columns) {
                val raw = readers.readJdbcValue(resultSet, column.position, context, plainTypes)
                val descriptor = column.metadata
                values[column.label] = if (descriptor == null) raw else raw.convert(descriptor, context)
            }
            add(values)
        } while (resultSet.next())
    }

    /** A raw star or nullable Any accepts every decoded value, including SQL NULL. */
    private fun MapResultShape.validationBound(): MapResultShape? =
        if (valueType?.let { !it.isMarkedNullable || !it.isAnyType() } == true) this else null

    /** Reserve enough space for each distinct label at the default 0.75 load factor. */
    private fun mapCapacity(columns: Int): Int = columns + (columns + 2) / 3

    /**
     * A duplicate label must fail after its own physical read but before its type
     * check or the next column. Checking the map size also detects SQL NULL as
     * the previous value without a second key lookup.
     */
    private fun RowReadState.readInitialMap(
        resultSet: ResultSet,
        context: KronosStatementContext,
        columns: Array<JdbcReadColumn>,
        values: LinkedHashMap<String, Any?>,
        bound: MapResultShape?
    ) {
        for (column in columns) {
            val value = readColumn(resultSet, column, context)
            values[column.label] = value
            require(values.size == column.position) {
                "Ambiguous row column label '${column.label}'; use a physical row mapper"
            }
            bound?.value(value, column.label)
        }
    }

    /**
     * Any? and star declarations require no extra assignability test. Keep the
     * typed path separate so the inner loop does not branch on the declaration.
     * Both paths still dispatch physical readers and planned conversions per cell.
     */
    private fun RowReadState.readNextMap(
        resultSet: ResultSet,
        context: KronosStatementContext,
        columns: Array<JdbcReadColumn>,
        values: LinkedHashMap<String, Any?>,
        bound: MapResultShape?
    ) {
        if (bound == null) {
            for (column in columns) values[column.label] = readColumn(resultSet, column, context)
        } else {
            // Check even raw Any bounds: a later row can introduce a SQL NULL.
            for (column in columns) {
                val value = readColumn(resultSet, column, context)
                values[column.label] = value
                bound.value(value, column.label)
            }
        }
    }

    /**
     * Maps the first column of each row to one scalar target.
     *
     * A target of `Any` remains raw when no column metadata exists. If exactly one metadata
     * entry is supplied, it may describe the scalar even when its planned label differs from
     * the driver's label.
     */
    fun toObjectList(
        resultSet: ResultSet,
        targetType: KType,
        context: KronosStatementContext,
        resultColumns: Map<String, ResultColumnMetadata> = emptyMap(),
        maxRows: Int = Int.MAX_VALUE
    ): List<Any?> = scalarRows(resultSet, targetType, context, resultColumns, maxRows, targetType.exactResultClass())

    /**
     * Resolve the physical label only after the first successful cursor advance.
     * The exact class is a validation hint and must never select a physical reader
     * or suppress logical conversion, even when the driver returns the requested type.
     */
    private fun scalarRows(
        resultSet: ResultSet,
        targetType: KType,
        context: KronosStatementContext,
        resultColumns: Map<String, ResultColumnMetadata>,
        maxRows: Int,
        exactClass: Class<*>?,
        statement: SqlQuery? = null
    ): List<Any?> {
        require(maxRows >= 0) { "maxRows must not be negative" }
        val longColumns = if (context.isOracleFamily) oracleLongColumns(resultSet, context) else null
        val first = firstScalarRow(resultSet, context, longColumns, maxRows)
        if (first == null) {
            context.returnedRows = 0
            return ArrayList()
        }

        // Preserve LONG prefetch before label resolution. Validate the first
        // value before probing for more rows, even when that value is null.
        return resultSet.withScalarColumn(targetType, resultColumns, exactClass) { label, metadata, driver ->
            val raw = first.readValue(resultSet, 1, context)
            val value = decodeResult(raw, metadata, context, exactClass, targetType, label)
            if (maxRows == 1 || !resultSet.next()) {
                // COUNT and other one-row lists need neither the query AST nor
                // ArrayList's ten-slot initial growth. Keep a mutable result.
                val single = ArrayList<Any?>(1)
                single.add(value)
                context.returnedRows = 1
                return@withScalarColumn single
            }

            val rows = scalarList(value, statement, maxRows)
            val getter = if (metadata == null) null else driver.physicalGetter(context, 1)
            if (metadata != null && getter != null) {
                rows.appendBoundScalars(resultSet, context, getter, metadata, label, exactClass, targetType, maxRows)
            } else {
                rows.appendUnboundScalars(resultSet, context, longColumns, label, metadata, exactClass, targetType, maxRows)
            }
            context.returnedRows = rows.size
            rows
        }
    }

    /** LONG prefetch must follow the cursor advance but precede even the first label lookup. */
    private fun firstScalarRow(
        resultSet: ResultSet,
        context: KronosStatementContext,
        longColumns: Set<Int>?,
        maxRows: Int
    ): RowReadState? {
        if (maxRows == 0 || !resultSet.next()) return null
        return if (longColumns == null) ordinaryRow else rowState(resultSet, context, longColumns)
    }

    /** Only estimate capacity after finding a second row. A SQL limit is just a hint. */
    private fun scalarList(first: Any?, statement: SqlQuery?, maxRows: Int): ArrayList<Any?> {
        val capacity = estimatedRows(statement)?.coerceAtMost(maxRows)
        val rows = if (capacity == null) ArrayList<Any?>() else ArrayList<Any?>(maxOf(2, capacity))
        rows.add(first)
        return rows
    }

    /** Select the physical read loop once per bound column. */
    private fun ArrayList<Any?>.appendBoundScalars(
        resultSet: ResultSet,
        context: KronosStatementContext,
        getter: JdbcPhysicalGetter,
        metadata: ResultColumnMetadata,
        label: String,
        exact: Class<*>?,
        target: KType,
        maxRows: Int
    ) {
        val readers = context.config.columnMappers
        if (getter === JdbcPhysicalGetter.STRING || getter === JdbcPhysicalGetter.BYTES) {
            val text = getter === JdbcPhysicalGetter.STRING
            appendScalars(resultSet, context, metadata, label, exact, target, maxRows) {
                readers.readReferenceScalar(resultSet, context, text)
            }
        } else {
            appendScalars(resultSet, context, metadata, label, exact, target, maxRows) {
                readers.readPhysicalValue(resultSet, 1, context, getter)
            }
        }
    }

    /**
     * Preserve generic reads and Oracle LONG ordering without folding these
     * branches into the scalar entry point. The cursor is on the second row.
     */
    private fun ArrayList<Any?>.appendUnboundScalars(
        resultSet: ResultSet,
        context: KronosStatementContext,
        longColumns: Set<Int>?,
        label: String,
        metadata: ResultColumnMetadata?,
        exact: Class<*>?,
        target: KType,
        maxRows: Int
    ) {
        if (longColumns.isNullOrEmpty()) {
            val readers = context.config.columnMappers
            do {
                val raw = readers.readJdbcValue(resultSet, 1, context)
                add(decodeResult(raw, metadata, context, exact, target, label))
            } while (size < maxRows && resultSet.next())
            return
        }
        do {
            val row = rowState(resultSet, context, longColumns)
            val raw = row.readValue(resultSet, 1, context)
            add(decodeResult(raw, metadata, context, exact, target, label))
        } while (size < maxRows && resultSet.next())
    }

    /**
     * Keep the hot loop independent of label resolution, metadata and LONG
     * prefetch. Validate the decoded value, never the physical getter type.
     */
    private inline fun ArrayList<Any?>.appendScalars(
        resultSet: ResultSet,
        context: KronosStatementContext,
        metadata: ResultColumnMetadata,
        label: String,
        exact: Class<*>?,
        target: KType,
        maxRows: Int,
        read: () -> Any?
    ) {
        val decoder = JdbcColumnDecoder(metadata)
        val dbType = context.dbType
        do {
            val raw = read()
            add(checkedResult(decoder.decode(raw, dbType), exact, target, label))
        } while (size < maxRows && resultSet.next())
    }

    /**
     * Maps one result operation to fresh KPojo instances.
     *
     * A factory may be reused across operations, but returning the same instance
     * for two rows in one operation is rejected before the second row is assigned.
     * Each matched field is decoded exactly once from its physical JDBC value.
     *
     * @throws UnsupportedTypeException when field metadata is unavailable for [targetType]
     * @throws InvalidKPojoFactoryResult when a factory reuses an instance within this mapping operation
     */
    fun toKPojoList(
        resultSet: ResultSet,
        targetType: KType,
        context: KronosStatementContext,
        resultColumns: Map<String, ResultColumnMetadata> = emptyMap(),
        maxRows: Int = Int.MAX_VALUE,
        statement: SqlQuery? = null
    ): List<KPojo> {
        val columns = fieldsMapCache[targetType]
            ?: throw UnsupportedTypeException("Cannot find fields in $targetType")
        require(maxRows >= 0) { "maxRows must not be negative" }
        val longColumns = oracleLongColumns(resultSet, context)
        val rows = ArrayList<KPojo>()
        if (maxRows > 0 && resultSet.next()) {
            // LONG prefetch precedes even the first factory callback. Only a real
            // first row can trigger construction and physical label resolution.
            val row = rowState(resultSet, context, longColumns)
            val plan = KPojoConstructionPlan(targetType)
            val first = plan.create()
            val driver = resultSet.metaData
            val fields = driver.entityColumns(columns, resultColumns)
            row.assignFields(first, resultSet, fields, context)
            rows.add(first)

            // Resolve every field and finish the first row before probing the cursor.
            // A bounded first() must never read ahead.
            if (maxRows > 1 && resultSet.next()) {
                // Some drivers allocate metadata on every getMetaData call.
                // The same instance resolved the first row's labels and positions.
                if (longColumns.isEmpty()) fields.bindPhysicalColumns(driver, context)
                rows.appendEntities(resultSet, context, targetType, plan, fields, longColumns, maxRows, statement)
            }
        }
        context.returnedRows = rows.size
        return rows
    }

    /**
     * The cursor is already on row two. Keep multi-row allocation and duplicate
     * detection outside the single-row path. Reuse the first row's column binding,
     * but obtain a fresh factory result and re-evaluate readers for each row.
     */
    private fun ArrayList<KPojo>.appendEntities(
        resultSet: ResultSet,
        context: KronosStatementContext,
        targetType: KType,
        plan: KPojoConstructionPlan,
        fields: JdbcEntityColumns,
        longColumns: Set<Int>,
        maxRows: Int,
        statement: SqlQuery?
    ) {
        // A generic dense cursor can remember plain classes. Sparse and LONG
        // cursors always need the full reader chain in the original order.
        val prefetch = longColumns.isNotEmpty()
        val physical = fields.physical
        val plainTypes = fields.plainTypeHints(prefetch)
        var seen: Array<KPojo?>? = null
        do {
            // Preserve LONG prefetch before the factory and reject reuse before any assignment.
            val row = if (prefetch) rowState(resultSet, context, longColumns) else ordinaryRow
            val entity = plan.create()
            seen = checkFreshEntity(entity, targetType, seen, statement, maxRows)
            if (physical == null) {
                row.assignFields(entity, resultSet, fields, context, plainTypes)
            } else {
                // The generated setter checks the name before accepting the position.
                for (index in physical.indices) {
                    val column = physical[index]
                    entity.__kSetAt(index, column.label, column.read(resultSet, context))
                }
            }
            add(entity)
        } while (size < maxRows && resultSet.next())
    }

    private fun JdbcEntityColumns.plainTypeHints(prefetch: Boolean): Array<Class<*>?>? =
        if (physical == null && !prefetch && isDense) arrayOfNulls<Class<*>>(physicalCount) else null

    /** Rebuild from the complete result prefix on promotion and at half occupancy. */
    private fun ArrayList<KPojo>.checkFreshEntity(
        entity: KPojo,
        targetType: KType,
        seen: Array<KPojo?>?,
        statement: SqlQuery?,
        maxRows: Int
    ): Array<KPojo?>? {
        val tracker = if (size == LINEAR_IDENTITY_LIMIT || (seen != null && size == seen.size / 2)) {
            identityTracker(statement, maxRows)
        } else seen
        val duplicate = if (tracker == null) containsInstance(entity) else tracker.recordInstance(entity)
        if (duplicate) reusedEntity(targetType, entity)
        return tracker
    }

    /** Equal field values do not imply the same instance. Never invoke a user's equals or hashCode. */
    private fun ArrayList<KPojo>.containsInstance(entity: KPojo): Boolean {
        for (index in indices) if (this[index] === entity) return true
        return false
    }

    /**
     * The cursor only needs membership. Each occupied slot contains one
     * reference to an entity that the result list already retains.
     * Rebuild from the ordered output so even the first row remains protected.
     * A SQL limit is only a bounded allocation hint on the first promotion.
     */
    private fun ArrayList<KPojo>.identityTracker(statement: SqlQuery?, maxRows: Int): Array<KPojo?> {
        val expected = if (size == LINEAR_IDENTITY_LIMIT) {
            val estimate = estimatedRows(statement)?.coerceAtMost(maxRows)
            if (estimate != null) ensureCapacity(estimate)
            estimate?.takeIf { it > size } ?: minOf(maxRows, INITIAL_IDENTITY_CAPACITY)
        } else size + 1

        // Round up to a power of two, with room for one empty slot per key.
        // The largest positive power-of-two JVM array has 2^30 slots.
        check(expected <= (1 shl 29)) { "Entity identity index capacity exhausted" }
        val table = arrayOfNulls<KPojo>(Integer.highestOneBit(expected - 1) shl 2)
        for (index in indices) table.recordInstance(this[index])
        return table
    }

    /**
     * Return true only for the same object, even if two factory results share
     * an identity hash. Linear probing wraps at the power-of-two table boundary.
     * No user equals, hashCode or entity properties are observed.
     */
    private fun Array<KPojo?>.recordInstance(entity: KPojo): Boolean {
        val mask = lastIndex
        var slot = System.identityHashCode(entity) and mask
        while (true) {
            val existing = this[slot] ?: break
            if (existing === entity) return true
            slot = (slot + 1) and mask
        }
        this[slot] = entity
        return false
    }

    /** Only bounded decimal row counts can supply an initial capacity. Ignore percentages and parameters. */
    private fun estimatedRows(statement: SqlQuery?): Int? {
        val fetch = (statement as? SqlQuery.Select)?.limit?.fetch
        if (fetch == null || fetch.mode != SqlFetchMode.Only || fetch.unit != SqlFetchUnit.RowCount) return null
        val literal = fetch.limit as? SqlExpr.NumberLiteral ?: return null
        if (literal.number.length > 10) return null // Int.MAX_VALUE has ten decimal digits.
        return literal.number.toIntOrNull()?.takeIf { it > 0 }?.coerceAtMost(MAX_INITIAL_ROWS)
    }

    private const val LINEAR_IDENTITY_LIMIT = 16
    private const val INITIAL_IDENTITY_CAPACITY = 128
    private const val MAX_INITIAL_ROWS = 256

    private val ordinaryRow = RowReadState()

    private fun rowState(
        resultSet: ResultSet,
        context: KronosStatementContext,
        longColumns: Set<Int>
    ): RowReadState {
        if (longColumns.isEmpty()) return ordinaryRow
        val longValues = longColumns.associateWith {
            context.config.columnMappers.readJdbcValue(resultSet, it, context)
        }
        return RowReadState(overrideValues = longValues)
    }

    /** Only Oracle-family drivers with the workaround enabled require a pre-read before other columns. */
    private fun oracleLongColumns(resultSet: ResultSet, context: KronosStatementContext): Set<Int> {
        if (context.config.oracleLongColumnStrategy != KronosOracleLongColumnStrategy.READ_FIRST ||
            !context.isOracleFamily
        ) {
            return emptySet()
        }
        val metaData = resultSet.metaData
        return (1..metaData.columnCount)
            .filter {
                val typeName = metaData.getColumnTypeName(it)
                typeName.equals("LONG", ignoreCase = true) ||
                    typeName.equals("LONG RAW", ignoreCase = true)
            }
            .toSet()
    }

    /** Null denotes an ordinary row. A present LONG entry can itself contain SQL NULL. */
    internal class RowReadState(
        private val overrideValues: Map<Int, Any?>? = null
    ) {
        /**
         * Share the same tight column loop across the first and remaining rows.
         * Only the layout is stable. Re-read the physical value, codec policy and
         * actual setter on every assignment, in driver order, including projections.
         */
        fun assignFields(
            entity: KPojo,
            resultSet: ResultSet,
            fields: JdbcEntityColumns,
            context: KronosStatementContext,
            plainTypes: Array<Class<*>?>? = null
        ) {
            if (overrideValues == null && fields.isDense) {
                fields.assignDense(entity, resultSet, context, plainTypes)
                return
            }
            // Sparse layouts and prefetched LONG values need the physical position.
            fields.forEach { position, name, metadata ->
                val raw = readValue(resultSet, position, context)
                entity[name] = raw.convert(metadata, context)
            }
        }

        /** Read the current physical value even when the label and logical type are reused. */
        fun readColumn(resultSet: ResultSet, column: JdbcReadColumn, context: KronosStatementContext): Any? {
            val raw = readValue(resultSet, column.position, context)
            val metadata = column.metadata ?: return raw
            return raw.convert(metadata, context)
        }

        /** Prefetched LONG columns, including null, must never reach a second driver read. */
        fun readValue(
            resultSet: ResultSet,
            position: Int,
            context: KronosStatementContext,
            plainTypes: Array<Class<*>?>? = null
        ): Any? = if (overrideValues != null && position in overrideValues) {
            overrideValues[position]
        } else {
            context.config.columnMappers.readJdbcValue(resultSet, position, context, plainTypes)
        }
    }
}

/** Keep physical reader registrations live even on the dense, sequential assignment path. */
private fun JdbcEntityColumns.assignDense(
    entity: KPojo,
    resultSet: ResultSet,
    context: KronosStatementContext,
    plainTypes: Array<Class<*>?>?
) {
    val readers = context.config.columnMappers
    forEachDense { position, name, metadata ->
        val raw = readers.readJdbcValue(resultSet, position, context, plainTypes)
        entity[name] = raw.convert(metadata, context)
    }
}

/**
 * Resolve scalar and row-callback values at the same decode boundary. The
 * physical type is never sufficient to skip a codec. An exact class match
 * only shortens validation after the current codec has run.
 */
internal fun decodeResult(
    raw: Any?,
    metadata: ResultColumnMetadata?,
    context: KronosStatementContext,
    exact: Class<*>?,
    target: KType,
    label: String
): Any? {
    val value = if (metadata == null) raw else decodeJdbcValue(raw, metadata, context.dbType)
    return checkedResult(value, exact, target, label)
}

/** A changed codec can return a different type or null on any row. */
private fun checkedResult(value: Any?, exact: Class<*>?, target: KType, label: String): Any? =
    if (value != null && value.javaClass === exact) value else requireResultValueType(value, target, label)

/** Report a reused factory result before another row can overwrite its properties. */
private fun reusedEntity(target: KType, entity: KPojo): Nothing =
    throw InvalidKPojoFactoryResult(
        target, entity.__kType,
        "factory reused the same instance within one JDBC result mapping operation"
    )

private val stableTypeClass = typeOf<Any>().javaClass

/** Only the runtime implementation has fixed arguments. Never cache a forwarding KType's classifier. */
internal fun KType.exactResultClass(): Class<*>? =
    if (javaClass === stableTypeClass && arguments.isEmpty()) classifierClass()?.javaObjectType else null

private fun KType.classifierClass(): KClass<*>? = classifier as? KClass<*>

/**
 * Performs the single logical database-to-Kotlin conversion for one typed result value.
 *
 * @receiver raw physical JDBC value, including null
 * @param metadata logical target and result-column metadata
 * @param context active JDBC statement context
 * @return value converted to the logical target type
 */
private fun Any?.convert(metadata: ResultColumnMetadata, context: KronosStatementContext): Any? =
    decodeJdbcValue(this, metadata, context.dbType)

/**
 * Builds direct Map row semantics from this complete logical result type.
 *
 * JDBC always materializes a row as [LinkedHashMap], so arbitrary Map subtypes cannot be
 * returned safely and their own generic argument order cannot describe Map key/value types.
 * Direct Map declarations retain their complete key/value [KType], including nested
 * arguments and nullability. Star, Any, and Any? values intentionally remain raw.
 *
 * @receiver complete logical result type, including top-level nullability
 * @return validated Map mapping, or null when this type is outside the Map hierarchy
 * @throws UnsupportedTypeException when a Map subtype or unsupported key type is requested
 */
private fun KType.directMapMappingOrNull(): MapResultShape? = try {
    mapResultShapeOrNull()
} catch (failure: IllegalArgumentException) {
    throw UnsupportedTypeException(failure.message.orEmpty()).apply { initCause(failure) }
}

/**
 * Checks for Any or Any? through its direct classifier and arguments.
 *
 * @receiver logical target type
 * @return true for Any or Any?, and false for every generic or other target type
 */
private fun KType.isAnyType(): Boolean = classifierClass() == Any::class && arguments.isEmpty()
