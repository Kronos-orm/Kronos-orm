/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.sql

import com.kotlinorm.database.snapshotColumn
import com.kotlinorm.syntax.SqlIdentifier
import com.kotlinorm.syntax.SqlNode
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.statement.SqlSelectItemAliasMetadata
import com.kotlinorm.syntax.statement.SqlSelectItemSourceScope
import com.kotlinorm.syntax.expr.SqlBuiltinFunction
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlInRightOperand
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.utils.RuntimeReentrantLock
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.atomicArrayOfNulls

private const val SQL_AST_CACHE_SIZE = 4096
private const val SQL_AST_CACHE_STRIPE_COUNT = 64
private const val MAX_CACHED_SHAPE_LENGTH = 512
private const val MAX_CALL_SITE_ID_LENGTH = 128
private const val HASH_MULTIPLIER = 31

/** scalar() passes these operands separately before the optional argument list. */
private const val DIRECT_SCALAR_ARGUMENT_COUNT = 3

/**
 * A bounded cache with lock-free reads for immutable SQL AST nodes emitted at compiled DSL call sites.
 *
 * The cache stores the existing [SqlNode] directly. It does not wrap or retain parameter values,
 * fields, wrappers, query scopes or other execution state. The shape key must include every
 * runtime choice that changes the node tree. A collision only replaces a cache entry and never
 * affects the returned SQL expression.
 *
 * One direct-mapped slot per hash keeps memory bounded. Contending or unrelated call sites can
 * evict one another, which affects hit rate only. Reads are lock-free. Striped miss locks and a
 * second lookup guarantee one construction for a live entry while unrelated misses can proceed.
 * Eviction permits later reconstruction.
 */
@OptIn(ExperimentalAtomicApi::class)
internal object CompiledSqlAstCache : SqlAstCache()

/** Keep user-provided site ids and factories out of the compiler's node namespace. */
private val applicationCache by lazy { SqlAstCache() }

@OptIn(ExperimentalAtomicApi::class)
internal open class SqlAstCache {
    private data class Entry(
        val callSiteId: String,
        val shapeCode: Long,
        val shapeText: String?,
        val tableName: String?,
        val columnName: String?,
        val operator: SqlBinaryOperator?,
        val alias: String?,
        val functionName: String?,
        val node: SqlNode,
        val expressionArguments: List<SqlExpr>? = null
    )

    private val entries = atomicArrayOfNulls<Entry>(SQL_AST_CACHE_SIZE)
    private val missLocks = Array(SQL_AST_CACHE_STRIPE_COUNT) { RuntimeReentrantLock() }

    /**
     * Return the cached node for an exact call-site and runtime-shape pair, building it on miss.
     *
     * Equality checks use every key component rather than their array index hash. Generated code
     * must use one static node type for each call-site and shape pair.
     */
    @Suppress("UNCHECKED_CAST")
    fun <T : SqlNode> getOrBuild(callSiteId: String, shapeKey: String, factory: () -> T): T {
        requireValidCallSiteId(callSiteId)
        if (shapeKey.length > MAX_CACHED_SHAPE_LENGTH) return factory()
        val shapeHash = shapeKey.hashCode().toLong()
        val index = index(callSiteId, shapeHash, shapeKey, null, null)
        val current = entries.loadAt(index)
        if (current != null && current.matches(callSiteId, shapeHash, shapeKey, null, null)) return current.node as T

        return missLocks[index % missLocks.size].withLock {
            val afterLock = entries.loadAt(index)
            if (afterLock != null && afterLock.matches(callSiteId, shapeHash, shapeKey, null, null)) return@withLock afterLock.node as T

            val created = factory()
            val replacement = Entry(callSiteId, shapeHash, shapeKey, null, null, null, null, null, created)
            check(entries.compareAndSetAt(index, afterLock, replacement)) {
                "Compiled SQL AST cache entry changed while its miss lock was held."
            }
            created
        }
    }

    /**
     * Cache a compact compiler-known shape plus existing dynamic identifier strings without
     * concatenating a key on the query hot path. Equality still checks every key component.
     */
    inline fun <T : SqlNode> getOrBuild(
        callSiteId: String,
        shapeCode: Long,
        tableName: String?,
        columnName: String,
        crossinline factory: () -> T
    ): T = getOrBuildNamed(callSiteId, shapeCode, tableName, columnName) { _, _ -> factory() }

