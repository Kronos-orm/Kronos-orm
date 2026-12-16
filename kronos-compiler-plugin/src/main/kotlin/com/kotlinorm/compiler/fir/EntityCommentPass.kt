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

package com.kotlinorm.compiler.fir

import com.kotlinorm.compiler.utils.extractDeclarationComment
import com.kotlinorm.compiler.utils.realStartOffset
import org.jetbrains.kotlin.fir.declarations.FirClass
import org.jetbrains.kotlin.fir.declarations.FirDeclarationDataKey
import org.jetbrains.kotlin.fir.declarations.FirDeclarationDataRegistry
import org.jetbrains.kotlin.fir.declarations.FirFile
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirFileSymbol
import org.jetbrains.kotlin.text

private object EntityComment : FirDeclarationDataKey()
private object SourceLines : FirDeclarationDataKey()
private var FirClass.tableComment: String? by FirDeclarationDataRegistry.data(EntityComment)
private var FirFile.commentLines: List<String>? by FirDeclarationDataRegistry.data(SourceLines)

/** The compiler owns the current document, including unsaved PSI and in-memory LightTree sources. */
@OptIn(SymbolInternals::class)
internal fun FirClass.captureTableComment(file: FirFileSymbol?) {
    tableComment = readTableComment(file?.fir)
}

/** Some compilations omit declaration checkers. Reuse the same FIR source in that case. */
internal fun FirClass.resolvedTableComment(file: FirFile?): String = tableComment ?: readTableComment(file)

private fun FirClass.readTableComment(file: FirFile?): String {
    val declaration = source ?: return ""
    if (file == null) return declaration.text?.lines()?.commentAt(0).orEmpty()
    val lines = file.commentLines ?: file.source?.text?.lines()?.also { file.commentLines = it }
        ?: return declaration.text?.lines()?.commentAt(0).orEmpty()
    val offset = declaration.startOffset
    if (offset < 0) return ""
    val line = file.sourceFileLinesMapping?.getLineByOffset(offset)
        ?: file.source?.text?.takeIf { offset <= it.length }?.subSequence(0, offset)?.count { it == '\n' }
        ?: return ""
    return lines.commentAt(line)
}

private fun List<String>.commentAt(line: Int): String {
    if (line !in indices) return ""
    return extractDeclarationComment(this, line..realStartOffset(this, line)).orEmpty()
}
