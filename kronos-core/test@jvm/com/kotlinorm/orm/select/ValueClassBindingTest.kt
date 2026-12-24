/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

package com.kotlinorm.orm.select

import com.kotlinorm.Kronos
import com.kotlinorm.annotations.PrimaryKey
import com.kotlinorm.annotations.Serialize
import com.kotlinorm.annotations.Table
import com.kotlinorm.enums.ValueCodecDirection
import com.kotlinorm.enums.ValueCodecOrigin
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.ValueCodecContext
import com.kotlinorm.interfaces.valueCodec
import com.kotlinorm.testutils.MysqlTestBase
import com.kotlinorm.utils.StaticTypeRef
import com.kotlinorm.wrappers.SampleMysqlJdbcWrapper
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@JvmInline
internal value class BindingKey(val raw: Long)

@Table("binding_row")
internal class BindingRow(
    @PrimaryKey var id: Int = 0,
    var owner: BindingKey = BindingKey(0),
    var parent: BindingKey? = null,
    @Serialize var history: List<BindingKey?>? = null
) : KPojo

/** Exercise compiler-generated field descriptors and predicate bindings together. */
class ValueClassBindingTest : MysqlTestBase() {
    private val mysql = SampleMysqlJdbcWrapper()

    /**
     * Entity.where treats captured null as data. A SelectClause.where member would
     * apply the optional-filter policy and could legitimately drop the parent condition.
     */
    private fun lookup(owner: BindingKey, parent: BindingKey?) = BindingRow()
        .where { it.owner == owner && it.parent == parent }
        .cascade(false).build(mysql).atomicTask

    /** Boxing into Any? must preserve the declared Kotlin type and its nullability. */
    private fun checkType(context: ValueCodecContext, nullable: Boolean) {
        val type = if (nullable) typeOf<BindingKey?>() else typeOf<BindingKey>()
        val ref = StaticTypeRef("com.kotlinorm.orm.select.BindingKey", nullable)
        assertEquals(type, context.sourceType)
        assertEquals(type, context.targetType)
        assertEquals(ref, context.sourceTypeInfo?.type)
        assertEquals(ref, context.targetTypeInfo?.type)
    }

    /**
     * The offset makes a skipped conversion visible in JDBC output. Keep the registration
     * local to each test so a failure cannot change unrelated parameter bindings.
     */
    private fun withKeyCodec(check: (List<ValueCodecContext>) -> Unit) {
        val encoded = mutableListOf<ValueCodecContext>()
        val registration = Kronos.registerValueCodec(valueCodec(
            supports = { value, context ->
                value is BindingKey && context.direction == ValueCodecDirection.ENCODE &&
                    context.origin == ValueCodecOrigin.PARAMETER
            },
            convert = { value, context ->
                encoded += context
                // Offset the stored number so bypassing the codec is observable.
                (value as BindingKey).raw + 1000L
            }
        ))
        try {
            check(encoded)
        } finally {
            registration.close()
        }
    }

    /** A collection stored in one column must retain both levels of nullability. */
    @Test
    fun serializedKeysRetainContainerAndElementTypes() {
        val field = BindingRow().__columns.single { it.name == "history" }
        val container = requireNotNull(field.typeInfo)
        val element = StaticTypeRef("com.kotlinorm.orm.select.BindingKey", nullable = true)
        assertEquals(typeOf<List<BindingKey?>?>(), field.kType)
        assertTrue(container.type.nullable)
        assertEquals(element, container.type.arguments.single().type)
        assertEquals(element, container.elementType)
    }

    /** Keep both captures in the source predicate without introducing a derived table. */
    private fun matching(ownerKeys: List<BindingKey>, parentKey: Any?) = BindingRow()
        .where { it.owner in ownerKeys && it.parent == parentKey }
        .cascade(false).build(mysql).atomicTask

    /** A captured null on a clause member is an absent optional filter. */
    private fun optional(owner: BindingKey, parent: BindingKey?) = BindingRow().select()
        .where { it.owner == owner && it.parent == parent }
        .cascade(false).build(mysql).atomicTask