    /**
     * Pass the actual names to a non-capturing builder only on a miss. This lets scalar
     * projections reuse one function across executions without retaining a row or alias.
     * A hit is necessarily for the same identifier validated when the node was published.
     */
    @Suppress("UNCHECKED_CAST")
    fun <T : SqlNode> getOrBuildNamed(
        callSiteId: String,
        shapeCode: Long,
        tableName: String?,
        columnName: String,
        factory: (String?, String) -> T
    ): T {
        val index = index(callSiteId, shapeCode, "generic", tableName, columnName)
        val current = entries.loadAt(index)
        if (current != null && current.matches(callSiteId, shapeCode, "generic", tableName, columnName)) return current.node as T
        requireValidCallSiteId(callSiteId)

        return missLocks[index % missLocks.size].withLock {
            val afterLock = entries.loadAt(index)
            if (afterLock != null && afterLock.matches(callSiteId, shapeCode, "generic", tableName, columnName)) {
                return@withLock afterLock.node as T
            }
            val created = factory(tableName, columnName)
            val replacement = Entry(callSiteId, shapeCode, "generic", tableName, columnName, null, null, null, created)
            check(entries.compareAndSetAt(index, afterLock, replacement)) {
                "Compiled SQL AST cache entry changed while its miss lock was held."
            }
            created
        }
    }

    /**
     * Match a logical parent against both complete child nodes. Index by the call site
     * and operator, avoiding a recursive hash of every subtree on every execution.
     * Cached children usually match by identity. New children still need structural
     * comparison so a changed alias, slot, list name or dynamic branch cannot be lost.
     */
    fun logicalPredicate(
        site: String, operator: SqlBinaryOperator, left: SqlExpr, right: SqlExpr,
        canRetain: (SqlExpr) -> Boolean
    ): SqlExpr.Binary {
        val tag = "logical-predicate"
        val index = index(site, 0L, tag, null, null, operator)
        val hit = entries.loadAt(index)
        hit?.matchingPredicate(site, operator, left, right)?.let { return it }
        requireValidCallSiteId(site)
        // Never execute a traversal under a shared stripe lock or retain raw SQL values.
        if (!canRetain(left) || !canRetain(right)) return SqlExpr.Binary(left, operator, right)
        return missLocks[index % missLocks.size].withLock {
            val previous = entries.loadAt(index)
            previous?.matchingPredicate(site, operator, left, right)?.let { return@withLock it }
            val node = SqlExpr.Binary(left, operator, right)
            val entry = Entry(site, 0L, tag, null, null, operator, null, null, node)
            check(entries.compareAndSetAt(index, previous, entry))
            node
        }
    }

    /** Only the logical namespace admits operands without their own entry metadata. */
    private fun Entry.matchingPredicate(
        site: String, op: SqlBinaryOperator, left: SqlExpr, right: SqlExpr
    ): SqlExpr.Binary? {
        if (shapeText != "logical-predicate" || callSiteId != site || operator !== op) return null
        val predicate = node as SqlExpr.Binary
        return predicate.takeIf { it.left == left && it.right == right }
    }

    /**
     * A field and a named placeholder determine a complete comparison or IN predicate.
     * A null operator denotes list expansion. Keep the allocated parameter suffix in the
     * key, while the parser independently handles cardinality for each execution.
     */
    fun fieldPredicate(
        site: String, table: String?, column: String, parameter: String,
        operator: SqlBinaryOperator?, negated: Boolean
    ): SqlExpr {
        val shape = if (negated) 1L else 0L
        val tag = "field-predicate"
        val index = index(site, shape, tag, table, column, operator, outputName = parameter)
        val hit = entries.loadAt(index)
        if (hit != null && hit.matches(site, shape, tag, table, column, operator, outputName = parameter)) {
            return hit.node as SqlExpr
        }
        requireValidCallSiteId(site)
        return missLocks[index % missLocks.size].withLock {
            val previous = entries.loadAt(index)
            if (previous != null && previous.matches(site, shape, tag, table, column, operator, outputName = parameter)) {
                return@withLock previous.node as SqlExpr
            }
            // Construct both operands once without acquiring any other cache stripe.
            val field = snapshotColumn(table, column)
            val value = SqlExpr.Parameter(SqlParameter.Named(parameter), expandAsList = operator == null)
            val node = if (operator == null) {
                SqlExpr.In(field, SqlInRightOperand.Values(listOf(value)), negated)
            } else SqlExpr.Binary(field, operator, value)
            val entry = Entry(site, shape, tag, table, column, operator, parameter, null, node)
            check(entries.compareAndSetAt(index, previous, entry))
            node
        }
    }

