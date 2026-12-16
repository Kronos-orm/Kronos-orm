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

package com.kotlinorm.compiler.fir.dsl

import com.kotlinorm.compiler.utils.FunctionKind
import com.kotlinorm.compiler.utils.KotlinSqlFunctionKind
import com.kotlinorm.compiler.utils.KotlinSqlFunctionRule
import com.kotlinorm.compiler.utils.KotlinSqlFunctionRules
import com.kotlinorm.compiler.utils.KronosFunctionAnnotationFqName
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
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.Name

/** Only a resolved SQL scope, standard library overload or supported operator can emit a SQL call. */
internal class FunctionPass(private val scalar: ScalarPass) {
    private val calls get() = scalar.calls

    fun resolve(call: FirFunctionCall): Scalar? {
        val symbol = call.callable() as? FirNamedFunctionSymbol ?: return null
        val receiverName = symbol.extensionClassId()?.asFqNameString()
        val args = call.argumentList.arguments.flatMap {
            if (it is FirVarargArgumentsExpression) it.arguments else listOf(it)
        }
        if (FunctionKind.resolve(receiverName) != FunctionKind.OTHER) {
            return scopedFunction(call, symbol, args)
        }
        return receiverFunction(call, symbol, args)
    }

    private fun FirNamedFunctionSymbol.extensionClassId(): ClassId? {
        val receiver = (fir.receiverParameter?.typeRef as? FirResolvedTypeRef)?.coneType
        return (receiver as? ConeClassLikeType)?.lookupTag?.classId
    }

    private fun scopedFunction(
        call: FirFunctionCall,
        symbol: FirNamedFunctionSymbol,
        args: List<FirExpression>
    ): Scalar? {
        val annotation = symbol.fir.getAnnotationByClassId(ClassId.topLevel(KronosFunctionAnnotationFqName), calls.session)
        val annotationName = annotation?.findArgumentByName(Name.identifier("name")) as? FirLiteralExpression
        val name = (annotationName?.value as? String)?.takeIf { it.isNotBlank() } ?: symbol.name.asString()
        val values = args.map { scalar.read(it)?.expression ?: return null }
        return Scalar(calls.function(call, name, values) ?: return null, true)
    }

    private fun receiverFunction(
        call: FirFunctionCall,
        symbol: FirNamedFunctionSymbol,
        args: List<FirExpression>
    ): Scalar? {
        val owner = call.explicitReceiver ?: return null
        val left = scalar.read(owner) ?: return null
        val id = symbol.callableId
        if (id.packageName.asString() == "kotlin.text" || id.classId?.asFqNameString() == "kotlin.String") {
            kotlin(call, left)?.let { return it }
        }
        if (id.packageName.asString() !in setOf("kotlin", "com.kotlinorm.beans.dsl")) return null
        return binaryOperator(call, symbol.name, owner, args, left)
    }

    private fun binaryOperator(
        call: FirFunctionCall,
        operator: Name,
        owner: FirExpression,
        args: List<FirExpression>,
        left: Scalar
    ): Scalar? {
        val argument = args.singleOrNull() ?: return null
        val right = scalar.read(argument) ?: return null
        if (!left.column && !right.column) return null
        val name = operatorName(operator, owner, argument) ?: return null
        return Scalar(calls.function(call, name, listOf(left.expression, right.expression)) ?: return null, true)
    }

    private fun operatorName(operator: Name, left: FirExpression, right: FirExpression): String? {
        val name = operator.asString()
        if (name == "plus" && (left.isStringType() || right.isStringType())) return "concat"
        return arithmeticNames[name]
    }

    private fun FirExpression.isStringType(): Boolean =
        (coneTypeOrNull as? ConeClassLikeType)?.lookupTag?.classId?.asFqNameString() in stringTypes

    fun kotlin(selector: FirQualifiedAccessExpression, receiver: Scalar): Scalar? {
        if (!receiver.column) return null
        val rule = kotlinRule(selector) ?: return null
        val args = (selector as? FirFunctionCall)?.argumentList?.arguments.orEmpty()
        if (!rule.acceptsArguments(args)) return null
        val values = args.take(rule.sqlValueArgumentCount).map { scalar.read(it)?.expression ?: return null }
        val name = rule.emittedName()
        return Scalar(calls.function(selector, name, listOf(receiver.expression) + values) ?: return null, true)
    }

    private fun kotlinRule(selector: FirQualifiedAccessExpression): KotlinSqlFunctionRule? {
        val symbol = selector.callable() ?: return null
        val id = symbol.callableId ?: return null
        val function = symbol as? FirNamedFunctionSymbol
        val owner = function?.extensionClassId() ?: id.classId
        val parameterCount = function?.fir?.valueParameters?.size ?: 0
        return KotlinSqlFunctionRules.singleOrNull {
            it.callableFqName == id.asSingleFqName() && it.receiverFqName == owner?.asSingleFqName() &&
                it.valueParameterCount == parameterCount && it.propertyGetter == (selector is FirPropertyAccessExpression)
        }
    }

    private fun KotlinSqlFunctionRule.acceptsArguments(args: List<FirExpression>): Boolean =
        args.size == sqlValueArgumentCount ||
            (requiresFalseTrailingArgument && (args.lastOrNull() as? FirLiteralExpression)?.value == false)

    private fun KotlinSqlFunctionRule.emittedName(): String = when (kind) {
        KotlinSqlFunctionKind.Direct -> sqlFunctionName
        KotlinSqlFunctionKind.SubstringFrom -> "kotlin.substringFrom"
        KotlinSqlFunctionKind.SubstringRange -> "kotlin.substringRange"
    }

    private companion object {
        val arithmeticNames = mapOf("plus" to "add", "minus" to "sub", "times" to "mul", "div" to "div", "rem" to "mod")
        val stringTypes = setOf("kotlin.String", "kotlin.CharSequence")
    }
}
