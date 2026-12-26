/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License").
 * You may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

@file:OptIn(UnsafeDuringIrConstructionAPI::class)
@file:Suppress("DEPRECATION")

package com.kotlinorm.compiler.backend.transformers

import com.kotlinorm.compiler.backend.transformers.StaticQueryLowering.Inputs
import com.kotlinorm.compiler.utils.CompiledHelper
import com.kotlinorm.compiler.utils.FieldFqName
import com.kotlinorm.compiler.utils.KPojoFqName
import com.kotlinorm.compiler.utils.KTableForConditionFqName
import com.kotlinorm.compiler.utils.KotlinStdlib
import com.kotlinorm.compiler.utils.StringFqName
import com.kotlinorm.compiler.utils.SyntaxSqlExprFqName
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.ir.builders.IrBuilderWithScope
import org.jetbrains.kotlin.ir.builders.irBlock
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irGet
import org.jetbrains.kotlin.ir.builders.irImplicitCast
import org.jetbrains.kotlin.ir.builders.irTemporary
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrValueParameter
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrReturn
import org.jetbrains.kotlin.ir.symbols.IrClassSymbol
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.util.kotlinFqName
import org.jetbrains.kotlin.ir.util.properties
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.name.StandardClassIds

/**
 * Match the whole WHERE recorder before changing any IR. For (a && b) || c,
 * publish a single Binary tree and emit the three bind calls in that exact
 * order. Each logical node reads its two known children once. There is no
 * runtime visitor, argument array, per-leaf cache, or additional callback.
 *
 * Keep the original WHERE receiver. A custom column getter can establish a
 * correlated alias, and even a plain collection can run code in isEmpty().
 */