    /**
     * Probe once for the whole filter. The site and connective identify a candidate only.
     * Each comparison must still validate its own operator, slot and current source names.
     * This namespace contains only the direct, value-free comparisons published below.
     */
    fun scalarPairCandidate(site: String, operator: SqlBinaryOperator): SqlExpr.Binary? {
        val index = index(site, 0L, "scalar-pair", null, null, operator)
        val current = entries.loadAt(index) ?: return null
        if (current.shapeText != "scalar-pair" || current.callSiteId != site || current.operator !== operator) return null
        return current.node as SqlExpr.Binary
    }

    /** The pair will own both leaves. On a miss, avoid two independent entries and stripe locks. */
    fun newPairOperand(
        site: String, operator: SqlBinaryOperator, table: String?, column: String
    ): SqlExpr.Binary {
        requireValidCallSiteId(site)
        val operand = snapshotColumn(table, column)
        return SqlExpr.Binary(operand, operator, SqlExpr.Parameter(SqlParameter.SlotRef(site, 0)))
    }

    /** Publish only ordinary slot-zero bindings. Repeated sites have execution-local slot numbers. */
    fun storeScalarPair(
        site: String, operator: SqlBinaryOperator, left: SqlExpr.Binary, right: SqlExpr.Binary
    ): SqlExpr.Binary {
        requireValidCallSiteId(site)
        val pair = SqlExpr.Binary(left, operator, right)
        if (!left.isDirectSlot() || !right.isDirectSlot()) return pair
        val index = index(site, 0L, "scalar-pair", null, null, operator)
        val replacement = Entry(site, 0L, "scalar-pair", null, null, operator, null, null, pair)
        return missLocks[index % missLocks.size].withLock {
            val previous = entries.loadAt(index)
            if (previous?.shapeText == "scalar-pair" && previous.callSiteId == site && previous.node == pair) {
                return@withLock previous.node as SqlExpr.Binary
            }
            check(entries.compareAndSetAt(index, previous, replacement))
            pair
        }
    }

    private fun SqlExpr.Binary.isDirectSlot(): Boolean {
        val parameter = right as? SqlExpr.Parameter ?: return false
        return left is SqlExpr.Column && !parameter.expandAsList && operator !is SqlBinaryOperator.UnsafeCustom &&
            (parameter.parameter as? SqlParameter.SlotRef)?.slotId == 0
    }

    /**
     * A compiled scalar site owns slot zero before import into an execution scope.
     * Reuse the validated placeholder together with its expression. Importers rebase
     * collisions locally, so a repeated site cannot evict the canonical entry.
     */
    fun scalarComparison(
        callSiteId: String,
        shapeCode: Long,
        tableName: String?,
        columnName: String,
        operator: SqlBinaryOperator,
        isNull: Boolean,
        functionName: String? = null
    ): SqlExpr.Binary {
        // Equality alone changes shape for null. Keep all bits of the caller's shape code.
        val nullEquality = isNull && (operator == SqlBinaryOperator.Equal || operator == SqlBinaryOperator.NotEqual)
        val tag = if (nullEquality) "scalar-null" else "scalar-comparison"
        val index = index(callSiteId, shapeCode, tag, tableName, columnName, operator, functionName = functionName)
        val current = entries.loadAt(index)
        if (current != null && current.matches(
                callSiteId, shapeCode, tag, tableName, columnName, operator, functionName = functionName
            )
        ) return current.node as SqlExpr.Binary

        // Only an exact match can reuse a previously validated identifier.
        requireValidCallSiteId(callSiteId)
        return missLocks[index % missLocks.size].withLock {
            val afterLock = entries.loadAt(index)
            if (afterLock != null && afterLock.matches(
                    callSiteId, shapeCode, tag, tableName, columnName, operator, functionName = functionName
                )
            ) return@withLock afterLock.node as SqlExpr.Binary
            val column = snapshotColumn(tableName, columnName)
            val left = functionName?.let { name ->
                val builtin = SqlBuiltinFunction.fromDslName(name)
                SqlExpr.Function(
                    name = SqlIdentifier.of(builtin?.standardSqlName ?: name),
                    args = listOf(column),
                    builtinFunction = builtin
                )
            } ?: column
            val node = if (nullEquality) {
                SqlExpr.Binary(
                    left,
                    SqlBinaryOperator.Is(withNot = operator == SqlBinaryOperator.NotEqual),
                    SqlExpr.NullLiteral
                )
            } else {
                SqlExpr.Binary(left, operator, SqlExpr.Parameter(SqlParameter.SlotRef(callSiteId, 0)))
            }
            val entry = Entry(callSiteId, shapeCode, tag, tableName, columnName, operator, null, functionName, node)
            check(entries.compareAndSetAt(index, afterLock, entry)) {
                "Compiled SQL AST cache entry changed while its miss lock was held."
            }
            node
        }
    }

