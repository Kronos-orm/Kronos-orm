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

package com.kotlinorm.compiler.utils

import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

/** Shared entity naming contract for diagnostics and generated table and column initializers. */
internal object EntityNamingSymbols {
    val table = MappingAnnotations.table
    val column = ClassId.topLevel(AnnotationFqNames.Column)
    val naming = Name.identifier("naming")
    val namingWith = Name.identifier("namingWith")
    val builtIn = ClassId.topLevel(FqName("com.kotlinorm.beans.config.Naming"))
    val configuration = ClassId.topLevel(FqName("com.kotlinorm.beans.config.KronosNamingConfig"))
    val contract = ClassId.topLevel(FqName("com.kotlinorm.interfaces.NamingStrategy"))
    val inherit = Name.identifier("INHERIT")
    val none = Name.identifier("NONE")
    val lineHump = Name.identifier("LINE_HUMP")
}

/**
 * Fold only explicit built-in conventions. The compiler has no runtime Core dependency,
 * so a parity test checks every built-in against the same names used by the runtime.
 * Keep ASCII word boundaries and invariant Unicode case conversion consistent on every host.
 */
internal fun fixedDatabaseName(strategy: Name, input: String): String = when (strategy) {
    EntityNamingSymbols.none -> input
    EntityNamingSymbols.lineHump -> {
        val text = input.trim()
        // Capital runs are individual segments, e.g. URLValue becomes u_r_l_value.
        buildString {
            var start = 0
            for (i in 1 until text.length) {
                if (text[i] !in 'A'..'Z') continue
                append(text.substring(start, i).lowercase()).append('_')
                start = i
            }
            append(text.substring(start).lowercase())
        }
    }
    else -> error("Unsupported Kronos naming strategy: $strategy")
}
