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

package com.kotlinorm.compiler.fir

import com.kotlinorm.compiler.fir.generators.stringLiteral
import com.kotlinorm.compiler.fir.resolvers.annotationArrayElements
import com.kotlinorm.compiler.fir.resolvers.annotationConstant
import com.kotlinorm.compiler.fir.resolvers.constantBoolean
import com.kotlinorm.compiler.fir.resolvers.constantString
import com.kotlinorm.compiler.fir.resolvers.constantStrings
import com.kotlinorm.compiler.fir.resolvers.hasResolvedArgumentMapping
import com.kotlinorm.compiler.fir.resolvers.optionalDimension
import com.kotlinorm.compiler.utils.KotlinStdlib
import org.jetbrains.kotlin.descriptors.EffectiveVisibility
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.descriptors.Visibilities
import org.jetbrains.kotlin.fir.FirModuleData
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.PrivateSessionConstructor
import org.jetbrains.kotlin.fir.declarations.FirDeclarationOrigin
import org.jetbrains.kotlin.fir.declarations.builder.buildProperty
import org.jetbrains.kotlin.fir.declarations.impl.FirResolvedDeclarationStatusImpl
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.expressions.builder.buildAnnotation
import org.jetbrains.kotlin.fir.expressions.builder.buildAnnotationArgumentMapping
import org.jetbrains.kotlin.fir.expressions.builder.buildArgumentList
import org.jetbrains.kotlin.fir.expressions.builder.buildCollectionLiteral
import org.jetbrains.kotlin.fir.expressions.builder.buildFunctionCall
import org.jetbrains.kotlin.fir.expressions.builder.buildPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.builder.buildVarargArgumentsExpression
import org.jetbrains.kotlin.fir.references.builder.buildResolvedNamedReference
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirRegularPropertySymbol
import org.jetbrains.kotlin.fir.types.builder.buildResolvedTypeRef
import org.jetbrains.kotlin.fir.types.coneType
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.platform.jvm.JvmPlatforms
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Exercise the FIR forms that Kotlin usually folds before the box suite reaches
 * class checkers. No compiler pipeline or lazy declaration resolver is installed.
 */
@OptIn(PrivateSessionConstructor::class, UnresolvedExpressionTypeAccess::class)
class EntityAnnotationArgumentsTest {
    private val session = object : FirSession(FirSession.Kind.Source) {}
    private val valueName = Name.identifier("value")

    @Test
    fun constantChainsRequireStableDeclarations() {
        val first = property("first", stringLiteral("tenant"))
        val second = property("second", reference(first))
        assertEquals("tenant", reference(second).annotationConstant())
        assertNull(reference(property("ordinary", stringLiteral("x"), constant = false)).annotationConstant())
        assertNull(reference(property("missing", null)).annotationConstant())
        assertNull(arrayCall(KotlinStdlib.arrayOfFunction).annotationConstant())
    }

    @Test
    fun cyclicReferencesStopAtTheRepeatedSymbol() {
        val first = property("first", null)
        val second = property("second", reference(first))
        first.replaceInitializer(reference(second))
        assertNull(reference(first).annotationConstant())
    }

    /**
     * Kotlin can present array literals, a resolved vararg group or a call
     * with the synthetic group as its only argument. Preserve element order
     * in every representation and reject same-named user functions.
     */
    @Test
    fun arrayFormsShareOneOrderedArgumentList() {
        val elements = listOf(stringLiteral("owner"), stringLiteral("id"))
        val group = buildVarargArgumentsExpression { arguments += elements }
        val literal = buildCollectionLiteral {
            argumentList = buildArgumentList { arguments += elements }
        }
        assertEquals(elements, group.annotationArrayElements())
        assertEquals(elements, literal.annotationArrayElements())
        assertEquals(elements, arrayCall(KotlinStdlib.arrayOfFunction, group).annotationArrayElements())
        // The name alone is not sufficient evidence of Kotlin's array factory.
        val custom = CallableId(FqName("example"), Name.identifier("arrayOf"))
        assertNull(arrayCall(custom, group).annotationArrayElements())
        assertNull(stringLiteral("owner").annotationArrayElements())
    }

    @Test
    fun binaryMappingRetainsMissingAndMismatchedArguments() {
        val annotation = binaryAnnotation(stringLiteral("name"))
        assertTrue(annotation.hasResolvedArgumentMapping())
        assertEquals("name", annotation.constantString(session, valueName))
        assertNull(annotation.constantBoolean(session, valueName))
        assertNull(annotation.optionalDimension(session, valueName))
        val missing = Name.identifier("missing")
        assertNull(annotation.constantString(session, missing))
        assertNull(annotation.constantStrings(session, missing))
        assertEquals(0, annotation.optionalDimension(session, missing))
    }

    @Test
    fun binaryArrayCanContainAConstReference() {
        val column = reference(property("column", stringLiteral("owner")))
        val annotation = binaryAnnotation(arrayCall(KotlinStdlib.arrayOfFunction, column, stringLiteral("id")))
        assertEquals(listOf("owner", "id"), annotation.constantStrings(session, valueName))
    }

    /** Deserialized annotations expose their mapping without the original constructor call. */
    private fun binaryAnnotation(value: FirExpression) = buildAnnotation {
        annotationTypeRef = session.builtinTypes.stringType
        argumentMapping = buildAnnotationArgumentMapping { mapping[valueName] = value }
    }

    private fun arrayCall(id: CallableId, vararg values: FirExpression) = buildFunctionCall {
        argumentList = buildArgumentList { arguments.addAll(values) }
        calleeReference = buildResolvedNamedReference {
            name = id.callableName
            resolvedSymbol = FirNamedFunctionSymbol(id)
        }
    }

    /** Bind the real property symbol so a cycle is observable without executing a getter. */
    private fun reference(property: org.jetbrains.kotlin.fir.declarations.FirProperty) = buildPropertyAccessExpression {
        calleeReference = buildResolvedNamedReference {
            name = property.name
            resolvedSymbol = property.symbol
        }
    }

    /**
     * Model a library property without a source element. Keep the initializer
     * optional to model binary declarations whose constants are not available.
     */
    private fun property(identifier: String, value: FirExpression?, constant: Boolean = true) = buildProperty {
        moduleData = module
        origin = FirDeclarationOrigin.Library
        isLocal = false
        isVar = false
        name = Name.identifier(identifier)
        symbol = FirRegularPropertySymbol(CallableId(FqName("example"), name))
        returnTypeRef = buildResolvedTypeRef { coneType = session.builtinTypes.stringType.coneType }
        // An ordinary immutable property must never be read as a const declaration.
        status = FirResolvedDeclarationStatusImpl(Visibilities.Public, Modality.FINAL, EffectiveVisibility.Public)
            .apply { isConst = constant }
        initializer = value
    }

    private val module = object : FirModuleData() {
        override val name = Name.special("<entity-annotations>")
        override val dependencies = emptyList<FirModuleData>()
        override val dependsOnDependencies = emptyList<FirModuleData>()
        override val allDependsOnDependencies = emptyList<FirModuleData>()
        override val friendDependencies = emptyList<FirModuleData>()
        override val platform = JvmPlatforms.defaultJvmPlatform
        override val isCommon = false
        override val session = this@EntityAnnotationArgumentsTest.session
        override val stableModuleName = "entity-annotations"
        override val areRedeclarationsEquivalent = false
    }
}
