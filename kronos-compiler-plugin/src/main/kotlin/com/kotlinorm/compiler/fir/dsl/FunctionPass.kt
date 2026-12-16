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
        val declaration = symbol.fir
        val receiver = (declaration.receiverParameter?.typeRef as? FirResolvedTypeRef)?.coneType
        val receiverName = (receiver as? ConeClassLikeType)?.lookupTag?.classId?.asFqNameString()
        val args = call.argumentList.arguments.flatMap {
            if (it is FirVarargArgumentsExpression) it.arguments else listOf(it)
        }
        if (FunctionKind.resolve(receiverName) != FunctionKind.OTHER) {
            val annotation = declaration.getAnnotationByClassId(ClassId.topLevel(KronosFunctionAnnotationFqName), calls.session)
            val annotationName = annotation?.findArgumentByName(Name.identifier("name")) as? FirLiteralExpression
            val name = (annotationName?.value as? String)?.takeIf { it.isNotBlank() } ?: symbol.name.asString()
            val values = args.map { scalar.read(it)?.expression ?: return null }
            return Scalar(calls.function(call, name, values) ?: return null, true)
        }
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
        val right = scalar.read(args.singleOrNull() ?: return null) ?: return null
        if (!left.column && !right.column) return null
        val name = when (operator.asString()) {
            "plus" -> if ((listOf(owner) + args).any {
                    (it.coneTypeOrNull as? ConeClassLikeType)?.lookupTag?.classId?.asFqNameString() in stringTypes
                }) "concat" else "add"
            "minus" -> "sub"
            "times" -> "mul"
            "div" -> "div"
            "rem" -> "mod"
            else -> return null
        }
        return Scalar(calls.function(call, name, listOf(left.expression, right.expression)) ?: return null, true)
    }

    fun kotlin(selector: FirQualifiedAccessExpression, receiver: Scalar): Scalar? {
        if (!receiver.column) return null
        val symbol = selector.callable() ?: return null
        val id = symbol.callableId ?: return null
        val declaration = (symbol as? FirNamedFunctionSymbol)?.fir
        val extension = (declaration?.receiverParameter?.typeRef as? FirResolvedTypeRef)?.coneType
        val owner = (extension as? ConeClassLikeType)?.lookupTag?.classId ?: id.classId
        val args = (selector as? FirFunctionCall)?.argumentList?.arguments.orEmpty()
        val rule = KotlinSqlFunctionRules.singleOrNull {
            it.callableFqName == id.asSingleFqName() && it.receiverFqName == owner?.asSingleFqName() &&
                it.valueParameterCount == (declaration?.valueParameters?.size ?: 0) &&
                it.propertyGetter == (selector is FirPropertyAccessExpression)
        } ?: return null
        if (args.size != rule.sqlValueArgumentCount) {
            if (!rule.requiresFalseTrailingArgument || (args.lastOrNull() as? FirLiteralExpression)?.value != false) return null
        }
        val values = args.take(rule.sqlValueArgumentCount).map { scalar.read(it)?.expression ?: return null }
        val name = when (rule.kind) {
            KotlinSqlFunctionKind.Direct -> rule.sqlFunctionName
            KotlinSqlFunctionKind.SubstringFrom -> "kotlin.substringFrom"
            KotlinSqlFunctionKind.SubstringRange -> "kotlin.substringRange"
        }
        return Scalar(calls.function(selector, name, listOf(receiver.expression) + values) ?: return null, true)
    }

    private companion object {
        val stringTypes = setOf("kotlin.String", "kotlin.CharSequence")
    }
}
