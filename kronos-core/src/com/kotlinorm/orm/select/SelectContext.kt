/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.select

import com.kotlinorm.orm.sql.importExpression
import com.kotlinorm.Kronos
import com.kotlinorm.beans.config.KronosCommonStrategy
import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.KTableIndex
import com.kotlinorm.beans.dsl.KSelectable
import com.kotlinorm.beans.dsl.SourceBinding
import com.kotlinorm.beans.dsl.SourceIdentityScope
import com.kotlinorm.beans.dsl.SqlSlotBindings
import com.kotlinorm.beans.dsl.KTableForCondition
import com.kotlinorm.beans.dsl.KTableForSelect
import com.kotlinorm.beans.dsl.PhysicalSelection
import com.kotlinorm.beans.dsl.withUniqueOutputNames
import com.kotlinorm.enums.KOperationType
import com.kotlinorm.enums.IgnoreAction
import com.kotlinorm.cache.fieldsMapCache
import com.kotlinorm.cache.kPojoAllColumnsCache
import com.kotlinorm.cache.kPojoAllFieldsCache
import com.kotlinorm.cache.kPojoDefaultSelectColumnsCache
import com.kotlinorm.cache.kPojoDefaultSelectFieldsCache
import com.kotlinorm.cache.kPojoInstanceCache
import com.kotlinorm.cache.metadataCacheKey
import com.kotlinorm.cache.selectLogicDeleteStrategy
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.pagination.CursorSpec
import com.kotlinorm.orm.sql.BatchBindings
import com.kotlinorm.orm.sql.SelectBindings
import com.kotlinorm.orm.sql.SmallBindings
import com.kotlinorm.orm.sql.renameNamedParameters
import com.kotlinorm.orm.sql.toSqlExpr
import com.kotlinorm.syntax.SqlIdentifier
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlInRightOperand
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.expr.SqlWindow
import com.kotlinorm.syntax.group.SqlGroup
import com.kotlinorm.syntax.limit.SqlLimit
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.syntax.order.SqlOrderingItem
import com.kotlinorm.syntax.statement.SqlLock
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.statement.SqlSelectItemSourceScope
import com.kotlinorm.utils.LinkedHashSet
import com.kotlinorm.utils.isDynamicKPojoMarker
import com.kotlinorm.utils.isRuntimeType
import com.kotlinorm.utils.resolveInstanceMetadata
import com.kotlinorm.utils.resolvePrimaryKeyOrNull
import com.kotlinorm.utils.runtimeTableIndexes
import com.kotlinorm.utils.toLinkedSet
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.atomicArrayOfNulls
import kotlin.reflect.KClass
import kotlin.reflect.KType

/** Aggregate FILTER callbacks bind directly to the enclosing query's parameter namespace. */
private typealias AggregateFilterBinder = (SqlExpr?, Map<String, Any?>, Map<String, Field>) -> SqlExpr?

