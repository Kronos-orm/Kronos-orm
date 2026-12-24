/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.select

import com.kotlinorm.orm.sql.importExpression
import com.kotlinorm.Kronos
import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.KSelectable
import com.kotlinorm.beans.dsl.SourceBinding
import com.kotlinorm.beans.dsl.SourceIdentityScope
import com.kotlinorm.beans.dsl.SqlSlotBindings
import com.kotlinorm.beans.dsl.KTableForSelect
import com.kotlinorm.beans.dsl.PhysicalSelection
import com.kotlinorm.beans.dsl.withUniqueOutputNames
import com.kotlinorm.enums.KOperationType
import com.kotlinorm.enums.IgnoreAction
import com.kotlinorm.cache.kPojoDefaultSelectColumnsCache
import com.kotlinorm.cache.kPojoDefaultSelectFieldsCache
import com.kotlinorm.cache.metadataCacheKey
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.pagination.CursorSpec
import com.kotlinorm.orm.sql.renameNamedParameters
import com.kotlinorm.orm.sql.toSqlExpr
import com.kotlinorm.syntax.SqlIdentifier
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlInRightOperand
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.expr.SqlWindow
import com.kotlinorm.syntax.limit.SqlLimit
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.syntax.statement.SqlLock
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.statement.SqlSelectItemSourceScope
import com.kotlinorm.utils.LinkedHashSet
import com.kotlinorm.utils.isRuntimeType
import com.kotlinorm.utils.resolveRuntimeMetadata
import com.kotlinorm.utils.toLinkedSet
import kotlin.reflect.KType

