/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.syntax.expr

import com.kotlinorm.syntax.SqlNode

sealed interface SqlParameter : SqlNode {
    data class Named(val name: String) : SqlParameter

    data class Positional(val index: Int) : SqlParameter

    /**
     * Identifies a parameter value supplied by one execution of a compiled SQL call site.
     *
     * The immutable syntax tree may be reused across calls and even inserted multiple times
     * into one statement. Runtime binding therefore associates each occurrence of this
     * reference with the corresponding execution-local value and field metadata. The syntax
     * node never stores a captured value.
     *
     * [callSiteId] is stable for one compiler-emitted source call site. [slotId] identifies
     * one source parameter use within that call site, not a field name or a runtime value.
     */
    data class SlotRef(val callSiteId: String, val slotId: Int) : SqlParameter {
        init {
            require(callSiteId.length in 1..128 && callSiteId.all {
                it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_'
            }) { "A SQL slot call-site id must use 1 to 128 ASCII letters, digits or underscores." }
            require(slotId >= 0) { "A SQL slot id must not be negative." }
        }
    }
}
