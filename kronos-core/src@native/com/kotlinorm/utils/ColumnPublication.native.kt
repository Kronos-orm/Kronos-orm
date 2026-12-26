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

package com.kotlinorm.utils

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Native retains its existing atomic publication protocol across workers. */
@OptIn(ExperimentalAtomicApi::class)
internal actual abstract class ColumnPublication<S : Any> actual constructor() {
    private val state = AtomicReference<S?>(null)

    protected actual fun publishedState(): S? = state.load()
    protected actual fun publishState(expected: S?, candidate: S): Boolean =
        state.compareAndSet(expected, candidate)
}
