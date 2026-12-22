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

@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")

package com.kotlinorm.compiler.fir.utils

import org.jetbrains.kotlin.fir.declarations.FirRegularClass
import org.jetbrains.kotlin.fir.extensions.FirDeclarationGenerationExtension
import org.jetbrains.kotlin.fir.ownerGenerator

/**
 * FIR normally records ownership during classifier lookup. Projections and entity descriptor
 * objects are bound directly after lookup, so register their owner before publishing them.
 * Keep access to this Kotlin compiler internal confined to this helper.
 */
internal fun FirRegularClass.registerGenerator(generator: FirDeclarationGenerationExtension) {
    ownerGenerator = generator
}