internal class SelectContext<Source : KPojo, Selected : KPojo, Context : KPojo>(
    val pojo: Source,
    val receiverPojo: Context,
    val projectionType: KType
) {
    private val metadata = pojo.resolveRuntimeMetadata()
    val kType = metadata.kType
    val tableName = metadata.tableName
    val allFields = metadata.allFields
    val allColumns = metadata.allColumns
    /** Include relations eligible for cascade loading, but only project physical columns into SQL. */
    val defaultSelectFields: List<Field>
    val defaultSelectColumns: List<Field>

    init {
        when {
            metadata.dynamic -> {
                // A dynamic row owns its fields, even when another row shares its table name.
                defaultSelectFields = dynamicFields()
                defaultSelectColumns = dynamicColumns(defaultSelectFields)
            }
            kType.isRuntimeType() -> {
                // Both caches use the same selector. Resolve the stable type only once.
                val key = kType.metadataCacheKey()
                defaultSelectFields = kPojoDefaultSelectFieldsCache.getByCacheKey(kType, key)!!
                defaultSelectColumns = kPojoDefaultSelectColumnsCache.getByCacheKey(kType, key)!!
            }
            else -> {
                // A forwarding KType may change its classifier or projections between reads.
                defaultSelectFields = kPojoDefaultSelectFieldsCache[kType]!!
                defaultSelectColumns = kPojoDefaultSelectColumnsCache[kType]!!
            }
        }
    }

    /** Read dynamic ignore rules before inspecting any column flags, preserving getter order. */
    private fun dynamicFields(): List<Field> =
        allFields.filterNot { IgnoreAction.SELECT in it.ignoreRules }

    /** Keep this second scan off the generated entity constructor path. */
    private fun dynamicColumns(fields: List<Field>): List<Field> = fields.filter(Field::isColumn)

    val fieldMap = metadata.fieldMap
    val primaryKey = metadata.primaryKey
    private val tableIndexes = metadata.tableIndexes
    /**
     * Fields generated for a statically annotated KPojo keep the declared
     * table name, while callers may override __tableName for tenant/shard
     * routing. Keep every known declaration as an input alias so the same
     * binding works for both dynamic objects and ordinary KPojo instances.
     */
    private val dynamicSourceTableNames = declaredTableAliases()
    private val sourceColumnNames = if (dynamicSourceTableNames.isEmpty()) emptySet() else routedColumnNames()

    /** Only routed sources need the column ownership index. Capture it before opening the source frame. */
    private fun routedColumnNames(): Set<String> = allColumns.mapTo(hashSetOf()) { it.columnName }

    private val sourceIdentityFrame = SourceIdentityScope.frame(pojo)
    private var currentBinding: SourceBinding? = null

    /**
     * Keep a binding until a correlated subquery introduces an alias or a derived
     * query changes the source shape. Physical columns require no output-name map.
     * Recheck both attributes on every access because alias allocation can happen
     * inside a nested predicate, after earlier fields have already been read.
     */
    val sourceBinding: SourceBinding
        get() {
            val alias = effectiveSourceAlias()
            val derived = sourceQuery != null
            val previous = currentBinding
            if (previous != null && previous.alias == alias && previous.derived == derived) return previous

            // Only derived tables expose projected names in place of physical column names.
            val outputs = if (derived) allColumns.associate { field ->
                field.columnName to field.name.ifBlank { field.columnName }
            } else emptyMap()
            return SourceBinding(tableName, alias, dynamicSourceTableNames, sourceColumnNames, derived, outputs)
                .also { currentBinding = it }
        }

    /**
     * Ordinary static entities with one matching table need no routing lookup.
     * For sharded entities preserve declared names. Dynamic rows also accept the
     * compiler's anonymous and inferred table names, excluding empty and live names.
     */
    private fun declaredTableAliases(): Set<String> {
        if (!metadata.dynamic && allFields.all { it.tableName == tableName || it.tableName.isEmpty() }) return emptySet()
        return buildSet {
            if (metadata.dynamic) {
                pojo::class.simpleName?.let(Kronos.naming.table::k2db)?.let(::add)
                add(Kronos.naming.table.k2db("<no name provided>"))
            }
            allFields.mapTo(this) { it.tableName }
            remove(tableName)
            remove("")
        }
    }

    // Capture getters now. Conditions must still see the original values after callers mutate the entity.
    val sourceValues: MutableMap<String, Any?> = pojo.toDataMap()
    private var patches: MutableMap<String, Any?>? = null

    /** The planner can inspect an unpatched query without creating a mutable map. */
    val appliedPatches: Map<String, Any?> get() = patches.orEmpty()

    /** Only a builder mutation asks for writable patches, which belong to this context alone. */
    val patchValues: MutableMap<String, Any?>
        get() = patches ?: linkedMapOf<String, Any?>().also { patches = it }

    // An ordinary scalar or range uses compiled slots, so planning it should not
    // materialize the independent named namespace needed by patches and subqueries.
    private var namedValues: MutableMap<String, Any?>? = null
    private var namedFields: MutableMap<String, Field>? = null
    val parameterValues: MutableMap<String, Any?>
        get() = namedValues ?: LinkedHashMap<String, Any?>(INITIAL_NAMED_PARAMETER_CAPACITY).also { namedValues = it }
    val parameterFields: MutableMap<String, Field>
        get() = namedFields ?: LinkedHashMap<String, Field>(INITIAL_NAMED_PARAMETER_CAPACITY).also { namedFields = it }
    val capturedValues: Map<String, Any?> get() = namedValues.orEmpty()
    val capturedFields: Map<String, Field> get() = namedFields.orEmpty()
    /** Compiled parameter values remain scoped to this query until final SQL binding. */
    val compiledSqlSlots = SqlSlotBindings()
    private var parameterNameCounter: MutableMap<String, Int>? = null

    var databaseName: String? = null
    var sourceQuery: KSelectable<*>? = null
    var sourceTableAlias: String? = null
    var logicDeleteStrategy = metadata.logicDeleteStrategy
    var cascadeEnabled = true
    var cascadeAllowed: Set<Field>? = null
    var cascadeSelectedProps: Set<Field>? = null
    var operationType = KOperationType.SELECT

    // Builders replace the whole partition. An implicit projection has no explicit fields
    // and should not allocate either ordered set before the projection callback runs.
    var selectedFields: Set<Field> = emptySet()
        private set
    var selectedFieldsByOutputName: Map<String, Field> = emptyMap()
    var cascadeFields: Set<Field> = emptySet()
        private set
    var physicalSelection: PhysicalSelection? = null
        private set

    // Only a dynamic operation requests the intermediate field/subquery representation.
    var projectionItems: List<KTableForSelect.ProjectionItem> = emptyList()
        get() = physicalSelection?.records() ?: field
        set(value) {
            physicalSelection = null
            field = value
        }
    var selectAll = true
    var distinct = false
    var where: SqlExpr? = null
    var having: SqlExpr? = null
    var groupByItems: List<SqlExpr> = emptyList()
    var orderByItems: List<SelectOrderItem> = emptyList()
    var limit: SqlLimit? = null
    var lock: SqlLock? = null
    var cursorSpec: CursorSpec? = null

    /** Keep the clause's own source active until all fields, aliases and parameters have been bound. */
    inline fun <T> withSourceScope(block: () -> T): T =
        SourceIdentityScope.withQueryFrame(sourceIdentityFrame, block)

    fun sourceIdentityAlias(): String? =
        sourceIdentityFrame.existingAliasFor(pojo)

    fun effectiveSourceAlias(): String? =
        sourceTableAlias ?: sourceIdentityAlias()

    var cursorOnlySelectFields: List<Pair<Field, String>> = emptyList()
        private set

    /**
     * Isolate the pagination builder from its source while preserving the original
     * property snapshot, explicit overrides and the next free parameter suffix.
     * Copy optional maps only if populated so an unpatched query stays allocation-free there.
     */
    fun copyStateFrom(source: SelectContext<Source, Selected, Context>) {
        sourceValues.clear()
        sourceValues.putAll(source.sourceValues)
        // Preserve any existing mutable view on the destination without sharing the source map.
        patches?.clear()
        if (source.appliedPatches.isNotEmpty()) patchValues.putAll(source.appliedPatches)
        namedValues?.clear()
        if (source.capturedValues.isNotEmpty()) parameterValues.putAll(source.capturedValues)
        namedFields?.clear()
        if (source.capturedFields.isNotEmpty()) parameterFields.putAll(source.capturedFields)
        compiledSqlSlots.clear()
        compiledSqlSlots.merge(source.compiledSqlSlots)
        parameterNameCounter = source.parameterNameCounter?.toMutableMap()
        databaseName = source.databaseName
        sourceQuery = source.sourceQuery
        sourceTableAlias = source.sourceTableAlias
        logicDeleteStrategy = source.logicDeleteStrategy
        cascadeEnabled = source.cascadeEnabled
        cascadeAllowed = source.cascadeAllowed?.toSet()
        cascadeSelectedProps = source.cascadeSelectedProps?.toSet()
        operationType = source.operationType
        selectedFields = source.selectedFields.snapshotFields()
        selectedFieldsByOutputName = source.selectedFieldsByOutputName.toMap(linkedMapOf())
        cascadeFields = source.cascadeFields.snapshotFields()
        // Final SQL columns are read-only after the callback and can survive a page copy.
        projectionItems = if (source.physicalSelection == null) source.projectionItems.toList() else emptyList()
        physicalSelection = source.physicalSelection
        selectAll = source.selectAll
        distinct = source.distinct
        where = source.where
        having = source.having
        groupByItems = source.groupByItems.toList()
        orderByItems = source.orderByItems.toList()
        limit = source.limit
        lock = source.lock
        cursorSpec = source.cursorSpec?.copy(values = source.cursorSpec?.values.orEmpty().toMap())
        cursorOnlySelectFields = source.cursorOnlySelectFields.toList()
    }

    /** Rehash live field descriptors when copying a nonempty selection into a pagination builder. */
    private fun Set<Field>.snapshotFields(): Set<Field> = if (isEmpty()) emptySet() else toLinkedSet()

    /**
     * A direct projection already has unique output labels and contains no relations.
     * Adopt its field index for cursor mapping and its SQL list for all subsequent plans.
     */
    fun adoptPhysicalSelection(selection: PhysicalSelection) {
        selection.close()
        projectionItems = emptyList()
        physicalSelection = selection
        selectedFieldsByOutputName = selection.fields
        selectedFields = selection.fields.values.toSet()
        cascadeFields = emptySet()
        selectAll = false
    }

    fun setSelectedFields(fields: Iterable<Field>) {
        partitionFields(fields, sourceBinding, deduplicateAcrossKinds = false) { it }
        projectionItems = selectedFields
            .map { KTableForSelect.ProjectionItem.FieldItem(it) }
            .withUniqueOutputNames()
        selectedFieldsByOutputName = projectionItems.fieldItemsByOutputName()
        selectAll = selectedFields.isEmpty()
        distinct = false
    }

    /**
     * Route each field once, retaining encounter order in each collection.
     * Compiled projections originally deduplicated across both kinds before splitting.
     * Direct field replacement instead allows equal descriptors in different sets.
     */
    private inline fun <T> partitionFields(
        fields: Iterable<T>,
        binding: SourceBinding,
        deduplicateAcrossKinds: Boolean,
        fieldOf: (T) -> Field?
    ) {
        // A function-only projection has neither set. Plain columns need no relation set.
        var columns: LinkedHashSet<Field>? = null
        var relations: LinkedHashSet<Field>? = null
        for (item in fields) {
            val bound = binding.bindField(fieldOf(item) ?: continue)
            // Field equality excludes isColumn. Keep the first descriptor even
            // when a dynamic source also supplies an equal field of the other kind.
            if (bound.isColumn) {
                if (deduplicateAcrossKinds && relations?.contains(bound) == true) continue
                if (columns == null) columns = LinkedHashSet()
                columns.add(bound)
            } else {
                if (deduplicateAcrossKinds && columns?.contains(bound) == true) continue
                if (relations == null) relations = LinkedHashSet()
                relations.add(bound)
            }
        }
        selectedFields = columns ?: emptySet()
        cascadeFields = relations ?: emptySet()
    }

    /**
     * Capture the callback's fields and output labels independently. A relation can
     * request cascade loading without contributing an expression to the SQL list.
     * Only aliasing and dynamic table routing require a second binding pass.
     */
    fun setProjectionItems(projections: List<KTableForSelect.ProjectionItem>, fields: Iterable<Field>?) {
        val binding = sourceBinding
        // A single descriptor cannot collide with a second field or relation.
        // Snapshot just the bound descriptor, never the callback's mutable list.
        val single = when {
            fields == null -> (projections.singleOrNull() as? KTableForSelect.ProjectionItem.FieldItem)?.field
            fields is List -> fields.singleOrNull()
            else -> null
        }
        if (single != null) {
            val field = binding.bindField(single)
            val column = field.isColumn
            selectedFields = if (column) setOf(field) else emptySet()
            cascadeFields = if (column) emptySet() else setOf(field)
        } else if (fields != null) {
            partitionFields(fields, binding, deduplicateAcrossKinds = true) { it }
        } else {
            partitionFields(projections, binding, deduplicateAcrossKinds = true) {
                (it as? KTableForSelect.ProjectionItem.FieldItem)?.field
            }
        }
        val qualified = projections.qualifyProjectionItems(sourceTableAlias)
        val bound = if (binding.requiresRebinding) qualified.map(binding::bindProjectionItem) else qualified
        // Naming always creates a fresh list, so callers need not copy the callback list.
        projectionItems = bound.withUniqueOutputNames()
        selectedFieldsByOutputName = projectionItems.fieldItemsByOutputName()
        selectAll = selectedFields.isEmpty() && projections.none {
            it is KTableForSelect.ProjectionItem.SelectItemValue || it is KTableForSelect.ProjectionItem.ScalarSubqueryValue
        }
    }

    fun selectExpr(field: Field): SqlExpr =
        if (effectiveSourceAlias() == null) {
            field.toSqlExpr(false)
        } else {
            SqlExpr.Column(tableName = effectiveSourceAlias(), columnName = sourceColumnName(field))
        }

    fun sourceColumnName(field: Field): String =
        if (sourceQuery == null) field.columnName else sourceBinding.columnName(field)

    fun bindExpr(expr: SqlExpr): SqlExpr =
        sourceBinding.bindExpr(expr)

    fun bindSelectItem(item: SqlSelectItem): SqlSelectItem =
        sourceBinding.bindSelectItem(item)

    fun prepareCursorOrder() {
        require(orderByItems.isNotEmpty()) { "Cursor pagination requires orderBy()." }
        requireCursorShape()

        val orderedFieldItems = orderByItems.map { item ->
            require(item is SelectOrderItem.FieldItem) { "Cursor pagination requires field-based orderBy items." }
            item
        }
        val keyCandidates = stableSourceKeyCandidates()
        val orderedKeys = orderedFieldItems.map { it.field.cursorColumnKey() }.toSet()
        val stableKey = keyCandidates.firstOrNull { key ->
            key.all { it.cursorColumnKey() in orderedKeys }
        }

        if (stableKey == null) {
            val tieBreaker = requireNotNull(keyCandidates.firstOrNull()) {
                "Cursor pagination requires a primary key or unique key tie-breaker."
            }
            val missingTieBreakers = tieBreaker.filterNot { it.cursorColumnKey() in orderedKeys }
            if (missingTieBreakers.isNotEmpty()) {
                orderByItems = orderByItems + missingTieBreakers.map { field ->
                    SelectOrderItem.FieldItem(field, SqlOrdering.Asc)
                }
            }
        }

        val usedOutputNames = projectionOutputNames().toMutableSet()
        cursorOnlySelectFields = orderByItems
            .filterIsInstance<SelectOrderItem.FieldItem>()
            .map { it.field }
            .distinctBy { it.cursorColumnKey() }
            .filterNot(::isCursorFieldReadableFromRows)
            .map { field -> field to allocateCursorOnlyAlias(field, usedOutputNames) }
    }

    fun cursorValueLabel(field: Field): String =
        cursorOnlySelectFields.firstOrNull { (cursorField, _) ->
            cursorField.cursorColumnKey() == field.cursorColumnKey()
        }?.second
            ?: selectedFieldsByOutputName.entries.firstOrNull { (_, selected) ->
                selected.cursorColumnKey() == field.cursorColumnKey()
            }?.key
            ?: field.name

    fun outputStableKeyCandidates(): List<List<String>> =
        stableSourceKeyCandidates().mapNotNull { key ->
            key.map { field -> outputLabelForStableField(field) }
                .takeIf { labels -> labels.all { it != null } }
                ?.filterNotNull()
                ?.takeIf { labels -> labels.isNotEmpty() }
        }.distinct()

    fun addFieldConditions(fields: Iterable<Field>, values: Map<String, Any?>) {
        val expressions = fields.map { field ->
            val parameterName = bindParameter(field.name, values[field.name], field)
            SqlExpr.Binary(
                selectExpr(field),
                SqlBinaryOperator.Equal,
                SqlExpr.Parameter(SqlParameter.Named(parameterName))
            )
        }.toList()
        andWhere(expressions.drop(1).fold(expressions.firstOrNull() ?: return) { left, right ->
            SqlExpr.Binary(left, SqlBinaryOperator.And, right)
        })
    }

    fun addSourceValueConditions() {
        val logicDeleteFieldName = logicDeleteStrategy?.field?.name
        val expressions = allColumns.mapNotNull { field ->
            val value = sourceValues[field.name] ?: return@mapNotNull null
            if (field.name == logicDeleteFieldName) return@mapNotNull null
            val parameterName = bindParameter(field.name, value, field)
            SqlExpr.Binary(
                selectExpr(field),
                SqlBinaryOperator.Equal,
                SqlExpr.Parameter(SqlParameter.Named(parameterName))
            )
        }
        andWhere(expressions.drop(1).fold(expressions.firstOrNull() ?: return) { left, right ->
            SqlExpr.Binary(left, SqlBinaryOperator.And, right)
        })
    }

    fun andWhere(
        expr: SqlExpr?,
        parameters: Map<String, Any?> = emptyMap(),
        fields: Map<String, Field> = emptyMap(),
        slots: SqlSlotBindings? = null
    ) {
        val scoped = expr?.let { compiledSqlSlots.importExpression(it, slots) }
        where = and(where, mergeParameters(bindNullableExpr(scoped), parameters, fields))
    }

    /**
     * Build the scalar cascade predicate directly in the child query's namespace.
     * A fresh query binds parent keys in encounter order (id, id@1, ...). Reserve
     * the final suffix once so later predicates cannot overwrite those keys.
     *
     * Keep field resolution on the existing source map, just as for andWhere with
     * no explicit parameter descriptors. Routed and derived sources are bound there.
     */
    internal fun andWhereIn(columnName: String, baseName: String, values: Collection<Any>) {
        val column = SqlExpr.Column(columnName = columnName)
        val fresh = parameterValues.isEmpty() && parameterNameCounter == null &&
            baseName.isNotEmpty() && baseName.all { it in ' '..'~' && it != '@' }
        val shared = if (fresh) MembershipParameters.bind(baseName, values, parameterValues) else null
        val items = shared ?: values.mapIndexed { index, value ->
            val name = if (index == 0) baseName else "$baseName@$index"
            // Existing or explicitly suffixed names must obey ordinary collision rules.
            val bound = if (fresh) {
                parameterValues[name] = value
                name
            } else bindParameter(name, value)
            SqlExpr.Parameter(SqlParameter.Named(bound))
        }
        if (fresh && items.size > 1) parameterNameCounter = mutableMapOf(baseName to items.lastIndex)
        andWhere(SqlExpr.In(column, SqlInRightOperand.Values(items)))
    }

    fun andHaving(
        expr: SqlExpr?,
        parameters: Map<String, Any?> = emptyMap(),
        fields: Map<String, Field> = emptyMap(),
        slots: SqlSlotBindings? = null
    ) {
        val scoped = expr?.let { compiledSqlSlots.importExpression(it, slots) }
        having = and(having, mergeParameters(bindNullableExpr(scoped), parameters, fields))
    }

    fun qualifySource(alias: String) {
        projectionItems = projectionItems.qualifyProjectionItems(alias)
        groupByItems = groupByItems.map { it.qualifySourceExpr(alias) }
        orderByItems = orderByItems.map { it.qualifySource(alias) }
        where = where?.qualifySourceExpr(alias)
        having = having?.qualifySourceExpr(alias)
    }

    private fun and(left: SqlExpr?, right: SqlExpr?): SqlExpr? =
        when {
            left == null -> right
            right == null -> left
            else -> SqlExpr.Binary(left, SqlBinaryOperator.And, right)
        }

    /**
     * Bind a local predicate into this query's namespace. Preserve its expression
     * tree when all names are available, allocating a rename table only on collision.
     * Keep each field beside its value so parameter codecs see the same source.
     */
    internal fun mergeParameters(
        expr: SqlExpr?,
        parameters: Map<String, Any?>,
        fields: Map<String, Field>
    ): SqlExpr? {
        if (expr == null) return null
        if (parameters.isEmpty()) return expr
        // A single local parameter is common for cursor comparisons. Consume its
        // entry once; no rename table is needed unless its name already exists.
        if (parameters.size == 1) {
            val (name, value) = parameters.entries.first()
            val bound = bindParameter(name, value, fields[name])
            return if (name == bound) expr else expr.renameNamedParameters(mapOf(name to bound))
        }
        return mergeParameterGroup(expr, parameters, fields)
    }

    /** Resolve all conflicts in encounter order, then rename the expression in a single traversal. */
    private fun mergeParameterGroup(
        expr: SqlExpr,
        parameters: Map<String, Any?>,
        fields: Map<String, Field>
    ): SqlExpr {
        var renames: MutableMap<String, String>? = null
        for ((name, value) in parameters) {
            val uniqueName = bindParameter(name, value, fields[name])
            if (uniqueName != name) {
                if (renames == null) renames = linkedMapOf()
                renames[name] = uniqueName
            }
        }
        return if (renames == null) expr else expr.renameNamedParameters(renames)
    }

    private fun bindParameter(name: String, value: Any?, field: Field? = null): String {
        val uniqueName = uniqueParameterName(name)
        parameterValues[uniqueName] = value
        field?.let { parameterFields[uniqueName] = it }
        return uniqueName
    }

    /**
     * Plain, unused names require no allocation. A nested query can already supply
     * a suffix, in which case subsequent duplicates must continue from the largest
     * suffix observed, even when lower numbers remain unused.
     */
    private fun uniqueParameterName(name: String): String {
        if ('@' !in name && name !in parameterValues) return name
        return reserveParameterSuffix(name)
    }

    /**
     * Honor explicit suffixes supplied by nested predicates. Even an unused
     * numbered name must advance the sequence for later references to its base.
     */
    private fun reserveParameterSuffix(name: String): String {
        // A collision or an explicit suffix is the first point at which history matters.
        val counters = parameterNameCounter ?: mutableMapOf<String, Int>().also { parameterNameCounter = it }
        val (baseName, existingSuffix) = splitParameterSuffix(name)
        if (name !in parameterValues) {
            counters[baseName] = maxOf((counters[baseName] ?: 0), existingSuffix ?: 0)
            return name
        }

        var count = maxOf((counters[baseName] ?: 0), existingSuffix ?: 0)
        var candidate: String
        do {
            count++
            candidate = "$baseName@$count"
        } while (candidate in parameterValues)
        counters[baseName] = count
        return candidate
    }

    /**
     * Conditions number repeated field references before returning them to the query.
     * Parse ordinary names directly so a range does not create a regex matcher and
     * group list. Preserve regex semantics for unusual source names and Unicode.
     */
    private fun splitParameterSuffix(name: String): Pair<String, Int?> {
        val separator = name.lastIndexOf('@')
        if (separator < 0) return name to null
        if (separator > 0 && separator < name.lastIndex && name.isSimpleNumberedParameter(separator)) {
            // Keep integer overflow visible just as it is for explicit nested names.
            return name.substring(0, separator) to name.substring(separator + 1).toInt()
        }
        // The general parser also handles platform-specific regex digit and newline rules.
        val match = parameterSuffixRegex.matchEntire(name) ?: return name to null
        return match.groupValues[1] to match.groupValues[2].toInt()
    }

    /** Accept printable ASCII names and a nonempty decimal suffix after the last separator. */
    private fun String.isSimpleNumberedParameter(separator: Int): Boolean {
        for (index in 0 until separator) if (this[index] !in ' '..'~') return false
        for (index in separator + 1 until length) if (this[index] !in '0'..'9') return false
        return true
    }

    private fun bindNullableExpr(expr: SqlExpr?): SqlExpr? =
        expr?.let(::bindExpr)

    private fun stableSourceKeyCandidates(): List<List<Field>> {
        sourceQuery?.let { query ->
            return query.outputStableKeyCandidates().mapNotNull { key ->
                key.map { outputName -> derivedSourceField(outputName) }
                    .takeIf { fields -> fields.all { it != null } }
                    ?.filterNotNull()
                    ?.takeIf { fields -> fields.isNotEmpty() }
            }.distinctBy { key -> key.joinToString("|") { it.cursorColumnKey() } }
        }

        val candidates = buildList {
            primaryKey?.let { add(listOf(sourceBinding.bindField(it))) }
            tableIndexes
                .filter { it.type.equals("UNIQUE", ignoreCase = true) || it.method.equals("UNIQUE", ignoreCase = true) }
                .mapNotNull { index ->
                    index.columns
                        .map { column -> allColumns.fieldByNameOrColumn(column) }
                        .takeIf { fields -> fields.all { it != null } }
                        ?.filterNotNull()
                        ?.map(sourceBinding::bindField)
                        ?.takeIf { fields -> fields.isNotEmpty() && fields.all { !it.nullable } }
                }
                .forEach(::add)
        }
        return candidates.distinctBy { key -> key.joinToString("|") { it.cursorColumnKey() } }
    }

    private fun derivedSourceField(outputName: String): Field? =
        allColumns.firstOrNull { field -> sourceColumnName(field) == outputName }

    private fun outputLabelForStableField(field: Field): String? {
        if (selectAll) {
            return field.takeIf { candidate -> defaultSelectColumns.any { it.cursorColumnKey() == candidate.cursorColumnKey() } }
                ?.let { it.name.ifBlank { it.columnName } }
        }
        return selectedFieldsByOutputName.entries.firstOrNull { (_, selected) ->
            selected.cursorColumnKey() == field.cursorColumnKey()
        }?.key
    }

    private fun List<Field>.fieldByNameOrColumn(name: String): Field? =
        firstOrNull { it.name == name || it.columnName == name }

    private fun isCursorFieldReadableFromRows(field: Field): Boolean =
        (selectAll && defaultSelectColumns.any { it.cursorColumnKey() == field.cursorColumnKey() }) ||
            selectedFieldsByOutputName.values.any { selected ->
            selected.cursorColumnKey() == field.cursorColumnKey()
        }

    private fun requireCursorShape() {
        require(!distinct) { "Cursor pagination does not support DISTINCT queries." }
        require(groupByItems.isEmpty() && having == null) {
            "Cursor pagination does not support GROUP BY or HAVING queries."
        }
        val physical = physicalSelection
        require(if (physical == null) projectionItems.none { it.isAggregateProjection() }
            else physical.items.none { it.metadata?.scope == SqlSelectItemSourceScope.Aggregate }
        ) {
            "Cursor pagination does not support aggregate projections."
        }
    }

    private fun projectionOutputNames(): Set<String> {
        if (selectAll) return defaultSelectColumns.mapTo(linkedSetOf()) { it.name.ifBlank { it.columnName } }
        physicalSelection?.let { return it.items.mapNotNullTo(linkedSetOf()) { item -> item.metadata?.outputName } }
        return projectionItems.mapNotNullTo(linkedSetOf()) { item ->
            when (item) {
                is KTableForSelect.ProjectionItem.FieldItem ->
                    item.outputName ?: item.field.name.ifBlank { item.field.columnName }
                is KTableForSelect.ProjectionItem.ScalarSubqueryValue -> item.alias
                is KTableForSelect.ProjectionItem.SelectItemValue ->
                    (item.item as? SqlSelectItem.Expr)?.let { selectItem ->
                        selectItem.alias ?: selectItem.metadata?.outputName
                    }
            }
        }
    }

    private fun allocateCursorOnlyAlias(field: Field, usedOutputNames: MutableSet<String>): String {
        val base = "__kronos_cursor_${field.name.ifBlank { field.columnName }}"
        var label = base
        var suffix = 0
        while (!usedOutputNames.reserveIgnoreCase(label)) {
            label = "${base}_${++suffix}"
        }
        return label
    }

    private fun MutableSet<String>.reserveIgnoreCase(name: String): Boolean {
        if (any { existing -> existing.equals(name, ignoreCase = true) }) return false
        return add(name)
    }

    private fun KTableForSelect.ProjectionItem.isAggregateProjection(): Boolean =
        this is KTableForSelect.ProjectionItem.SelectItemValue &&
            (item as? SqlSelectItem.Expr)?.metadata?.scope == SqlSelectItemSourceScope.Aggregate

    private fun Field.cursorColumnKey(): String =
        if (sourceQuery != null) {
            "${sourceTableAlias ?: "q"}.${sourceColumnName(this)}"
        } else {
            "${tableName.ifBlank { this@SelectContext.tableName }}.$columnName"
        }

    private companion object {
        val parameterSuffixRegex = Regex("""^(.+)@(\d+)$""")
    }
}

