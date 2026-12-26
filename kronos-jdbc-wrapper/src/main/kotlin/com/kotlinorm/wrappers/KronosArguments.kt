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

package com.kotlinorm.wrappers

import com.kotlinorm.beans.task.JdbcParameterTypeHints
import java.math.BigDecimal
import java.math.BigInteger
import java.sql.PreparedStatement
import java.sql.Types
import java.time.Instant
import java.util.Date

/**
 * Binds one already-materialized value to one JDBC parameter position.
 *
 * Implementations must bind only [position] and may use [context] for operation-local
 * metadata such as the SQL type hint for a null value. The position is one-based, as
 * required by [PreparedStatement]. Binding failures from the driver are propagated.
 */
fun interface KronosArgument {
    /**
     * Applies this binding strategy to a prepared statement.
     *
     * @param position one-based JDBC parameter position
     * @param statement statement receiving the value
     * @param context statement metadata and per-operation configuration
     */
    fun apply(position: Int, statement: PreparedStatement, context: KronosStatementContext)
}

/**
 * Selects a [KronosArgument] for one value before it is bound.
 *
 * Returning `null` declines the value and lets the registry try the next factory. A
 * factory should not perform logical serialization here; values are expected to have
 * already crossed the `ValueCodec` encode boundary before parameter binding.
 */
fun interface KronosArgumentFactory {
    /**
     * Builds a binding strategy, or declines the value.
     *
     * @param value value to bind; `null` represents SQL `NULL`
     * @param context statement metadata and per-operation configuration
     * @return a binding strategy, or `null` when this factory does not handle the value
     */
    fun build(value: Any?, context: KronosStatementContext): KronosArgument?
}

/**
 * Ordered registry of JDBC parameter binding strategies.
 *
 * Factories are tried in registration order and the first non-null strategy wins.
 * [register] prepends by default so an application or database plugin can override a
 * built-in binding. [copy] creates an independent registry for a statement handle.
 */
class KronosArgumentRegistry private constructor(
    private val useTypedSetters: Boolean,
    @Volatile private var factories: Array<KronosArgumentFactory>
) {
    constructor() : this(false, NO_FACTORIES)

    /**
     * Adds a factory to this registry. Appending to [defaults] cannot override its
     * terminal setObject strategy. Prepend to customize how a default registry binds.
     *
     * @param factory factory to register
     * @param prepend whether the factory takes priority over existing factories
     */
    @Synchronized
    fun register(factory: KronosArgumentFactory, prepend: Boolean = true) {
        // The default registry ends with an unconditional setObject fallback. An
        // appended factory cannot win there, even when the value is vendor-specific.
        if (useTypedSetters && !prepend) return
        val current = factories
        factories = if (prepend) {
            Array(current.size + 1) { if (it == 0) factory else current[it - 1] }
        } else current + factory
    }

    /**
     * Resolves the first binding strategy for [value].
     *
     * If every custom factory declines, [defaults] still selects typed setters.
     * A registry created without defaults falls back to `PreparedStatement.setObject`.
     * The returned argument is always non-null.
     *
     * @param value value to bind, including `null`
     * @param context statement metadata and per-operation configuration
     * @return selected binding strategy
     */
    fun argumentFor(value: Any?, context: KronosStatementContext): KronosArgument {
        factories.firstNotNullOfOrNull { it.build(value, context) }?.let { return it }
        return if (useTypedSetters) {
            KronosArgument { position, statement, operation -> statement.bindTyped(position, value, operation) }
        } else {
            KronosArgument { position, statement, _ -> statement.setObject(position, value) }
        }
    }

    /**
     * Binds all [values] in array order using one-based JDBC positions.
     *
     * With no overrides, dispatch directly to JDBC so each column costs neither a
     * factory lookup nor a captured argument. A custom factory may inspect or change
     * the operation context, so resolve it separately for each position.
     *
     * @param statement statement receiving the values
     * @param values values corresponding to the statement's positional parameters
     * @param context statement metadata, including parameter names and null type hints
     */
    fun bind(statement: PreparedStatement, values: Array<Any?>, context: KronosStatementContext) {
        if (useTypedSetters && factories.isEmpty()) {
            values.forEachIndexed { index, value -> statement.bindTyped(index + 1, value, context) }
            return
        }
        values.forEachIndexed { index, value ->
            val argument = factories.firstNotNullOfOrNull { it.build(value, context) }
            when {
                argument != null -> argument.apply(index + 1, statement, context)
                useTypedSetters -> statement.bindTyped(index + 1, value, context)
                else -> statement.setObject(index + 1, value)
            }
        }
    }

    /**
     * Shares the current factory order without copying it on every statement.
     * Registration publishes a new array and never mutates an existing snapshot.
     *
     * @return independently mutable registry with equivalent factories
     */
    fun copy(): KronosArgumentRegistry = KronosArgumentRegistry(useTypedSetters, factories)

    /** Custom binders receive a mutable context and therefore require their own settings. */
    internal fun usesBuiltInBinders(): Boolean = useTypedSetters && factories.isEmpty()

    companion object {
        private val NO_FACTORIES = emptyArray<KronosArgumentFactory>()

        /**
         * Creates the default registry for common JVM values and SQL nulls.
         *
         * Null binding consults the operation's [JdbcParameterTypeHints] before falling
         * back to `Types.NULL`; known scalar and temporal values use typed JDBC setters,
         * and the final fallback delegates to `setObject`.
         *
         * @return a new registry; callers may add higher-priority factories
         */
        fun defaults(): KronosArgumentRegistry = KronosArgumentRegistry(true, NO_FACTORIES)
    }
}

