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
import org.jetbrains.kotlin.diagnostics.PositioningStrategyKinds
import org.jetbrains.kotlin.diagnostics.Severity
import org.jetbrains.kotlin.diagnostics.rendering.BaseDiagnosticRendererFactory

/** The compiler selects a PSI or light-tree strategy itself from the requested kind. */
internal fun kronosDiagnostic(
    name: String,
    severity: Severity,
    renderer: BaseDiagnosticRendererFactory,
    declarationName: Boolean = false
): KtDiagnosticFactory0 {
    val kind = if (declarationName) PositioningStrategyKinds.DECLARATION_NAME else PositioningStrategyKinds.DEFAULT
    return KtDiagnosticFactory0(name, severity, kind, renderer)
}