/** Keep the output label captured at projection time even if the descriptor is later renamed. */
private fun KTableForSelect.ProjectionItem.FieldItem.label(): String =
    outputName ?: field.name.ifBlank { field.columnName }

/**
 * Only physical field items carry a descriptor. A single projection needs either
 * one immutable entry or none. Preserve insertion order for multi-column output
 * and retain the exact field references expected by cursor and mapping code.
 */
private fun List<KTableForSelect.ProjectionItem>.fieldItemsByOutputName(): Map<String, Field> {
    if (isEmpty()) return emptyMap()
    if (size == 1) {
        val item = first() as? KTableForSelect.ProjectionItem.FieldItem ?: return emptyMap()
        return mapOf(item.label() to item.field)
    }
    // Computed items and scalar subqueries carry metadata separately.
    return buildMap {
        for (item in this@fieldItemsByOutputName) {
            if (item is KTableForSelect.ProjectionItem.FieldItem) put(item.label(), item.field)
        }
    }
}

internal sealed class SelectOrderItem {
    abstract val ordering: SqlOrdering

    data class FieldItem(
        val field: Field,
        override val ordering: SqlOrdering,
        val expr: SqlExpr.Column? = null
    ) : SelectOrderItem()

    data class ExprItem(val expr: SqlExpr, override val ordering: SqlOrdering) : SelectOrderItem()

