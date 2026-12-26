/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

package com.kotlinorm.compiler

import com.kotlinorm.compiler.backend.transformers.MAX_STATIC_PREDICATE_DEPTH
import com.kotlinorm.compiler.backend.transformers.MAX_STATIC_PREDICATE_LEAVES
import com.kotlinorm.compiler.backend.transformers.StaticQueryAst
import com.kotlinorm.compiler.backend.transformers.StaticQueryAstEmitter
import com.kotlinorm.compiler.utils.SyntaxExprPackageFqName
import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.jetbrains.kotlin.compiler.plugin.registerExtension
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.ir.builders.irBlockBody
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irReturn
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.symbols.IrClassSymbol
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.test.builders.TestConfigurationBuilder
import org.jetbrains.kotlin.test.model.TestModule
import org.jetbrains.kotlin.test.services.EnvironmentConfigurator
import org.jetbrains.kotlin.test.services.TestServices
import org.junit.jupiter.api.Test

class StaticSyntaxCompatibilityBoxTest : AbstractKronosJvmBoxSuite("select") {
    override fun configure(builder: TestConfigurationBuilder) {
        super.configure(builder)
        builder.useConfigurators(::SyntaxCompatibilityConfigurator)
    }

    @Test
    fun publishOnlyCompleteInitializers() = box("syntaxCompatibility")
}

@OptIn(ExperimentalCompilerApi::class)
private class SyntaxCompatibilityConfigurator(services: TestServices) : EnvironmentConfigurator(services) {
    override fun CompilerPluginRegistrar.ExtensionStorage.registerCompilerExtensions(
        module: TestModule, configuration: CompilerConfiguration
    ) {
        if (module.files.any { it.name == "syntaxCompatibility.kt" }) {
            IrGenerationExtension.registerExtension(SyntaxCompatibilityFixture)
        }
    }
}

/** Hide one declaration at a time without changing the compiler or the actual runtime on the test classpath. */
private class PartialSyntax(private val original: IrPluginContext, private val missing: String) :
    IrPluginContext by original {
    override fun referenceClass(classId: ClassId): IrClassSymbol? =
        if (classId.relativeClassName.asString() == missing) null else original.referenceClass(classId)

    override fun referenceFunctions(callableId: CallableId): Collection<IrSimpleFunctionSymbol> =
        if (callableId.callableName.asString() == missing) emptyList() else original.referenceFunctions(callableId)
}

@OptIn(UnsafeDuringIrConstructionAPI::class)
private object SyntaxCompatibilityFixture : IrGenerationExtension {
    override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
        // Generated companions can share the physical source path with the original file.
        val file = moduleFragment.files.single { candidate ->
            candidate.declarations.any { it is IrSimpleFunction && it.name.asString() == "page" }
        }
        val page = file.declarations.filterIsInstance<IrSimpleFunction>().single { it.name.asString() == "page" }
        val builder = DeclarationIrBuilder(pluginContext, page.symbol)
        val anchor = builder.irCall(page.symbol)
        SyntaxProbe(pluginContext, file, anchor).verify()

        // Reuse the very same file after unsuccessful attempts. No failed initializer may reserve its holder.
        val emitter = StaticQueryAstEmitter(pluginContext)
        val pageRead = checkNotNull(emitter.emit(file, anchor, StaticQueryAst.Limit(7, 0)))
        page.body = builder.irBlockBody { +irReturn(pageRead) }
        emitter.finish(file)
    }
}

@OptIn(UnsafeDuringIrConstructionAPI::class)
private class SyntaxProbe(private val context: IrPluginContext, private val file: IrFile, private val anchor: IrCall) {
    private val equal = operator("Equal")
    private val and = operator("And")
    private val slot = StaticQueryAst.Comparison("books", "year", equal, "fir_year", null)
    private val named = slot.copy(site = null, parameter = "otherYear")
    private val membership = StaticQueryAst.Membership("books", "year", "years", true)
    private val projection = StaticQueryAst.Projection("author_id", "authorId")
    private val limit = StaticQueryAst.Limit(8, 4)

    private fun operator(name: String) = checkNotNull(
        context.referenceClass(ClassId(SyntaxExprPackageFqName, FqName("SqlBinaryOperator." + name), false))
    )

    /** Each complete shape must work with the real ABI and fail cleanly on partial runtimes. */
    private fun requires(ast: StaticQueryAst, vararg dependencies: String) {
        check(StaticQueryAstEmitter(context).emit(file, anchor, ast) != null) { "Unresolved shape: $ast" }
        for (missing in dependencies) {
            val emitter = StaticQueryAstEmitter(PartialSyntax(context, missing))
            check(emitter.emit(file, anchor, ast) == null) { "$ast ignored missing $missing" }
            checkUnpublished(emitter)
        }
    }