    /**
     * Keep the owner comparison in every query to distinguish omission of one term
     * from loss of the entire WHERE. A literal null explicitly requests a null check.
     */
    @Test
    fun clauseWhereOmitsMissingKeyButKeepsLiteralNull() = withKeyCodec { encoded ->
        val present = optional(BindingKey(11), BindingKey(12))
        val missing = optional(BindingKey(13), null)
        val owner = BindingKey(14)
        val explicit = BindingRow().select()
            .where { it.owner == owner && it.parent == null }
            .cascade(false).build(mysql).atomicTask

        // Inspect only WHERE because the unfiltered projection also includes parent.
        val predicate = missing.sql.substringAfter(" WHERE ", "")
        assertTrue("`owner`" in predicate && "`parent`" !in predicate, missing.sql)
        assertTrue("`parent` IS NULL" in explicit.sql.substringAfter(" WHERE ", ""), explicit.sql)
        assertEquals(listOf<Any?>(1011L, 1012L), present.parsed().jdbcParamList.toList())
        assertEquals(listOf<Any?>(1013L), missing.parsed().jdbcParamList.toList())
        assertEquals(listOf<Any?>(1014L), explicit.parsed().jdbcParamList.toList())
        assertEquals(4, encoded.size)
        assertEquals(1, encoded.count { it.field?.name == "parent" })
        encoded.forEach { checkType(it, nullable = it.field?.name == "parent") }
    }

    /** A projection alias must not rename the underlying IN parameter's codec field. */
    @Test
    fun aliasedOwnerKeepsOriginalCodecField() = withKeyCodec { encoded ->
        val ownerKeys = listOf(BindingKey(9), BindingKey(7))
        val query = BindingRow().select { [it.owner.alias("ownerKey")] }
            .where { it.owner in ownerKeys }.cascade(false).build(mysql).atomicTask
        assertTrue(query.sql.contains("ownerKey"), query.sql)
        assertEquals(listOf<Any?>(1009L, 1007L), query.parsed().jdbcParamList.toList())
        assertEquals(listOf("owner", "owner"), encoded.map { it.field?.name })
        encoded.forEach { checkType(it, nullable = false) }
    }

    /**
     * Change IN width while a boxed nullable capture switches to IS NULL. The first
     * task must still read its own elements, each encoded using the original field.
     */
    @Test
    fun boxedKeysBindByFieldAcrossListWidths() = withKeyCodec { encoded ->
        val first = matching(listOf(BindingKey(9), BindingKey(7)), BindingKey(8))
        val second = matching(listOf(BindingKey(6)), null)
        assertTrue(second.sql.contains("IS NULL", ignoreCase = true), second.sql)
        assertEquals(listOf<Any?>(1006L), second.parsed().jdbcParamList.toList())
        assertEquals(listOf<Any?>(1009L, 1007L, 1008L), first.parsed().jdbcParamList.toList())
        assertEquals(4, encoded.size)
        assertEquals(3, encoded.count { it.field?.name == "owner" })
        assertEquals(1, encoded.count { it.field?.name == "parent" })
        encoded.forEach { checkType(it, nullable = it.field?.name == "parent") }
    }

    /**
     * Keep the first task alive while a null comparison removes the second parameter
     * and a third query restores it. A reused predicate must never retain boxed values,
     * lose source metadata, or run a codec for SQL NULL.
     */
    @Test
    fun capturedKeysKeepTheirDeclaredTypeAndBindOnlyPresentValues() = withKeyCodec { encoded ->
        val first = lookup(BindingKey(1), BindingKey(2))
        val missing = lookup(BindingKey(3), null)
        val last = lookup(BindingKey(4), BindingKey(5))

        // Parse after all three builds to expose shared mutable parameter storage.
        assertEquals(first.sql, last.sql)
        assertTrue(missing.sql.contains("IS NULL", ignoreCase = true), missing.sql)
        assertEquals(listOf<Any?>(1001L, 1002L), first.parsed().jdbcParamList.toList())
        assertEquals(listOf<Any?>(1003L), missing.parsed().jdbcParamList.toList())
        assertEquals(listOf<Any?>(1004L, 1005L), last.parsed().jdbcParamList.toList())

        // The nullable field still carries BindingKey? when a non-null key is captured.
        assertEquals(5, encoded.size)
        assertEquals(3, encoded.count { it.field?.name == "owner" })
        assertEquals(2, encoded.count { it.field?.name == "parent" })
        encoded.forEach { checkType(it, nullable = it.field?.name == "parent") }
    }
}
