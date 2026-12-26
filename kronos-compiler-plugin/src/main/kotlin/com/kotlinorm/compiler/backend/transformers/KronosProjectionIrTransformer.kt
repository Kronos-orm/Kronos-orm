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

import com.kotlinorm.compiler.backend.generators.ProjectionClassGenerator
import com.kotlinorm.compiler.backend.generators.ProjectionOutputFiles
import com.kotlinorm.compiler.fir.projection.KronosProjectionGeneratedMembers
import com.kotlinorm.compiler.fir.projection.KronosProjectionRegistry
import com.kotlinorm.compiler.utils.GeneratedProjectionPackageFqName
import com.kotlinorm.compiler.fir.projection.ProjectionSymbols
import com.kotlinorm.compiler.utils.SelectConstructorProjectionCallableId
import com.kotlinorm.compiler.utils.SelectGeneratedProjectionFunctionName
import org.jetbrains.kotlin.backend.common.IrElementTransformerVoidWithContext
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.fir.backend.FirMetadataSource
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrProperty
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.types.defaultType
import org.jetbrains.kotlin.ir.types.typeWith
import org.jetbrains.kotlin.ir.util.kotlinFqName
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.ClassIdBasedLocality
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.platform.jvm.isJvm

/**
 * Input: a refined select call or a getter referring to a lazy FIR projection.
 * Output: the same call linked to the emitted class, with matching getter and type arguments.
 *
 * A projection id becomes known during body resolution, potentially after Kotlin has cached
 * the top-level class ids. Its fixed FIR symbol can therefore reach FIR2IR as a lazy class.
 * In Kotlin 2.5.0 AbstractFir2IrLazyFunction always returns a null body and rejects a non-null
 * replacement. Emit concrete storage/accessors and link the resolved calls to those symbols.
 */
