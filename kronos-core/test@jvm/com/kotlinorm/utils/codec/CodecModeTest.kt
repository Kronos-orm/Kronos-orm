/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 * You may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)

package com.kotlinorm.utils.codec

import com.kotlinorm.Kronos
import com.kotlinorm.beans.config.CodecMode
import com.kotlinorm.beans.task.ResultColumnMetadata
import com.kotlinorm.enums.DBType
import com.kotlinorm.enums.ValueCodecDirection.DECODE
import com.kotlinorm.enums.ValueCodecDirection.ENCODE
import com.kotlinorm.enums.ValueCodecOrigin.DATABASE
import com.kotlinorm.enums.ValueCodecOrigin.PARAMETER
import com.kotlinorm.enums.ValueStorage
import com.kotlinorm.exceptions.MissingSerializedCodec
import com.kotlinorm.exceptions.ValueMappingException
import com.kotlinorm.interfaces.serializedValueCodec
import com.kotlinorm.interfaces.valueCodec
import com.kotlinorm.utils.decodeDatabaseValue
import com.kotlinorm.utils.decodeJdbcValue
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame

/** Exercise the same column plans, requests and registrations across live mode changes. */
class CodecModeTest {
    /** Never leak a global conversion policy into a later ORM test if an assertion fails. */
    private inline fun withMode(mode: CodecMode, block: () -> Unit) {
        val previous = Kronos.codec.mode
        try {
            Kronos.codec.mode = mode
            block()
        } finally {
            Kronos.codec.mode = previous
        }
    }

    /**
     * A direct scalar reader may already be cached when the mode changes. Auto
     * accepts numeric flags, strict only permits lossless integer width changes,
     * and the two modes without built-ins must never silently coerce either.
     */
    @Test
    fun columnReadersObserveTheCurrentMode() = withMode(CodecMode.AUTO) {
        val flag = ResultColumnMetadata(typeOf<Boolean>(), columnLabel = "flag")
        val number = ResultColumnMetadata(typeOf<Int>(), columnLabel = "amount")
        for (mode in CodecMode.entries + CodecMode.AUTO) {
            Kronos.codec.mode = mode
            // Exact values remain legal even with both user and built-in codecs disabled.
            assertEquals(9, decodeJdbcValue(9, number, DBType.H2))
            assertEquals(true, decodeDatabaseValue(true, flag))
            if (mode == CodecMode.AUTO) {
                assertEquals(true, decodeDatabaseValue(1, flag))
            } else {
                val error = assertFailsWith<ValueMappingException> { decodeDatabaseValue(1, flag) }
                assertEquals("flag", error.valueName)
            }
            if (mode == CodecMode.AUTO || mode == CodecMode.STRICT) {
                assertEquals(9, decodeJdbcValue(9L, number, DBType.H2))
            } else {
                assertFailsWith<ValueMappingException> { decodeJdbcValue(9L, number, DBType.H2) }
            }
        }
    }

    /**
     * User codecs can override even exact values. Disabling them must suppress
     * supports as well as convert, while a later mode change retains registrations.
     */
    @Test
    fun registeredOverridesSurviveTemporaryDisabling() = withMode(CodecMode.AUTO) {
        val request = ValueConversionRequest("raw", DECODE, DATABASE, typeOf<String>())
        var supports = 0
        var conversions = 0
        val registration = Kronos.registerValueCodec(valueCodec(
            supports = { value, _ ->
                supports++
                value == "raw"
            },
            convert = { _, _ ->
                conversions++
                "custom"
            }
        ))
        try {
            for (mode in listOf(CodecMode.AUTO, CodecMode.STRICT, CodecMode.CUSTOM_ONLY)) {
                Kronos.codec.mode = mode
                assertEquals("custom", ValueCodecRegistry.convert(request))
            }
            // Reuse the same request, including across the transition back to CUSTOM_ONLY.
            Kronos.codec.mode = CodecMode.DISABLED
            assertSame(request.value, ValueCodecRegistry.convert(request))
            assertEquals(3, supports)
            assertEquals(3, conversions)
            Kronos.codec.mode = CodecMode.CUSTOM_ONLY
            assertEquals("custom", ValueCodecRegistry.convert(request))
        } finally {
            registration.close()
        }
        assertSame(request.value, ValueCodecRegistry.convert(request))
    }

