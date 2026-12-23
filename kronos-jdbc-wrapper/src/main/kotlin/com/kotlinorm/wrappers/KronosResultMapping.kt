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

import com.kotlinorm.utils.KPojoConstructionPlan
import com.kotlinorm.beans.UnsupportedTypeException
import com.kotlinorm.beans.task.KronosAtomicQueryTask
import com.kotlinorm.beans.task.ResultColumnMetadata
import com.kotlinorm.cache.fieldsMapCache
import com.kotlinorm.enums.DBType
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
import com.kotlinorm.utils.decodeJdbcValue
import com.kotlinorm.utils.isKPojoType
import java.io.InputStream
import java.io.Reader
import java.sql.Blob
import java.sql.Clob
import java.sql.ResultSet
import java.sql.SQLXML
import java.sql.Types
import java.util.IdentityHashMap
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
    @Volatile private var physicalReaders: Array<KronosPhysicalValueReader>,
    @Volatile private var vendorReaders: Array<KronosVendorValueReader>
) {
    /**
     * Creates an empty physical reader registry; readers can then be registered
     * with explicit prepend/append priority.
     */
    constructor() : this(emptyArray(), emptyArray())

    /**
     * Registers a physical reader without changing existing reader instances.
     *
     * @param reader reader to add
     * @param prepend true to give this reader priority over existing readers
     */
    @Synchronized
    fun register(reader: KronosPhysicalValueReader, prepend: Boolean = true) {
        physicalReaders = if (prepend) arrayOf(reader) + physicalReaders else physicalReaders + reader
    }

    /**
     * Registers a vendor normalizer without changing existing reader instances.
     *
     * @param reader normalizer to add
     * @param prepend true to give this normalizer priority over existing readers
     */
    @Synchronized
    fun registerVendorReader(reader: KronosVendorValueReader, prepend: Boolean = true) {
        vendorReaders = if (prepend) arrayOf(reader) + vendorReaders else vendorReaders + reader
    }

    /**
     * Install the PostgreSQL plugin ahead of the current readers. Keep both plugin
     * and fallback calls when PGobject.getValue() declines with null. Only these
     * built-ins can prove that plain JDBC scalars will always be declined.
     */
    @Synchronized
    internal fun registerPostgresReader() {
        val readers = vendorReaders
        vendorReaders = when {
            readers.isEmpty() -> defaultVendorReaders
            readers === defaultVendorReaders -> postgresVendorReaders
            else -> arrayOf(postgresObjectReader) + readers
        }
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
    fun readJdbcValue(resultSet: ResultSet, position: Int, context: KronosStatementContext): Any? {
        // Only Oracle and DM8 use the built-in numeric reader. A registration on
        // either side of it replaces the array and always restores full dispatch.
        val physical = physicalReaders
        if (physical !== defaultPhysicalReaders || context.dbType == DBType.Oracle || context.dbType == DBType.DM8) {
            val result = readPhysical(physical, resultSet, position, context)
            if (result is KronosPhysicalReadResult.Handled) return result.value
        }
        val value = resultSet.getObject(position) ?: return null
        // A driver callback may register a vendor reader. Sample that array after getObject.
        val readers = vendorReaders
        if ((readers === defaultVendorReaders || readers === postgresVendorReaders) && value.isPlainJdbcValue()) return value
        return normalizeVendorValue(readers, resultSet, position, value, context)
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
    fun copy(): KronosColumnMapperRegistry =
        KronosColumnMapperRegistry(physicalReaders, vendorReaders)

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
            KronosColumnMapperRegistry(defaultPhysicalReaders, defaultVendorReaders)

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
    if (dbType != DBType.Oracle && dbType != DBType.DM8) return false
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

    /** Maps at most the first decoded task row. */
    fun first(
        resultSet: ResultSet,
        task: KAtomicQueryTask,
        context: KronosStatementContext
    ): Any? = toList(resultSet, task.targetType, task.resultColumns, context, maxRows = 1).firstOrNull()

    /** Maps every active JDBC row through a [KronosRow] backed by the current result-set row. */
    fun <T> toList(
        resultSet: ResultSet,
        task: KAtomicQueryTask,
        context: KronosStatementContext,
        mapper: (KronosRow) -> T
    ): List<T> = mapRows(resultSet, context) { rowState, rowNumber ->
        mapKronosRow(resultSet, rowNumber, task.resultColumns, context, rowState, mapper)
    }

    /** Maps at most the first active JDBC row and preserves whether that row existed. */
    fun <T> first(
        resultSet: ResultSet,
        task: KAtomicQueryTask,
        context: KronosStatementContext,
        mapper: (KronosRow) -> T
    ): KronosRowFirstResult<T> {
        val rows = mapRows(resultSet, context, maxRows = 1) { rowState, rowNumber ->
            mapKronosRow(resultSet, rowNumber, task.resultColumns, context, rowState, mapper)
        }
        return if (rows.isEmpty()) KronosRowFirstResult.Empty else KronosRowFirstResult.Present(rows.single())
    }

    /** Give a custom mapper exclusive access to this row until it returns or throws. */
    private inline fun <T> mapKronosRow(
        resultSet: ResultSet,
        rowNumber: Int,
        resultColumns: Map<String, ResultColumnMetadata>,
        context: KronosStatementContext,
        rowState: RowReadState,
        mapper: (KronosRow) -> T
    ): T {
        val row = JdbcKronosRow(resultSet, rowNumber, resultColumns, context, rowState)
        return try {
            mapper(row)
        } finally {
            row.invalidate()
        }
    }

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

    /**
     * Resolve the mapping once per cursor. An ordinary class can dispatch directly
     * and reuse the same boxed class for scalar validation. Generic, forwarding and
     * Map declarations still need the complete type and key/value checks.
     */
    private fun toList(
        resultSet: ResultSet,
        targetType: KType,
        resultColumns: Map<String, ResultColumnMetadata>,
        context: KronosStatementContext,
        maxRows: Int = Int.MAX_VALUE,
        statement: SqlQuery? = null
    ): List<Any?> {
        val exact = targetType.exactResultClass()
        val entity = if (exact != null && !Map::class.java.isAssignableFrom(exact)) {
            KPojo::class.java.isAssignableFrom(exact)
        } else {
            // Reject unsupported map subclasses before any row or metadata access.
            targetType.directMapMappingOrNull()?.let { shape ->
                return toMapList(resultSet, shape, context, resultColumns, maxRows)
            }
            targetType.classifierClass() ?: error("Unsupported query result type: $targetType")
            targetType.isKPojoType()
        }
        return if (entity) toKPojoList(resultSet, targetType, context, resultColumns, maxRows, statement)
        else scalarRows(resultSet, targetType, context, resultColumns, maxRows, exact)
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
        resultColumns: Map<String, ResultColumnMetadata> = emptyMap(),
        maxRows: Int = Int.MAX_VALUE
    ): List<Map<String, Any?>> {
        val validate = shape.valueType?.let { !it.isMarkedNullable || !it.isAnyType() } == true
        require(maxRows >= 0) { "maxRows must not be negative" }
        val longColumns = oracleLongColumns(resultSet, context)
        val rows = ArrayList<Map<String, Any?>>()
        if (maxRows > 0 && resultSet.next()) {
            // Preserve LONG prefetch before label lookup, including for the first row.
            val first = rowState(resultSet, context, longColumns)
            val columns = resultSet.mapColumns(shape, resultColumns)
            val capacity = columns.size + (columns.size + 2) / 3
            val bound = if (validate) shape else null
            val initial = LinkedHashMap<String, Any?>(capacity)
            first.readInitialMap(resultSet, context, columns, initial, bound)
            rows.add(initial)

            // The first successful row proves uniqueness for this cursor only.
            while (rows.size < maxRows && resultSet.next()) {
                val row = rowState(resultSet, context, longColumns)
                val values = LinkedHashMap<String, Any?>(capacity)
                row.readNextMap(resultSet, context, columns, values, bound)
                rows.add(values)
            }
        }
        context.returnedRows = rows.size
        return rows
    }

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
        exactClass: Class<*>?
    ): List<Any?> {
        require(maxRows >= 0) { "maxRows must not be negative" }
        val longColumns = oracleLongColumns(resultSet, context)
        val rows = if (maxRows == 1) ArrayList<Any?>(1) else ArrayList<Any?>()
        if (maxRows > 0 && resultSet.next()) {
            // Only a LONG workaround needs row state. Prefetch it before label resolution,
            // including any LONG columns after the one consumed by this scalar result.
            var prefetched = if (longColumns.isEmpty()) null else rowState(resultSet, context, longColumns)
            val column = resultSet.scalarColumn(targetType, resultColumns)
            val metadata = column.metadata
            val readers = context.config.columnMappers
            while (true) {
                // Keep the registry live. An explicit branch preserves a prefetched SQL NULL.
                val raw = if (prefetched == null) readers.readJdbcValue(resultSet, 1, context)
                else prefetched.readValue(resultSet, 1, context)
                val decoded = if (metadata == null) raw else decodeJdbcValue(raw, metadata, context.dbType)
                // Nulls, subtypes, generic bounds and dynamic types require full validation.
                if (decoded != null && decoded.javaClass === exactClass) rows.add(decoded)
                else rows.add(requireResultValueType(decoded, targetType, column.label))
                if (rows.size >= maxRows || !resultSet.next()) break
                if (prefetched != null) prefetched = rowState(resultSet, context, longColumns)
            }
        }
        context.returnedRows = rows.size
        return rows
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
            val fields = resultSet.entityColumns(columns, resultColumns)
            row.assignFields(first, resultSet, fields, context)
            rows.add(first)

            // Resolve every field and finish the first row before probing the cursor.
            // A bounded first() must never read ahead.
            if (maxRows > 1 && resultSet.next()) {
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
        val seen = identityTracker(statement, maxRows)
        seen[this[0]] = true
        do {
            // Preserve LONG prefetch before the factory and reject reuse before any assignment.
            val row = rowState(resultSet, context, longColumns)
            val entity = plan.create()
            if (seen.put(entity, true) != null) reusedEntity(targetType, entity)
            row.assignFields(entity, resultSet, fields, context)
            add(entity)
        } while (size < maxRows && resultSet.next())
    }

    /**
     * A second row needs identity tracking. Reserve space for both collections only
     * when a fixed row count is available. Keep the normal growth policy for raw SQL,
     * parameterized bounds and percentage fetches. Never trust a huge user limit as
     * a JVM allocation size, or use this estimate to decide when to stop reading.
     */
    private fun ArrayList<KPojo>.identityTracker(statement: SqlQuery?, maxRows: Int): IdentityHashMap<KPojo, Boolean> {
        val fetch = (statement as? SqlQuery.Select)?.limit?.fetch
        if (fetch == null || fetch.mode != SqlFetchMode.Only || fetch.unit != SqlFetchUnit.RowCount) {
            return IdentityHashMap()
        }
        val literal = fetch.limit as? SqlExpr.NumberLiteral ?: return IdentityHashMap()
        if (literal.number.length > 10) return IdentityHashMap() // Int.MAX_VALUE has ten decimal digits.
        val count = literal.number.toIntOrNull() ?: return IdentityHashMap()
        if (count < 2) return IdentityHashMap()
        // A mostly empty page should not tie up a large backing array after return.
        val capacity = minOf(count, maxRows, MAX_INITIAL_ENTITY_ROWS)
        ensureCapacity(capacity)
        return IdentityHashMap(capacity)
    }

    private const val MAX_INITIAL_ENTITY_ROWS = 256

    /**
     * Advances every row, applies the mapping callback, and records the returned row count.
     * Oracle-family `LONG`/`LONG RAW` values are prefetched when the configured workaround requires it.
     */
    private inline fun <T> mapRows(
        resultSet: ResultSet,
        context: KronosStatementContext,
        maxRows: Int = Int.MAX_VALUE,
        crossinline mapper: (RowReadState, Int) -> T
    ): List<T> {
        require(maxRows >= 0) { "maxRows must not be negative" }
        val longColumns = oracleLongColumns(resultSet, context)
        val rows = mutableListOf<T>()
        var rowNumber = 0
        while (rows.size < maxRows && resultSet.next()) {
            rows.add(mapper(rowState(resultSet, context, longColumns), rowNumber++))
        }
        context.returnedRows = rows.size
        return rows
    }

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
            (context.dbType != DBType.Oracle && context.dbType != DBType.DM8)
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

    /** Lightweight logical view over the current JDBC row. */
    private class JdbcKronosRow(
        private val resultSet: ResultSet,
        private val mappedRowNumber: Int,
        private val resultColumns: Map<String, ResultColumnMetadata>,
        private val context: KronosStatementContext,
        private val rowState: RowReadState
    ) : KronosRow() {
        private val metaData = resultSet.metaData
        private val rawValues = mutableMapOf<Int, Any?>()
        private val decodedValues = mutableMapOf<DecodedColumnKey, Any?>()
        private var active = true

        override val rowNumber: Int
            get() {
                requireActive()
                return mappedRowNumber
            }

        fun invalidate() {
            active = false
        }

        /** Cache by position and requested type inside the current row. A decoded null is a cache hit. */
        override fun get(position: Int, targetType: KType): Any? {
            requireActive()
            require(position in 1..metaData.columnCount) {
                "JDBC result column position $position is outside 1..${metaData.columnCount}"
            }
            val key = DecodedColumnKey(position, targetType)
            if (decodedValues.containsKey(key)) return decodedValues[key]

            val label = metaData.getColumnLabel(position)
            val rawValue = rawValue(position)
            val declaredColumn = resultColumns.columnMetadata(label)
            val column = resultColumnForType(targetType, declaredColumn, label)
            val value = if (column == null) rawValue else rawValue.convert(column, context)
            decodedValues[key] = requireResultValueType(value, targetType, label)
            return decodedValues[key]
        }

        override fun get(label: String, targetType: KType): Any? {
            requireActive()
            return get(positionOf(label), targetType)
        }

        private fun requireActive() {
            check(active) { "KronosRow is only valid while its mapper is running" }
        }

        private fun rawValue(position: Int): Any? {
            if (rawValues.containsKey(position)) return rawValues[position]
            return rowState.readValue(resultSet, position, context).also { rawValues[position] = it }
        }

        private fun positionOf(label: String): Int {
            require(label.isNotBlank()) { "JDBC result column label must not be blank" }
            val exact = (1..metaData.columnCount).filter { metaData.getColumnLabel(it) == label }
            if (exact.size == 1) return exact.single()
            if (exact.size > 1) {
                throw IllegalArgumentException("Ambiguous JDBC result column label '$label'; use an SQL alias")
            }

            val insensitive = (1..metaData.columnCount)
                .filter { metaData.getColumnLabel(it).equals(label, ignoreCase = true) }
            return when (insensitive.size) {
                1 -> insensitive.single()
                0 -> throw IllegalArgumentException("No JDBC result column with label '$label'")
                else -> throw IllegalArgumentException("Ambiguous JDBC result column label '$label'; use an SQL alias")
            }
        }

        private data class DecodedColumnKey(val position: Int, val targetType: KType)
    }

    /** Null denotes an ordinary row. A present LONG entry can itself contain SQL NULL. */
    private class RowReadState(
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
            context: KronosStatementContext
        ) {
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

        fun readValue(resultSet: ResultSet, position: Int, context: KronosStatementContext): Any? =
            if (overrideValues != null && position in overrideValues) {
                overrideValues[position]
            } else {
                context.config.columnMappers.readJdbcValue(resultSet, position, context)
            }
    }
}

/** Report a reused factory result before another row can overwrite its properties. */
private fun reusedEntity(target: KType, entity: KPojo): Nothing =
    throw InvalidKPojoFactoryResult(
        target, entity.__kType,
        "factory reused the same instance within one JDBC result mapping operation"
    )

private val stableTypeClass = typeOf<Any>().javaClass

/** Only the runtime implementation has fixed arguments. Never cache a forwarding KType's classifier. */
private fun KType.exactResultClass(): Class<*>? =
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
