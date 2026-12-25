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

import com.kotlinorm.compiler.fir.dsl.function.FirSqlModifiers
import com.kotlinorm.compiler.fir.dsl.function.extensionReceiverClassId
import com.kotlinorm.compiler.fir.dsl.function.sqlFunctionKind
import com.kotlinorm.compiler.fir.dsl.function.sqlModifier
import com.kotlinorm.compiler.fir.dsl.referencesRow
import com.kotlinorm.compiler.fir.utils.argumentValue
import com.kotlinorm.compiler.fir.utils.callable
import com.kotlinorm.compiler.fir.utils.isKPojoLikeType
import com.kotlinorm.compiler.utils.FunctionKind
import com.kotlinorm.compiler.utils.KTableForConditionClassId
import com.kotlinorm.compiler.utils.KotlinSqlFunctionKind
import com.kotlinorm.compiler.utils.KotlinSqlFunctionRule
import com.kotlinorm.compiler.utils.KotlinSqlFunctionRules
import com.kotlinorm.compiler.utils.KotlinStdlib
import com.kotlinorm.compiler.utils.KronosFunctionAnnotationFqName
import com.kotlinorm.compiler.utils.MappingAnnotations
import com.kotlinorm.compiler.utils.StringClassId
import org.jetbrains.kotlin.fir.declarations.findArgumentByName
import org.jetbrains.kotlin.fir.declarations.getAnnotationByClassId
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirLiteralExpression
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirQualifiedAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirVarargArgumentsExpression
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.resolvedType
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.name.StandardClassIds

/**
 * Chooses a SQL function by the resolved receiver, declaration and overload.
 *
 * ```kotlin
 * User().select { [it.username.lowercase().alias("login")] }
 * ```
 *
 * SQL-function representation of the standard-library call
 *
 * ```kotlin
 * compiledFunction("lower", compiledColumn(it, "username"))
 * ```
 *
 * This shows the function operand only, not the complete projection callback. Here username is a non-null
 * String. An application function with the same spelling must not inherit the standard-library mapping.
 */
internal class FirSqlFunctionResolver(private val scalar: FirScalarExpressionResolver) {
    private val calls get() = scalar.calls

    /**
     * Resolve a complete modifier chain before handling individual calls. For a plain call,
     * distinguish registered SQL functions from operations mapped through a typed receiver.
     */
    fun resolve(call: FirFunctionCall): Scalar? {
        val symbol = call.callable() as? FirNamedFunctionSymbol ?: return null
        if (call.sqlModifier() != null) return FirSqlModifiers(scalar).resolve(call)
        val args = call.argumentList.arguments.flatMap {
            if (it is FirVarargArgumentsExpression) it.arguments else listOf(it)
        }
        if (symbol.sqlFunctionKind() != FunctionKind.OTHER) {
            return scopedFunction(call, symbol, args)
        }
        return receiverFunction(call, symbol, args)
    }

    /**
     * Resolve the SQL name from the registered function annotation, falling back to the resolved
     * Kotlin declaration name when the annotation supplies no override. Resolve each operand before
     * emitting the call.
     */
    private fun scopedFunction(
        call: FirFunctionCall,
        symbol: FirNamedFunctionSymbol,
        args: List<FirExpression>
    ): Scalar? {
        val annotation = symbol.fir.getAnnotationByClassId(ClassId.topLevel(KronosFunctionAnnotationFqName), calls.session)
        val annotationName = annotation?.findArgumentByName(MappingAnnotations.name) as? FirLiteralExpression
        val name = (annotationName?.value as? String)?.takeIf { it.isNotBlank() } ?: symbol.name.asString()
        val operands = args.map { argument(it) ?: return null }
        return emitFunction(call, name, operands)
    }

    /**
     * Emit a value-free function call when each argument is either known syntax or a slot.
     * Kotlin substring uses its start index twice in SQL. Keep that operand on the ordinary
     * path until a repeated placeholder can be represented without re-evaluating Kotlin.
     */
    private fun emitFunction(origin: FirExpression, name: String, operands: List<Scalar>): Scalar? {
        val values = captureArguments(name, operands)
        val bound = values.any(Scalar::requiresBindings)
        val site = if (values.all(Scalar::cacheable)) scalar.cacheSite(origin, "function", bound) else null
        val emitted = calls.function(origin, name, values.map(Scalar::expression), site ?: calls.text("")) ?: return null
        val label = if (name in substringFunctions) "substr" else name
        return Scalar(emitted, true, site != null, bound, label)
    }

    /**
     * Dialects may consume Kotlin-only arguments as literal syntax, as with Oracle repeat.
     * For column expressions leave the repeated substring start index unbound.
     */
    private fun captureArguments(name: String, operands: List<Scalar>): List<Scalar> {
        if (operands.none(Scalar::column)) return operands
        val values = ArrayList<Scalar>(operands.size)
        for ((index, value) in operands.withIndex()) {
            val repeatedStart = index == 1 && name in substringFunctions
            values.add(if (repeatedStart) value else scalar.capture(value))
        }
        return values
    }