    private fun checkUnpublished(emitter: StaticQueryAstEmitter) {
        val before = file.declarations.toList()
        emitter.finish(file)
        check(file.declarations == before) { "A failed syntax initializer changed the source file" }
    }

    fun verify() {
        requires(slot, "SqlExpr.Column", "snapshotIdentifier", "SqlParameter.SlotRef", "SqlExpr.Parameter", "SqlExpr.Binary")
        requires(named, "SqlParameter.Named")
        requires(membership, "SqlParameter.Named", "SqlExpr.Parameter", "listOf", "SqlInRightOperand.Values", "SqlExpr.In")
        requires(limit, "SqlLimit", "SqlExpr.NumberLiteral", "SqlFetch", "SqlFetchUnit", "SqlFetchMode")
        requires(StaticQueryAst.Group("year"), "SqlGroup", "SqlGroupingItem.Expr", "listOf")
        for (descending in listOf(true, false)) {
            requires(StaticQueryAst.Order("year", descending), "SqlOrderingItem", "SqlOrdering")
        }
        requires(projection, "SqlSelectItemSourceScope", "snapshotIdentifier", "SqlExpr.Column",
            "SqlSelectItemSource", "SqlSelectItemAliasMetadata", "SqlSelectItem.Expr")
        requires(StaticQueryAst.UnaryProjection("sum", "amount", "total"), "constructorAggregate")
        requires(StaticQueryAst.NullaryProjection("count", "total"), "compiledNullaryProjection")
        requires(StaticQueryAst.NullaryProjection("count", "total", true), "generatedFunctionSelection")
        val incomplete = StaticQueryAstEmitter(PartialSyntax(context, "constructorColumns"))
        check(incomplete.constructorColumns(file, anchor, listOf("id" to projection)) == null)
        checkUnpublished(incomplete)
        invalidShapes()
        predicateLimits()
    }

    /** A malformed binding cannot be repaired by choosing a different parameter kind. */
    private fun invalidShapes() {
        val emitter = StaticQueryAstEmitter(context)
        val nonOperator = context.irBuiltIns.stringClass
        val invalid = listOf(
            slot.copy(operator = nonOperator), slot.copy(table = " "), slot.copy(column = ""),
            slot.copy(site = "not a site"), slot.copy(site = null), named.copy(parameter = ""),
            slot.copy(parameter = "duplicate"), membership.copy(column = ""), membership.copy(parameter = " "),
            StaticQueryAst.Pair(slot, nonOperator, named), StaticQueryAst.Pair(slot.copy(site = ""), and, named),
            StaticQueryAst.Pair(slot, and, named.copy(parameter = "")),
            StaticQueryAst.Logical(projection, and, membership), StaticQueryAst.Logical(slot, and, limit),
            StaticQueryAst.Group(""), StaticQueryAst.Order("", false), projection.copy(name = ""),
            projection.copy(column = ""), StaticQueryAst.Limit(null, null), limit.copy(count = -1), limit.copy(offset = -1)
        )
        for (ast in invalid) check(emitter.emit(file, anchor, ast) == null) { "Unexpected initializer: $ast" }
        check(emitter.constructorColumns(file, anchor, listOf("bad" to projection.copy(name = ""))) == null)
        checkUnpublished(emitter)
    }

    /** A balanced tree exhausts the leaf budget separately from a left-deep tree's recursion bound. */
    private fun predicateLimits() {
        fun tree(leaves: Int): StaticQueryAst = when (leaves) {
            1 -> membership
            2 -> StaticQueryAst.Pair(slot, and, named)
            else -> StaticQueryAst.Logical(tree(leaves / 2), and, tree(leaves - leaves / 2))
        }
        val emitter = StaticQueryAstEmitter(context)
        val full = tree(MAX_STATIC_PREDICATE_LEAVES)
        check(emitter.emit(file, anchor, StaticQueryAst.Logical(full, and, slot)) == null)
        check(emitter.emit(file, anchor, tree(MAX_STATIC_PREDICATE_LEAVES + 1)) == null)
        var nested: StaticQueryAst = StaticQueryAst.Pair(slot, and, named)
        repeat(MAX_STATIC_PREDICATE_DEPTH) { nested = StaticQueryAst.Logical(nested, and, membership) }
        check(emitter.emit(file, anchor, nested) == null)
        check(emitter.emit(file, anchor, StaticQueryAst.Logical(nested, and, slot)) == null)
        checkUnpublished(emitter)
        check(emitter.emit(file, anchor, full) != null)
    }
}
