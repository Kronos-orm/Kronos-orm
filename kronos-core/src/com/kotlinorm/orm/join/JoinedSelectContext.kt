/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.join

import com.kotlinorm.orm.sql.SelectBindings
import com.kotlinorm.orm.sql.importExpression
import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.SqlSlotBindings
import com.kotlinorm.beans.dsl.KTableForSelect
import com.kotlinorm.beans.dsl.KTableForSort
import com.kotlinorm.beans.dsl.withUniqueOutputNames
import com.kotlinorm.enums.KOperationType
import com.kotlinorm.enums.IgnoreAction
import com.kotlinorm.cache.kPojoDefaultSelectColumnsCache
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.pagination.CursorSpec
import com.kotlinorm.orm.sql.renameNamedParameters
import com.kotlinorm.syntax.SqlIdentifier
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.limit.SqlLimit
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.syntax.statement.SqlLock
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItemSourceScope
import com.kotlinorm.syntax.table.SqlJoinType
import com.kotlinorm.utils.KPojoRuntimeMetadata
import com.kotlinorm.utils.KTypeKey
import com.kotlinorm.utils.LinkedHashSet
import com.kotlinorm.utils.createKPojo
import com.kotlinorm.utils.resolveInstanceMetadata
import com.kotlinorm.utils.resolveRuntimeMetadata
import com.kotlinorm.utils.toLinkedSet
import com.kotlinorm.utils.IdentityHashMap
import kotlin.reflect.KType