    data class SelectableItem(val query: KSelectable<*>, override val ordering: SqlOrdering) : SelectOrderItem()
}

internal fun List<KTableForSelect.ProjectionItem>.qualifyProjectionItems(alias: String?): List<KTableForSelect.ProjectionItem> {
    if (alias == null) return this
    return map { item ->
        when (item) {
            is KTableForSelect.ProjectionItem.FieldItem -> item
            is KTableForSelect.ProjectionItem.SelectItemValue ->
                item.copy(item = item.item.qualifySourceSelectItem(alias))
            is KTableForSelect.ProjectionItem.ScalarSubqueryValue -> item
        }
    }
}

internal fun SelectOrderItem.qualifySource(alias: String): SelectOrderItem =
    when (this) {
        is SelectOrderItem.FieldItem -> this
        is SelectOrderItem.ExprItem -> copy(expr = expr.qualifySourceExpr(alias))
        is SelectOrderItem.SelectableItem -> this
    }

internal fun SqlSelectItem.qualifySourceSelectItem(alias: String): SqlSelectItem =
    when (this) {
        is SqlSelectItem.Asterisk -> this
        is SqlSelectItem.Expr -> copy(
            expr = expr.qualifySourceExpr(alias),
            metadata = metadata?.let { it.copy(expression = it.expression.qualifySourceExpr(alias)) }
        )
    }

