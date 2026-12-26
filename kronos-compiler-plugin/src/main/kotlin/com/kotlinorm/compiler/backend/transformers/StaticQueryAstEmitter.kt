/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License").
 * You may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

package com.kotlinorm.compiler.backend.transformers

import com.kotlinorm.compiler.backend.generators.StaticQueryFields
import com.kotlinorm.compiler.backend.symbols.StaticSyntaxSymbols
import com.kotlinorm.compiler.backend.symbols.pairClassSymbol
import com.kotlinorm.compiler.backend.symbols.pairConstructorSymbol
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.ir.builders.IrBuilderWithScope
import org.jetbrains.kotlin.ir.builders.irBlock
import org.jetbrains.kotlin.ir.builders.irBoolean
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irGet
import org.jetbrains.kotlin.ir.builders.irGetObject
import org.jetbrains.kotlin.ir.builders.irInt
import org.jetbrains.kotlin.ir.builders.irNull
import org.jetbrains.kotlin.ir.builders.irString
import org.jetbrains.kotlin.ir.builders.irTemporary
import org.jetbrains.kotlin.ir.builders.irVararg
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrEnumEntry
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.impl.IrGetEnumValueImpl
import org.jetbrains.kotlin.ir.symbols.IrClassSymbol
import org.jetbrains.kotlin.ir.symbols.IrConstructorSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.typeWith
import org.jetbrains.kotlin.ir.util.defaultType

