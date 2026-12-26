/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License").
 * You may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

package com.kotlinorm.compiler.backend.symbols

import com.kotlinorm.compiler.utils.KotlinStdlib
import com.kotlinorm.compiler.utils.PhysicalSelectionFqName
import com.kotlinorm.compiler.utils.SelectPackageFqName
import com.kotlinorm.compiler.utils.SqlOrderingClassId
import com.kotlinorm.compiler.utils.SqlOrderingItemClassId
import com.kotlinorm.compiler.utils.StringFqName
import com.kotlinorm.compiler.utils.SyntaxExprPackageFqName
import com.kotlinorm.compiler.utils.SyntaxSqlExprColumnClassId
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.ir.declarations.IrEnumEntry
import org.jetbrains.kotlin.ir.symbols.IrConstructorSymbol
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.util.constructors
import org.jetbrains.kotlin.ir.util.isVararg
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

// constructorAggregate takes the function name, physical column and output alias.
private const val CONSTRUCTOR_AGGREGATE_ARITY = 3

/**
 * Resolve the optional JVM syntax ABI once in this compilation. A changed constructor
 * or absent helper disables only sites that use it. No symbol crosses compiler sessions.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal class StaticSyntaxSymbols(private val context: IrPluginContext) {
    private val statementPackage = FqName("com.kotlinorm.syntax.statement")
    private val limitPackage = FqName("com.kotlinorm.syntax.limit")
    private fun grouping(name: String) = ClassId(FqName("com.kotlinorm.syntax.group"), FqName(name), isLocal = false)
    private fun paging(name: String) = ClassId(limitPackage, FqName(name), isLocal = false)
    private fun expression(name: String) = ClassId(SyntaxExprPackageFqName, FqName(name), isLocal = false)
    private fun statement(name: String) = ClassId(statementPackage, FqName(name), isLocal = false)

    val column by constructor(SyntaxSqlExprColumnClassId, "tableName", "columnName", "qualifier", "identifier")
    val binary by constructor(expression("SqlExpr.Binary"), "left", "operator", "right")
    val parameter by constructor(expression("SqlExpr.Parameter"), "parameter", "expandAsList")
    val slot by constructor(expression("SqlParameter.SlotRef"), "callSiteId", "slotId")
    val named by constructor(expression("SqlParameter.Named"), "name")
    val membership by constructor(expression("SqlExpr.In"), "expr", "in", "withNot")
    val values by constructor(expression("SqlInRightOperand.Values"), "items")
    val number by constructor(expression("SqlExpr.NumberLiteral"), "number")
    val limit by constructor(paging("SqlLimit"), "offset", "fetch")
    val fetch by constructor(paging("SqlFetch"), "limit", "unit", "mode")
    val fetchRows by enumEntry(paging("SqlFetchUnit"), "RowCount")
    val fetchOnly by enumEntry(paging("SqlFetchMode"), "Only")
    val group by constructor(grouping("SqlGroup"), "quantifier", "items")
    val groupItem by constructor(grouping("SqlGroupingItem.Expr"), "item")
    val ordering by constructor(SqlOrderingItemClassId, "expr", "ordering", "nullsOrdering")
    val projection by constructor(statement("SqlSelectItem.Expr"), "expr", "alias", "metadata")
    val source by constructor(statement("SqlSelectItemSource"), "tableName", "columnName", "qualifier", "identifier")
    val metadata by constructor(
        statement("SqlSelectItemAliasMetadata"), "outputName", "expression", "scope", "source", "userReferenceable"
    )

    val ascending by enumEntry(SqlOrderingClassId, "Asc")
    val descending by enumEntry(SqlOrderingClassId, "Desc")
    val sourceScope by enumEntry(statement("SqlSelectItemSourceScope"), "Source")
    val selectedScope by enumEntry(statement("SqlSelectItemSourceScope"), "Selected")
    val identifier by stringFunction(
        "com.kotlinorm.database", "snapshotIdentifier", 1, FqName("com.kotlinorm.syntax.SqlIdentifier")
    )
    val constructorColumns by lazy {
        val id = CallableId(SelectPackageFqName, Name.identifier("constructorColumns"))
        context.referenceFunctions(id).singleOrNull { symbol ->
            val parameter = symbol.owner.parameters.singleOrNull()
            parameter?.varargElementType?.classFqName == FqName("kotlin.Pair") &&
                symbol.owner.returnType.classFqName == FqName("kotlin.collections.List")
        }
    }
    val unaryProjection by stringFunction(
        SelectPackageFqName.asString(), "constructorAggregate", CONSTRUCTOR_AGGREGATE_ARITY,
        statement("SqlSelectItem.Expr").asSingleFqName()
    )
    val functionSelection by stringFunction(
        SelectPackageFqName.asString(), "generatedFunctionSelection", 2, PhysicalSelectionFqName
    )
    val nullaryProjection by stringFunction(
        "com.kotlinorm.functions", "compiledNullaryProjection", 2, statement("SqlSelectItem.Expr").asSingleFqName()
    )

    // SQL IN retains this list for the life of its class. Use the immutable singleton
    // overload, never a vararg array that a caller could expose as a mutable view.
    val singleton by lazy {
        context.referenceFunctions(KotlinStdlib.listOfFunction).singleOrNull {
            val parameter = it.owner.parameters.singleOrNull()
            parameter != null && !parameter.isVararg && it.owner.typeParameters.size == 1
        }
    }

    /** Check the complete parameter order before assigning positional IR arguments. */
    private fun constructor(id: ClassId, vararg names: String): Lazy<IrConstructorSymbol?> = lazy {
        context.referenceClass(id)?.constructors?.singleOrNull { constructor ->
            val parameters = constructor.owner.parameters
            parameters.size == names.size && parameters.indices.all { parameters[it].name.asString() == names[it] }
        }
    }

    private fun enumEntry(id: ClassId, name: String) = lazy {
        context.referenceClass(id)?.owner?.declarations?.filterIsInstance<IrEnumEntry>()
            ?.singleOrNull { it.name.asString() == name }
    }

    /** Reject unrelated or inaccessible overloads before building a static initializer. */
    private fun stringFunction(
        pkg: String,
        name: String,
        count: Int,
        result: FqName
    ): Lazy<IrSimpleFunctionSymbol?> = lazy {
        val id = CallableId(FqName(pkg), Name.identifier(name))
        context.referenceFunctions(id).singleOrNull {
            val function = it.owner
            val visibility = function.visibility
            (visibility == DescriptorVisibilities.PUBLIC || visibility == DescriptorVisibilities.INTERNAL) &&
                function.typeParameters.isEmpty() && function.returnType.classFqName == result &&
                function.parameters.size == count && function.parameters.all { p -> p.type.classFqName == StringFqName }
        }
    }
}
