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

package com.kotlinorm.compiler.fir.resolvers

import com.kotlinorm.compiler.utils.extractDeclarationComment
import com.kotlinorm.compiler.utils.realStartOffset
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.declarations.FirClass
import org.jetbrains.kotlin.fir.declarations.FirDeclarationDataKey
import org.jetbrains.kotlin.fir.declarations.FirDeclarationDataRegistry
import org.jetbrains.kotlin.fir.declarations.FirFile
import org.jetbrains.kotlin.fir.resolve.transformers.FirDummyCompilerLazyDeclarationResolver
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirFileSymbol
import org.jetbrains.kotlin.fir.symbols.lazyDeclarationResolver
import org.jetbrains.kotlin.text

/**
 * Captures the entity table comment from the compiler's current source snapshot.
 *
 * ```kotlin
 * // KDoc on User reads “Customer accounts”.
 * data class User(val id: Long) : KPojo
 * ```
 *
 * Resolved result
 *
 * ```text
 * User.__tableComment → "Customer accounts"
 * ```
 *
 * An unsaved editor document may differ from the file on disk. Use the FIR file and declaration offsets
 * from the same compilation.
 */
@OptIn(SymbolInternals::class)
internal fun FirClass.captureTableComment(session: FirSession, file: FirFileSymbol?) {
    // Table comments are emitted only in compiled metadata. IDE diagnostics must not
    // read and cache an entire editor snapshot for each partially resolved class.
    if (session.lazyDeclarationResolver !== FirDummyCompilerLazyDeclarationResolver) return
    tableComment = readTableComment(file?.fir)
}

private object EntityComment : FirDeclarationDataKey()
private object SourceLines : FirDeclarationDataKey()
private var FirClass.tableComment: String? by FirDeclarationDataRegistry.data(EntityComment)
private var FirFile.commentSource: EntityCommentResolver? by FirDeclarationDataRegistry.data(SourceLines)

/** Some compilations omit declaration checkers. Reuse the same FIR source in that case. */
internal fun FirClass.resolvedTableComment(file: FirFile? = null): String = tableComment ?: readTableComment(file)

/**
 * Cache the source once per FIR file. If the file is missing or has no text,
 * declaration text starts at offset zero, independent of its offset in the file.
 */
private fun FirClass.readTableComment(file: FirFile?): String {
    val declaration = source ?: return ""
    val snapshot = file?.commentSnapshot()
        ?: return EntityCommentResolver(declaration.text).commentAt(0)
    val offset = declaration.startOffset
    if (offset < 0) return ""
    return snapshot.commentAt(offset, file.sourceFileLinesMapping?.getLineByOffset(offset))
}

/** Avoid re-reading a PSI document and re-splitting the same file for every entity. */
private fun FirFile.commentSnapshot(): EntityCommentResolver? {
    commentSource?.let { return it }
    val text = source?.text ?: return null
    return EntityCommentResolver(text).also { commentSource = it }
}

/**
 * Resolve a table's comment from the same text snapshot as its declaration.
 * Compiler line numbers take precedence. Without a line map use the same
 * CR, LF and CRLF rules as lines() so classic Mac source offsets also work.
 */
internal class EntityCommentResolver(private val text: CharSequence) {
    private val lines = text.lines()

    /** Invalid source positions cannot be associated with a nearby entity's comment. */
    fun commentAt(offset: Int, mappedLine: Int? = null): String {
        if (offset !in 0..text.length) return ""
        val line = mappedLine ?: text.subSequence(0, offset).lineSequence().count() - 1
        if (line !in lines.indices) return ""
        return extractDeclarationComment(lines, line..realStartOffset(lines, line)).orEmpty()
    }
}
