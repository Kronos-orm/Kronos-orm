/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.beans.config

import kotlin.concurrent.Volatile

/**
 * Controls semantic conversion of parameters and results. Every mode checks nullability,
 * logical types and physical binding constraints. Changing mode never unregisters a codec.
 */
enum class CodecMode(
    internal val useRegistered: Boolean,
    internal val useBuiltIns: Boolean
) {
    /** Try user codecs first and use built-in conversions for unmatched values. */
    AUTO(useRegistered = true, useBuiltIns = true),

    /** Keep user codecs and physical encoding, but restrict implicit conversions on reads. */
    STRICT(useRegistered = true, useBuiltIns = true),

    /** Use registered codecs only. Unmatched values must already satisfy the target type. */
    CUSTOM_ONLY(useRegistered = true, useBuiltIns = false),

    /** Skip all codec callbacks. Values must already meet the target and storage contracts. */
    DISABLED(useRegistered = false, useBuiltIns = false)
}

/** Process-wide codec policy shared by all data sources. Each value uses one mode snapshot. */
class KronosCodecConfig internal constructor() {
    /** Controls future conversions, including reads from already prepared result columns. */
    @Volatile
    var mode: CodecMode = CodecMode.AUTO
}