internal class JoinedSelectContext<Source : KPojo, Selected : KPojo, Context : KPojo>(
    val state: JoinSourceState<Source>,
    val receiverPojo: Context,
    val projectionType: KType,
    val nullableProjectionType: KType,
    implicitProjection: Boolean
) {
    val root: Source = state.root
    private val rootMetadata = root.resolveRuntimeMetadata()
    private val metadataBySource = captureMetadata()
    private val derivedAliases = assignDerivedAliases()

    /** Secondary rows can have required constructors or custom getters. Always read the live row. */
    private fun captureMetadata() = JoinSourceSnapshot.capture(state.sources) { source ->
        if (source === root) rootMetadata else source.resolveInstanceMetadata()
    }

    /**
     * Only derived tables use generated q, q_2, ... aliases. Number them by
     * occurrence, including repeated references to the same derived row.
     * A physical JOIN has no derived namespace to allocate or search.
     */
    private fun assignDerivedAliases(): IdentityHashMap<KPojo, String>? {
        var aliases: IdentityHashMap<KPojo, String>? = null
        var count = 0
        for (leaf in state.leaves) {
            if (leaf.query == null) continue
            if (aliases == null) aliases = IdentityHashMap()
            count++
            aliases[leaf.pojo] = if (count == 1) "q" else "q_$count"
        }
        return aliases
    }

    /**
     * Qualifiers emitted while this query's DSL blocks are captured. A nested
     * correlated query can allocate an alias for an outer source later, so the
     * qualifier in an already captured projection/condition/order expression
     * must remain available as the replacement key.
     */
    private var capturedQualifiers = captureQualifiers()

    private fun captureQualifiers() = JoinSourceSnapshot.capture(state.sources, state::qualifierFor)

    val tableName: String = rootMetadata.tableName

    /** Only a cascade loader consumes these pairs. Never retain a joined row in shared caches. */
    fun cascadeSources(): List<Pair<KType, KPojo>> = state.sources.map { source ->
        metadataFor(source).kType to source
    }

    val allFields: List<Field> = rootMetadata.allColumns

    /**
     * An explicit projection already supplies every visible field and hidden cascade key.
     * Do not acquire the default-column cache lock for those queries. Implicit projections
     * keep the original construction-time snapshot, including dynamic table exclusions.
     */
    val defaultSelectFields: List<Field> = when {
        !implicitProjection -> emptyList()
        rootMetadata.dynamic -> allFields.filterNot { IgnoreAction.SELECT in it.ignoreRules }
        else -> kPojoDefaultSelectColumnsCache[rootMetadata.kType]!!
    }
    private val allSourceFields: List<Field> = captureSourceFields()

    /** Preserve source and field order before any user-supplied data callbacks run. */
    private fun captureSourceFields(): List<Field> = buildList {
        for (source in state.sources) addAll(metadataFor(source).allFields)
    }

    val rootLogicDeleteStrategy = rootMetadata.logicDeleteStrategy.takeIf {
        state.current.rootLeaf().query == null
    }

    val sourceValues: MutableMap<String, Any?> = state.captureSourceValues()

    // FIR commonly supplies only positional slots. Keep the named namespace absent
    // until the first patch, explicit binding or nested query actually needs it.
    private var patches: MutableMap<String, Any?>? = null
    private var namedValues: MutableMap<String, Any?>? = null
    private var namedFields: MutableMap<String, Field>? = null
    private var parameterNameCounter: MutableMap<String, Int>? = null
    val patchValues: MutableMap<String, Any?>
        get() = patches ?: linkedMapOf<String, Any?>().also { patches = it }
    val parameterValues: MutableMap<String, Any?>
        get() = namedValues ?: linkedMapOf<String, Any?>().also { namedValues = it }
    val parameterFields: MutableMap<String, Field>
        get() = namedFields ?: linkedMapOf<String, Field>().also { namedFields = it }

    /** Isolate this render's inputs before a nested query can change the builder. */
    fun snapshotBindings() = SelectBindings(
        compiledSqlSlots, namedValues.orEmpty(), namedFields.orEmpty(), patches.orEmpty()
    )

    /** Runtime bindings for compiled parameter slots in joined clauses and derived sources. */
    val compiledSqlSlots = SqlSlotBindings()

    var where: SqlExpr? = null
    var having: SqlExpr? = null
    var selectedFields: Set<Field> = emptySet()
    var selectAll: Boolean = true
    var selectedFieldsByOutputName: Map<String, Field> = emptyMap()
    var projectionItems: List<KTableForSelect.ProjectionItem> = emptyList()
    var groupByFields: Set<Field> = emptySet()
    var orderByItems: List<KTableForSort.SortItem> = emptyList()
    var distinct: Boolean = false
    var limit: SqlLimit? = null
    var lock: SqlLock? = null
    var cascadeEnabled: Boolean = true
    var cascadeAllowed: Set<Field>? = null
    var cascadeSelectedProps: Set<Field>? = null
    var cursorSpec: CursorSpec? = null
    var cursorOnlySelectFields: List<Pair<Field, String>> = emptyList()
        private set
    var operationType: KOperationType = KOperationType.SELECT

    // Most joins stay in their default database. Avoid boxing an identity hash
    // every time a projection or predicate asks for an unconfigured override.
    private var databaseBySource: IdentityHashMap<KPojo, String>? = null

    internal inline fun <T> withSourceScope(block: () -> T): T = state.withSourceScope(block)

    fun setDatabase(source: KPojo, databaseName: String) {
        val databases = databaseBySource ?: IdentityHashMap<KPojo, String>().also { databaseBySource = it }
        databases[source] = databaseName
    }

    fun databaseFor(source: KPojo): String? = databaseBySource?.get(source)

    fun metadataFor(source: KPojo): KPojoRuntimeMetadata =
        metadataBySource[source] ?: throw NoSuchElementException("Unknown JOIN source")

    /** Database routing and derived labels can both change qualified column syntax. */
    val needsDerivedBinding: Boolean get() = derivedAliases != null || databaseBySource != null

    fun derivedAliasFor(source: KPojo): String? = derivedAliases?.get(source)

    /** Map a physical column only after its owner has been resolved to a derived source. */
    fun derivedOutputName(alias: String, columnName: String): String {
        val aliases = derivedAliases ?: return columnName
        val source = state.sources.firstOrNull { aliases[it] == alias } ?: return columnName
        val fields = metadataFor(source).allColumns
        if (fields.any { it.name == columnName }) return columnName
        return fields.firstOrNull { it.columnName == columnName }?.name?.ifBlank { columnName } ?: columnName
    }

    fun derivedAliasForUnqualifiedColumn(columnName: String): String? =
        state.sources.singleOrNull { source ->
            metadataFor(source).allFields.any { candidate ->
                candidate.name.ifBlank { candidate.columnName } == columnName
            }
        }?.let(::derivedAliasFor)

    fun sourceAliasFor(source: KPojo): String? =
        derivedAliasFor(source) ?: state.qualifierFor(source).takeUnless {
            it == metadataFor(source).tableName
        }

    fun qualifierFor(source: KPojo): String {
        derivedAliasFor(source)?.let { return it }
        val qualifier = state.qualifierFor(source)
        val tableName = metadataFor(source).tableName
        val database = databaseFor(source)
        return if (database != null && qualifier == tableName) "$database.$tableName" else qualifier
    }

    fun qualifierFor(tableNameOrAlias: String): String {
        state.sources.firstOrNull { qualifierFor(it) == tableNameOrAlias }?.let { return tableNameOrAlias }
        val matches = sourcesMatchingQualifier(tableNameOrAlias)
        return matches.singleOrNull()?.let(::qualifierFor) ?: tableNameOrAlias
    }

    fun qualifierIdentifierFor(tableNameOrAlias: String): SqlIdentifier {
        val source = state.sources.firstOrNull { qualifierFor(it) == tableNameOrAlias }
            ?: sourcesMatchingQualifier(tableNameOrAlias).singleOrNull()
            ?: return SqlIdentifier.of(tableNameOrAlias)
        val database = databaseFor(source)
        val tableName = metadataFor(source).tableName
        return if (database != null && derivedAliasFor(source) == null && state.qualifierFor(source) == tableName) {
            SqlIdentifier.of(database, tableName)
        } else {
            SqlIdentifier.of(qualifierFor(source))
        }
    }

    /** An ON condition was captured at join time, before subsequent source aliases were available. */
    fun conditionExpression(snapshot: JoinConditionSnapshot): SqlExpr {
        var changes: QualifierChanges? = null
        snapshot.qualifiers.forEachOccurrence { source, captured ->
            changes = changes.recordChange(captured, qualifierFor(source))
        }
        val replacements = changes?.resolved() ?: return snapshot.expression
        return snapshot.expression.rewriteJoinQualifiers(replacements, ::qualifierIdentifierFor)
    }

    /**
     * Re-evaluate the live aliases for each rewrite. Nested queries, shard names and
     * mutable fields can change them after earlier expressions have been planned.
     * Stream captured names first and physical declarations second, preserving
     * access order without building pair lists, groups or per-source sequences.
     */
    fun runtimeQualifierReplacements(): Map<String, String> {
        var changes: QualifierChanges? = null
        val leaves = state.leaves
        for (index in leaves.indices) {
            val source = leaves[index].pojo
            val captured = capturedQualifiers[source] ?: continue
            changes = changes.recordChange(captured, qualifierFor(source))
        }
        // A self-join can have two destinations for the same physical table name.
        val sources = state.sources
        for (index in sources.indices) {
            val source = sources[index]
            val resolved = qualifierFor(source)
            for (field in metadataFor(source).allFields) {
                val name = field.tableName
                if (name != resolved && name.isNotBlank()) changes = changes.recordChange(name, resolved)
            }
        }
        return changes?.resolved().orEmpty()
    }

    /** A physical JOIN normally uses its declared names throughout. Allocate only on a real change. */
    private fun QualifierChanges?.recordChange(captured: String, resolved: String): QualifierChanges? {
        if (captured == resolved) return this
        val result = this ?: QualifierChanges()
        result.record(captured, resolved)
        return result
    }

    /**
     * Omit a name permanently once two distinct destinations claim it. Later
     * fields of the same table must not reintroduce that ambiguous mapping.
     * Most queries keep their original qualifiers and allocate neither collection.
     */
    private class QualifierChanges {
        private val names = linkedMapOf<String, String>()
        private var ambiguous: MutableSet<String>? = null

        /** Unchanged qualifiers are not candidates. Repeated identical replacements are harmless. */
        fun record(captured: String, resolved: String) {
            if (ambiguous?.contains(captured) == true) return
            val previous = names[captured]
            if (previous == null) names[captured] = resolved
            else if (previous != resolved) {
                names.remove(captured)
                val conflicts = ambiguous ?: mutableSetOf<String>().also { ambiguous = it }
                conflicts.add(captured)
            }
        }

        fun resolved(): Map<String, String> = names
    }

    private fun sourcesMatchingQualifier(tableNameOrAlias: String): List<KPojo> =
        state.sources.filter { source ->
            val metadata = metadataFor(source)
            metadata.tableName == tableNameOrAlias ||
                source.__tableName == tableNameOrAlias ||
                metadata.allFields.any { field -> field.tableName == tableNameOrAlias }
        }

    /**
     * Preserve encounter order for both visible fields and hidden cascade keys.
     * A plain column list requires no additional key collection. Allocate output
     * labels against all visible and hidden items before indexing the source fields.
     */
    fun registerProjectionItems(
        items: List<KTableForSelect.ProjectionItem>,
        fields: Collection<Field>?
    ) {
        val projectedFields = fields?.toLinkedSet() ?: items.mapNotNullTo(LinkedHashSet<Field>()) {
            (it as? KTableForSelect.ProjectionItem.FieldItem)?.field
        }
        val locals = missingCascadeKeys(projectedFields)
        // Delay merging until all relations have inspected the original projection.
        if (locals.isNotEmpty()) projectedFields.addAll(locals)
        selectedFields = projectedFields
        val combined = if (locals.isEmpty()) items else items + locals.map {
            KTableForSelect.ProjectionItem.FieldItem(it)
        }
        projectionItems = combined.withUniqueOutputNames()
        val byName = linkedMapOf<String, Field>()
        for (item in projectionItems) {
            if (item !is KTableForSelect.ProjectionItem.FieldItem) continue
            byName[item.outputName ?: item.field.name.ifBlank { item.field.columnName }] = item.field
        }
        selectedFieldsByOutputName = byName
        selectAll = false
    }

    /**
     * Check the physical owner as well as the name. Different relations can
     * require the same missing key, so retain each occurrence for label allocation.
     */
    private fun missingCascadeKeys(fields: LinkedHashSet<Field>): List<Field> {
        var missing: MutableList<Field>? = null
        for (field in fields) {
            if (field.isColumn) continue
            for (local in cascadeLocalFieldsFor(field)) {
                if (fields.any { it.name == local.name && it.tableName == local.tableName }) continue
                if (missing == null) missing = mutableListOf()
                missing.add(local)
            }
        }
        return missing.orEmpty()
    }

    /**
     * Returns the source-table columns required to execute a projected cascade relation.
     * The relation itself is a result property, never a physical SQL column.
     */
    private fun cascadeLocalFieldsFor(field: Field): List<Field> {
        val source = state.sources.firstOrNull { source ->
            metadataFor(source).tableName == field.tableName || qualifierFor(source) == field.tableName
        } ?: return emptyList()
        val metadata = metadataFor(source)
        val direct = field.cascade?.properties.orEmpty().asSequence()
        val reverse = (field.elementKType ?: field.kType)
            ?.let { relationType ->
                val relationFields = relationType.kPojoInstanceOrNull()?.resolveRuntimeMetadata()?.allFields.orEmpty()
                relationFields.asSequence()
                    .filter { relation ->
                        relation.cascade != null &&
                            relation.cascade.targetProperties.all { target ->
                                metadata.allFields.any { sourceField -> sourceField.name == target }
                            } &&
                            (relation.elementKType ?: relation.kType)?.sameDeclaredTypeAs(source.__kType) == true
                    }
                    .flatMap { relation -> relation.cascade?.targetProperties.orEmpty().asSequence() }
            }
            .orEmpty()
        return (direct + reverse)
            .distinct()
            .mapNotNull { name -> metadata.allFields.firstOrNull { it.name == name } }
            .toList()
    }

    private fun KType.kPojoInstanceOrNull(): KPojo? =
        runCatching { createKPojo(this) }.getOrNull()

    private fun KType.sameDeclaredTypeAs(other: KType): Boolean =
        KTypeKey.from(this, ignoreTopLevelNullability = true) ==
            KTypeKey.from(other, ignoreTopLevelNullability = true)

    /**
     * Build a single binding index for this render. Re-read mutable names each time.
     * Later sources win under the same key, physical labels outrank property names,
     * and an explicitly bound field always wins, including renamed parameters.
     */
    fun bindingFields(parameters: Map<String, Field>): Map<String, Field> {
        val fields = LinkedHashMap<String, Field>(allSourceFields.size + parameters.size)
        for (field in allSourceFields) fields[field.name] = field
        for (field in allSourceFields) fields[field.columnName] = field
        fields.putAll(parameters)
        return fields
    }

    fun sourceValue(field: Field): Any? {
        val source = state.sources.firstOrNull { source -> qualifierFor(source) == field.tableName }
            ?: sourcesMatchingQualifier(field.tableName).singleOrNull()
            ?: root
        return source.toDataMap()[field.name]
    }

    fun andWhere(
        expr: SqlExpr?,
        parameters: Map<String, Any?> = emptyMap(),
        fields: Map<String, Field> = emptyMap(),
        slots: SqlSlotBindings? = null
    ) {
        val scoped = expr?.let { compiledSqlSlots.importExpression(it, slots) }
        where = and(where, mergeParameters(scoped, parameters, fields))
    }

    fun andHaving(
        expr: SqlExpr?,
        parameters: Map<String, Any?> = emptyMap(),
        fields: Map<String, Field> = emptyMap(),
        slots: SqlSlotBindings? = null
    ) {
        val scoped = expr?.let { compiledSqlSlots.importExpression(it, slots) }
        having = and(having, mergeParameters(scoped, parameters, fields))
    }

    fun bindParameter(name: String, value: Any?, field: Field? = null): String {
        val uniqueName = uniqueParameterName(name)
        parameterValues[uniqueName] = value
        field?.let { parameterFields[uniqueName] = it }
        return uniqueName
    }

    fun and(left: SqlExpr?, right: SqlExpr?): SqlExpr? =
        when {
            left == null -> right
            right == null -> left
            else -> SqlExpr.Binary(left, SqlBinaryOperator.And, right)
        }

    fun andAll(expressions: Iterable<SqlExpr>): SqlExpr? {
        val items = expressions.toList()
        return items.drop(1).fold(items.firstOrNull()) { left, right -> and(left, right) }
    }

    fun prepareCursorOrder() {
        require(orderByItems.isNotEmpty()) { "Cursor pagination requires orderBy()." }
        requireCursorShape()
        state.current.requireCursorSafeSourceTree()

        val cursorOrderItems = orderByItems.map { item ->
            require(item is KTableForSort.SortItem.FieldItem) {
                "Cursor pagination requires field-based orderBy items."
            }
            item.normalizeCursorSelectedField()
        }
        orderByItems = cursorOrderItems
        val orderedFields = cursorOrderItems.mapTo(mutableListOf()) { it.field }
        val orderedKeys = orderedFields.mapTo(mutableSetOf()) { it.resolvedCursorKey() }
        state.leaves.forEach { leaf ->
            val candidates = stableCursorKeyCandidates(leaf.pojo)
            val tieBreaker = candidates.firstOrNull { candidate ->
                candidate.all { it.resolvedCursorKey() in orderedKeys }
            } ?: candidates.firstOrNull() ?: throw IllegalArgumentException(
                "Cursor pagination requires every JOIN base source to define a primary key or non-null unique key; " +
                    "source '${metadataFor(leaf.pojo).tableName}' has no stable key."
            )
            tieBreaker.filterNot { it.resolvedCursorKey() in orderedKeys }.forEach { field ->
                orderByItems = orderByItems + KTableForSort.SortItem.FieldItem(
                    field = field,
                    ordering = SqlOrdering.Asc,
                    expr = field.cursorOrderExpr()
                )
                orderedFields += field
                orderedKeys += field.resolvedCursorKey()
            }
        }
        val usedOutputNames = projectionOutputNames().toMutableSet()
        cursorOnlySelectFields = orderByItems
            .filterIsInstance<KTableForSort.SortItem.FieldItem>()
            .map { it.field }
            .distinctBy { field -> cursorKey(field) }
            .filterNot(::isCursorFieldVisible)
            .map { field ->
                val base = "__kronos_cursor_${field.name.ifBlank { field.columnName }}"
                var label = base
                var suffix = 0
                while (!usedOutputNames.reserveIgnoreCase(label)) {
                    label = "${base}_${++suffix}"
                }
                field to label
            }
    }

    fun cursorValueLabel(field: Field): String =
        cursorOnlySelectFields.firstOrNull { (cursorField, _) ->
            cursorField.resolvedCursorKey() == field.resolvedCursorKey()
        }
            ?.second
            ?: selectedFieldsByOutputName.entries.firstOrNull { (_, selected) ->
                selected.resolvedCursorKey() == field.resolvedCursorKey()
            }?.key
            ?: field.name

    /**
     * Snapshot mutable JOIN state for independent pagination and count planning.
     * Keep the original captured qualifiers for later alias rewrites, but isolate
     * every mutable binding, override and collection from subsequent changes.
     */
    fun copyStateFrom(source: JoinedSelectContext<Source, Selected, Context>) {
        // Qualifiers are immutable. Overrides below are copied because snapshots can diverge.
        capturedQualifiers = source.capturedQualifiers
        sourceValues.clear()
        sourceValues.putAll(source.sourceValues)
        // Keep destination views live without allocating missing maps for a slot-only filter.
        patches?.clear()
        source.patches?.let { patchValues.putAll(it) }
        namedValues?.clear()
        source.namedValues?.let { parameterValues.putAll(it) }
        namedFields?.clear()
        source.namedFields?.let { parameterFields.putAll(it) }
        compiledSqlSlots.clear()
        compiledSqlSlots.merge(source.compiledSqlSlots)
        parameterNameCounter = source.parameterNameCounter?.toMutableMap()
        source.databaseBySource?.forEach { (key, value) -> setDatabase(key, value) }
        where = source.where
        having = source.having
        selectedFields = if (source.selectedFields.isEmpty()) emptySet() else source.selectedFields.toLinkedSet()
        selectAll = source.selectAll
        selectedFieldsByOutputName = source.selectedFieldsByOutputName.toMap(linkedMapOf())
        projectionItems = source.projectionItems.toList()
        groupByFields = if (source.groupByFields.isEmpty()) emptySet() else source.groupByFields.toLinkedSet()
        orderByItems = source.orderByItems.toList()
        distinct = source.distinct
        limit = source.limit
        lock = source.lock
        cascadeEnabled = source.cascadeEnabled
        cascadeAllowed = source.cascadeAllowed?.toSet()
        cascadeSelectedProps = source.cascadeSelectedProps?.toSet()
        cursorSpec = source.cursorSpec?.copy(values = source.cursorSpec?.values.orEmpty().toMap())
        cursorOnlySelectFields = source.cursorOnlySelectFields.toList()
        operationType = source.operationType
    }

    private fun isCursorFieldVisible(field: Field): Boolean =
        (selectAll && field in defaultSelectFields) || selectedFieldsByOutputName.values.any { selected ->
            selected.resolvedCursorKey() == field.resolvedCursorKey()
        }

    fun cursorKey(field: Field): String = field.resolvedCursorKey()

    private fun projectionOutputNames(): Set<String> {
        if (selectAll) return defaultSelectFields.mapTo(linkedSetOf()) { it.name.ifBlank { it.columnName } }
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

    private fun requireCursorShape() {
        require(!distinct) { "Cursor pagination does not support DISTINCT queries." }
        require(groupByFields.isEmpty() && having == null) {
            "Cursor pagination does not support GROUP BY or HAVING queries."
        }
        require(projectionItems.none { it.isAggregateProjection() }) {
            "Cursor pagination does not support aggregate projections."
        }
    }

    private fun stableCursorKeyCandidates(source: KPojo): List<List<Field>> {
        val metadata = metadataFor(source)
        val candidates = buildList {
            metadata.primaryKey?.let { add(listOf(it.bindCursorSource(source))) }
            metadata.tableIndexes
                .filter { it.type.equals("UNIQUE", ignoreCase = true) || it.method.equals("UNIQUE", ignoreCase = true) }
                .mapNotNull { index ->
                    index.columns
                        .map { column -> metadata.allColumns.fieldByNameOrColumn(column) }
                        .takeIf { fields -> fields.all { it != null } }
                        ?.filterNotNull()
                        ?.takeIf { fields -> fields.isNotEmpty() && fields.all { !it.nullable } }
                        ?.map { it.bindCursorSource(source) }
                }
                .forEach(::add)
        }
        return candidates.distinctBy { key -> key.joinToString("|") { it.resolvedCursorKey() } }
    }

    private fun Field.bindCursorSource(source: KPojo): Field =
        copy(tableName = qualifierFor(source))

    private fun KTableForSort.SortItem.FieldItem.normalizeCursorSelectedField(): KTableForSort.SortItem.FieldItem {
        if (field.tableName.isNotBlank()) return this
        val outputName = field.name.ifBlank { field.columnName }
        val selectedField = selectedFieldsByOutputName[outputName] ?: return this
        return copy(field = selectedField, expr = null)
    }

    private fun Field.cursorOrderExpr(): SqlExpr.Column {
        val table = qualifierFor(tableName)
        return SqlExpr.Column(
            tableName = table,
            columnName = columnName,
            qualifier = qualifierIdentifierFor(table)
        )
    }

    private fun Field.resolvedCursorKey(): String = "${qualifierFor(tableName)}.$columnName"

    /**
     * Copy the callback namespace in encounter order, including explicit nulls.
     * A name collision is the only reason to allocate a replacement table and
     * rewrite the predicate. Unchanged names keep the original expression.
     */
    internal fun mergeParameters(
        expr: SqlExpr?,
        parameters: Map<String, Any?>,
        fields: Map<String, Field>
    ): SqlExpr? {
        if (expr == null || parameters.isEmpty()) return expr
        var renames: MutableMap<String, String>? = null
        for ((name, value) in parameters) {
            val uniqueName = bindParameter(name, value, fields[name])
            if (uniqueName == name) continue
            if (renames == null) renames = linkedMapOf()
            renames[name] = uniqueName
        }
        return if (renames == null) expr else expr.renameNamedParameters(renames)
    }

    /**
     * Reserve bound parameter names in encounter order. Only names containing
     * an at sign can advance a numeric suffix. A conflicting name must also
     * skip any already bound suffix in the same namespace.
     */
    private fun uniqueParameterName(name: String): String {
        if ('@' !in name && name !in parameterValues) return name
        val counters = parameterNameCounter ?: mutableMapOf<String, Int>().also { parameterNameCounter = it }
        val match = if ('@' in name) parameterSuffixRegex.matchEntire(name) else null
        val baseName = match?.groupValues?.get(1) ?: name
        val existingSuffix = match?.groupValues?.get(2)?.toIntOrNull()
        return reserveParameterName(name, baseName, existingSuffix, counters)
    }

    /** Explicit suffixes advance the counter even when the original name is available. */
    private fun reserveParameterName(
        name: String, baseName: String, existingSuffix: Int?, counters: MutableMap<String, Int>
    ): String {
        val occupied = name in parameterValues
        var count = maxOf(counters[baseName] ?: 0, existingSuffix ?: 0)
        if (!occupied) {
            counters[baseName] = count
            return name
        }
        var candidate: String
        do {
            candidate = "$baseName@${++count}"
        } while (candidate in parameterValues)
        counters[baseName] = count
        return candidate
    }

    private companion object {
        val parameterSuffixRegex = Regex("""^(.+)@(\d+)$""")
    }
}

/**
 * A joined cursor must distinguish every row on both sides of every join.
 * Reject derived leaves and joins that cannot guarantee a complete key on each side.
 */
private fun FromSourceNode.requireCursorSafeSourceTree() {
    when (this) {
        is FromSourceNode.Leaf -> require(source.query == null) {
            "Cursor pagination does not support JOIN derived or union sources because row uniqueness cannot be proven."
        }
        is FromSourceNode.Join -> {
            when (joinType) {
                SqlJoinType.Inner,
                SqlJoinType.Cross -> Unit
                SqlJoinType.Left,
                SqlJoinType.Right,
                SqlJoinType.Full -> throw IllegalArgumentException(
                    "Cursor pagination does not support outer JOIN sources because row uniqueness cannot be proven."
                )
                is SqlJoinType.UnsafeCustom -> throw IllegalArgumentException(
                    "Cursor pagination does not support custom JOIN sources because row uniqueness cannot be proven."
                )
            }
            left.requireCursorSafeSourceTree()
            right.requireCursorSafeSourceTree()
        }
    }
}

/** Index declarations may name a Kotlin property or its physical column. */
private fun List<Field>.fieldByNameOrColumn(name: String): Field? =
    firstOrNull { it.name == name || it.columnName == name }

private fun KTableForSelect.ProjectionItem.isAggregateProjection(): Boolean =
    this is KTableForSelect.ProjectionItem.SelectItemValue &&
        (item as? SqlSelectItem.Expr)?.metadata?.scope == SqlSelectItemSourceScope.Aggregate

/** Cursor labels must be unique even when the driver folds result labels to one case. */
private fun MutableSet<String>.reserveIgnoreCase(name: String): Boolean {
    if (any { existing -> existing.equals(name, ignoreCase = true) }) return false
    return add(name)
}
