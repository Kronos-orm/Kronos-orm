/**
 * Copyright 2022-2026 kronos-orm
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

package com.kotlinorm.beans.dsl

import com.kotlinorm.enums.KColumnType
import com.kotlinorm.enums.IgnoreAction
import com.kotlinorm.enums.IgnoreRules
import com.kotlinorm.enums.KOperationType
import com.kotlinorm.enums.PrimaryKeyType
import com.kotlinorm.utils.StaticContainerKind
import com.kotlinorm.utils.StaticTypeInfo
import com.kotlinorm.utils.StaticTypeRef
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.reflect.typeOf

class FieldTest {

    /** A subclass may compute metadata lazily. Failed reads must retry and a successful false must stick. */
    @Test
    fun collectionClassificationRetriesThenCachesFalse() {
        var reads = 0
        val field = object : Field("items", kType = typeOf<List<Int>>()) {
            override val typeInfo: StaticTypeInfo
                get() {
                    if (++reads == 1) error("not ready")
                    return StaticTypeInfo(StaticTypeRef("kotlin.String", nullable = false))
                }
        }
        // Reading the element token must not trigger the independent collection lookup.
        assertEquals(typeOf<Int>(), field.elementKType)
        assertEquals(0, reads)
        assertFailsWith<IllegalStateException> { field.cascadeIsCollectionOrArray }
        assertFalse(field.cascadeIsCollectionOrArray)
        assertFalse(field.cascadeIsCollectionOrArray)
        assertEquals(2, reads)
    }

    @Test
    fun `field copies retain immutable ignore rules without rebuilding them`() {
        val rules = IgnoreRules.of(IgnoreAction.SELECT, IgnoreAction.CASCADE_SELECT)
        val field = Field("note", ignoreRules = rules)

        assertSame(rules, field.copy().ignoreRules)
        assertSame(rules, (field + "Alias").ignoreRules)
        assertTrue(IgnoreAction.SELECT in field.ignoreRules)
        assertFalse(IgnoreAction.TO_MAP in field.ignoreRules)
        assertTrue(IgnoreRules.of(IgnoreAction.ALL).let { IgnoreAction.CASCADE_SELECT in it })
        assertSame(IgnoreRules.NONE, IgnoreRules.of())
    }

    @Test
    fun testFieldCreation() {
        val field = Field(
            columnName = "user_name",
            name = "userName",
            type = KColumnType.VARCHAR,
            primaryKey = PrimaryKeyType.NOT,
            nullable = true
        )
        
        assertEquals("user_name", field.columnName)
        assertEquals("userName", field.name)
        assertEquals(KColumnType.VARCHAR, field.type)
        assertEquals(PrimaryKeyType.NOT, field.primaryKey)
        assertTrue(field.nullable)
    }

    @Test
    fun testFieldToString() {
        val field = Field(columnName = "test_field", name = "testField")
        assertEquals("testField", field.toString())
    }

    @Test
    fun testFieldEquals() {
        val field1 = Field(columnName = "id", name = "id", tableName = "users")
        val field2 = Field(columnName = "id", name = "id", tableName = "users")
        val field3 = Field(columnName = "id", name = "id", tableName = "orders")
        
        assertEquals(field1, field2)
        assertNotEquals<Field?>(field1, field3)
    }

    @Test
    fun testFieldHashCode() {
        val field1 = Field(columnName = "id", name = "id", tableName = "users")
        val field2 = Field(columnName = "id", name = "id", tableName = "users")
        
        assertEquals(field1.hashCode(), field2.hashCode())
    }

    @Test
    fun testFieldPlusOperator() {
        val field = Field(columnName = "name", name = "name")
        val newField = field + "_suffix"
        
        assertEquals("name_suffix", newField.name)
        assertEquals("name", newField.columnName)
    }

    @Test
    fun testFieldRefUseFor() {
        val cascade = KCascade(usage = arrayOf(KOperationType.SELECT, KOperationType.INSERT))
        val field = Field(columnName = "items", cascade = cascade)
        
        assertTrue(field.refUseFor(KOperationType.SELECT))
        assertTrue(field.refUseFor(KOperationType.INSERT))
        assertFalse(field.refUseFor(KOperationType.DELETE))
    }

    @Test
    fun testFieldRefUseForNoCascade() {
        val field = Field(columnName = "name")
        
        assertFalse(field.refUseFor(KOperationType.SELECT))
    }

    @Test
    fun testFieldCopy() {
        val field = Field(
            columnName = "id",
            name = "id",
            type = KColumnType.INT,
            primaryKey = PrimaryKeyType.IDENTITY,
            nullable = false
        )
        
        val copied = field.copy(name = "userId")
        
        assertEquals("id", copied.columnName)
        assertEquals("userId", copied.name)
        assertEquals(KColumnType.INT, copied.type)
        assertEquals(PrimaryKeyType.IDENTITY, copied.primaryKey)
        assertFalse(copied.nullable)
    }

    @Test
    fun testFieldWithAllProperties() {
        val field = Field(
            columnName = "email",
            name = "email",
            type = KColumnType.VARCHAR,
            primaryKey = PrimaryKeyType.NOT,
            dateFormat = "yyyy-MM-dd",
            tableName = "users",
            length = 255,
            scale = 0,
            defaultValue = "test@example.com",
            nullable = false,
            serializable = true
        )
        
        assertEquals("email", field.columnName)
        assertEquals("email", field.name)
        assertEquals(KColumnType.VARCHAR, field.type)
        assertEquals("yyyy-MM-dd", field.dateFormat)
        assertEquals("users", field.tableName)
        assertEquals(255, field.length)
        assertEquals("test@example.com", field.defaultValue)
        assertFalse(field.nullable)
        assertTrue(field.serializable)
    }

    @OptIn(ExperimentalStdlibApi::class)
    @Test
    fun testFieldDerivesKTypeMetadataForScalarType() {
        val field = Field(columnName = "age", name = "age", kType = typeOf<Int?>())

        assertEquals(typeOf<Int?>(), field.kType)
        assertFalse(field.cascadeIsCollectionOrArray)
        assertNull(field.elementKType)
    }

    @OptIn(ExperimentalStdlibApi::class)
    @Test
    fun testFieldDerivesElementMetadataForCollectionType() {
        val field = Field(columnName = "items", name = "items", kType = typeOf<List<FieldTestChild>?>())

        assertEquals(typeOf<FieldTestChild>(), field.elementKType)
        assertTrue(field.cascadeIsCollectionOrArray)
    }

    @OptIn(ExperimentalStdlibApi::class)
    @Test
    fun testFieldDerivesElementMetadataForPrimitiveArrayType() {
        val field = Field(columnName = "numbers", name = "numbers", kType = typeOf<IntArray>())

        assertEquals(typeOf<Int>(), field.elementKType)
        assertTrue(field.cascadeIsCollectionOrArray)
    }

    @OptIn(ExperimentalStdlibApi::class)
    @Test
    fun testFieldRetainsStarProjectionWithoutInventingAnElementType() {
        val field = Field(columnName = "items", name = "items", kType = typeOf<List<*>?>())

        assertEquals(typeOf<List<*>?>(), field.kType)
        assertNull(field.elementKType)
        assertTrue(field.cascadeIsCollectionOrArray)
    }

    @OptIn(ExperimentalStdlibApi::class)
    @Test
    fun testFieldUsesGeneratedContainerKindBeforeJvmClassifierFallback() {
        val iterableMetadata = StaticTypeInfo(
            StaticTypeRef("test.Iterable", false),
            containerKind = StaticContainerKind.ITERABLE
        )
        val noneMetadata = StaticTypeInfo(
            StaticTypeRef("test.None", false),
            containerKind = StaticContainerKind.NONE
        )

        assertTrue(
            Field(
                columnName = "items",
                kType = typeOf<String>(),
                typeInfo = iterableMetadata
            ).cascadeIsCollectionOrArray
        )
        assertFalse(
            Field(
                columnName = "items",
                kType = typeOf<List<FieldTestChild>>(),
                typeInfo = noneMetadata
            ).cascadeIsCollectionOrArray
        )
    }

    @OptIn(ExperimentalStdlibApi::class)
    @Test
    fun testFieldDoesNotTreatMapMetadataAsCascadeCollection() {
        val field = Field(
            columnName = "items",
            kType = typeOf<List<FieldTestChild>>(),
            typeInfo = StaticTypeInfo(
                StaticTypeRef("test.Map", false),
                containerKind = StaticContainerKind.MAP
            )
        )

        assertFalse(field.cascadeIsCollectionOrArray)
    }

    @OptIn(ExperimentalStdlibApi::class)
    @Test
    fun testFieldJvmFallbackDoesNotTreatMapAsCascadeCollection() {
        val field = Field(
            columnName = "items",
            kType = typeOf<Map<String, FieldTestChild>>()
        )

        assertFalse(field.cascadeIsCollectionOrArray)
    }

    @Test
    fun testDatabaseMetadataFieldAllowsNullKType() {
        val field = Field(columnName = "db_only")

        assertNull(field.kType)
        assertNull(field.elementKType)
        assertFalse(field.cascadeIsCollectionOrArray)
    }

    data class FieldTestChild(val id: Int? = null)
}
