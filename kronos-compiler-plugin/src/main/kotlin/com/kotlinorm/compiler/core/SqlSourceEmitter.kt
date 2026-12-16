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

package com.kotlinorm.compiler.core

import com.kotlinorm.compiler.fir.SqlSourceExpr
import com.kotlinorm.compiler.fir.SqlSourcePlans
import com.kotlinorm.compiler.utils.irListOf
import com.kotlinorm.compiler.utils.kotlinSqlFunctionRuleOrNull
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.fir.backend.FirMetadataSource
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.builders.IrBuilderWithScope
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irGetObject
import org.jetbrains.kotlin.ir.builders.irString
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrGetValue
import org.jetbrains.kotlin.ir.expressions.IrWhen
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.defaultType
import org.jetbrains.kotlin.ir.util.deepCopyWithSymbols
import org.jetbrains.kotlin.ir.util.file
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid

/** Bind only source leaves, never infer SQL meaning from the compiler's synthetic null guards. */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext, builder: IrBuilderWithScope)
internal fun buildSourceExpression(
    function: IrFunction,
    expression: IrExpression,
    errors: ErrorReporter
): IrExpression? {
    val file = (function.file.metadata as? FirMetadataSource.File)?.fir ?: return null
    val plan = SqlSourcePlans.find(file.symbol, expression.startOffset, expression.endOffset) ?: return null
    val leaves = mutableListOf<IrExpression>()
    expression.acceptChildrenVoid(object : IrVisitorVoid() {
        override fun visitElement(element: IrElement) {
            if (element is IrExpression) leaves += element
            element.acceptChildrenVoid(this)
        }
    })

    fun wrap(kind: String, args: List<IrExpression>) = builder.irCall(conditionalExpressionSymbol).apply {
        dispatchReceiver = builder.irGetObject(kronosFunctionExpressionsSymbol)
        arguments[1] = builder.irString(kind)
        arguments[2] = irListOf(context.irBuiltIns.anyNType, args)
    }

    fun emit(node: SqlSourceExpr): IrExpression {
        val matches = leaves.filter { it.endOffset == node.end && it.startOffset >= node.start }
        return when (node.operation) {
            "COLUMN" -> {
                val getter = matches.filterIsInstance<IrCall>().firstOrNull { it.isKronosSourcePropertyAccess() }
                    ?: error("Cannot bind SQL column at ${node.start}")
                buildFieldFromPropertyAccess(getter, errors)
            }
            "VALUE" -> matches.firstOrNull {
                it is IrConst || it is IrGetValue || it is IrCall && it.startOffset == node.start
            }?.deepCopyWithSymbols() ?: error("Cannot bind Kotlin value at ${node.start}")
            "SAFE" -> {
                val selector = matches.filterIsInstance<IrCall>().firstOrNull { it.kotlinSqlFunctionRuleOrNull() != null }
                    ?: error("Unsupported safe SQL call at ${node.start}")
                val source = emit(node.operands.single())
                val rule = requireNotNull(selector.kotlinSqlFunctionRuleOrNull())
                val args = buildKotlinSqlFunctionArguments(rule, selector, source) { it.deepCopyWithSymbols() }
                builder.irCall(kronosFunctionCallArgsSymbol).apply {
                    dispatchReceiver = builder.irGetObject(kronosFunctionExpressionsSymbol)
                    arguments[1] = builder.irString(rule.sqlFunctionName)
                    arguments[2] = irListOf(context.irBuiltIns.anyNType, args)
                }
            }
            "CHOICE" -> {
                val choice = expression.deepCopyWithSymbols() as? IrWhen
                    ?: error("Expected a Kotlin conditional")
                require(choice.branches.size * 2 == node.operands.size + 1)
                choice.type = kronosFunctionExprClassSymbol.defaultType
                choice.branches.forEachIndexed { index, branch ->
                    val result = node.operands[minOf(2 * index + 1, node.operands.lastIndex)]
                    branch.result = wrap("VALUE", listOf(emit(result)))
                }
                choice
            }
            else -> wrap(node.operation, node.operands.map(::emit))
        }
    }
    return emit(plan)
}
