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

package com.kotlinorm.compiler.fir.ide

import org.jetbrains.kotlin.KtPsiSourceElement
import org.jetbrains.kotlin.KtSourceElement

/** LSP supplies unshaded PSI, including temporary copies while completing an expression. */
internal fun KtSourceElement.projectionCallbackText(): String? = (this as? KtPsiSourceElement)?.psi?.text

/** The official server runs without IDEA's documentation and editor extension points. */
internal fun hasProjectionNavigationHost(source: KtSourceElement? = null): Boolean =
    source is KtPsiSourceElement && source.psi.isValid && !source.psi.project.isDisposed
