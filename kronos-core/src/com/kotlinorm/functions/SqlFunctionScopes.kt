/**
 * Copyright 2022-2025 kronos-orm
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

package com.kotlinorm.functions

/** SQL shorthand is available only on a Kronos expression receiver. */
@DslMarker
annotation class KronosSqlDsl

@KronosSqlDsl
interface SqlScalarScope

/** Conditions share this scope because HAVING supports aggregate expressions.
 * FIR checks the enclosing clause. */
interface SqlAggregateScope : SqlScalarScope

/** Aggregates whose input order matters, such as groupConcat. */
interface SqlOrderedAggregateScope : SqlAggregateScope

/** Ordered-set aggregates require WITHIN GROUP. */
interface SqlOrderedSetScope : SqlAggregateScope

interface SqlWindowScope : SqlOrderedAggregateScope, SqlOrderedSetScope