    /**
     * A declining matcher may change the global policy. This request must finish
     * under its original mode and only the next conversion may see the change.
     */
    @Test
    fun policyChangesDuringMatchingApplyOnTheNextRequest() = withMode(CodecMode.CUSTOM_ONLY) {
        val request = ValueConversionRequest("42", DECODE, DATABASE, typeOf<Int>())
        val registration = Kronos.registerValueCodec(valueCodec(
            supports = { _, _ ->
                Kronos.codec.mode = CodecMode.AUTO
                false
            },
            convert = { _, _ -> error("A declining codec cannot run") }
        ))
        try {
            assertFailsWith<ValueMappingException> { ValueCodecRegistry.convert(request) }
            assertEquals(42, ValueCodecRegistry.convert(request))
            // A caller-specified strict request remains strict even in AUTO.
            assertFailsWith<ValueMappingException> { ValueCodecRegistry.convert(request.copy(strict = true)) }
        } finally {
            registration.close()
        }
    }

    /**
     * A matching codec cannot bypass target validation or fall through to
     * a built-in when it produces a wrong type. Test both conversion directions.
     */
    @Test
    fun invalidUserOutputsNeverFallBack() = withMode(CodecMode.CUSTOM_ONLY) {
        val registration = Kronos.registerValueCodec(valueCodec(
            supports = { value, _ -> value == 42 },
            convert = { _, _ -> "wrong" }
        ))
        try {
            val read = ValueConversionRequest(42, DECODE, DATABASE, typeOf<Int>())
            val write = ValueConversionRequest(42, ENCODE, PARAMETER, typeOf<Int>(), physicalTargetType = typeOf<Int>())
            for (mode in listOf(CodecMode.CUSTOM_ONLY, CodecMode.AUTO, CodecMode.STRICT)) {
                Kronos.codec.mode = mode
                assertFailsWith<ValueMappingException> { ValueCodecRegistry.convert(read) }
                assertFailsWith<ValueMappingException> { ValueCodecRegistry.convert(write) }
            }
            // With the codec disabled these already correct scalar values pass as-is.
            Kronos.codec.mode = CodecMode.DISABLED
            assertEquals(42, ValueCodecRegistry.convert(read))
            assertEquals(42, ValueCodecRegistry.convert(write))
        } finally {
            registration.close()
        }
    }

    /**
     * The global policy never authorizes an invalid JDBC value, a missing required
     * field, or an incompatible generic element. Check prepared parameters too,
     * since those bypass user dispatch by design.
     */
    @Test
    fun everyModeEnforcesNullabilityAndPhysicalTypes() {
        val required = ValueConversionRequest(null, DECODE, DATABASE, typeOf<String>())
        val optional = required.copy(targetType = typeOf<String?>())
        val parameter = ValueConversionRequest(4, ENCODE, PARAMETER, typeOf<Int>(), physicalTargetType = typeOf<Boolean>())
        val invalidList = required.copy(value = listOf(4), targetType = typeOf<List<String>>())
        for (mode in CodecMode.entries) withMode(mode) {
            assertNull(ValueCodecRegistry.convert(optional))
            assertFailsWith<ValueMappingException> { ValueCodecRegistry.convert(required) }
            assertFailsWith<ValueMappingException> { ValueCodecRegistry.convert(invalidList) }
            // Prepared values are already encoded and cannot be reshaped to repair an invalid type.
            assertFailsWith<ValueMappingException> { ValueCodecRegistry.acceptPrepared(parameter) }
        }
    }

    /**
     * Serialized text requires an explicit registered codec. Disabling conversion
     * must report the missing codec even if a handler remains registered.
     */
    @Test
    fun serializedStorageIsNeverAnImplicitScalarConversion() = withMode(CodecMode.CUSTOM_ONLY) {
        val request = ValueConversionRequest(
            "a,b", DECODE, DATABASE, typeOf<List<String>>(), storage = ValueStorage.SERIALIZED
        )
        var decodes = 0
        val registration = Kronos.registerValueCodec(serializedValueCodec(
            encode = { _, _ -> error("Unexpected encode") },
            decode = { value, _ ->
                decodes++
                value.split(',')
            }
        ))
        try {
            assertEquals(listOf("a", "b"), ValueCodecRegistry.convert(request))
            // Keep the full storage contract enforced after switching off the registered decoder.
            Kronos.codec.mode = CodecMode.DISABLED
            assertFailsWith<MissingSerializedCodec> { ValueCodecRegistry.convert(request) }
            assertEquals(1, decodes)
        } finally {
            registration.close()
        }
    }
}
