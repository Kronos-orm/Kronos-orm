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

package com.kotlinorm.compiler.fir.resolvers

import com.kotlinorm.compiler.fir.dsl.condition.IterableCondition
import com.kotlinorm.compiler.fir.dsl.condition.gatedCondition
import com.kotlinorm.compiler.fir.dsl.referencesRow
import com.kotlinorm.compiler.fir.utils.callable
import com.kotlinorm.compiler.fir.utils.collectionLiteralItemsOrNull
import com.kotlinorm.compiler.fir.utils.isBooleanNot
import com.kotlinorm.compiler.fir.utils.isMembershipSource
import com.kotlinorm.compiler.fir.utils.isQuery
import com.kotlinorm.compiler.fir.utils.lastExpression
import com.kotlinorm.compiler.fir.utils.projectionStatementOrNull
import com.kotlinorm.compiler.utils.CompiledHelper
import com.kotlinorm.compiler.utils.KTableForConditionClassId
import com.kotlinorm.compiler.utils.KotlinStdlib
import com.kotlinorm.compiler.utils.PredicateGate
import org.jetbrains.kotlin.fir.FirElement
import org.jetbrains.kotlin.fir.expressions.FirAnonymousFunctionExpression
import org.jetbrains.kotlin.fir.expressions.FirCollectionLiteral
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirLiteralExpression
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirReturnExpression
import org.jetbrains.kotlin.fir.expressions.FirStatement
import org.jetbrains.kotlin.fir.expressions.builder.buildBlock
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.types.resolvedType
import org.jetbrains.kotlin.fir.visitors.FirDefaultVisitorVoid
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.util.OperatorNameConventions

/**
 * Lower invokes such as it.name.startsWith(prefix) or it.age in 18..65.
 * A matching function name is only meaningful on the supported resolved callable.
 */
