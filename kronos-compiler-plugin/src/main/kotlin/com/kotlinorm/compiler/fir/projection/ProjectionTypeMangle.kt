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

package com.kotlinorm.compiler.fir.projection

import java.security.MessageDigest
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.fir.types.ConeKotlinTypeProjection
import org.jetbrains.kotlin.fir.types.ProjectionKind


private const val PROJECTION_HASH_BYTE_COUNT = 8

/**
 * Generate a stable suffix from the source and projected fields. When the receiver
 * of an alias is unresolved, include the callback in the digest so unrelated queries
 * cannot replace one another's members while waiting for type refinement.
 */
internal fun mangleProjectionName(
    sourceType: ConeKotlinType,
    fields: List<KronosProjectionField>,
    pendingAlias: CharSequence?,
): String {
    val sourceClass = sourceType.renderForMangle()
    val raw = buildString {
        append(sourceClass)
        // Resolved models keep the existing name, independent of source formatting.
        if (pendingAlias != null) append("|pending:").append(pendingAlias.length).append(':').append(pendingAlias)
        fields.forEach { field ->
            append('|')
            // Include both names so an explicit alias differs from an automatically suffixed duplicate.
            append(field.requestedName.asString())
            append("->")
            append(field.name.asString())
            append(':')
            append(field.sourceName.asString())
            append(':')
            append(if (field.isSourceAlias) "source" else "expression")
            append(':')
            append(field.signature)
            append(':')
            append(field.type.renderForMangle())
        }
    }
    return stableHash(raw)
}

private fun stableHash(value: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
    return digest.take(PROJECTION_HASH_BYTE_COUNT).joinToString("") { byte -> "%02x".format(byte) }
}

/**
 * Render the resolved field type for the generated projection class name.
 * Fully qualified class names distinguish equally named classes in different
 * packages. Recurse into type arguments and keep variance, stars and nullability
 * so, for example, `List<String>` and `List<String?>` produce different class IDs.
 */
private fun ConeKotlinType.renderForMangle(): String {
    if (this !is ConeClassLikeType) return toString()
    val arguments = typeArguments.joinToString(",", prefix = "<", postfix = ">") { argument ->
        // A star has no resolved argument type or variance.
        val projection = argument as? ConeKotlinTypeProjection
        val type = projection?.type?.renderForMangle() ?: "*"
        when (projection?.kind) {
            ProjectionKind.IN -> "in $type"
            ProjectionKind.OUT -> "out $type"
            else -> type
        }
    }.takeUnless { typeArguments.isEmpty() }.orEmpty()
    return buildString {
        append(lookupTag.classId.asFqNameString())
        append(arguments)
        if (isMarkedNullable) append('?')
    }
}
