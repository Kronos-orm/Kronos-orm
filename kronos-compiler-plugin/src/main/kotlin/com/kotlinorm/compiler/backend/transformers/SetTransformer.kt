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

package com.kotlinorm.compiler.backend.transformers

import com.kotlinorm.compiler.core.ErrorReporter
import com.kotlinorm.compiler.core.KTableTransformer
import com.kotlinorm.compiler.core.buildFieldFromPropertyAccess
import com.kotlinorm.compiler.core.isSelectableTypeHintValue
import com.kotlinorm.compiler.core.safeSelectableValueExpression
import com.kotlinorm.compiler.core.setAssignMethodSymbol
import com.kotlinorm.compiler.core.setValueMethodSymbol
import com.kotlinorm.compiler.utils.extensionReceiver
import com.kotlinorm.compiler.utils.extensionReceiverArgument
import com.kotlinorm.compiler.utils.dispatchReceiverArgument
import com.kotlinorm.compiler.utils.getValueArgumentSafe
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.builders.IrBlockBuilder
import org.jetbrains.kotlin.ir.builders.irBlock
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irGet
import org.jetbrains.kotlin.ir.builders.irString
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.expressions.IrBlock
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrReturn
import org.jetbrains.kotlin.ir.expressions.IrStatementOrigin
import org.jetbrains.kotlin.ir.expressions.IrTypeOperatorCall
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.util.deepCopyWithSymbols

/**
 * Set Transformer
 *
 * Transform IR blocks in Kotlin code. It enriches the block by appending a field parameter mapping at the end.
 * @author: OUSC
 *
 * Roughly speaking, the transform will turn the following:
 *
 *     // file: Foo.kt
 *     ```kotlin
 *     fun <T: KPojo> T.foo() {
 *          val action: (KTableForSet<T>.(T) -> Unit) = { it: T ->
 *              it.username = "Hello World"
 *              it.password = "123456"
 *          }
 *          KTable<T>().action(this)
 *     }
 *     ```
 *
 * into the following equivalent representation:
 *
 *    // file: Foo.kt
 *     ```kotlin
 *     fun <T: KPojo> foo() {
 *          val action: (KTableForSet<T>.(T) -> Unit) = { it: T ->
 *              setValue(Field("username",...), "Hello World")
 *              setValue(Field("password",...), "123456")
 *              it.username = "Hello World"
 *              it.password = "123456"
 *          }
 *          KTable<T>().action(this)
 *    }
 *    ```
 */
class SetTransformer(
    private val pluginContext: IrPluginContext,
    irFunction: IrFunction,
    errorReporter: ErrorReporter
) : KTableTransformer(irFunction, errorReporter) {

    @OptIn(UnsafeDuringIrConstructionAPI::class)
    override fun visitBlock(expression: IrBlock): IrExpression {
        return if (expression.origin == null) {
            with(pluginContext) {
                DeclarationIrBuilder(pluginContext, irFunction.symbol).irBlock {
                    val stmts = putSetParamStatements(irFunction, expression)
                    expression.dropSelectableTypeHintAssignments()
                    +expression.statements
                    +stmts
                    super.visitBlock(expression)
                }
            }
        } else {
            super.visitBlock(expression)
        }
    }

    @OptIn(UnsafeDuringIrConstructionAPI::class)
    context(context: IrPluginContext, builder: IrBlockBuilder)
    private fun putSetParamStatements(
        irFunction: IrFunction,
        element: IrElement
    ): List<IrExpression> {
        val statements = mutableListOf<IrExpression>()
        fun receiver() = builder.irGet(irFunction.parameters.extensionReceiver!!)

        when (element) {
            is IrBlockBody -> {
                element.statements.forEach { statement ->
                    statements += putSetParamStatements(irFunction, statement)
                }
            }

            is IrBlock -> {
                if (element.origin == null) {
                    element.statements.forEach { statement ->
                        statements += putSetParamStatements(irFunction, statement)
                    }
                }
            }

            is IrTypeOperatorCall -> {
                statements += putSetParamStatements(irFunction, element.argument)
            }

            is IrReturn -> {
                statements += putSetParamStatements(irFunction, element.value)
            }

            is IrCall -> {
                // FIR has already recorded this assignment. Its source can still carry PLUSEQ.
                if (element.symbol.owner.fqNameWhenAvailable?.asString() == "com.kotlinorm.functions.compiledSet") {
                    return statements
                }
                val extReceiver = element.extensionReceiverArgument
                val dispReceiver = element.dispatchReceiverArgument

                when (element.origin) {
                    IrStatementOrigin.EQ -> {
                        val value = element.getValueArgumentSafe(0)
                        if ((value as? IrCall)?.symbol?.owner?.fqNameWhenAvailable?.asString() ==
                            "com.kotlinorm.functions.compiledAssignment") return statements
                        val fieldExpr = buildFieldFromPropertyAccess(element, errorReporter)
                        if (value != null) {
                            val valueExpression = value.safeSelectableValueExpression()
                            val setValueArgument = if (value.isSelectableTypeHintValue()) {
                                valueExpression
                            } else {
                                valueExpression.copySetRuntimeValue()
                            }
                            statements += builder.irCall(setValueMethodSymbol).apply {
                                dispatchReceiver = receiver()
                                arguments[1] = fieldExpr
                                arguments[2] = setValueArgument
                            }
                        }
                    }

                    IrStatementOrigin.PLUSEQ,
                    IrStatementOrigin.MINUSEQ -> {
                        val target = (extReceiver ?: dispReceiver) as? IrCall ?: return statements
                        val fieldExpr = buildFieldFromPropertyAccess(target, errorReporter)
                        val value = element.getValueArgumentSafe(0)
                        if (value != null) {
                            statements += builder.irCall(setAssignMethodSymbol).apply {
                                dispatchReceiver = receiver()
                                arguments[1] = builder.irString(if (element.origin == IrStatementOrigin.PLUSEQ) "+" else "-")
                                arguments[2] = fieldExpr
                                arguments[3] = value.copySetRuntimeValue()
                            }
                        }
                    }

                    else -> {}
                }
            }
        }

        return statements
    }

    private fun IrExpression.copySetRuntimeValue(): IrExpression {
        return deepCopyWithSymbols(initialParent = irFunction)
    }

    @OptIn(UnsafeDuringIrConstructionAPI::class)
    context(context: IrPluginContext)
    private fun IrBlock.dropSelectableTypeHintAssignments() {
        statements.removeAll { statement ->
            statement is IrCall && statement.origin == IrStatementOrigin.EQ &&
                statement.getValueArgumentSafe(0)?.isSelectableTypeHintValue() == true
        }
        statements.filterIsInstance<IrBlock>()
            .filter { it.origin == null }
            .forEach { statement ->
                statement.dropSelectableTypeHintAssignments()
            }
    }

}