internal class FirPredicateCallResolver(
    private val scalar: FirScalarExpressionResolver,
    private val scope: () -> FirExpression,
    private val operands: FirPredicateOperandResolver,
    private val predicate: (FirExpression, Boolean) -> FirExpression?,
    private val emit: (FirExpression, String, FirExpression, FirExpression, Boolean) -> FirExpression?
) {
    private val calls get() = scalar.calls

    /**
     * Separate predicate combinators from comparison operators. Use resolved callable identities
     * before interpreting each overload so Kotlin operations of the same spelling keep their meaning.
     */
    fun resolve(call: FirFunctionCall, negated: Boolean): FirExpression? {
        val id = call.callable()?.callableId ?: return null
        val method = id.callableName
        if (method in iterablePredicates) {
            return IterableCondition(scalar, scope).resolve(call, negated)
        }
        val args = call.argumentList.arguments
        val dsl = id.classId == KTableForConditionClassId
        if (dsl && method == exists) {
            val query = args.singleOrNull() ?: return null
            return calls.emit(call, CompiledHelper.EXISTS, scope(), query, calls.text(if (negated) "NOT_EXISTS" else "EXISTS"))
        }
        if (id == KotlinStdlib.runFunction && call.explicitReceiver == null) {
            return runtimeBlock(call, negated)
        }
        val receiver = call.explicitReceiver ?: return null
        if (id.isBooleanNot()) return predicate(receiver, !negated)
        if (dsl && method == asSql && !receiver.referencesRow(scalar.rows)) {
            return calls.emit(call, CompiledHelper.RAW_CONDITION, scope(), receiver)
        }
        PredicateGate.resolve(id)?.let { gate ->
            val test = args.singleOrNull() ?: return null
            if (test.referencesRow(scalar.rows)) return null
            return gatedCondition(call, test, predicate(receiver, negated) ?: return null, gate == PredicateGate.EXCLUDE_IF)
        }
        if (method == OperatorNameConventions.CONTAINS) {
            closedRange(call, negated)?.let { return it }
            if (dsl || id.packageName == KotlinStdlib.collections) {
                val argument = args.singleOrNull() ?: return null
                if (receiver.isQuery()) {
                    tupleItems(argument)?.let { return tupleMembership(call, receiver, it, negated) }
                }
                val column = operands.resolve(argument)?.takeIf { it.column }
                if (column != null && receiver.isMembershipSource() && !receiver.referencesRow(scalar.rows)) {
                    return emit(call, "IN", column.expression, receiver, negated)
                }
            }
        }
        val argument = patternArgument(id, args) ?: return null
        return comparePattern(call, id, receiver, argument, negated)
    }

    /**
     * Preserve the Kotlin prefix of a run block and lower its returned predicate. A prefix that
     * depends on a row, or a return targeting another lambda, cannot be moved into this expression.
     */
    private fun runtimeBlock(call: FirFunctionCall, negated: Boolean): FirExpression? {
        val argument = call.argumentList.arguments.singleOrNull()?.projectionStatementOrNull()
            as? FirAnonymousFunctionExpression ?: return null
        val lambda = argument.anonymousFunction
        val body = lambda.body ?: return null
        val last = body.statements.lastOrNull() ?: return null
        val end = last as? FirReturnExpression
        if (end != null && end.target.labeledElement !== lambda) return null

        // A multi-statement inline lambda can retain local declarations and their symbol identities.
        // Decline nested returns because their target would disappear with the original run call.
        val prefix = body.statements.dropLast(1)
        if (prefix.any { !isSafeRuntimePrefix(it) }) return null
        val value = predicate(body.lastExpression() as? FirExpression ?: return null, negated) ?: return null
        if (prefix.isEmpty()) return value
        return buildBlock {
            source = call.source
            coneTypeOrNull = value.resolvedType
            statements += prefix
            statements += value
        }
    }

    /**
     * Keep the Kotlin prefix only when none of its statements reads the placeholder row or
     * carries an explicit return target. Both checks also apply inside local initializers.
     */
    private fun isSafeRuntimePrefix(statement: FirStatement): Boolean {
        var safe = true
        statement.accept(object : FirDefaultVisitorVoid() {
            override fun visitElement(element: FirElement) {
                if (safe) element.acceptChildren(this)
            }

            override fun visitReturnExpression(returnExpression: FirReturnExpression) {
                safe = false
            }

            override fun visitPropertyAccessExpression(propertyAccessExpression: FirPropertyAccessExpression) {
                if (scalar.rows.contains(propertyAccessExpression)) safe = false
                else visitElement(propertyAccessExpression)
            }
        })
        return safe
    }

    /** Accept tuple syntax and explicit standard-library list/array construction only. */
    private fun tupleItems(expression: FirExpression): List<FirStatement>? {
        if (expression is FirCollectionLiteral) return expression.argumentList.arguments
        val id = (expression as? FirFunctionCall)?.callable()?.callableId ?: return null
        if (id !in KotlinStdlib.tupleFactories) return null
        return expression.collectionLiteralItemsOrNull()
    }

    /**
     * Resolve all tuple elements to columns before emitting the condition. Tuple membership
     * requires at least two fields, in the same order as the subquery's projection.
     */
    private fun tupleMembership(
        call: FirFunctionCall,
        receiver: FirExpression,
        tuple: List<FirStatement>,
        negated: Boolean
    ): FirExpression? {
        if (tuple.size < 2) return null
        val fields = tuple.map {
            // Core's tuple constructor consumes Fields. General SQL function operands
            // cannot be passed through its vararg parameter.
            val field = it.projectionStatementOrNull() as? FirPropertyAccessExpression ?: return null
            val owner = field.explicitReceiver as? FirPropertyAccessExpression ?: return null
            if (!scalar.rows.contains(owner)) return null
            scalar.read(field)?.takeIf { it.column }?.expression ?: return null
        }
        val args = calls.varargs(CompiledHelper.TUPLE_MEMBERSHIP, fields) ?: return null
        val kind = calls.text(if (negated) "NOT_IN" else "IN")
        return calls.emit(call, CompiledHelper.TUPLE_MEMBERSHIP, scope(), receiver, kind, args)
    }

    private fun patternArgument(id: CallableId, args: List<FirExpression>): FirExpression? {
        val text = id.packageName == KotlinStdlib.text
        if (id.classId != KTableForConditionClassId && !text) return null
        if (args.size == 1) return args.first()
        // Kotlin text operations also accept an explicit ignoreCase = false.
        if (!text || args.size != 2) return null
        return if ((args.last() as? FirLiteralExpression)?.value == false) args.first() else null
    }

    /**
     * Choose an operator allowed by the declared callable and normalize side order. Text methods
     * consume a column on the receiver; collection membership can instead put it in the argument.
     */
    private fun comparePattern(
        call: FirFunctionCall,
        id: CallableId,
        receiver: FirExpression,
        argument: FirExpression,
        negated: Boolean
    ): FirExpression? {
        val source = operands.resolve(receiver) ?: return null
        if (id.classId == KTableForConditionClassId && id.callableName in rangePredicates
            && argument is FirFunctionCall && hasValueBounds(argument) && source.column
        ) {
            return emit(call, dslMethods.getValue(id.callableName.asString()), source.expression, argument, negated)
        }
        val value = operands.resolve(argument) ?: return null
        val dsl = id.classId == KTableForConditionClassId
        val name = id.callableName.asString()
        if (!source.column) {
            // The collection or selectable is the Kotlin receiver of contains. SQL places
            // the column on the left of IN. A text predicate keeps the receiver on the left.
            if (!dsl || name != "contains" || !value.column || !receiver.isMembershipSource()) return null
            return emit(call, "IN", value.expression, source.expression, negated)
        }
        val operators = if (dsl) dslMethods else textMethods
        val kind = operators[name] ?: return null
        return emit(call, kind, source.expression, value.expression, negated)
    }

    // A progression or an open-ended range may have a different upper bound or step.
    private fun closedRange(call: FirFunctionCall, negated: Boolean): FirExpression? {
        val range = closedRangeReceiver(call) ?: return null
        if (!hasValueBounds(range)) return null
        val value = operands.resolve(call.argumentList.arguments.singleOrNull() ?: return null)
            ?.takeIf { it.column } ?: return null
        return emit(call, "BETWEEN", value.expression, range, negated)
    }

    private fun hasValueBounds(range: FirFunctionCall): Boolean {
        val start = range.explicitReceiver ?: return false
        val end = range.argumentList.arguments.singleOrNull() ?: return false
        return operands.isKotlinValue(start) && operands.isKotlinValue(end)
    }

    private fun isRangeContains(call: FirFunctionCall): Boolean {
        val id = call.callable()?.callableId ?: return false
        return id.callableName == OperatorNameConventions.CONTAINS &&
            (id.classId == KTableForConditionClassId || id.packageName == KotlinStdlib.ranges)
    }

    private fun closedRangeReceiver(call: FirFunctionCall): FirFunctionCall? {
        if (!isRangeContains(call)) return null
        val range = call.explicitReceiver as? FirFunctionCall ?: return null
        val id = range.callable()?.callableId ?: return null
        if (id.callableName != OperatorNameConventions.RANGE_TO || id.packageName !in KotlinStdlib.rangePackages) return null
        return range
    }

    private companion object {
        val iterablePredicates = setOf("any", "all", "none").mapTo(hashSetOf(), Name::identifier)
        val rangePredicates = setOf("between", "notBetween").mapTo(hashSetOf(), Name::identifier)
        val exists = Name.identifier("exists")
        val asSql = Name.identifier("asSql")
        val textMethods = mapOf("contains" to "CONTAINS", "startsWith" to "STARTS", "endsWith" to "ENDS")
        val dslMethods = textMethods + mapOf(
            "notBetween" to "NOT_BETWEEN", "notLike" to "NOT_LIKE", "notRegexp" to "NOT_REGEXP",
            "between" to "BETWEEN", "like" to "LIKE", "regexp" to "REGEXP")
    }
}
