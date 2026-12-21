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

// Verifies compiler-wide opt-in accepts duplicate Selected names and shadowed Context reads.
// OPT_IN: com.kotlinorm.annotations.UnsafeProjectionOverride

import com.kotlinorm.annotations.Table
import com.kotlinorm.functions.bundled.exts.StringFunctions.length
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.map

@Table("tb_projection_compiler_opt_in")
data class ProjectionCompilerOptInUser(
    var id: Int? = null,
    var username: String? = null,
) : KPojo

fun compilerWideDuplicateIsAccepted() {
    ProjectionCompilerOptInUser().map { [it.id, it.id] }
}

fun compilerWideContextShadowIsAccepted() {
    ProjectionCompilerOptInUser()
        .map { [it.id, length(it.username).alias("username")] }
        .<!DEPRECATION!>orderBy<!> { it.username.desc() }
}