/**
 * Bind common row values immediately, or when a caller applies a deferred [KronosArgument].
 * Resolve null hints from the applying statement, whose parameter names and positions
 * can differ from those of the context originally used to select the argument.
 */
private fun PreparedStatement.bindTyped(position: Int, value: Any?, context: KronosStatementContext) {
    when (value) {
        is String -> setString(position, value)
        is Int -> setInt(position, value)
        is Long -> setLong(position, value)
        is Boolean -> setBoolean(position, value)
        null -> setNull(position, context.contextJdbcNullType(position) ?: Types.NULL)
        is Number -> bindNumber(position, value)
        else -> bindPhysical(position, value)
    }
}

/**
 * Keep decimal values exact, including integers wider than a Long. The common Int and
 * Long cases have already been bound, so only vendor-specific numbers reach setObject.
 */
private fun PreparedStatement.bindNumber(position: Int, value: Number) {
    when (value) {
        is Double -> setDouble(position, value)
        is Float -> setFloat(position, value)
        is Byte -> setByte(position, value)
        is Short -> setShort(position, value)
        is BigDecimal -> setBigDecimal(position, value)
        is BigInteger -> setBigDecimal(position, value.toBigDecimal())
        else -> setObject(position, value)
    }
}

/**
 * Preserve the JDBC distinction between a SQL date, time and timestamp.
 * Local and offset Java time objects, enums and driver-specific objects pass through
 * unchanged. Converting those here would duplicate codecs or choose a time zone.
 */
private fun PreparedStatement.bindPhysical(position: Int, value: Any) {
    when (value) {
        is Char -> setString(position, value.toString())
        is ByteArray -> setBytes(position, value)
        is Date -> bindDate(position, value)
        is Instant -> setTimestamp(position, java.sql.Timestamp.from(value))
        else -> setObject(position, value)
    }
}

/** Check SQL subclasses first to avoid truncating timestamp nanos or converting date-only values. */
private fun PreparedStatement.bindDate(position: Int, value: Date) {
    when (value) {
        is java.sql.Date -> setDate(position, value)
        is java.sql.Time -> setTime(position, value)
        is java.sql.Timestamp -> setTimestamp(position, value)
        else -> setTimestamp(position, java.sql.Timestamp(value.time))
    }
}

/**
 * Looks up an SQL type hint for a null JDBC parameter.
 *
 * Expanded list parameters use names suffixed with `@<index>`; when an exact hint is
 * absent, the unsuffixed base name is checked. Returning `null` deliberately leaves the
 * caller to use JDBC's generic `Types.NULL` fallback.
 */
private fun KronosStatementContext.contextJdbcNullType(position: Int): Int? {
    val hints = stash?.get(JdbcParameterTypeHints.STASH_KEY) as? Map<*, *> ?: return null
    val name = parameterNames.getOrNull(position - 1) ?: return null
    hints.jdbcType(name)?.let { return it }
    val suffix = name.indexOf('@')
    return if (suffix < 0) null else hints.jdbcType(name.substring(0, suffix))
}

/**
 * Read only the requested hint. Rebuilding all normalized hints on every null would
 * make wide, sparse batches quadratic. The task's stash is mutable between rows.
 * For other map implementations compare actual keys, as [JdbcParameterTypeHints.from]
 * does, so a sorted map with non-string keys cannot reject a String lookup.
 */
private fun Map<*, *>.jdbcType(name: String): Int? {
    if (this is HashMap<*, *>) return (get(name) as? Number)?.toInt()
    var type: Int? = null
    for ((key, value) in this) {
        if (key is String && key == name && value is Number) type = value.toInt()
    }
    return type
}