internal class StaticPredicateLowering(
    private val context: IrPluginContext,
    private val emitter: StaticQueryAstEmitter
) {
    /** Replace only a fully matched recorder, preserving its enclosing return when present. */
    fun lower(file: IrFile, where: IrCall, callback: StaticQueryCallback): IrCall? {
        val lambda = callback.function
        val body = lambda.body as? IrBlockBody ?: return null
        val statement = body.predicateStatement() ?: return null
        val root = callback.recorder
        val scope = callback.scope
        val row = callback.row
        val source = row.physicalSource() ?: return null
        val finish = filter ?: return null
        val plan = Matcher(scope, row, source).branch(root, 0) ?: return null
        val syntax = emitter.emit(file, root, plan.syntax) ?: return null
        val builder = DeclarationIrBuilder(context, lambda.symbol, root.startOffset, root.endOffset)
        // Emit the entire replacement before changing the original callback.
        val bound = builder.irCall(finish)
        bound.arguments[0] = root.arguments[0]
        bound.arguments[1] = plan.emit(builder, syntax)
        if (statement is IrReturn) statement.value = bound else body.statements[0] = bound
        return where
    }

    /** A callback containing any other statement must retain its original evaluation order. */
    private fun IrBlockBody.predicateStatement() =
        statements.singleOrNull()?.takeIf { it is IrReturn || it is IrCall }

    /** A row with unresolved or computed columns must retain its dynamic recorder. */
    private fun IrValueParameter.physicalSource(): IrClass? {
        val source = type.classOrNull?.owner ?: return null
        return source.takeIf { it.canResolvePhysicalColumns() }
    }

    /** Compiler-only generator. Its captured IR is never stored in the syntax initializer. */
    private class Plan(val syntax: StaticQueryAst, val emit: (IrBuilderWithScope, IrExpression) -> IrExpression)

    private inner class Matcher(
        private val scope: IrValueParameter,
        private val row: IrValueParameter,
        private val source: IrClass
    ) {
        private var leaves = 0
        private val names = mutableMapOf<String, Int>()

        /** The root filter takes the scope as an extra first argument. Nested operators do not. */
        fun branch(call: IrCall, depth: Int): Plan? {
            if (depth >= MAX_STATIC_PREDICATE_DEPTH) return null
            val start = if (depth == 0) 1 else 0
            val inputs = Inputs(call, source)
            if (!inputs.site(start)) return null
            val operator = inputs.connective(start + 1) ?: return null
            return logicalPlan(call, operator, start, depth)
        }

        /**
         * Match left before right to reserve parameter names in source order.
         * During emission each child references the same temporary parent, even
         * when an empty collection changes the resulting logical expression.
         */
        private fun logicalPlan(call: IrCall, operator: IrClassSymbol, start: Int, depth: Int): Plan? {
            val bind = logical ?: return null
            val left = leftGetter ?: return null
            val right = rightGetter ?: return null
            val lhs = child(call.arguments[start + 2], depth + 1) ?: return null
            val rhs = child(call.arguments[start + 3], depth + 1) ?: return null
            return Plan(StaticQueryAst.Logical(lhs.syntax, operator, rhs.syntax)) { builder, reference ->
                builder.irBlock(resultType = bind.owner.returnType) {
                    val parent = irTemporary(irImplicitCast(reference, bind.owner.parameters[0].type))
                    fun read(getter: IrSimpleFunctionSymbol) = irCall(getter).apply { arguments[0] = irGet(parent) }
                    val first = lhs.emit(this, read(left))
                    val second = rhs.emit(this, read(right))
                    +irCall(bind).apply {
                        arguments[0] = irGet(parent)
                        arguments[1] = first
                        arguments[2] = second
                    }
                }
            }
        }

        /** Logical nodes recurse without consuming the leaf budget. A leaf must read this WHERE scope. */
        private fun child(expression: IrExpression?, depth: Int): Plan? {
            val call = expression as? IrCall ?: return null
            if (call.matches(CompiledHelper.LOGICAL_PREDICATE, 4)) return branch(call, depth)
            if (++leaves > MAX_STATIC_PREDICATE_LEAVES || call.arguments.size < 2 || !call.reads(0, scope)) return null
            val inputs = Inputs(call, source)
            if (!inputs.site(1)) return null
            return matchLeaf(call, inputs)
        }

        /** Only inspect argument positions after checking the recorder's identity and complete arity. */
        private fun matchLeaf(call: IrCall, inputs: Inputs): Plan? = when {
            call.matches(CompiledHelper.COLUMN_COMPARISON, 7) -> columnComparison(call, inputs)
            call.matches(CompiledHelper.FIELD_COMPARISON, 5) -> fieldComparison(call, inputs)
            call.matches(CompiledHelper.FIELD_MEMBERSHIP, 5) -> fieldMembership(call, inputs)
            else -> null
        }

        /** A typed comparison keeps the live value and KType at the original argument positions. */
        private fun columnComparison(call: IrCall, inputs: Inputs): Plan? {
            val type = call.arguments[6] as? IrCall ?: return null
            if (!call.reads(3, row) || !inputs.acceptsScalarType(type)) return null
            val name = call.text(4) ?: return null
            val node = inputs.comparison(1, false, name) ?: return null
            return leaf(call, node, column ?: return null, 3)
        }

        /** FIR uses typeOf<T>() for scalars such as Double without a shared Core token. */
        private fun Inputs.acceptsScalarType(type: IrCall): Boolean =
            scalarSource(type) || (type.symbol.owner.kotlinFqName == KotlinStdlib.typeOf.asSingleFqName() &&
                type.arguments.isEmpty() && type.typeArguments.size == 1)

        /** Named comparisons and membership predicates share a single parameter namespace. */
        private fun fieldComparison(call: IrCall, inputs: Inputs): Plan? {
            val name = call.arguments[3].recordedField(row)?.text(1) ?: return null
            val node = inputs.comparison(1, true, name) ?: return null
            val parameter = node.parameter ?: return null
            return leaf(call, node.copy(parameter = reserve(parameter)), field ?: return null, 3)
        }

        /** Leave subquery membership and unknown collection types on the ordinary recorder path. */
        private fun fieldMembership(call: IrCall, inputs: Inputs): Plan? {
            val name = call.arguments[2].recordedField(row)?.text(1) ?: return null
            if (call.arguments[3]?.type?.classFqName !in collections) return null
            val node = inputs.membership(name) ?: return null
            return leaf(call, node.copy(parameter = reserve(node.parameter)), membership ?: return null, 2)
        }

        /** Core rechecks the key when a field is renamed or an empty IN omitted a parameter. */
        private fun reserve(base: String): String {
            val index = names[base] ?: 0
            names[base] = index + 1
            return if (index == 0) base else "$base@$index"
        }

    }

    /**
     * Copy the live argument sequence intact. Named comparisons already evaluate
     * compiledColumn before the RHS. Typed comparisons read the column in Core
     * after the value and its KType. The IN flag is already in the syntax node.
     */
    private fun leaf(call: IrCall, node: StaticQueryAst, target: IrSimpleFunctionSymbol, start: Int): Plan =
        Plan(node) { builder, reference ->
            builder.irCall(target).apply {
                arguments[0] = call.arguments[0]
                arguments[1] = builder.irImplicitCast(reference, target.owner.parameters[1].type)
                for (i in 2 until arguments.size) arguments[i] = call.arguments[start + i - 2]
            }
        }

    /** Resolve only exact, non-generic recording signatures in this compilation. */
    private fun binder(name: String, result: FqName, vararg inputs: FqName) = lazy {
        val id = CallableId(CompiledHelper.FILTER.fqName.parent(), Name.identifier(name))
        context.referenceFunctions(id).singleOrNull {
            val function = it.owner
            val parameters = function.parameters
            function.typeParameters.isEmpty() && function.returnType.classFqName == result &&
                parameters.size == inputs.size && parameters.indices.all { index ->
                    parameters[index].kind == IrParameterKind.Regular && parameters[index].type.classFqName == inputs[index]
                }
        }
    }

    private val filter by binder("compiledFilter", FqName("kotlin.Boolean"), KTableForConditionFqName, SyntaxSqlExprFqName)
    private val logical by binder("bindLogicalPredicate", SyntaxSqlExprFqName, binary, SyntaxSqlExprFqName, SyntaxSqlExprFqName)
    private val column by binder(
        "bindColumnComparison", binary, KTableForConditionFqName, binary, KPojoFqName,
        StringFqName, FqName("kotlin.Any"), FqName("kotlin.reflect.KType")
    )
    private val field by binder("bindFieldComparison", binary, KTableForConditionFqName, binary, FieldFqName, FqName("kotlin.Any"))
    private val membership by binder(
        "bindFieldMembership", SyntaxSqlExprFqName, KTableForConditionFqName,
        SyntaxSqlExprFqName.child(Name.identifier("In")), FieldFqName, FqName("kotlin.Any")
    )

    private fun getter(name: String) = lazy {
        logical?.owner?.parameters?.first()?.type?.classOrNull?.owner?.properties
            ?.singleOrNull { it.name.asString() == name }?.getter?.symbol
    }

    private val leftGetter by getter("left")
    private val rightGetter by getter("right")

    companion object {
        private val binary = SyntaxSqlExprFqName.child(Name.identifier("Binary"))
        val collections = (KotlinStdlib.expandableArrays + setOf(
            KotlinStdlib.iterable,
            StandardClassIds.Collection, StandardClassIds.MutableCollection, StandardClassIds.List,
            StandardClassIds.MutableList, StandardClassIds.Set, StandardClassIds.MutableSet
        )).mapTo(mutableSetOf()) { it.asSingleFqName() }
    }
}
