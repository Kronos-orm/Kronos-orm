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

/**
 * Most database rows never expose their field list. Store the state directly
 * on that list so an unread row needs no AtomicReference. Reads stay lock-free.
 */
internal actual abstract class ColumnPublication<S : Any> actual constructor() {
    @Volatile
    private var state: S? = null

    protected actual fun publishedState(): S? = state

    /**
     * Only compare references and publish under this list's monitor. No field
     * creation, reflection, callbacks, equality or nested locks run here.
     */
    protected actual fun publishState(expected: S?, candidate: S): Boolean = synchronized(this) {
        if (state !== expected) return@synchronized false
        state = candidate
        true
    }
}
