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

import com.kotlinorm.compiler.backend.generators.EntityMemberGenerator
import com.kotlinorm.compiler.backend.resolvers.registrationType
import com.kotlinorm.compiler.backend.utils.collectConcreteEnumLeaves
import com.kotlinorm.compiler.backend.utils.declaredType
import com.kotlinorm.compiler.backend.utils.entityProperties
import com.kotlinorm.compiler.backend.utils.firstTypeArgument
import com.kotlinorm.compiler.backend.utils.isKPojoType
import com.kotlinorm.compiler.backend.utils.prepareHydrationStorage
import com.kotlinorm.compiler.utils.GeneratedProjectionPackageFqName
import com.kotlinorm.compiler.utils.KronosAtomicQueryTaskFqName
import com.kotlinorm.compiler.utils.isTypedResultCall
import com.kotlinorm.compiler.utils.mayBeTypedResultCall
import org.jetbrains.kotlin.backend.common.IrElementTransformerVoidWithContext
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrClassReference
import org.jetbrains.kotlin.ir.expressions.IrConstructorCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrFunctionAccessExpression
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.types.getClass
import org.jetbrains.kotlin.ir.util.defaultType
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.kotlinFqName

/**
 * Visits the IR module after FIR has resolved DSL calls and generated declarations.
 *
 * For `task.toList<User>()`, FIR supplies the result descriptor. The module traversal
 * records User against its final output file for provider registration. Direct task
 * constructors contribute their concrete result types through the same registration path.
 */
class KronosModuleTransformer(
    private val pluginContext: IrPluginContext
) : IrElementTransformerVoidWithContext() {

    val kPojoClasses = mutableSetOf<IrClass>()
    val enumClasses = mutableSetOf<IrClass>()
    val queryTypes = linkedSetOf<IrType>()

    /**
     * Query descriptors retain use-site ownership so incremental compilation replaces only the
     * fragment for the changed call site. Enum factories belong to their declaration's source.
     */
    val queryTypesByFile = linkedMapOf<IrFile, MutableSet<IrType>>()
    private val transformedKPojoClasses = mutableSetOf<IrClass>()
    private var currentSourceFile: IrFile? = null

    override fun visitFileNew(declaration: IrFile): IrFile {
        val previousFile = currentSourceFile
        currentSourceFile = declaration
        return try {
            super.visitFileNew(declaration)
        } finally {
            currentSourceFile = previousFile
        }
    }

    /**
     * Record a model as a metadata root and generate missing entity members for concrete classes.
     * Projection classes are handled separately because expanding their lazy FIR-backed bodies here
     * can bind them before their owning output file is known.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    override fun visitClassNew(declaration: IrClass): IrStatement =
        if (declaration.isGeneratedProjectionClass()) declaration else {
            if (with(pluginContext) { declaration.defaultType.isKPojoType() }) {
                // Interfaces participate in static type metadata even though they cannot
                // receive generated bodies or a construction factory.
                kPojoClasses.add(declaration)
                if (declaration.kind != ClassKind.INTERFACE) {
                    processKPojoClass(declaration)
                }
            }
            super.visitClassNew(declaration)
        }

    /**
     * Collect type roots at the use site, including descriptors supplied by FIR. Visit
     * arguments before applying the call-specific change so nested queries and model references
     * contribute their own metadata.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    override fun visitCall(expression: IrCall): IrExpression {
        val typedResult = expression.isStaticTypedResultCall()
        if (typedResult) expression.type.collectConcreteEnumLeaves(enumClasses)
        // A type argument may require both a model factory and nested enum readers.
        for (index in 0 until expression.typeArguments.size) {
            val argument = expression.typeArguments[index]
            collectKPojoFactoryCandidate(argument)
            if (typedResult) argument?.collectConcreteEnumLeaves(enumClasses)
        }
        val transformed = super.visitCall(expression) as IrCall
        if (typedResult) registerTypedResult(transformed)
        return transformed
    }

    @OptIn(UnsafeDuringIrConstructionAPI::class)
    override fun visitClassReference(expression: IrClassReference): IrExpression {
        collectKPojoFactoryCandidate(expression.classType)
        return super.visitClassReference(expression)
    }

    @OptIn(UnsafeDuringIrConstructionAPI::class)
    override fun visitConstructorCall(expression: IrConstructorCall): IrExpression {
        collectKPojoFactoryCandidate(expression.type)
        val transformed = super.visitConstructorCall(expression) as IrConstructorCall
        if ((transformed.symbol.owner.parent as? IrClass)?.fqNameWhenAvailable == KronosAtomicQueryTaskFqName) {
            registerTypedResult(transformed)
        }
        return transformed
    }

    /** Keep the final IR symbols for registrations owned by this call's output file. */
    private fun registerTypedResult(call: IrFunctionAccessExpression) {
        val type = call.registrationType(pluginContext) ?: return
        collectKPojoFactoryCandidate(type)
        type.collectConcreteEnumLeaves(enumClasses)
        recordQueryType(type)
    }

    /**
     * Register cascade targets and prepare each source entity once. For example,
     * a List<Order> property contributes Order even when its getter computes the list.
     * Only properties backed by a field in this class need storage changes.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun processKPojoClass(irClass: IrClass) {
        if (!transformedKPojoClasses.add(irClass)) return
        for (property in irClass.entityProperties) {
            // Storage does not depend on whether the declared type is available.
            property.prepareHydrationStorage(irClass)
            val type = property.declaredType() ?: continue
            collectKPojoFactoryCandidate(type)
            collectKPojoFactoryCandidate(type.firstTypeArgument())
        }
        EntityMemberGenerator(pluginContext, irClass).generateMissingMembers()
    }

    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun collectKPojoFactoryCandidate(type: IrType?) {
        type?.toKPojoFactoryCandidate()?.let { kPojoClasses.add(it) }
    }

    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun IrCall.isStaticTypedResultCall(): Boolean =
        symbol.owner.name.mayBeTypedResultCall() && symbol.owner.fqNameWhenAvailable?.isTypedResultCall() == true

    private fun recordQueryType(type: IrType) {
        queryTypes += type
        currentSourceFile?.let { sourceFile ->
            queryTypesByFile.getOrPut(sourceFile, ::linkedSetOf) += type
        }
    }

    /**
     * Synthetic projection classes are FIR-backed lazy classes. Expanding their members while
     * visiting a call type argument can ask FIR2IR for property symbols before they are bound.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun IrClass.isGeneratedProjectionClass(): Boolean =
        kotlinFqName.parent() == GeneratedProjectionPackageFqName

    private fun IrType.isGeneratedProjectionClassType(): Boolean =
        classFqName?.parent() == GeneratedProjectionPackageFqName

    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun IrType.toKPojoFactoryCandidate(): IrClass? {
        if (isGeneratedProjectionClassType()) return null
        val irClass = getClass() ?: classOrNull?.owner ?: return null
        if (irClass.kind == ClassKind.INTERFACE || irClass.isGeneratedProjectionClass()) return null
        return irClass.takeIf { with(pluginContext) { it.defaultType.isKPojoType() } }
    }
}