/**
 * For a resolved predicate such as user.id > limit, emit a private static
 * SqlExpr.Binary(Column("users", "id"), GreaterThan, Parameter(SlotRef(...))).
 * Only the read replaces syntax construction. The original limit expression
 * still runs in the caller and Core still checks the actual source at execution.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal class StaticQueryAstEmitter(private val context: IrPluginContext) {
    private val fields = StaticQueryFields(context)
    private val symbols = StaticSyntaxSymbols(context)

    /** Validate the complete shape before allocating IR or publishing a read for this site. */
    fun emit(file: IrFile, call: IrCall, ast: StaticQueryAst): IrExpression? {
        val weight = when (ast) {
            is StaticQueryAst.Logical, is StaticQueryAst.Pair ->
                predicateLeaves(ast, 0, MAX_STATIC_PREDICATE_LEAVES) ?: return null
            else -> 1
        }
        return fields.read(file, call, weight) { builder -> builder.buildNode(ast) }
    }

    /**
     * Count leaves left to right and pass only the unused budget to the sibling.
     * The depth guard protects recursive compiler visitors even for a long, skewed
     * chain. A SELECT item or page limit cannot accidentally become a predicate.
     */
    private fun predicateLeaves(ast: StaticQueryAst, depth: Int, budget: Int): Int? {
        if (depth > MAX_STATIC_PREDICATE_DEPTH || budget <= 0) return null
        return when (ast) {
            is StaticQueryAst.Logical -> logicalLeaves(ast, depth + 1, budget)
            is StaticQueryAst.Pair -> if (depth < MAX_STATIC_PREDICATE_DEPTH && budget >= 2) 2 else null
            is StaticQueryAst.Comparison, is StaticQueryAst.Membership -> 1
            else -> null
        }
    }

    /** Charge the left subtree before visiting the right one at the same depth. */
    private fun logicalLeaves(ast: StaticQueryAst.Logical, depth: Int, budget: Int): Int? {
        val first = predicateLeaves(ast.left, depth, budget) ?: return null
        val second = predicateLeaves(ast.right, depth, budget - first) ?: return null
        return first + second
    }

    fun finish(file: IrFile) = fields.finish(file)

    /** Keep the closed set of supported syntax forms explicit. No user IR is copied into a field. */
    private fun IrBuilderWithScope.buildNode(ast: StaticQueryAst): IrExpression? = when (ast) {
        is StaticQueryAst.Comparison -> comparison(ast)
        is StaticQueryAst.Pair -> logical(ast.left, ast.connective, ast.right)
        is StaticQueryAst.Logical -> logical(ast.left, ast.connective, ast.right)
        is StaticQueryAst.Membership -> membership(ast)
        else -> selectionNode(ast)
    }

    /** Only a recognized SELECT clause can publish a non-predicate node. */
    private fun IrBuilderWithScope.selectionNode(ast: StaticQueryAst): IrExpression? = when (ast) {
        is StaticQueryAst.Limit -> limit(ast)
        is StaticQueryAst.Group -> group(ast)
        is StaticQueryAst.Order -> order(ast)
        is StaticQueryAst.Projection -> projection(ast)
        is StaticQueryAst.NullaryProjection -> nullaryProjection(ast)
        is StaticQueryAst.UnaryProjection -> unaryProjection(ast)
        else -> null
    }

    /** Build a real constructor call. The symbol resolver checked its complete argument order. */
    private fun IrBuilderWithScope.node(constructor: IrConstructorSymbol, vararg args: IrExpression): IrExpression =
        irCall(constructor).apply {
            for (index in args.indices) arguments[index] = args[index]
        }

    /** Mirror snapshotColumn so the renderer recognizes both immutable identifier parts. */
    private fun IrBuilderWithScope.column(table: String?, name: String): IrExpression? {
        if (name.isBlank() || table?.isBlank() == true) return null
        val constructor = symbols.column ?: return null
        val identifier = symbols.identifier ?: return null
        fun label(text: String) = irCall(identifier).apply { arguments[0] = irString(text) }
        return node(
            constructor, table?.let { irString(it) } ?: irNull(), irString(name),
            table?.let(::label) ?: irNull(), label(name)
        )
    }

    /**
     * A named predicate and a positional predicate have different binding contracts.
     * Reject ambiguous shapes and invalid slot IDs here so a bad initializer can never
     * turn an executable dynamic query into an ExceptionInInitializerError.
     */
    private fun IrBuilderWithScope.comparison(ast: StaticQueryAst.Comparison): IrExpression? {
        if (ast.operator.owner.kind != ClassKind.OBJECT) return null
        val column = column(ast.table, ast.column) ?: return null
        val key = comparisonKey(ast) ?: return null
        val right = node(symbols.parameter ?: return null, key, irBoolean(false))
        return node(symbols.binary ?: return null, column, irGetObject(ast.operator), right)
    }

    /** A positional slot must have a valid site and no competing named parameter. */
    private fun IrBuilderWithScope.comparisonKey(ast: StaticQueryAst.Comparison): IrExpression? {
        val slot = ast.site
        if (slot != null) {
            if (ast.parameter != null || !sitePattern.matches(slot)) return null
            return node(symbols.slot ?: return null, irString(slot), irInt(0))
        }
        val parameter = ast.parameter?.takeIf { it.isNotBlank() } ?: return null
        return node(symbols.named ?: return null, irString(parameter))
    }

    /**
     * Build each subtree once, without flattening or regrouping. For example,
     * (A OR B) AND (C OR D) retains two nested OR nodes, and each leaf keeps
     * its own parameter identity even when all four columns coincide.
     */
    private fun IrBuilderWithScope.logical(
        left: StaticQueryAst,
        connective: IrClassSymbol,
        right: StaticQueryAst
    ): IrExpression? {
        if (connective.owner.kind != ClassKind.OBJECT) return null
        val lhs = buildNode(left) ?: return null
        val rhs = buildNode(right) ?: return null
        return node(symbols.binary ?: return null, lhs, irGetObject(connective), rhs)
    }

    /**
     * Emit one expanding parameter, never one element per observed value. Core owns
     * empty-list handling and SQL placeholder expansion on each invocation. The list
     * embedded in SqlInRightOperand.Values is the immutable singleton overload.
     */
    private fun IrBuilderWithScope.membership(ast: StaticQueryAst.Membership): IrExpression? {
        val column = column(ast.table, ast.column) ?: return null
        if (ast.parameter.isBlank()) return null
        val key = node(symbols.named ?: return null, irString(ast.parameter))
        val parameter = node(symbols.parameter ?: return null, key, irBoolean(true))
        val items = immutableSingleton(parameter) ?: return null
        val right = node(symbols.values ?: return null, items)
        return node(symbols.membership ?: return null, column, right, irBoolean(ast.negated))
    }

    /** A physical GROUP BY column is unqualified until the runtime source is known. */
    private fun IrBuilderWithScope.group(ast: StaticQueryAst.Group): IrExpression? {
        val column = column(null, ast.column) ?: return null
        val item = node(symbols.groupItem ?: return null, column)
        return node(symbols.group ?: return null, irNull(), immutableSingleton(item) ?: return null)
    }

    /** Emit the immutable listOf(element) overload, never a mutable list shared by all calls. */
    private fun IrBuilderWithScope.immutableSingleton(item: IrExpression): IrExpression? {
        return irCall(symbols.singleton ?: return null).apply {
            typeArguments[0] = item.type
            type = context.irBuiltIns.listClass.typeWith(item.type)
            arguments[0] = item
        }
    }

    private fun IrBuilderWithScope.entry(value: IrEnumEntry): IrExpression =
        IrGetEnumValueImpl(startOffset, endOffset, (value.parent as IrClass).defaultType, value.symbol)

    /**
     * Reproduce SqlLimit.limit or a standalone OFFSET directly from integer
     * literals. Keep an explicit zero. Reject negatives so the original DSL
     * reports invalid input at the caller, never during class initialization.
     */
    private fun IrBuilderWithScope.limit(ast: StaticQueryAst.Limit): IrExpression? {
        val count = ast.count
        val start = ast.offset
        if (!validLimit(count, start)) return null
        val literal = symbols.number ?: return null
        val offset = if (start == null) irNull() else node(literal, irString(start.toString()))
        val fetch = if (count == null) irNull() else fetchRows(literal, count) ?: return null
        return node(symbols.limit ?: return null, offset, fetch)
    }

    /** The DSL asks for a row count without ties. Missing enum entries keep the dynamic call intact. */
    private fun IrBuilderWithScope.fetchRows(literal: IrConstructorSymbol, count: Int): IrExpression? {
        return node(
            symbols.fetch ?: return null,
            node(literal, irString(count.toString())),
            entry(symbols.fetchRows ?: return null),
            entry(symbols.fetchOnly ?: return null)
        )
    }

    /** Either clause may be omitted independently, including LIMIT without an OFFSET. */
    private fun validLimit(count: Int?, start: Int?): Boolean =
        (count != null || start != null) && (count == null || count >= 0) && (start == null || start >= 0)

    /** Physical ORDER BY has an explicit direction and no table qualifier or NULLS modifier. */
    private fun IrBuilderWithScope.order(ast: StaticQueryAst.Order): IrExpression? {
        val column = column(null, ast.column) ?: return null
        val direction = if (ast.descending) symbols.descending else symbols.ascending
        return node(symbols.ordering ?: return null, column, entry(direction ?: return null), irNull())
    }

    /**
     * Match SelectSyntax.physicalColumnItem including its alias metadata. Bind the
     * identifier and column once in the initializer so source and output metadata
     * refer to the very same objects. Each IR read still needs a distinct node.
     */
    private fun IrBuilderWithScope.projection(ast: StaticQueryAst.Projection): IrExpression? {
        if (ast.column.isBlank() || ast.name.isBlank()) return null
        val alias = ast.name.takeIf { it != ast.column }
        val scope = (if (alias == null) symbols.sourceScope else symbols.selectedScope) ?: return null
        return projectedColumn(ast, alias, scope)
    }

    /**
     * Resolve all constructor symbols before emitting the block. Its two temporary values ensure
     * that both the origin and the output metadata reference the same frozen physical identifier.
     */
    private fun IrBuilderWithScope.projectedColumn(
        ast: StaticQueryAst.Projection,
        alias: String?,
        scope: IrEnumEntry
    ): IrExpression? {
        val identifier = symbols.identifier ?: return null
        val column = symbols.column ?: return null
        val source = symbols.source ?: return null
        val metadata = symbols.metadata ?: return null
        val item = symbols.projection ?: return null
        return irBlock(resultType = item.owner.returnType) {
            val label = irTemporary(irCall(identifier).apply { arguments[0] = irString(ast.column) })
            val expression = irTemporary(node(column, irNull(), irString(ast.column), irNull(), irGet(label)))
            val origin = node(source, irNull(), irString(ast.column), irNull(), irGet(label))
            val info = node(metadata, irString(ast.name), irGet(expression), entry(scope), origin, irBoolean(true))
            +node(item, irGet(expression), alias?.let { irString(it) } ?: irNull(), info)
        }
    }

    /**
     * Publish the immutable argument sequence after all its SQL items. References therefore
     * point only to earlier fields, even if a wide constructor crosses a holder boundary.
     * Property names remain separate from physical SQL labels for live naming policies.
     */
    fun constructorColumns(
        file: IrFile, call: IrCall, columns: List<Pair<String, StaticQueryAst>>
    ): IrCall? {
        val factory = symbols.constructorColumns ?: return null
        val items = columns.map { emit(file, call, it.second) ?: return null }
        val propertyType = context.irBuiltIns.stringType
        val itemType = items.first().type
        val pair = with(context) { pairConstructorSymbol }
        val pairType = with(context) { pairClassSymbol.typeWith(propertyType, itemType) }
        return fields.read(file, call, columns.size) { builder ->
            val argumentsByPosition = items.mapIndexed { index, item ->
                builder.irCall(pair).apply {
                    type = pairType
                    typeArguments[0] = propertyType
                    typeArguments[1] = itemType
                    arguments[0] = builder.irString(columns[index].first)
                    arguments[1] = item
                }
            }
            builder.irCall(factory).apply { arguments[0] = builder.irVararg(pairType, argumentsByPosition) }
        }
    }

    /** A unary built-in records its exact column. The binding can still change the qualifier. */
    private fun IrBuilderWithScope.unaryProjection(ast: StaticQueryAst.UnaryProjection): IrExpression? {
        val factory = symbols.unaryProjection ?: return null
        return irCall(factory).apply {
            arguments[0] = irString(ast.functionName)
            arguments[1] = irString(ast.column)
            arguments[2] = irString(ast.alias)
        }
    }

    /** This closed Core helper constructs the same argument-free function metadata as the DSL. */
    private fun IrBuilderWithScope.nullaryProjection(ast: StaticQueryAst.NullaryProjection): IrExpression? {
        val factory = (if (ast.standalone) symbols.functionSelection else symbols.nullaryProjection) ?: return null
        return irCall(factory).apply {
            arguments[0] = irString(ast.functionName)
            arguments[1] = irString(ast.alias)
        }
    }

    private companion object {
        val sitePattern = Regex("[A-Za-z0-9_]{1,128}")
    }
}