internal class SelectContext<Source : KPojo, Selected : KPojo, Context : KPojo>(
    val pojo: Source,
    val receiverPojo: Context,
    val projectionType: KType,
    snapshotSource: Boolean
) : AggregateFilterBinder {
    constructor(pojo: Source, receiverPojo: Context, projectionType: KType) :
        this(pojo, receiverPojo, projectionType, snapshotSource = true)

    // Read both instance properties once, in the same order as resolveRuntimeMetadata.
    val kType = pojo.__kType
    val tableName = pojo.__tableName
    val allFields: LinkedHashSet<Field>
    val allColumns: List<Field>
    val fieldMap: Map<String, Field>
    val primaryKey: Field?
    private val tableIndexes: List<KTableIndex>
    var logicDeleteStrategy: KronosCommonStrategy?
    val defaultSelectFields: List<Field>
    val defaultSelectColumns: List<Field>
    private var currentBinding: SourceBinding

    /**
     * Store the SELECT snapshot on the clause itself. A static query needs no
     * intermediate metadata object or create/update/version references. Keep the
     * observable order of cache loads and live instance getters, including failures.
     */
    init {
        val dynamic = kType.isDynamicKPojoMarker()
        if (dynamic) {
            // Instance-owned fields and strategies must never enter a type cache.
            val instance = pojo.resolveInstanceMetadata(kType, tableName)
            allFields = instance.allFields
            allColumns = instance.allColumns
            fieldMap = instance.fieldMap
            primaryKey = instance.primaryKey
            tableIndexes = instance.tableIndexes
            logicDeleteStrategy = instance.logicDeleteStrategy
            defaultSelectFields = dynamicFields()
            defaultSelectColumns = dynamicColumns(defaultSelectFields)
        } else {
            val key = kType.metadataCacheKey()
            allFields = kPojoAllFieldsCache.getByCacheKey(kType, key)!!
            allColumns = kPojoAllColumnsCache.getByCacheKey(kType, key)!!
            fieldMap = fieldsMapCache.getByCacheKey(kType, key)!!
            // A global primary-key rule or cached instance can change between calls.
            primaryKey = resolvePrimaryKeyOrNull(allColumns)
            tableIndexes = kPojoInstanceCache.getByCacheKey(kType, key)!!.runtimeTableIndexes()
            logicDeleteStrategy = selectLogicDeleteStrategy(kType, key)
            if (kType.isRuntimeType()) {
                // Only a bare runtime class has no nested user-supplied projections.
                val selectionKey = if (key is KClass<*>) key else kType.metadataCacheKey()
                defaultSelectFields = kPojoDefaultSelectFieldsCache.getByCacheKey(kType, selectionKey)!!
                defaultSelectColumns = kPojoDefaultSelectColumnsCache.getByCacheKey(kType, selectionKey)!!
            } else {
                // A forwarding KType can change between these two lookups.
                defaultSelectFields = kPojoDefaultSelectFieldsCache[kType]!!
                defaultSelectColumns = kPojoDefaultSelectColumnsCache[kType]!!
            }
        }
        // Capture routing before opening the source frame or exporting property values.
        currentBinding = initialBinding(dynamic)
    }

    /** Read dynamic ignore rules before inspecting any column flags, preserving getter order. */
    private fun dynamicFields(): List<Field> =
        allFields.filterNot { IgnoreAction.SELECT in it.ignoreRules }

    /** Keep this second scan off the generated entity constructor path. */
    private fun dynamicColumns(fields: List<Field>): List<Field> = fields.filter(Field::isColumn)

    private val sourceIdentityFrame = SourceIdentityScope.frame(pojo)

    /**
     * A nested query can introduce a correlation after the first field is read.
     * Refresh only this clause's binding, keeping its original routing snapshot.
     */
    val sourceBinding: SourceBinding
        get() {
            val previous = currentBinding
            val alias = effectiveSourceAlias()
            val derived = sourceQuery != null
            if (previous.alias == alias && previous.derived == derived) return previous
            return rebind(previous, alias, derived).also { currentBinding = it }
        }

    /** Derived labels must be read from the live fields when the source changes. */
    private fun rebind(previous: SourceBinding, alias: String?, derived: Boolean): SourceBinding {
        val outputs = if (derived) allColumns.associate { field ->
            field.columnName to field.name.ifBlank { field.columnName }
        } else emptyMap()
        return previous.copy(alias = alias, derived = derived, derivedOutputNamesByColumn = outputs)
    }

    /**
     * A static unmapped table needs only its name. When a tenant overrides the
     * table, preserve the complete declaration set, including any relation fields.
     * Dynamic rows also accept the compiler's anonymous and inferred table names.
     */
    private fun initialBinding(dynamic: Boolean): SourceBinding {
        val table = tableName
        if (!dynamic && allFields.all { it.tableName == table || it.tableName.isEmpty() }) {
            return PhysicalSources.binding(table)
        }
        val aliases = buildSet {
            if (dynamic) {
                pojo::class.simpleName?.let(Kronos.naming.table::k2db)?.let(::add)
                add(Kronos.naming.table.k2db("<no name provided>"))
            }
            allFields.mapTo(this) { it.tableName }
            remove(table)
            remove("")
        }
        // Read column names only for a redirected source, in declaration order.
        val columns = if (aliases.isEmpty()) emptySet() else allColumns.mapTo(hashSetOf()) { it.columnName }
        return SourceBinding(table, dynamicTableNames = aliases, sourceColumnNames = columns)
    }

    // Escaping builders and any source-dependent condition must observe the original
    // values even after a mutation. A compiler-proven immediate query has no consumer.
    // Never reconstruct a missing snapshot later from a potentially different entity.
    private val sourceSnapshot = if (snapshotSource) pojo.toDataMap() else null
    val sourceValues: MutableMap<String, Any?>
        get() = checkNotNull(sourceSnapshot) { "An immediate selection cannot read source values" }
    private var patches: MutableMap<String, Any?>? = null

    /** The planner can inspect an unpatched query without creating a mutable map. */
    val appliedPatches: Map<String, Any?> get() = patches.orEmpty()

    /** Only a builder mutation asks for writable patches, which belong to this context alone. */
    val patchValues: MutableMap<String, Any?>
        get() = patches ?: linkedMapOf<String, Any?>().also { patches = it }

    // An ordinary scalar or range uses compiled slots, so planning it should not
    // materialize the independent named namespace needed by patches and subqueries.
    private var namedValues: Map<String, Any?>? = null
    private var namedFields: Map<String, Field>? = null
    val parameterValues: MutableMap<String, Any?>
        get() = namedValues.editable().also { namedValues = it }
    val parameterFields: MutableMap<String, Field>
        get() = namedFields.editable().also { namedFields = it }
    val capturedValues: Map<String, Any?> get() = namedValues.orEmpty()
    val capturedFields: Map<String, Field> get() = namedFields.orEmpty()

    /** Keep an escaped mutable view alive. Promote a compact predicate only on the first edit. */
    private fun <T> Map<String, T>?.editable(): MutableMap<String, T> = when (this) {
        null -> LinkedHashMap(INITIAL_NAMED_PARAMETER_CAPACITY)
        is LinkedHashMap -> this
        else -> LinkedHashMap(this)
    }

    /** A page may share frozen references, but it must not inherit a mutable map from its source. */
    private fun <T> Map<String, T>?.copyBindings(source: Map<String, T>?): Map<String, T>? {
        if (this is LinkedHashMap) {
            clear()
            if (source != null) putAll(source)
            return this
        }
        return when (source) {
            null, is SmallBindings, is BatchBindings -> source
            else -> LinkedHashMap(source)
        }
    }

    private var capturedSlots: SqlSlotBindings? = null
    private var ownsSlots = false

    /**
     * A callback can retain this mutable view indefinitely. Detach a compiler-owned
     * scope on first exposure so even a reentrant edit cannot affect an active render.
     * Subsequent callers must see the very same writable instance.
     */
    val slotScope: SqlSlotBindings?
        get() {
            val slots = capturedSlots ?: return null
            if (!ownsSlots) return slots
            val writable = slots.detachedCopy()
            capturedSlots = writable
            ownsSlots = false
            return writable
        }

    val compiledSqlSlots: SqlSlotBindings
        get() = slotScope ?: SqlSlotBindings().also { capturedSlots = it }

    /** Exported plans own their slots. Only synchronous renders may read private slots in place. */
    fun snapshotBindings(forRender: Boolean): SelectBindings = SelectBindings(
        capturedSlots, capturedValues, capturedFields, appliedPatches,
        borrowedSlots = forRender && ownsSlots
    )

    private var parameterNameCounter: MutableMap<String, Int>? = null

    var databaseName: String? = null
    var sourceQuery: KSelectable<*>? = null
    var sourceTableAlias: String? = null
    var cascadeEnabled = true
    var cascadeAllowed: Set<Field>? = null
    var cascadeSelectedProps: Set<Field>? = null
    var operationType = KOperationType.SELECT

    // Empty collections mean there is no explicit field. Null defers a single field
    // to its closed capture until a cascade, page or mutable projection requests it.
    private var selectedSet: Set<Field>? = emptySet()
    private var outputIndex: Map<String, Field>? = emptyMap()
    var selectedFields: Set<Field>
        get() = selectedSet ?: checkNotNull(physicalSelection).selectedFields().also { selectedSet = it }
        private set(value) { selectedSet = value }
    var selectedFieldsByOutputName: Map<String, Field>
        get() = outputIndex ?: checkNotNull(physicalSelection).fields.also { outputIndex = it }
        set(value) { outputIndex = value }
    val scalarOutput: PhysicalSelection? get() = if (outputIndex == null) physicalSelection else null

    /** A deferred singleton contains exactly the original field. Page copies still recheck membership. */
    fun matchesSelection(selection: PhysicalSelection): Boolean = selection.matchesFields(selectedSet)

    var cascadeFields: Set<Field> = emptySet()
        private set
    var physicalSelection: PhysicalSelection? = null
        private set

    // Only a dynamic operation requests the intermediate field/subquery representation.
    var projectionItems: List<KTableForSelect.ProjectionItem> = emptyList()
        get() = physicalSelection?.records() ?: field
        set(value) {
            // Qualification replaces the SQL items but retains the original result labels.
            if (selectedSet == null) selectedSet = checkNotNull(physicalSelection).selectedFields()
            if (outputIndex == null) outputIndex = checkNotNull(physicalSelection).fields
            physicalSelection = null
            field = value
        }
    var selectAll = true
    var distinct = false
    var where: SqlExpr? = null
    var having: SqlExpr? = null
    /** GROUP BY uses only immutable lists of expression keys, shared until a source is rebound. */
    var grouping: SqlGroup? = null
    var orderByItems: List<SelectOrderItem> = emptyList()
    var limit: SqlLimit? = null
    var lock: SqlLock? = null
    var cursorSpec: CursorSpec? = null

    /** A page copy owns a separate order snapshot and must never inherit a seek predicate. */
    @Volatile
    var cachedCursorCondition: CursorConditionTemplate? = null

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
        namedValues = namedValues.copyBindings(source.namedValues)
        namedFields = namedFields.copyBindings(source.namedFields)
        slotScope?.clear()
        source.capturedSlots?.let { compiledSqlSlots.merge(it) }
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
        grouping = source.grouping
        orderByItems = source.orderByItems.toList()
        limit = source.limit
        lock = source.lock
        cachedCursorCondition = null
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
        val scalar = selection.singleField
        // A custom descriptor may override equality. Keep its original set semantics.
        if (scalar != null && scalar::class == Field::class) {
            outputIndex = null
            selectedSet = null
        } else {
            selectedFieldsByOutputName = selection.fields
            selectedFields = selection.selectedFields()
        }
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

    /** A nested query may have assigned the source an alias since the field was recorded. */
    fun groupColumn(column: SqlExpr.Column?, field: Field): SqlExpr =
        column?.takeIf { it.tableName == effectiveSourceAlias() && it.columnName == sourceColumnName(field) }
            ?: selectExpr(field)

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

    /** Build the same left-associated conjunction directly, including an explicitly selected null. */
    fun addFieldConditions(fields: Iterable<Field>, values: Map<String, Any?>) {
        var predicate: SqlExpr? = null
        for (field in fields) {
            val name = bindParameter(field.name, values[field.name], field)
            predicate = and(predicate, fieldEqualsParameter(field, name))
        }
        if (predicate != null) andWhere(predicate)
    }

    /**
     * WHERE with no callback uses the entity snapshot taken at SELECT construction.
     * Keep the caller's column order and omit null and soft-delete fields. Only combine
     * the finished conjunction with an earlier WHERE so its grouping stays unchanged.
     */
    fun addSourceValueConditions() {
        val logicDeleteFieldName = logicDeleteStrategy?.field?.name
        var predicate: SqlExpr? = null
        for (field in allColumns) {
            val value = sourceValues[field.name] ?: continue
            if (field.name == logicDeleteFieldName) continue
            val name = bindParameter(field.name, value, field)
            predicate = and(predicate, fieldEqualsParameter(field, name))
        }
        if (predicate != null) andWhere(predicate)
    }

    /** The named argument has already reserved its suffix before we resolve the field alias. */
    private fun fieldEqualsParameter(field: Field, name: String): SqlExpr =
        SqlExpr.Binary(selectExpr(field), SqlBinaryOperator.Equal, SqlExpr.Parameter(SqlParameter.Named(name)))

    /**
     * FIR passes an unexposed slot scope for exactly one completed condition. Adopt it if the
     * query has not already exposed or populated its own scope. Otherwise use the normal
     * import to resolve collisions, including a reentrant query built by a field getter.
     * Never adopt a callback's slots, since its receiver can escape and mutate them later.
     */
    fun captureSlotCondition(expression: SqlExpr, slots: SqlSlotBindings) {
        val qualified = expression.qualifySourceAliasIfPresent(sourceTableAlias)
        if (capturedSlots == null) {
            capturedSlots = slots
            ownsSlots = true
            where = and(where, bindExpr(qualified))
        } else {
            andWhere(qualified, slots = slots)
        }
    }

    /**
     * Only a fresh namespace can adopt unsuffixed names. A callback can expose
     * either map while binding a source, so check again after rebinding.
     */
    private fun canAdoptParameters(name: String, second: KTableForCondition.CapturedParameter?): Boolean =
        namedValues == null && namedFields == null && '@' !in name && (second == null || '@' !in second.name)

    /**
     * Capture WHERE and HAVING only after nested queries have finalized the source alias.
     * An omitted predicate contributes neither its local names nor its compiled slots.
     * Preserve values and descriptors together if callbacks have edited either mutable map.
     */
    fun capturePredicate(table: KTableForCondition<*>, forHaving: Boolean) {
        val expression = table.sqlExpr?.qualifySourceAliasIfPresent(sourceTableAlias) ?: return
        val first = table.firstParameter
        val second = table.secondParameter
        if (first != null && canAdoptParameters(first.name, second)) {
            val slots = table.compiledSqlSlots
            val scoped = if (slots.isEmpty) expression else compiledSqlSlots.importExpression(expression, slots)
            captureNamedPredicate(scoped, first.name, first.value, first.field, second, forHaving)
            return
        }
        val values = table.capturedValues
        val fields = table.capturedFields
        if (forHaving) andHaving(expression, values, fields, table.compiledSqlSlots)
        else andWhere(expression, values, fields, table.compiledSqlSlots)
    }

    /**
     * Import a direct named comparison or the first two parameters of a normal callback.
     * Source rebinding may expose a writable parameter map, so check ownership only after
     * the expression has been bound. Numbered keys must always advance the suffix allocator.
     */
    fun captureNamedPredicate(
        expression: SqlExpr, name: String, value: Any?, field: Field,
        second: KTableForCondition.CapturedParameter? = null, forHaving: Boolean = false
    ) {
        val previous = if (forHaving) having else where
        val bound = bindExpr(expression)
        val values = SmallBindings(name, value, second?.name, second?.value)
        val fields = SmallBindings(name, field, second?.name, second?.field ?: field)
        val predicate = if (canAdoptParameters(name, second)) {
            namedValues = values
            namedFields = fields
            bound
        } else mergeParameters(bound, values, fields)
        if (forHaving) having = and(previous, predicate) else where = and(previous, predicate)
    }

    /** Named parameters alone never need a new or writable SQL slot scope. */
    private fun importPredicate(expr: SqlExpr?, slots: SqlSlotBindings?): SqlExpr? =
        if (expr == null || slots == null || slots.isEmpty) expr else compiledSqlSlots.importExpression(expr, slots)

    fun andWhere(
        expr: SqlExpr?,
        parameters: Map<String, Any?> = emptyMap(),
        fields: Map<String, Field> = emptyMap(),
        slots: SqlSlotBindings? = null
    ) {
        val scoped = importPredicate(expr, slots)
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
        val fresh = capturedValues.isEmpty() && parameterNameCounter == null &&
            baseName.isNotEmpty() && baseName.all { it in ' '..'~' && it != '@' }
        val items = if (fresh) {
            freshMembership(baseName, values)
        } else values.mapIndexed { index, value ->
            val name = if (index == 0) baseName else "$baseName@$index"
            SqlExpr.Parameter(SqlParameter.Named(bindParameter(name, value)))
        }
        if (fresh && items.size > 1) parameterNameCounter = mutableMapOf(baseName to items.lastIndex)
        andWhere(SqlExpr.In(column, SqlInRightOperand.Values(items)))
    }

    /**
     * A fresh cascade query owns its generated ArrayList. Bind that batch directly
     * into an immutable snapshot so planning never copies every name and key again.
     * A custom iterator can inspect the query as it advances, and an escaped mutable
     * map must still receive each write. Keep those cases on the live namespace.
     */
    private fun freshMembership(name: String, values: Collection<Any>): List<SqlExpr.Parameter> {
        if (namedValues != null || values::class != ArrayList::class) {
            return bindMembership(name, values, parameterValues)
        }
        lateinit var items: List<SqlExpr.Parameter>
        namedValues = BatchBindings(values.size) { items = bindMembership(name, values, this) }
        return items
    }

    /** Keep one placeholder per key for both reusable layouts and oversized batches. */
    private fun bindMembership(
        name: String, values: Collection<Any>, target: MutableMap<String, Any?>
    ): List<SqlExpr.Parameter> =
        MembershipParameters.bind(name, values, target) ?: values.mapIndexed { index, value ->
            val key = if (index == 0) name else "$name@$index"
            target[key] = value
            SqlExpr.Parameter(SqlParameter.Named(key))
        }

    fun andHaving(
        expr: SqlExpr?,
        parameters: Map<String, Any?> = emptyMap(),
        fields: Map<String, Field> = emptyMap(),
        slots: SqlSlotBindings? = null
    ) {
        val scoped = importPredicate(expr, slots)
        having = and(having, mergeParameters(bindNullableExpr(scoped), parameters, fields))
    }

    fun qualifySource(alias: String) {
        projectionItems = projectionItems.qualifyProjectionItems(alias)
        grouping = grouping?.mapGroupKeys { it.qualifySourceExpr(alias) }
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

    /** Both projection and ordering receivers call this query directly for aggregate FILTER values. */
    override fun invoke(
        expression: SqlExpr?,
        parameters: Map<String, Any?>,
        fields: Map<String, Field>
    ): SqlExpr? = mergeParameters(expression, parameters, fields)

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
        if (expr == null || parameters.isEmpty()) return expr
        return bindNamedValues(expr, parameters, fields)
    }

    /** Only callbacks with names need to reserve suffixes. Compiled slots never enter this branch. */
    private fun bindNamedValues(
        expr: SqlExpr,
        parameters: Map<String, Any?>,
        fields: Map<String, Field>
    ): SqlExpr {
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
        val match = ParameterSuffix.pattern.matchEntire(name) ?: return name to null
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
        require(grouping == null && having == null) {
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

    /** Only unusual imported parameter names require regular expression initialization. */
    private object ParameterSuffix {
        val pattern = Regex("""^(.+)@(\d+)$""")
    }
}

/**
 * Plain physical sources have no row, alias, routing, or projected names. Share
 * just the immutable name and empty collections. Colliding readers can replace a
 * bucket without locking because each keeps its own immutable reference.
 */
@OptIn(ExperimentalAtomicApi::class)
private object PhysicalSources {
    private const val CAPACITY = 32
    private const val MAX_NAME_LENGTH = 256
    private val sources = atomicArrayOfNulls<SourceBinding>(CAPACITY)

    fun binding(table: String): SourceBinding {
        if (table.length > MAX_NAME_LENGTH) return SourceBinding(table)
        val index = table.hashCode() and (CAPACITY - 1)
        val previous = sources.loadAt(index)
        if (previous != null && previous.tableName == table) return previous
        return SourceBinding(table).also { sources.storeAt(index, it) }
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
        val expr: SqlExpr.Column? = null,
        val syntax: SqlOrderingItem? = null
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
