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

import com.kotlinorm.compiler.fir.dsl.condition.relatedColumn
import com.kotlinorm.compiler.fir.dsl.function.extensionReceiverClassId
import com.kotlinorm.compiler.fir.dsl.function.sqlFunctionKind
import com.kotlinorm.compiler.fir.dsl.function.sqlModifier
import com.kotlinorm.compiler.fir.utils.callable
import com.kotlinorm.compiler.fir.utils.castOperandOrNull
import com.kotlinorm.compiler.fir.utils.isKPojoLikeType
import com.kotlinorm.compiler.fir.utils.isQuantifiedQuery
import com.kotlinorm.compiler.fir.utils.isQuery
import com.kotlinorm.compiler.utils.CompiledHelper
import com.kotlinorm.compiler.utils.FunctionKind
import com.kotlinorm.compiler.utils.KTableForConditionClassId
import com.kotlinorm.compiler.utils.KotlinStdlib
import com.kotlinorm.compiler.utils.KotlinValueOperand
import com.kotlinorm.compiler.utils.StringClassId
import org.jetbrains.kotlin.fir.FirElement
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirQualifiedAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirSafeCallExpression
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol
import org.jetbrains.kotlin.fir.types.resolvedType
import org.jetbrains.kotlin.fir.visitors.FirDefaultVisitorVoid
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.name.StandardClassIds

/** Distinguish comparisons against SQL columns, scalar queries and captured Kotlin values. */
internal class FirPredicateOperandResolver(private val scalar: FirScalarExpressionResolver) {
    private val calls get() = scalar.calls

    /**
     * Resolve the whole operand before retaining a Kotlin value. The cast of a scalar subquery
     * supplies its Kotlin result type, while the SQL comparison still needs the query itself.
     * A failed row-dependent operand must never be evaluated against the placeholder row.
     */
    fun resolve(expr: FirExpression): Scalar? {
        expr.castOperandOrNull()?.let { inner ->
            if (inner.isQuery()) return Scalar(inner, false)
            resolve(inner)?.takeIf { it.column }?.let { return it }
            return expr.takeIf { isKotlinValue(it) }?.let { Scalar(it, false) }
        }
        scalar.relatedColumn(expr)?.let { return it }
        if (expr.isQuery() || expr.isQuantifiedQuery()) return Scalar(expr, false)
        scalar.read(expr)?.let { value ->
            // Bare references can include DSL properties. Only preserve the explicit value escape.
            if (value.column) return nativeOperand(expr, value)
            if (isKotlinValue(expr)) return value
            return null
        }
        return expr.takeIf { isKotlinValue(it) }?.let { Scalar(it, false) }
    }

    /**
     * Preserve captured Kotlin expressions as parameter values. Reject SQL placeholders and
     * ordinary row access so a predicate cannot read the placeholder entity by accident.
     * An explicit .value and the standard Char case conversions are evaluated in Kotlin.
     */
    fun isKotlinValue(expr: FirExpression): Boolean {
        if (expr is FirPropertyAccessExpression && expr.callable()?.callableId == KotlinValueOperand) return true
        if (hasSqlRowReference(expr)) return false
        if (expr is FirQualifiedAccessExpression && !isCapturedValue(expr)) return false
        if (expr !is FirFunctionCall) return true
        return expr.sqlModifier() == null && expr.sqlFunctionKind() == FunctionKind.OTHER
    }

    /** Local symbols can lack a callable ID. Reject unresolved names, DSL properties and entity fields. */
    private fun isCapturedValue(expr: FirQualifiedAccessExpression): Boolean {
        val symbol = expr.callable() ?: return false
        if (symbol.callableId?.classId == KTableForConditionClassId) return false
        return expr.explicitReceiver?.resolvedType?.isKPojoLikeType(calls.session) != true
    }

    /**
     * Look for row symbols outside subexpressions deliberately evaluated in Kotlin. Prune each
     * such subtree so .value remains effective both before and after a native Kotlin call.
     * Char case conversions on a direct field keep Kotlin's character mapping when bound.
     */
    private fun hasSqlRowReference(expr: FirExpression): Boolean {
        var found = false
        expr.accept(object : FirDefaultVisitorVoid() {
            override fun visitElement(element: FirElement) {
                if (!found) element.acceptChildren(this)
            }

            override fun visitPropertyAccessExpression(propertyAccessExpression: FirPropertyAccessExpression) {
                if (propertyAccessExpression.callable()?.callableId == KotlinValueOperand) return
                if (scalar.rows.contains(propertyAccessExpression)) found = true
                else visitElement(propertyAccessExpression)
            }

            override fun visitFunctionCall(functionCall: FirFunctionCall) {
                if (!functionCall.readsCharValue(functionCall.explicitReceiver)) visitElement(functionCall)
            }

            override fun visitSafeCallExpression(safeCallExpression: FirSafeCallExpression) {
                // The selector receiver in FIR is a synthetic checked subject. Use the
                // safe call's original receiver to identify the field and preserve null.
                val selector = safeCallExpression.selector as? FirFunctionCall
                if (selector?.readsCharValue(safeCallExpression.receiver) != true) visitElement(safeCallExpression)
            }
        })
        return found
    }

    /** Preserve the zero-argument stdlib Char overloads, including the Char-returning variants. */
    private fun FirFunctionCall.readsCharValue(receiver: FirExpression?): Boolean {
        if (directRowField(receiver) == null) return false
        val symbol = callable() as? FirNamedFunctionSymbol ?: return false
        val id = symbol.callableId
        return id.packageName == KotlinStdlib.text && id.classId == null && id.callableName in charCaseFunctions &&
            symbol.extensionReceiverClassId() == StandardClassIds.Char && symbol.fir.valueParameters.isEmpty()
    }

    /**
     * Bind a comparison on a native string operation to the source column's parameter base name.
     * The SQL function node is unchanged. Explicit SQL functions retain their declared name.
     */
    private fun nativeOperand(expr: FirExpression, value: Scalar): Scalar? {
        val field = nativeStringField(expr) ?: return value
        val name = field.callable()?.name?.asString() ?: return null
        val named = calls.emit(expr, CompiledHelper.NATIVE_OPERAND, value.expression, calls.text(name)) ?: return null
        return Scalar(named, true)
    }

    /** A safe call's selector uses a synthetic receiver. Read the source receiver instead. */
    private fun nativeStringField(expr: FirExpression): FirPropertyAccessExpression? {
        val selector = (if (expr is FirSafeCallExpression) expr.selector else expr) as? FirQualifiedAccessExpression
            ?: return null
        val id = selector.callable()?.callableId ?: return null
        if (id.packageName != KotlinStdlib.text && id.classId != StringClassId) return null
        return directRowField(if (expr is FirSafeCallExpression) expr.receiver else selector.explicitReceiver)
    }

    /** A captured object or a nested property cannot supply the current row's parameter name. */
    private fun directRowField(receiver: FirExpression?): FirPropertyAccessExpression? {
        val field = receiver as? FirPropertyAccessExpression ?: return null
        val row = field.explicitReceiver as? FirPropertyAccessExpression ?: return null
        return field.takeIf { scalar.rows.contains(row) }
    }

    private companion object {
        val charCaseFunctions = setOf("lowercase", "uppercase", "lowercaseChar", "uppercaseChar").mapTo(
            hashSetOf(), Name::identifier
        )
    }
}
