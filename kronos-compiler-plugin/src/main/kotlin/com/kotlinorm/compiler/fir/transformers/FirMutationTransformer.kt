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

@file:OptIn(SymbolInternals::class, UnresolvedExpressionTypeAccess::class)

package com.kotlinorm.compiler.fir.transformers

import com.kotlinorm.compiler.fir.dsl.condition.nullArgument
import com.kotlinorm.compiler.fir.dsl.referencesRow
import com.kotlinorm.compiler.fir.dsl.FirMutationBody
import com.kotlinorm.compiler.fir.dsl.MutationIncrement
import com.kotlinorm.compiler.fir.resolvers.FirScalarExpressionResolver
import com.kotlinorm.compiler.fir.resolvers.FirWriteValueResolver
import com.kotlinorm.compiler.fir.dsl.compiledCallSiteId
import com.kotlinorm.compiler.fir.utils.callable
import com.kotlinorm.compiler.fir.utils.queryOperandOfCast
import com.kotlinorm.compiler.fir.generators.typeOfExpression
import com.kotlinorm.compiler.utils.CompiledHelper
import org.jetbrains.kotlin.fir.expressions.FirBlock
import org.jetbrains.kotlin.fir.expressions.FirCallableReferenceAccess
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirStatement
import org.jetbrains.kotlin.fir.expressions.FirVariableAssignment
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.expressions.builder.buildVariableAssignment
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.types.isSubtypeOf
import org.jetbrains.kotlin.fir.types.resolvedType
import org.jetbrains.kotlin.fir.expressions.FirLiteralExpression
import com.kotlinorm.compiler.fir.resolvers.isBindableWriteScalar

/**
 * Rewrites row assignments inside update callbacks.
 *
 * ```kotlin
 * User().where { it.id == id }.update { it.age = nextAge }
 * ```
 *
 * The update assignment records a write to the age column with nextAge as its value.
 * [FirMutationBody] preserves the callback's control flow and verifies the assignment target.
 */
internal class FirMutationTransformer(private val scalar: FirScalarExpressionResolver, private val scope: () -> FirExpression) {

    private val values = FirWriteValueResolver(scalar)

    /** Replace assignments as a unit while retaining branch, loop and return targets. */
    fun assignments(body: FirBlock, sqlOnly: Boolean): FirBlock? =
        FirMutationBody(
            scalar.rows, sqlOnly, ::assignment, ::increment
        ).rewrite(body)

    // FirMutationBody already verified the receiver symbol. An implicit receiver inside
    // apply/run/with is stored in dispatchReceiver even when explicitReceiver is absent.
    private fun targetField(target: FirPropertyAccessExpression): FirFunctionCall? {
        val name = target.callable()?.name?.asString() ?: return null
        val receiver = target.explicitReceiver ?: target.dispatchReceiver ?: return null
        return scalar.calls.emit(target, CompiledHelper.COLUMN, receiver, scalar.calls.text(name))
    }

    /** Both row.age and row::age identify a column. Other receivers cannot be incremented. */
    private fun incrementField(target: FirExpression): FirFunctionCall? = when (target) {
        is FirPropertyAccessExpression -> targetField(target)
        is FirCallableReferenceAccess -> values.referenceField(target, null)
        else -> null
    }

    /**
     * Record a compound assignment to the verified row column.
     *
     * A set callback records the direction and the increment separately. An update or conflict
     * callback records the full SQL expression so the database reads the current column value.
     */
    private fun increment(
        call: FirFunctionCall,
        operation: MutationIncrement,
        sqlOnly: Boolean
    ): FirFunctionCall? {
        val target = call.explicitReceiver ?: return null
        val field = incrementField(target) ?: return null
        val argument = call.argumentList.arguments.singleOrNull() ?: return null
        if (!sqlOnly) {
            val sign = scalar.calls.text(operation.sign)
            return scalar.calls.emit(call, CompiledHelper.INCREMENT, scope(), sign, field, argument)
        }
        // A conflict callback distinguishes the current row from the incoming insert row here.
        val current = scalar.read(target)?.expression ?: return null
        val amount = values.scalarValue(argument) ?: return null
        val value = scalar.calls.function(call, operation.sqlFunction, listOf(current, amount)) ?: return null
        return scalar.calls.emit(call, CompiledHelper.SET, scope(), field, value)
    }

    /**
     * Resolve the value for one row assignment after the target symbol has been checked.
     *
     * Update callbacks record the SQL write without invoking an entity setter. The set callback
     * retains the setter for ordinary Kotlin values and shares the evaluated value with the recorder.
     * A scalar subquery cast is a SQL type hint, so handing the query to a Kotlin setter is invalid.
     */
    private fun assignment(statement: FirVariableAssignment, sqlOnly: Boolean): FirStatement? {
        val target = statement.lValue as? FirPropertyAccessExpression ?: return null
        val field = targetField(target) ?: return null
        val rhs = statement.rValue
        val query = rhs.queryOperandOfCast(scalar.calls.session)
        if (query != null) {
            return sqlAssignment(target, field, rhs, query)
        }
        if (sqlOnly) {
            return compiledScalarAssignment(field, rhs) ?: sqlAssignment(target, field, rhs, null)
        }
        // An ordinary .set callback has a real Kotlin setter and exposes the field's
        // named parameter to hooks and patches. Record the RHS once, then return it
        // to that setter. Only a SQL-only .update callback owns anonymous SET slots.
        val recorded = scalar.calls.emit(rhs, CompiledHelper.ASSIGNMENT, scope(), field, rhs) ?: return null
        return buildVariableAssignment {
            source = statement.source
            lValue = target
            rValue = recorded
        }
    }

    /**
     * Emit a scalar assignment slot for a captured Kotlin scalar. SQL expressions, generic
     * values, value classes and user-defined values retain the established path so their
     * Field/Codec behavior is unchanged. Nullable primitive and String values keep their resolved
     * KType in the slot binding. The RHS remains a single evaluated argument.
     */
    private fun compiledScalarAssignment(
        field: FirFunctionCall,
        rhs: FirExpression
    ): FirFunctionCall? {
        if (rhs is FirLiteralExpression || rhs.referencesRow(scalar.rows)) return null
        val type = rhs.resolvedType
        if (!rhs.isBindableWriteScalar()) return null
        val callSiteId = rhs.compiledCallSiteId("set") ?: return null
        val sourceType = typeOfExpression(scalar.calls.session, type) ?: return null
        val scope = this.scope()
        val calls = scalar.calls
        return calls.emit(
            rhs,
            CompiledHelper.SET_SLOT,
            scope,
            calls.text(callSiteId),
            field,
            rhs,
            sourceType,
            nullArgument()
        )
    }

    /**
     * SQL writes omit the Kotlin setter. Check the original expression's type
     * before unwrapping a scalar query cast or lowering a column expression.
     */
    private fun sqlAssignment(
        target: FirPropertyAccessExpression,
        field: FirFunctionCall,
        rhs: FirExpression,
        query: FirExpression?,
    ): FirFunctionCall? {
        if (!rhs.resolvedType.isSubtypeOf(target.resolvedType, scalar.calls.session)) return null
        val value = query ?: values.scalarValue(rhs) ?: return null
        return scalar.calls.emit(rhs, CompiledHelper.SET, scope(), field, value)
    }
}
