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

package com.kotlinorm.beans.dsl

import com.kotlinorm.Kronos
import com.kotlinorm.enums.IgnoreRules
import com.kotlinorm.enums.KColumnType
import com.kotlinorm.enums.KColumnType.UNDEFINED
import com.kotlinorm.enums.KOperationType
import com.kotlinorm.enums.PrimaryKeyType
import com.kotlinorm.interfaces.ValueCodecField
import com.kotlinorm.utils.StaticContainerKind
import com.kotlinorm.utils.StaticTypeInfo
import com.kotlinorm.utils.codec.DatabaseScalarReader
import com.kotlinorm.utils.codec.databaseScalarReader
import kotlin.concurrent.Volatile
import kotlin.reflect.KClass
import kotlin.reflect.KType
import kotlin.reflect.typeOf

/**
 * Field
 *
 * Basic class of Kronos, which represents the field of a database table.
 *
 * @property columnName the name of the column in the database table
 * @property name the name of the field in Kotlin
 * @property type [KColumnType] of the field, default is UNDEFINED
 * @property primaryKey whether the field is a primary key and primary key type: none, default, identity, uuid, snowflake
 * @property dateFormat the format of the date field
 * @property tableName the name of the table
 * @property cascade the cascade of the field
 * @property kType the Kotlin declaration type of the field, or null for database metadata fields
 * @property elementKType the element type of collection and array fields
 * @property cascadeIsCollectionOrArray whether the cascade field is a collection or array
 * @property isColumn whether the field is a column of database, KPojo/Collection<KPojo> fields are not columns of database
 * @property length the length of the field
 * @property defaultValue the default value of the field
 * @property nullable whether the field is nullable
 * @property ignoreRules operations that should not include the field
 * @property typeInfo compiler-generated static type metadata when available
 *
 * @author: OUSC
 */
open class Field(
    override var columnName: String,
    override var name: String = Kronos.naming.column.db2k(columnName),
    override val type: KColumnType = UNDEFINED,
    var primaryKey: PrimaryKeyType = PrimaryKeyType.NOT,
    override val dateFormat: String? = null,
    var tableName: String = "",
    val cascade: KCascade? = null,
    val kType: KType? = null,
    val ignoreRules: IgnoreRules = IgnoreRules.NONE,
    val isColumn: Boolean = true,
    val length: Int = 0,
    val scale: Int = 0,
    val defaultValue: String? = null,
    override val nullable: Boolean = true,
    override val serializable: Boolean = false,
    val kDoc: String? = null,
    override val typeInfo: StaticTypeInfo? = null
) : ValueCodecField {
    // Keep deferred access without allocating two Lazy instances and two closures
    // for every field. A resolved star projection has a legitimate null element.
    private var elementResolved = false
    private var cachedElement: KType? = null
    private var cachedCollection: Boolean? = null

    /** Read Kotlin reflection only on demand. A failed lookup remains retryable. */
    val elementKType: KType?
        get() {
            if (!elementResolved) {
                cachedElement = kType?.primitiveArrayElementType() ?: kType?.arguments?.firstOrNull()?.type
                elementResolved = true
            }
            return cachedElement
        }

    /** Preserve the first successful classification, including false and subclass-supplied metadata. */
    val cascadeIsCollectionOrArray: Boolean
        get() = cachedCollection ?: resolveCollectionKind().also { cachedCollection = it }

    /** Static descriptors take precedence. Consult Kotlin reflection only for fields without one. */
    private fun resolveCollectionKind(): Boolean = when (typeInfo?.containerKind) {
        StaticContainerKind.ITERABLE,
        StaticContainerKind.ARRAY,
        StaticContainerKind.PRIMITIVE_ARRAY -> true

        StaticContainerKind.NONE,
        StaticContainerKind.MAP -> false

        null -> kType?.isCollectionOrArrayType() == true
    }

    @Volatile
    private var parameterReader: DatabaseScalarReader? = null

    /**
     * Only an ordinary declaration has a stable type and serialization flag.
     * Share its stateless exact-class test across bindings. The caller must still
     * resolve the physical target, dialect and current codec policy for every value.
     * Custom fields can compute metadata on access and never publish a reader.
     */
    internal fun parameterIdentityReader(): DatabaseScalarReader {
        parameterReader?.let { return it }
        if (this::class != Field::class || serializable) return DatabaseScalarReader.NONE
        val type = kType ?: return DatabaseScalarReader.NONE
        val reader = databaseScalarReader(type, this, typeInfo, normalizeIntegerWidth = false)
        parameterReader = reader
        return reader
    }

    // Returns the name of the field as a string
    override fun toString(): String {
        return name
    }

    /**
     * Check if this object is equal to another object.
     *
     * @param other the object to compare with
     * @return true if the objects are equal, false otherwise
     */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        other as Field
        if (columnName != other.columnName) return false
        if (name != other.name) return false
        if (tableName != other.tableName) return false
        return true
    }

    /**
     * Calculates the hash code value for the object.
     *
     * @return the hash code value of the object.
     */
    override fun hashCode(): Int {
        var result = columnName.hashCode()
        result = 31 * result + name.hashCode()
        result = 31 * result + tableName.hashCode()
        return result
    }

    /**
     * Concatenates the current field name with the given string and returns a new Field object.
     *
     * @param other the string to concatenate with the field name
     * @return a new Field object with the concatenated name
     */
    operator fun plus(other: String?): Field = copy(name = name + other)

    /** Checks whether the cascade mapping applies to [usage]. */
    fun refUseFor(usage: KOperationType): Boolean {
        return cascade != null && cascade.usage.contains(usage)
    }

    /** Rebind a field or change its alias while sharing the immutable operation rules. */
    fun copy(
        columnName: String = this.columnName,
        name: String = this.name,
        type: KColumnType = this.type,
        primaryKey: PrimaryKeyType = this.primaryKey,
        dateFormat: String? = this.dateFormat,
        tableName: String = this.tableName,
        cascade: KCascade? = this.cascade,
        kType: KType? = this.kType,
        ignoreRules: IgnoreRules = this.ignoreRules,
        isColumn: Boolean = this.isColumn,
        length: Int = this.length,
        scale: Int = this.scale,
        defaultValue: String? = this.defaultValue,
        nullable: Boolean = this.nullable,
        serializable: Boolean = this.serializable,
        kDoc: String? = this.kDoc,
        typeInfo: StaticTypeInfo? = this.typeInfo
    ): Field {
        return Field(
            columnName,
            name,
            type,
            primaryKey,
            dateFormat,
            tableName,
            cascade,
            kType,
            ignoreRules,
            isColumn,
            length,
            scale,
            defaultValue,
            nullable,
            serializable,
            kDoc,
            typeInfo
        )
    }

    private fun KType.primitiveArrayElementType(): KType? = when (classifier as? KClass<*>) {
        BooleanArray::class -> typeOf<Boolean>()
        ByteArray::class -> typeOf<Byte>()
        CharArray::class -> typeOf<Char>()
        DoubleArray::class -> typeOf<Double>()
        FloatArray::class -> typeOf<Float>()
        IntArray::class -> typeOf<Int>()
        LongArray::class -> typeOf<Long>()
        ShortArray::class -> typeOf<Short>()
        else -> null
    }

    private fun KType.isCollectionOrArrayType(): Boolean {
        val declaration = classifier as? KClass<*> ?: return false
        return com.kotlinorm.utils.platformIsCollectionClass(declaration)
    }
}