internal fun SqlExpr.qualifySourceAliasIfPresent(alias: String?): SqlExpr =
    alias?.let { qualifySourceExpr(it) } ?: this

internal fun SqlExpr.qualifySourceExpr(alias: String): SqlExpr =
    when (this) {
        is SqlExpr.Column -> if (tableName != alias || qualifier != SqlIdentifier.of(alias)) {
            copy(tableName = alias, qualifier = SqlIdentifier.of(alias))
        } else {
            this
        }
        is SqlExpr.Unary -> copy(expr = expr.qualifySourceExpr(alias))
        is SqlExpr.Binary -> copy(left = left.qualifySourceExpr(alias), right = right.qualifySourceExpr(alias))
        is SqlExpr.Tuple -> copy(items = items.map { it.qualifySourceExpr(alias) })
        is SqlExpr.Array -> copy(items = items.map { it.qualifySourceExpr(alias) })
        is SqlExpr.In -> copy(
            expr = expr.qualifySourceExpr(alias),
            `in` = when (val operand = `in`) {
                is SqlInRightOperand.Values -> operand.copy(items = operand.items.map { it.qualifySourceExpr(alias) })
                is SqlInRightOperand.Subquery -> operand
            }
        )
        is SqlExpr.Between -> copy(
            expr = expr.qualifySourceExpr(alias),
            start = start.qualifySourceExpr(alias),
            end = end.qualifySourceExpr(alias)
        )
        is SqlExpr.Like -> copy(
            expr = expr.qualifySourceExpr(alias),
            pattern = pattern.qualifySourceExpr(alias),
            escape = escape?.qualifySourceExpr(alias)
        )
        is SqlExpr.Function -> copy(
            args = args.map { it.qualifySourceExpr(alias) },
            orderBy = orderBy.map { it.copy(expr = it.expr.qualifySourceExpr(alias)) },
            withinGroup = withinGroup.map { it.copy(expr = it.expr.qualifySourceExpr(alias)) },
            filter = filter?.qualifySourceExpr(alias)
        )
        is SqlExpr.Window -> copy(expr = expr.qualifySourceExpr(alias), window = window.qualifySource(alias))
        is SqlExpr.Case -> copy(
            branches = branches.map {
                it.copy(`when` = it.`when`.qualifySourceExpr(alias), then = it.then.qualifySourceExpr(alias))
            },
            default = default?.qualifySourceExpr(alias)
        )
        is SqlExpr.SimpleCase -> copy(
            expr = expr.qualifySourceExpr(alias),
            branches = branches.map {
                it.copy(`when` = it.`when`.qualifySourceExpr(alias), then = it.then.qualifySourceExpr(alias))
            },
            default = default?.qualifySourceExpr(alias)
        )
        is SqlExpr.Coalesce -> copy(items = items.map { it.qualifySourceExpr(alias) })
        is SqlExpr.NullIf -> copy(expr = expr.qualifySourceExpr(alias), test = test.qualifySourceExpr(alias))
        is SqlExpr.Cast -> copy(expr = expr.qualifySourceExpr(alias))
        is SqlExpr.QuantifiedComparisonPredicate -> copy(expr = expr.qualifySourceExpr(alias))
        else -> this
    }

internal fun SqlWindow.qualifySource(alias: String): SqlWindow =
    copy(
        partitionBy = partitionBy.map { it.qualifySourceExpr(alias) },
        orderBy = orderBy.map { it.copy(expr = it.expr.qualifySourceExpr(alias)) }
    )

internal fun SqlExpr.numberLiteralInt(): Int? = (this as? SqlExpr.NumberLiteral)?.number?.toIntOrNull()

private const val INITIAL_NAMED_PARAMETER_CAPACITY = 4