    /** Reuse one immutable assignment placeholder without allocating a closure on the hit path. */
    fun parameterSlot(callSiteId: String, slotId: Int): SqlExpr.Parameter {
        require(slotId >= 0) { "A compiled SQL slot id must not be negative." }
        // Distinguish this node kind from every ordinary shape-code entry. Without the
        // tag, getOrBuild(callSiteId, slotId.toLong(), null, null) could publish another
        // SqlNode at the same key and the unchecked Parameter cast below would fail.
        val shapeCode = slotId.toLong()
        val shapeTag = "compiled-parameter-slot"
        val index = index(callSiteId, shapeCode, shapeTag, null, null)
        val current = entries.loadAt(index)
        if (current != null && current.matches(callSiteId, shapeCode, shapeTag, null, null)) return current.node as SqlExpr.Parameter
        requireValidCallSiteId(callSiteId)
        return missLocks[index % missLocks.size].withLock {
            val afterLock = entries.loadAt(index)
            if (afterLock != null && afterLock.matches(callSiteId, shapeCode, shapeTag, null, null)) {
                return@withLock afterLock.node as SqlExpr.Parameter
            }
            val parameter = SqlExpr.Parameter(SqlParameter.SlotRef(callSiteId, slotId))
            check(entries.compareAndSetAt(index, afterLock, Entry(callSiteId, shapeCode, shapeTag, null, null, null, null, null, parameter))) {
                "Compiled SQL AST cache entry changed while its miss lock was held."
            }
            parameter
        }
    }

    /** Build a source-bound projection/order column only on a shape-cache miss. */
    fun column(
        callSiteId: String,
        shapeCode: Long,
        tableName: String?,
        columnName: String
    ): SqlExpr.Column {
        requireValidCallSiteId(callSiteId)
        val index = index(callSiteId, shapeCode, null, tableName, columnName)
        val current = entries.loadAt(index)
        if (current != null && current.matches(callSiteId, shapeCode, null, tableName, columnName)) {
            return current.node as SqlExpr.Column
        }
        return missLocks[index % missLocks.size].withLock {
            val afterLock = entries.loadAt(index)
            if (afterLock != null && afterLock.matches(callSiteId, shapeCode, null, tableName, columnName)) {
                return@withLock afterLock.node as SqlExpr.Column
            }
            val node = snapshotColumn(tableName, columnName)
            check(entries.compareAndSetAt(index, afterLock, Entry(callSiteId, shapeCode, null, tableName, columnName, null, null, null, node))) {
                "Compiled SQL AST cache entry changed while its miss lock was held."
            }
            node
        }
    }

    /** Ordering only consumes the unlabelled expression. */
    fun function(
        callSiteId: String, shapeCode: Long, tableName: String?, columnName: String, functionName: String
    ): SqlExpr.Function =
        unaryNode(callSiteId, shapeCode, tableName, columnName, functionName, null) as SqlExpr.Function

    /** Share both the function and its output metadata when the final label is known. */
    fun projectedFunction(
        callSiteId: String, shapeCode: Long, tableName: String?, columnName: String,
        functionName: String, alias: String
    ): SqlSelectItem.Expr =
        unaryNode(callSiteId, shapeCode, tableName, columnName, functionName, alias) as SqlSelectItem.Expr

