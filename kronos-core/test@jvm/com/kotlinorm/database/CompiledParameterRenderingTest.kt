/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

package com.kotlinorm.database

import com.kotlinorm.Kronos
import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.SqlSlotBinding
import com.kotlinorm.beans.dsl.SqlSlotBindings
import com.kotlinorm.beans.parser.NoneDataSourceWrapper
import com.kotlinorm.enums.DBType
import com.kotlinorm.enums.ValueCodecDirection
import com.kotlinorm.exceptions.ValueMappingException
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.interfaces.valueCodec
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlInRightOperand
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.render.SqlDialect
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.table.SqlTable
import com.kotlinorm.syntax.table.SqlTableAlias
import com.kotlinorm.utils.StaticTypeInfo
import com.kotlinorm.utils.StaticTypeRef
import com.kotlinorm.utils.toDatabaseParameterValue
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame

class CompiledParameterRenderingTest {
    private val source = object : KronosDataSourceWrapper by NoneDataSourceWrapper {
        override val dbType = DBType.H2
        override val sqlDialect = SqlDialect.H2
    }
    private val first = SqlParameter.SlotRef("input", 3)
    private val second = SqlParameter.SlotRef("sibling", 5)
    private val column = SqlExpr.Column("s", "amount")
    private val field = Field("amount", kType = typeOf<Int?>())
    private val info = StaticTypeInfo(StaticTypeRef("kotlin.Int", false))

    /** Use a scalar per occurrence so source order and SQL order can vary independently. */
    private fun query(vararg keys: SqlParameter) = SqlQuery.Select(
        select = listOf(SqlSelectItem.Expr(column)),
        from = listOf(SqlTable.Ident("compiled_operand", SqlTableAlias("s"))),
        where = SqlExpr.In(column, SqlInRightOperand.Values(keys.map { SqlExpr.Parameter(it) }))
    )

    /**
     * Captured NULL must own its position even before a record is requested. Copy
     * through both import and snapshot boundaries, then overwrite the original.
     * Colliding operands must reserve new keys without losing their source types.
     */
    @Test
    fun directOperandRetainsMetadataAndOwnership() {
        val slots = SqlSlotBindings()
        slots.bindOperandValue(first, null, field, typeOf<Int?>(), info)
        val rebased = slots.bindOperandValue(first, 8, field, typeOf<Int>(), info)
        val detached = slots.detachedCopy()
        val imported = SqlSlotBindings()
        imported.importSlots(slots)
        slots.replace(first, SqlSlotBinding(11, field))
        assertEquals(11, slots.binding(first, 0).value)
        slots.clear()
        slots.bindOperandValue(second, 13, field, typeOf<Int>(), null)
        assertEquals(13, slots.binding(second, 0).value)

        for (copy in listOf(detached, imported)) {
            val row = query(rebased, first).renderForCore(source, emptyMap(), slotBindings = copy)
            assertEquals(listOf<Any?>(8, null), row.orderedParameters)
            val record = copy.binding(first, 0)
            assertSame(field, record.field)
            assertEquals(typeOf<Int?>(), record.sourceType)
            assertSame(info, record.sourceTypeInfo)
            assertNull(record.value)
            copy.bind(first, SqlSlotBinding(17, field))
            assertEquals(listOf<Any?>(null, 17), copy.snapshot().getValue(first).map { it.value })
        }
    }

    /**
     * Warm exact scalar conversion before registering a codec. Resolve each slot
     * only at its SQL position: the first callback replaces the following operand.
     * A prepared render must never encode either value a second time.
     */
    @Test
    fun cachedIdentityStillObservesCodecRegistrationAndSlotChanges() {
        val slots = SqlSlotBindings()
        slots.bindOperandValue(first, 4, field, typeOf<Int>(), info)
        slots.bindOperandValue(second, 8, field, typeOf<Int>(), info)
        val statement = query(second, first)
        fun render() = statement.renderForCore(source, emptyMap(), slotBindings = slots)
        assertEquals(listOf<Any?>(8, 4), render().orderedParameters)
        val seen = mutableListOf<Int>()
        val registration = Kronos.registerValueCodec(valueCodec(
            supports = { _, context -> context.direction == ValueCodecDirection.ENCODE && context.field === field },
            convert = { value, context ->
                assertEquals(info, context.sourceTypeInfo)
                assertEquals(typeOf<Int>(), context.sourceType)
                seen.add(value as Int)
                slots.replace(first, SqlSlotBinding(21, field, typeOf<Int>(), info))
                value + 1
            }
        ))
        try {
            val rendered = render()
            assertEquals(listOf<Any?>(9, 22), rendered.orderedParameters)
            val prepared = statement.renderPreparedForCore(source, rendered.parameters, slots.preparedFor(rendered))
            assertEquals(rendered.orderedParameters, prepared.orderedParameters)
            assertEquals(listOf(8, 21), seen)
        } finally {
            registration.close()
        }
        assertEquals(listOf<Any?>(8, 21), render().orderedParameters)
    }

    /** The target KType controls NULL validity. Failure diagnostics retain their batch and list positions. */
    @Test
    fun nullableAndRequiredDeclarationsUseDistinctValidation() {
        val fields = mapOf("amount" to field)
        assertNull(toDatabaseParameterValue(source, fields, "amount", null))
        val required = mapOf("amount" to Field("amount", kType = typeOf<Int>()))
        val failure = assertFailsWith<ValueMappingException> {
            toDatabaseParameterValue(
                source, required, "amount", listOf(3, null, 5), expandAsList = true, batchIndex = 7
            )
        }
        assertEquals("amount[1]", failure.valueName)
        assertEquals(7, failure.batchIndex)
    }

    /** A stable Kotlin declaration cannot freeze the physical representation chosen by the wrapper. */
    @Test
    fun physicalPolicyRemainsDynamicForTheSameField() {
        var native = false
        val wrapper = object : KronosDataSourceWrapper by source {
            override val sqlDialect: SqlDialect get() = SqlDialect.H2.copy(nativeBooleanValues = native)
        }
        val fields = mapOf("enabled" to Field("enabled", kType = typeOf<Boolean>()))
        assertEquals(1, toDatabaseParameterValue(wrapper, fields, "enabled", true))
        native = true
        assertEquals(true, toDatabaseParameterValue(wrapper, fields, "enabled", true))
        native = false
        assertEquals(0, toDatabaseParameterValue(wrapper, fields, "enabled", false))
    }

    /**
     * Only the spellings may be cached. A computed map can return a new field for
     * the exact key, or supply a value on the second lookup of an undecorated key.
     */
    @Test
    fun cachedNamesKeepLookupPrecedenceAndComputedMapReads() {
        val statement = query(SqlParameter.Named("amountList@2"), SqlParameter.Named("plain"))
        val inputs = mapOf("amountList@2" to 3, "plain" to 4)
        statement.renderForCore(source, inputs)
        val reads = mutableListOf<String>()
        var exact = false
        val fields = object : AbstractMap<String, Field>() {
            override val entries: Set<Map.Entry<String, Field>> = emptySet()
            override fun get(key: String): Field? {
                reads.add(key)
                return if (key == "amount" || exact && key == "amountList@2") field else null
            }
        }
        val rendered = statement.renderForCore(source, inputs, fields)
        assertIs<UniqueParameterOrder>(rendered.parameterNames)
        assertEquals(listOf("amountList@2", "amountList", "amount", "plain", "plain"), reads)
        reads.clear()
        exact = true
        statement.renderForCore(source, inputs, fields)
        assertEquals(listOf("amountList@2", "plain", "plain"), reads)
    }
}
