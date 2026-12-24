/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 * You may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

package com.kotlinorm.utils

import com.kotlinorm.annotations.InternalKronosApi
import com.kotlinorm.beans.task.ResultColumnMetadata
import com.kotlinorm.enums.DBType
import com.kotlinorm.utils.codec.DatabaseScalarReader
import com.kotlinorm.utils.codec.jdbcIdentityClass

/**
 * A cursor can read the same descriptor hundreds of times. Keep its stateless
 * reader local after the first eligible value instead of loading the shared
 * volatile metadata cache for every cell. Never share this object across cursors.
 * The storage gate, current codec mode and registrations still apply to each read.
 */
@InternalKronosApi
class JdbcColumnDecoder(private val metadata: ResultColumnMetadata) {
    private var reader: DatabaseScalarReader? = null
    private var identityClass: Class<*>? = null

    /**
     * Resolve once on the first non-null cell permitted by the current codec policy.
     * Most later values already have the reader's exact boxed class. A class miss
     * can still require checked integer conversion, a vendor codec or diagnostics.
     */
    fun decode(value: Any?, dbType: DBType): Any? {
        return metadata.decodeColumn(value, null, metadata.columnLabel, dbType) { cell ->
            if (cell.javaClass === identityClass) return cell
            reader ?: metadata.scalarReader().also {
                reader = it
                identityClass = it.jdbcIdentityClass()
            }
        }
    }
}
