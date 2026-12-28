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

package com.kotlinorm.compiler.fir.utils

import org.jetbrains.kotlin.diagnostics.KtDiagnosticFactory0
import org.jetbrains.kotlin.diagnostics.Severity
import org.jetbrains.kotlin.diagnostics.SourceElementPositioningStrategies
import org.jetbrains.kotlin.diagnostics.rendering.BaseDiagnosticRendererFactory

/** Kotlin 2.5.0 uses a concrete positioning strategy and the active PSI implementation. */
internal fun kronosDiagnostic(
    name: String,
    severity: Severity,
    renderer: BaseDiagnosticRendererFactory,
    declarationName: Boolean = false
): KtDiagnosticFactory0 {
    val strategy = if (declarationName) {
        SourceElementPositioningStrategies.DECLARATION_NAME
    } else {
        SourceElementPositioningStrategies.DEFAULT
    }
    return KtDiagnosticFactory0(name, severity, strategy, psiElement, renderer)
}

/** IDEA uses the unshaded IntelliJ class, whereas the embeddable CLI relocates it. */
private val psiElement = listOf("com.intellij.psi.PsiElement", "org.jetbrains.kotlin.com.intellij.psi.PsiElement")
    .firstNotNullOf { name ->
        try {
            Class.forName(name).kotlin
        } catch (_: ClassNotFoundException) {
            null
        }
    }