    /**
     * Resolve SQL operands first, then permit independent Kotlin inputs as bound values.
     * Reject an unresolved row reference, entity field, or SQL helper because executing it
     * directly can read an example row or run a placeholder instead of emitting SQL.
     */
    private fun argument(expr: FirExpression): Scalar? {
        scalar.readOperand(expr)?.let { return it }
        if (expr.referencesRow(scalar.rows)) return null
        when (expr) {
            is FirPropertyAccessExpression -> {
                if (expr.explicitReceiver?.resolvedType?.isKPojoLikeType(calls.session) == true) return null
            }
            is FirFunctionCall -> {
                if (expr.sqlModifier() != null) return null
                val symbol = expr.callable() as? FirNamedFunctionSymbol ?: return null
                if (symbol.sqlFunctionKind() != FunctionKind.OTHER) return null
            }
            else -> return null
        }
        return Scalar(expr, false)
    }

    /**
     * Resolve calls on column expressions by their exact declaration. Try the supported Kotlin string
     * mappings first, then allow arithmetic only for calls from the known Kotlin and DSL packages.
     */
    private fun receiverFunction(
        call: FirFunctionCall,
        symbol: FirNamedFunctionSymbol,
        args: List<FirExpression>
    ): Scalar? {
        val owner = call.explicitReceiver ?: return null
        val left = scalar.readOperand(owner) ?: return null
        val id = symbol.callableId
        if (id.packageName == KotlinStdlib.text || id.classId == StringClassId) {
            kotlin(call, left)?.let { return it }
        }
        if (id.packageName != KotlinStdlib.root && id.packageName != KTableForConditionClassId.packageFqName) return null
        return binaryOperator(call, symbol.name, owner, args, left)
    }

    /**
     * Lower a recognized binary operation only if at least one operand belongs to SQL. Leave
     * operations on two independent Kotlin values for ordinary evaluation, and choose concatenation
     * for string addition.
     */
    private fun binaryOperator(
        call: FirFunctionCall,
        operator: Name,
        owner: FirExpression,
        args: List<FirExpression>,
        left: Scalar
    ): Scalar? {
        val operand = args.singleOrNull() ?: return null
        val right = argument(operand) ?: return null
        if (!left.column && !right.column) return null
        val name = operatorName(operator, owner, operand) ?: return null
        return emitFunction(call, name, listOf(left, right))
    }

    private fun operatorName(operator: Name, left: FirExpression, right: FirExpression): String? {
        val name = operator.asString()
        if (name == "plus" && (left.isStringType() || right.isStringType())) return "concat"
        return arithmeticNames[name]
    }

    private fun FirExpression.isStringType(): Boolean =
        (coneTypeOrNull as? ConeClassLikeType)?.lookupTag?.classId in stringTypes

    /**
     * Resolve the exact Kotlin overload before translating its arguments. A substring start
     * can itself be an arithmetic tree. Suppress projection slots throughout that subtree
     * because the generated SQL references the index twice.
     */
    fun kotlin(selector: FirQualifiedAccessExpression, receiver: Scalar): Scalar? {
        if (!receiver.column) return null
        val rule = kotlinRule(selector) ?: return null
        val args = (selector as? FirFunctionCall)?.argumentList?.arguments.orEmpty()
        if (!rule.acceptsArguments(args)) return null
        val name = rule.emittedName()
        val operands = args.take(rule.sqlValueArgumentCount).mapIndexed { index, arg ->
            val resolver = if (index == 0 && name in substringFunctions) {
                FirSqlFunctionResolver(scalar.withoutProjectionSlots())
            } else this
            resolver.argument(arg) ?: return null
        }
        return emitFunction(selector, name, listOf(receiver) + operands)
    }

    /**
     * Match the resolved Kotlin overload by its exact declaration, receiver, and arity.
     * A property getter and a function with the same name can have different SQL mappings.
     */
    private fun kotlinRule(selector: FirQualifiedAccessExpression): KotlinSqlFunctionRule? {
        val symbol = selector.callable() ?: return null
        val id = symbol.callableId ?: return null
        val function = symbol as? FirNamedFunctionSymbol
        val owner = function?.extensionReceiverClassId() ?: id.classId
        val parameterCount = function?.fir?.valueParameters?.size ?: 0
        return KotlinSqlFunctionRules.singleOrNull {
            it.callableFqName == id.asSingleFqName() && it.receiverFqName == owner?.asSingleFqName() &&
                it.valueParameterCount == parameterCount && it.propertyGetter == (selector is FirPropertyAccessExpression)
        }
    }

    /**
     * Some Kotlin overloads carry an ignoreCase flag that SQL cannot reproduce portably.
     * Omission uses the Kotlin default. An explicitly supplied false has the same meaning.
     */
    private fun KotlinSqlFunctionRule.acceptsArguments(args: List<FirExpression>): Boolean {
        if (args.size == sqlValueArgumentCount) return true
        if (!requiresFalseTrailingArgument || args.size != valueParameterCount) return false
        val flag = args.last().argumentValue()
        return (flag as? FirLiteralExpression)?.value == false
    }

    private fun KotlinSqlFunctionRule.emittedName(): String = when (kind) {
        KotlinSqlFunctionKind.Direct -> sqlFunctionName
        KotlinSqlFunctionKind.SubstringFrom -> "kotlin.substringFrom"
        KotlinSqlFunctionKind.SubstringRange -> "kotlin.substringRange"
    }

    private companion object {
        val substringFunctions = setOf("kotlin.substringFrom", "kotlin.substringRange")
        val arithmeticNames = mapOf("plus" to "add", "minus" to "sub", "times" to "mul", "div" to "div", "rem" to "mod")
        val stringTypes = setOf(StandardClassIds.String, StandardClassIds.CharSequence)
    }
}
