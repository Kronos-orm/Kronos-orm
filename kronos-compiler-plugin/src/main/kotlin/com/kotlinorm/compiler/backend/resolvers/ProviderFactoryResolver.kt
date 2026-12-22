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

package com.kotlinorm.compiler.backend.resolvers

import com.kotlinorm.compiler.core.ErrorReporter
import com.kotlinorm.compiler.fir.resolvers.factoryCallable
import com.kotlinorm.compiler.fir.resolvers.enumProviderVisibility
import com.kotlinorm.compiler.fir.resolvers.factoryCandidate
import com.kotlinorm.compiler.utils.ErrorMessages
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.fir.backend.FirMetadataSource
import org.jetbrains.kotlin.fir.declarations.FirConstructor
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrConstructor
import org.jetbrains.kotlin.ir.declarations.IrDeclarationParent
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrValueDeclaration
import org.jetbrains.kotlin.ir.expressions.IrGetValue
import org.jetbrains.kotlin.ir.symbols.IrValueSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.util.constructors
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid

/**
 * Selects a constructor callable without runtime arguments from the generated package.
 *
 * A required parameter rules out its constructor. Parameters with defaults are legal
 * because the generated IR call uses the compiler-resolved constructor defaults. Failure is
 * reported at compile time and never replaced with reflective construction.
 *
 * Input:  class User(val id: Int = 0) : KPojo
 * Output: a constructor symbol callable as User(), with its default argument omitted.
 *
 * FIR records eligibility on the original declarations. The backend selects the actual
 * IR constructor and checks captures for local classes whose enclosing values now exist.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal fun IrClass.factoryConstructor(errorReporter: ErrorReporter): IrConstructor? {
    val constructors = try {
        constructors
    } catch (_: IllegalStateException) {
        errorReporter.reportWarning(this, ErrorMessages.kpojoNoNoArgConstructor(fqNameWhenAvailable))
        return null
    }
    return constructors.firstOrNull { constructor ->
        val source = (constructor.metadata as? FirMetadataSource.Function)?.fir as? FirConstructor
        source?.factoryCallable ?: constructor.isCallableWithoutArguments()
    } ?: run {
        errorReporter.reportWarning(this, ErrorMessages.kpojoNoNoArgConstructor(fqNameWhenAvailable))
        null
    }
}

// Backend-generated constructors and binary stubs may have no checked FIR declaration.
private fun IrConstructor.isCallableWithoutArguments(): Boolean =
    visibility.isAccessibleFromGeneratedProvider() &&
        parameters.none { it.kind == IrParameterKind.Regular && it.defaultValue == null }

/**
 * Reuse the visibility decision recorded for source enums. For generated classes
 * and binary declarations, every enclosing class must also be visible to the provider.
 * A local model is eligible only when the caller permits it and its constructor can
 * run without values captured from the enclosing function.
 */
internal fun IrClass.isAccessibleFromGeneratedProvider(allowLocalClass: Boolean = false): Boolean {
    (metadata as? FirMetadataSource.Class)?.fir?.enumProviderVisibility?.let { return it }
    // Synthetic classes and dependency stubs need their final platform visibility.
    var owner: IrDeclarationParent = this
    while (owner is IrClass) {
        val isLocalRoot = owner === this && owner.visibility == DescriptorVisibilities.LOCAL
        if (owner.name.isSpecial || (!isLocalRoot && !owner.visibility.isAccessibleFromGeneratedProvider())) return false
        if (isLocalRoot && !allowLocalClass) return false
        owner = owner.parent
    }
    return owner is IrFile || (allowLocalClass && owner is IrFunction && !capturesExternalValues())
}

/**
 * Check whether a local model can be constructed outside its source function. Record values declared
 * within its class first, then identify reads of symbols from an enclosing scope. Skip nested classes
 * because their captures belong to their own constructors.
 */
private fun IrClass.capturesExternalValues(): Boolean {
    val declaredValues = mutableSetOf<IrValueSymbol>()
    acceptChildrenVoid(object : IrVisitorVoid() {
        override fun visitElement(element: IrElement) {
            if (element is IrValueDeclaration) declaredValues += element.symbol
            element.acceptChildrenVoid(this)
        }

        override fun visitClass(declaration: IrClass) = Unit
    })

    // Resolve reads after collecting declarations, including locals introduced later in IR.
    var capturesExternalValue = false
    acceptChildrenVoid(object : IrVisitorVoid() {
        override fun visitElement(element: IrElement) {
            if (!capturesExternalValue) element.acceptChildrenVoid(this)
        }

        override fun visitClass(declaration: IrClass) = Unit

        override fun visitGetValue(expression: IrGetValue) {
            if (expression.symbol !in declaredValues) capturesExternalValue = true
        }
    })
    return capturesExternalValue
}

internal fun IrClass.isGeneratedFactoryCandidate(): Boolean {
    (metadata as? FirMetadataSource.Class)?.fir?.factoryCandidate?.let { return it }
    // Local classes need capture analysis. Synthetic declarations may have no source metadata.
    return kind == ClassKind.CLASS &&
        modality != Modality.ABSTRACT &&
        modality != Modality.SEALED &&
        !isInner &&
        typeParameters.isEmpty() &&
        isAccessibleFromGeneratedProvider(allowLocalClass = true)
}

private fun org.jetbrains.kotlin.descriptors.DescriptorVisibility.isAccessibleFromGeneratedProvider(): Boolean =
    this == DescriptorVisibilities.PUBLIC || this == DescriptorVisibilities.INTERNAL
