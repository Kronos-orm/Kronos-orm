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

package com.kotlinorm.beans.config

import com.kotlinorm.interfaces.KronosNamingStrategy

/**
 * Built-in naming strategies are stateless. Custom strategies implement [KronosNamingStrategy]
 * directly, so they can use application configuration without modifying this enum.
 */
enum class NamingStrategy : KronosNamingStrategy {
    /** Preserve table and property names exactly as declared. */
    NONE {
        override fun k2db(name: String): String = name
        override fun db2k(name: String): String = name
    },

    /** Convert lower camel case to underscore-separated names and back. */
    LINE_HUMP {
        override fun k2db(name: String): String = humpToLine(name)
        override fun db2k(name: String): String = lineToHump(name)
    },

    /**
     * Leave the choice to the enclosing mapping. At the global level the root
     * convention is NONE, since there is no parent configuration to consult.
     */
    INHERIT {
        override fun k2db(name: String): String = NONE.k2db(name)
        override fun db2k(name: String): String = NONE.db2k(name)
    }
}

/**
 * Converts a line separated string to a hump case string.
 *
 * @param line The line separated string to be converted.
 * @return The hump case string.
 */
private fun lineToHump(line: String): String {
    val str = line.trim()
    val separator = str.indexOf('_')
    if (separator < 0) return str
    // Consecutive separators represent empty words. Uppercase only the next nonempty word.
    return buildString(str.length) {
        append(str, 0, separator)
        var capitalize = true
        for (i in separator + 1 until str.length) {
            val ch = str[i]
            if (ch != '_') append(if (capitalize) ch.uppercaseChar() else ch)
            capitalize = ch == '_'
        }
    }
}

/**
 * Converts a hump case string to a line separated string.
 *
 * @param hump The hump case string to be converted.
 * @return The line separated string.
 */
private fun humpToLine(hump: String): String {
    val str = hump.trim()
    var start = 0
    var result: StringBuilder? = null
    for (i in 1 until str.length) {
        if (str[i] !in 'A'..'Z') continue
        // Use invariant case rules so generated names agree across compiler and runtime locales.
        val buffer = result ?: StringBuilder(str.length + 4).also { result = it }
        buffer.append(str.substring(start, i).lowercase()).append('_')
        start = i
    }
    // Most database properties already consist of one word.
    return result?.append(str.substring(start).lowercase())?.toString()
        ?: str.lowercase()
}