    /**
     * The alias names the projection only. Keep the function and its latest labelled
     * projection in one slot so changing a label never rebuilds the expression. A
     * different label replaces the immutable item without mutating any earlier query.
     * Ordering can read the expression from either representation without locking.
     */
    private fun unaryNode(
        site: String, shape: Long, table: String?, column: String, name: String, alias: String?
    ): SqlNode {
        requireValidCallSiteId(site)
        val bucket = index(site, shape, "unary", table, column, functionName = name)
        val current = entries.loadAt(bucket)
        if (current != null && current.matches(site, shape, "unary", table, column, functionName = name)) {
            if (alias == null) return current.unaryExpression()
            if (current.node is SqlSelectItem.Expr && current.node.alias == alias) return current.node
        }
        return missLocks[bucket % missLocks.size].withLock {
            val previous = entries.loadAt(bucket)
            // Another writer may have installed a matching projection or replaced the source.
            val expression = if (previous != null && previous.matches(
                    site, shape, "unary", table, column, functionName = name
                )
            ) {
                if (alias == null) return@withLock previous.unaryExpression()
                if (previous.node is SqlSelectItem.Expr && previous.node.alias == alias) return@withLock previous.node
                previous.unaryExpression()
            } else {
                val builtin = SqlBuiltinFunction.fromDslName(name)
                SqlExpr.Function(
                    name = SqlIdentifier.of(builtin?.standardSqlName ?: name),
                    args = listOf(SqlExpr.Column(tableName = table, columnName = column)),
                    builtinFunction = builtin
                )
            }
            val node = if (alias == null) expression else SqlSelectItem.Expr(
                expression, alias, SqlSelectItemAliasMetadata(alias, expression, SqlSelectItemSourceScope.Aggregate)
            )
            val entry = Entry(site, shape, "unary", table, column, null, null, name, node)
            check(entries.compareAndSetAt(bucket, previous, entry))
            node
        }
    }

    /** Both unary entry forms retain the same unlabelled function. */
    private fun Entry.unaryExpression(): SqlExpr.Function =
        (if (node is SqlSelectItem.Expr) node.expr else node) as SqlExpr.Function

    /**
     * Store only the SQL node and its immutable operands in the existing bounded
     * table. Most calls have zero to three operands. Compare those directly against the
     * saved list, allocating a list only on misses or for the tail of a wider function.
     * A missing operand is Kotlin null. A SQL null is always SqlExpr.NullLiteral.
     */
    fun scalar(
        site: String,
        form: String,
        name: String,
        first: SqlExpr?,
        second: SqlExpr?,
        third: SqlExpr?,
        tail: List<SqlExpr>?,
        build: (String, List<SqlExpr>) -> SqlExpr
    ): SqlExpr {
        requireValidCallSiteId(site)
        // A compiler site usually has one shape. Avoid recursively hashing its entire
        // nested AST on each lookup. Exact comparison below also handles changed sources.
        val bucket = index(site, 0L, form, null, null, functionName = name)
        val current = entries.loadAt(bucket)
        if (current != null && current.matchesScalar(site, form, name, first, second, third, tail)) {
            return current.node as SqlExpr
        }
        return missLocks[bucket % missLocks.size].withLock {
            val previous = entries.loadAt(bucket)
            if (previous != null && previous.matchesScalar(site, form, name, first, second, third, tail)) {
                return@withLock previous.node as SqlExpr
            }
            val arguments = buildList<SqlExpr> {
                if (first != null) add(first)
                if (second != null) add(second)
                if (third != null) add(third)
                if (tail != null) addAll(tail)
            }
            val result = build(name, arguments)
            val entry = Entry(site, 0L, form, null, null, null, null, name, result, arguments)
            check(entries.compareAndSetAt(bucket, previous, entry))
            result
        }
    }

    /** Identical nested operands hit by reference. Equivalent reconstructed leaves use structural equality. */
    private fun Entry.matchesScalar(
        site: String, form: String, name: String,
        first: SqlExpr?, second: SqlExpr?, third: SqlExpr?, tail: List<SqlExpr>?
    ): Boolean {
        if (callSiteId != site || shapeText != form || functionName != name) return false
        val args = expressionArguments ?: return false
        if (args.getOrNull(0) != first || args.getOrNull(1) != second || args.getOrNull(2) != third) return false
        if (tail == null) return args.size <= DIRECT_SCALAR_ARGUMENT_COUNT
        if (args.size != tail.size + DIRECT_SCALAR_ARGUMENT_COUNT) return false
        for (index in tail.indices) if (args[index + DIRECT_SCALAR_ARGUMENT_COUNT] != tail[index]) return false
        return true
    }