class KronosProjectionIrTransformer(
    private val pluginContext: IrPluginContext,
    nativeProjectionAnchorName: String? = null
) : IrElementTransformerVoidWithContext() {
    private val materializedProjectionClasses = linkedMapOf<FqName, ProjectionClassGenerator.Materialized>()
    private val localTables = mutableMapOf<ClassId, IrClass>()
    val projectionClasses: Collection<IrClass>
        get() = materializedProjectionClasses.values.map { it.declaration }

    private val files = ProjectionOutputFiles(nativeProjectionAnchorName)
    private var currentSourceFile: IrFile? = null
    private val staticQueries = if (pluginContext.platform?.isJvm() == true) StaticQueryLowering(pluginContext) else null
    private val queryTypes = staticQueries?.let { StaticQueryTypeLowering(pluginContext, it.immediate) }
    private var inlineDepth = 0

    /** A public inline body, including any nested lambda, must not access a file-private holder. */
    override fun visitFunctionNew(declaration: IrFunction): IrStatement {
        if (!declaration.isInline || staticQueries == null) return super.visitFunctionNew(declaration)
        inlineDepth++
        return try {
            super.visitFunctionNew(declaration)
        } finally {
            inlineDepth--
        }
    }

    override fun visitModuleFragment(declaration: IrModuleFragment): IrModuleFragment {
        files.attach(declaration)
        return super.visitModuleFragment(declaration)
    }

    /**
     * Track the current compilation session while resolving references to lazy classes.
     * The query's own FIR symbol determines emission ownership, independent of traversal order.
     */
    override fun visitFileNew(declaration: IrFile): IrFile {
        val previousSourceFile = currentSourceFile
        if (declaration.packageFqName != GeneratedProjectionPackageFqName) {
            currentSourceFile = declaration
        }
        return try {
            super.visitFileNew(declaration).also {
                staticQueries?.finish(declaration)
                queryTypes?.finish(declaration)
            }
        } finally {
            currentSourceFile = previousSourceFile
        }
    }

    /**
     * Links projection calls and property accesses to their emitted classes.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    override fun visitCall(expression: IrCall): IrExpression {
        val file = currentSourceFile
        val queries = if (inlineDepth == 0) staticQueries else null
        val prepared = prepareQuery(file, queries, expression)
        val call = super.visitCall(prepared ?: expression) as IrCall
        val resolved = bindProjectionTypes(call) ?: redirectProjectionAccessorCall(call) ?: call
        if (file == null || queries == null) return resolved
        return lowerResolvedQuery(file, queries, resolved)
    }

    /** Constructors and skip/take chains need their complete shape before child calls change. */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun prepareQuery(file: IrFile?, queries: StaticQueryLowering?, expression: IrCall): IrCall? {
        if (file == null || queries == null) return null
        return if (expression.symbol.owner.name == SelectConstructorProjectionCallableId.callableName) {
            queryTypes?.lowerConstructor(file, expression, queries.emitter, currentScope?.scope?.scopeOwnerSymbol)
        } else queries.lowerLiteralLimit(file, expression)
    }

    /** The generated result and context classes must exist before publishing their type literals. */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun lowerResolvedQuery(file: IrFile, queries: StaticQueryLowering, resolved: IrCall): IrExpression {
        val lowered = queries.lower(file, resolved) ?: resolved
        if (lowered !is IrCall) return lowered
        return queryTypes?.lower(file, lowered, currentScope?.scope?.scopeOwnerSymbol) ?: lowered
    }

    /**
     * Bind reads and writes to the physical accessor matching the original FIR property.
     * A setter can have several assignment origins, so identify it by its symbol. External
     * projections already have physical accessors and no local model to materialize.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun redirectProjectionAccessorCall(call: IrCall): IrCall? {
        val property = call.symbol.owner.correspondingPropertySymbol?.owner ?: return null
        val emitted = call.emittedProperty(property) ?: return null
        // Never replace a setter's Unit result with the projected value type.
        val accessor = when (call.symbol) {
            property.getter?.symbol -> emitted.getter
            property.setter?.symbol -> emitted.setter
            else -> null
        } ?: return null
        call.symbol = accessor.symbol
        call.type = accessor.returnType
        call.superQualifierSymbol = null
        return call
    }

    /** Look up a property only in the emitted class of its own generated receiver. */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun IrCall.emittedProperty(property: IrProperty): IrProperty? {
        val receiver = symbol.owner.parent as? IrClass ?: return null
        if (!receiver.isGeneratedProjectionClass()) return null
        val emitted = materializeGeneratedProjectionClass(receiver) ?: return null
        return emitted.properties[property.name]
    }

    /** Exclude regular helpers and foreign functions before reading positional type arguments. */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun IrCall.isProjectionHelper(): Boolean =
        symbol.owner.name == SelectGeneratedProjectionFunctionName &&
            symbol.owner.kotlinFqName in ProjectionSymbols.generatedHelperNames

    /** Both the result and context type arguments must denote FIR-generated classes. */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun IrCall.generatedClassAt(index: Int): IrClass? =
        typeArguments[index]?.classOrNull?.owner?.takeIf { it.isGeneratedProjectionClass() }

    /**
     * Preserve the selected helper and its source argument. Both generated class symbols must
     * be available before changing the call so that inline reification and the result type
     * see the same pair of classes, even when the first access was in a different file.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun bindProjectionTypes(call: IrCall): IrCall? {
        if (!call.isProjectionHelper()) return null
        val selectClass = call.type.classOrNull ?: return null
        val sourceType = call.typeArguments[ProjectionSymbols.sourceIndex] ?: return null
        val projectionClass = call.generatedClassAt(ProjectionSymbols.resultIndex) ?: return null
        val contextClass = call.generatedClassAt(ProjectionSymbols.contextIndex) ?: return null
        val source = sourceType.classOrNull?.owner
        val materializedProjectionType = materializeGeneratedProjectionClass(projectionClass, source)?.declaration?.symbol?.defaultType
            ?: return null
        val materializedContextType = materializeGeneratedProjectionClass(contextClass, source)?.declaration?.symbol?.defaultType
            ?: return null

        // FIR2IR referenced the lazy symbols. Bind reified arguments to the emitted classes.
        call.type = selectClass.typeWith(sourceType, materializedProjectionType, materializedContextType)
        call.typeArguments[ProjectionSymbols.resultIndex] = materializedProjectionType
        call.typeArguments[ProjectionSymbols.contextIndex] = materializedContextType
        return call
    }

    /**
     * Resolve the model for the FIR-generated projection and replace its lazy representation with a
     * concrete backend class in the owning file. Cache the materialization so different references to
     * the same projection reuse one declaration.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun materializeGeneratedProjectionClass(
        generatedClass: IrClass,
        source: IrClass? = null
    ): ProjectionClassGenerator.Materialized? {
        val fqName = generatedClass.kotlinFqName
        materializedProjectionClasses[fqName]?.let { return it }
        val useSite = currentSourceFile ?: (generatedClass.parent as? IrFile)
            ?.takeUnless { it.packageFqName == GeneratedProjectionPackageFqName }
            ?: error("Kronos projection materializer could not determine the source file for $fqName")
        val members = projectionMembers(generatedClass, useSite, ClassId.topLevel(fqName)) ?: return null
        // A cross-file getter must record dependencies against the query, not its consumer.
        // Some target compilations omit common source files from the physical module.
        val sourceFile = files.sourceOf(members.queryFile) ?: useSite
        val generator = ProjectionClassGenerator(pluginContext, sourceFile)
        val table = resolveTable(members, source, generator) ?: return null
        val output = files.forSource(sourceFile)
        // Publish the class and its accessor index together. Class references during generation
        // use the compiler's source finder and never re-enter this traversal.
        return generator.generate(generatedClass, output, members, table).also {
            materializedProjectionClasses[fqName] = it
        }
    }

    /** Consult the declaration's FIR session first, then the calling file's session. */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun projectionMembers(
        generatedClass: IrClass,
        useSite: IrFile,
        classId: ClassId
    ): KronosProjectionGeneratedMembers? {
        val owner = (generatedClass.metadata as? FirMetadataSource.Class)?.fir?.moduleData
        val caller = (useSite.metadata as? FirMetadataSource.File)?.fir?.moduleData
        return owner?.let { KronosProjectionRegistry.generatedMembers(it.session, classId) }
            ?: caller?.let { KronosProjectionRegistry.generatedMembers(it.session, classId) }
    }

    /** A reselect can reference a local table only by its original IR symbol. */
    @OptIn(UnsafeDuringIrConstructionAPI::class, ClassIdBasedLocality::class)
    private fun resolveTable(
        members: KronosProjectionGeneratedMembers,
        source: IrClass?,
        generator: ProjectionClassGenerator
    ): IrClass? {
        val tableId = members.tableId ?: return source
        if (tableId == members.sourceId && source != null) {
            if (tableId.isLocal) localTables[tableId] = source
            return source
        }
        return localTables[tableId] ?: generator.referenceProjectionSourceClass(tableId)?.owner
    }

    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun IrClass.isGeneratedProjectionClass(): Boolean =
        kotlinFqName.parent() == GeneratedProjectionPackageFqName

}
