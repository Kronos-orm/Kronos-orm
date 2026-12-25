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

import com.kotlinorm.annotations.Ignore
import com.kotlinorm.enums.IgnoreAction
import com.kotlinorm.interfaces.KPojo

class HydratedRecord : KPojo {
    val count: Int? = 9
    var rawText: String? = "original"
        get() = field?.uppercase()
        set(value) {
            field = value?.trim()
        }

    @Ignore([IgnoreAction.FROM_MAP])
    val ignored: String? = "default"
}

/**
 * Both mappers update the same instance through nullable field storage. Verify
 * that explicit null clears storage, absent or ignored keys preserve its value,
 * and only the safe mapper uses a codec for a mismatched numeric value.
 */
fun box(): String {
    val source = HydratedRecord()
    val direct = source.fromMapData<HydratedRecord>(
        mapOf("rawText" to " Ada ", "ignored" to "overwritten")
    )
    if (direct !== source) return "Fail: direct mapper returned another instance"
    if (direct.count != 9 || direct.ignored != "default") return "Fail: direct mapper updated an absent or ignored key"
    if (direct.rawText != " ADA ") return "Fail: direct mapper invoked the source setter"

    return verifySafeHydration(source)
}

/**
 * Decode a numeric value through the safe mapper, clear a nullable field and keep
 * ignored storage intact. The direct mapper must still bypass numeric conversion.
 */
private fun verifySafeHydration(source: HydratedRecord): String {
    val decoded = source.safeFromMapData<HydratedRecord>(
        mapOf("count" to 42L, "rawText" to null, "ignored" to "overwritten")
    )
    if (decoded !== source) return "Fail: safe mapper returned another instance"
    if (decoded.count != 42 || decoded.rawText != null || decoded.ignored != "default") {
        return "Fail: decoded fields were ${decoded.toDataMap()}"
    }

    // The same instance must now reject an incompatible Long when no codec is involved.
    source.fromMapData<HydratedRecord>(mapOf("count" to 12L))
    if (source.count != null) return "Fail: direct mapper decoded an incompatible value"
    return "OK"
}