    /**
     * Reuse a complete function/operator subtree whose operands are already value-free
     * syntax nodes. The operand list is part of the equality key, so nested calls, changed
     * source columns and overloaded SQL functions can never share an incompatible tree.
     */
    fun functionExpression(
        callSiteId: String,
        functionName: String,
        arguments: List<SqlExpr>,
        canRetain: ((List<SqlExpr>) -> Boolean)? = null,
        factory: () -> SqlExpr
    ): SqlExpr {
        requireValidCallSiteId(callSiteId)
        val shapeTag = "compiled-function-expression-v1"
        val shapeCode = arguments.hashCode().toLong()
        val index = index(
            callSiteId,
            shapeCode,
            shapeTag,
            null,
            null,
            functionName = functionName
        )
        val current = entries.loadAt(index)
        if (current != null && current.matches(
                callSiteId, shapeCode, shapeTag, null, null,
                functionName = functionName, expressionArguments = arguments
            )
        ) return current.node as SqlExpr

        // A hit returns an already validated node and retains no new arguments. Walk
        // dynamic subqueries only on misses and before taking the shared stripe lock.
        if (canRetain != null && !canRetain(arguments)) return factory()

        return missLocks[index % missLocks.size].withLock {
            val afterLock = entries.loadAt(index)
            if (afterLock != null && afterLock.matches(
                    callSiteId, shapeCode, shapeTag, null, null,
                    functionName = functionName, expressionArguments = arguments
                )
            ) return@withLock afterLock.node as SqlExpr

            val node = factory()
            check(entries.compareAndSetAt(
                index,
                afterLock,
                Entry(
                    callSiteId,
                    shapeCode,
                    shapeTag,
                    null,
                    null,
                    null,
                    null,
                    functionName,
                    node,
                    arguments.toList()
                )
            )) { "Compiled SQL AST cache entry changed while its miss lock was held." }
            node
        }
    }

    private fun index(
        callSiteId: String,
        shapeCode: Long,
        shapeText: String?,
        tableName: String?,
        columnName: String?,
        operator: SqlBinaryOperator? = null,
        outputName: String? = null,
        functionName: String? = null
    ): Int {
        var hash = callSiteId.hashCode().toLong()
        hash = hash * HASH_MULTIPLIER + shapeCode
        hash = hash * HASH_MULTIPLIER + (shapeText?.hashCode() ?: 0)
        hash = hash * HASH_MULTIPLIER + (tableName?.hashCode() ?: 0)
        hash = hash * HASH_MULTIPLIER + (columnName?.hashCode() ?: 0)
        hash = hash * HASH_MULTIPLIER + (operator?.hashCode() ?: 0)
        hash = hash * HASH_MULTIPLIER + (outputName?.hashCode() ?: 0)
        hash = hash * HASH_MULTIPLIER + (functionName?.hashCode() ?: 0)
        return (hash.toInt() and Int.MAX_VALUE) % SQL_AST_CACHE_SIZE
    }

    private fun Entry.matches(
        callSiteId: String,
        shapeCode: Long,
        shapeText: String?,
        tableName: String?,
        columnName: String?,
        operator: SqlBinaryOperator? = null,
        outputName: String? = null,
        functionName: String? = null,
        expressionArguments: List<SqlExpr>? = null
    ): Boolean = this.callSiteId == callSiteId && this.shapeCode == shapeCode &&
        this.shapeText == shapeText && this.tableName == tableName && this.columnName == columnName &&
        this.operator == operator && this.alias == outputName && this.functionName == functionName &&
        this.expressionArguments == expressionArguments

    /** Keep compiler-emitted call-site validation identical for every AST node-kind cache path. */
    private fun requireValidCallSiteId(callSiteId: String) {
        require(callSiteId.length in 1..MAX_CALL_SITE_ID_LENGTH && callSiteId.all {
            it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_'
        }) { "A SQL AST cache call-site id must use 1 to $MAX_CALL_SITE_ID_LENGTH ASCII letters, digits or underscores." }
    }
}

/** Return an existing syntax node from the bounded call-site cache, building it on a miss. */
fun <T : SqlNode> compiledSqlAst(callSiteId: String, shapeKey: String, factory: () -> T): T =
    applicationCache.getOrBuild(callSiteId, shapeKey, factory)

/** Reuse a fixed-shape AST while comparing dynamic SQL identifiers without building a key string. */
fun <T : SqlNode> compiledSqlAst(
    callSiteId: String,
    shapeCode: Long,
    tableName: String?,
    columnName: String,
    factory: () -> T
): T = applicationCache.getOrBuild(callSiteId, shapeCode, tableName, columnName, factory)
