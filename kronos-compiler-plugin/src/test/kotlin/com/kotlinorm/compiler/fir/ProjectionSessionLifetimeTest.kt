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

import com.kotlinorm.compiler.KronosCompilerTestEnvironment
import com.kotlinorm.compiler.fir.platform.NativeInitializationExtension
import com.kotlinorm.compiler.fir.projection.KronosProjectionCallRefinementExtension
import com.kotlinorm.compiler.fir.projection.KronosProjectionDeclarationGenerationExtension
import com.kotlinorm.compiler.fir.projection.KronosProjectionField
import com.kotlinorm.compiler.fir.projection.KronosProjectionModel
import com.kotlinorm.compiler.fir.projection.KronosProjectionRegistry
import com.kotlinorm.compiler.fir.projection.ProjectionAliasOccurrence
import com.kotlinorm.compiler.fir.projection.ProjectionReceiverBinding
import org.jetbrains.kotlin.KtRealPsiSourceElement
import org.jetbrains.kotlin.KtSourceElement
import org.jetbrains.kotlin.cli.extensionsStorage
import org.jetbrains.kotlin.cli.jvm.compiler.EnvironmentConfigFiles
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.descriptors.Visibilities
import org.jetbrains.kotlin.fir.FirImplementationDetail
import org.jetbrains.kotlin.fir.FirModuleData
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.PrivateSessionConstructor
import org.jetbrains.kotlin.fir.SessionConfiguration
import org.jetbrains.kotlin.fir.resolve.transformers.FirDummyCompilerLazyDeclarationResolver
import org.jetbrains.kotlin.fir.symbols.FirLazyDeclarationResolver
import org.jetbrains.kotlin.fir.caches.FirCachesFactory
import org.jetbrains.kotlin.fir.caches.FirThreadUnsafeCachesFactory
import org.jetbrains.kotlin.fir.expressions.builder.buildFunctionCall
import org.jetbrains.kotlin.fir.extensions.ExperimentalTopLevelDeclarationsGenerationApi
import org.jetbrains.kotlin.fir.extensions.FirExtensionApiInternals
import org.jetbrains.kotlin.fir.references.builder.buildSimpleNamedReference
import org.jetbrains.kotlin.fir.symbols.impl.FirFileSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirRegularClassSymbol
import org.jetbrains.kotlin.fir.types.coneType
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.platform.jvm.JvmPlatforms
import org.jetbrains.kotlin.psi.KtPsiFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import java.lang.ref.WeakReference


class ProjectionSessionLifetimeTest {
    @Test
    fun `generated projections stay alive with their session and release it afterward`() {
        val retired = generatedProjectionSession()
        repeat(10) {
            System.gc()
            if (retired.get() == null) return
            Thread.sleep(10)
        }
        assertNull(retired.get(), "Projection models or generated members retained a retired FIR session")
    }

    @Test
    @OptIn(ExperimentalTopLevelDeclarationsGenerationApi::class)
    fun `lazy declarations and member types belong to their compilation session`() = withSource { source ->
        val first = session()
        val other = session()
        val generator = KronosProjectionDeclarationGenerationExtension(first)
        val model = model(first, source)
        KronosProjectionRegistry.register(first, model)
        assertEquals(setOf(model.classId, model.contextClassId), generator.getTopLevelClassIds())
        assertTrue(generator.hasPackage(model.classId.packageFqName))
        assertFalse(generator.hasPackage(FqName("unrelated.package")))
        assertSame(model.symbol, generator.generateTopLevelClassLikeDeclaration(model.classId))
        assertSame(model.contextSymbol, generator.generateTopLevelClassLikeDeclaration(model.contextClassId))
        assertSame(model.symbol, generator.generateTopLevelClassLikeDeclaration(model.classId))
        assertNull(generator.generateTopLevelClassLikeDeclaration(ClassId.topLevel(FqName("unrelated.Absent"))))

        assertNull(KronosProjectionRegistry.find(other, model.classId))
        assertNull(KronosProjectionRegistry.declarationGenerator(other))
        assertTrue(KronosProjectionRegistry.allTopLevelClassIds(other).isEmpty())
        KronosProjectionRegistry.refineAliasFieldType(other, "value", ProjectionAliasOccurrence(1, 0, 1),
            other.builtinTypes.intType.coneType)
        KronosProjectionDeclarationGenerationExtension(other)
        val different = model(other, source).let { item ->
            val fields = item.fields.map { it.copy(type = other.builtinTypes.intType.coneType) }
            item.copy(fields = fields, contextFields = fields)
        }
        KronosProjectionRegistry.register(other, different)
        KronosProjectionDeclarationGenerationExtension.ensureProjectionClassBound(other, different)
        KronosProjectionDeclarationGenerationExtension.ensureContextClassBound(other, different)
        val firstMembers = KronosProjectionDeclarationGenerationExtension.projectionMembers(first, model.symbol, model)
        val otherMembers = KronosProjectionDeclarationGenerationExtension.projectionMembers(other, different.symbol, different)
        assertNotSame(firstMembers, otherMembers)
        assertSame(firstMembers, KronosProjectionRegistry.generatedMembers(first, model.classId))
        assertSame(otherMembers, KronosProjectionRegistry.generatedMembers(other, model.classId))
        assertEquals(first.builtinTypes.stringType.coneType, firstMembers.properties.single().returnTypeRef.coneType)
        assertEquals(other.builtinTypes.intType.coneType, otherMembers.properties.single().returnTypeRef.coneType)
        KronosProjectionRegistry.registerDeclarationGenerator(first, generator)
        assertSame(model, KronosProjectionRegistry.find(first, model.classId))
        assertSame(generator, KronosProjectionRegistry.declarationGenerator(first))
    }

    /** Neither call refiner may claim a projection when the analysis API restores a local symbol. */
    @Test
    @OptIn(FirExtensionApiInternals::class, ExperimentalTopLevelDeclarationsGenerationApi::class)
    fun `only the top level generator owns projection classes`() = withSource { source ->
        val session = session()
        val generator = KronosProjectionDeclarationGenerationExtension(session)
        val model = model(session, source)
        KronosProjectionRegistry.register(session, model)
        val select = buildFunctionCall {
            calleeReference = buildSimpleNamedReference { name = Name.identifier("select") }
        }
        val projection = KronosProjectionCallRefinementExtension(session)
        val startup = NativeInitializationExtension(session, FqName("example.registerApp"))

        // The result and the sorting context must both resolve through the same top-level symbols.
        for (symbol in listOf(model.symbol, model.contextSymbol)) {
            assertSame(symbol, generator.generateTopLevelClassLikeDeclaration(symbol.classId))
            assertFalse(projection.ownsSymbol(symbol))
            assertNull(projection.restoreSymbol(select, symbol.classId.shortClassName))
            assertFailsWith<IllegalStateException> { projection.anchorElement(symbol) }
            assertFalse(startup.ownsSymbol(symbol))
            assertNull(startup.restoreSymbol(select, symbol.classId.shortClassName))
            assertFailsWith<IllegalStateException> { startup.anchorElement(symbol) }
        }
    }

    /** A failed early IDE lookup must leave both symbols available for the correct session. */
    @Test
    @OptIn(FirImplementationDetail::class)
    fun `missing generator and foreign class ids cannot bind a projection`() = withSource { source ->
        val owner = session()
        val model = model(owner, source)
        KronosProjectionDeclarationGenerationExtension(owner)
        val other = session()
        assertFailsWith<IllegalStateException> {
            KronosProjectionDeclarationGenerationExtension.ensureProjectionClassBound(other, model)
        }
        assertFalse(model.symbol.isBound)
        assertFailsWith<IllegalStateException> {
            model.storageFields(ClassId.topLevel(FqName("example.Foreign")))
        }
        KronosProjectionDeclarationGenerationExtension.ensureProjectionClassBound(owner, model)
        assertTrue(model.symbol.isBound)
        assertNull(KronosProjectionRegistry.find(other, model.classId))
    }

    /**
     * Accessors can be visited before the projection helper. Both generated classes must
     * already identify the declaring file and expose a single coherent storage contract.
     */
    @Test
    fun `projection and context own the query file and expose mutable storage`() = withSource { source ->
        val session = session()
        KronosProjectionDeclarationGenerationExtension(session)
        val model = model(session, source)
        KronosProjectionRegistry.register(session, model)

        // Read the cached declarations without a second lookup through the consuming file.
        for (id in listOf(model.classId, model.contextClassId)) {
            val members = requireNotNull(KronosProjectionRegistry.generatedMembers(session, id))
            assertSame(model.queryFile, members.queryFile)
            val property = members.properties.single()
            assertTrue(property.isVar)
            assertSame(property.symbol, requireNotNull(property.getter).propertySymbol)
            assertSame(property.symbol, requireNotNull(property.setter).propertySymbol)
            assertSame(property.symbol, requireNotNull(property.backingField).propertySymbol)
        }
    }

    /** A missing source location during resolution still admits the nearest receiver. */
    @Test
    fun `receiver scope accepts an exact source and an unresolved location`() = withSource { source ->
        val type = session().builtinTypes.stringType.coneType
        val local = ProjectionReceiverBinding(Name.identifier("row"), null, type, source, 0)
        val captured = local.copy(scope = null, lexicalPriority = 1)
        assertTrue(local.contains(source))
        assertTrue(local.contains(null))
        assertTrue(captured.contains(source))
        assertTrue(local.scopeSize < captured.scopeSize)
    }

    /** A same-named receiver from either adjacent declaration lies outside the local row scope. */
    @Test
    fun `receiver scope excludes both preceding and following declarations`() = withDeclarations { declarations ->
        val (before, current, after) = declarations
        val type = session().builtinTypes.stringType.coneType
        val binding = ProjectionReceiverBinding(Name.identifier("row"), null, type, current, 0)
        assertFalse(binding.contains(before))
        assertTrue(binding.contains(current))
        assertFalse(binding.contains(after))
    }

    /**
     * A derived query can expose an alias only in its context. Late type resolution
     * must refresh this view without rewriting the public result fields. A missing
     * model in another session must not borrow either view from this session.
     */
    @Test
    fun `a context only alias cannot change the public result type`() = withSource { source ->
        val owner = session()
        val base = model(owner, source)
        assertNull(KronosProjectionRegistry.generatedMembers(owner, base.classId))
        KronosProjectionDeclarationGenerationExtension(owner)
        assertNull(KronosProjectionRegistry.generatedMembers(owner, base.contextClassId))
        val occurrence = ProjectionAliasOccurrence(1, 2, 10)
        val context = base.fields.single().copy(aliasOccurrence = occurrence)
        KronosProjectionRegistry.register(owner, base.copy(contextFields = listOf(context)))
        // Only the context field owns this alias occurrence.
        val newType = owner.builtinTypes.longType.coneType
        KronosProjectionRegistry.refineAliasFieldType(owner, "value", occurrence, newType)
        val updated = requireNotNull(KronosProjectionRegistry.find(owner, base.contextClassId))
        assertSame(base.fields, updated.fields)
        assertEquals(newType, updated.contextFields.single().type)
        assertSame(updated, KronosProjectionRegistry.find(owner, base.classId))
    }

    @Test
    fun `reselection carries the original table and alias without exposing cascade keys`() = withSource { source ->
        val session = session()
        KronosProjectionDeclarationGenerationExtension(session)
        val base = model(session, source)
        val original = Name.identifier("original")
        val field = base.fields.single().copy(isSourceAlias = true, sourceName = original)
        val key = field.copy(name = Name.identifier("hiddenId"))
        val first = base.copy(fields = listOf(field), cascadeKeys = mapOf(field.name to listOf(key)))
        KronosProjectionRegistry.register(session, first)
        KronosProjectionDeclarationGenerationExtension.ensureProjectionClassBound(session, first)
        val members = requireNotNull(KronosProjectionRegistry.generatedMembers(session, first.classId))
        assertEquals(listOf(field.name), members.properties.map { it.name })
        assertEquals(listOf(field.name, key.name), members.storage.map { it.property.name })
        // Hidden keys still support hydration, but their accessors cannot leak into a consumer API.
        assertSame(members.properties.single(), members.visibleProperty(field.name))
        assertNull(members.visibleProperty(key.name))
        assertNull(members.visibleProperty(Name.identifier("notSelected")))
        val hidden = members.storage.last().property
        assertEquals(Visibilities.Private, hidden.status.visibility)
        assertEquals(Visibilities.Private, hidden.getter?.status?.visibility)
        assertEquals(Visibilities.Private, hidden.setter?.status?.visibility)

        val id = ClassId.topLevel(FqName("com.kotlinorm.generated.projection.Derived"))
        val contextId = ClassId.topLevel(FqName("com.kotlinorm.generated.projection.DerivedContext"))
        val renamed = field.copy(name = Name.identifier("renamed"), sourceName = field.name)
        val derived = base.copy(
            classId = id, name = id.shortClassName, symbol = FirRegularClassSymbol(id),
            contextClassId = contextId, contextName = contextId.shortClassName, contextSymbol = FirRegularClassSymbol(contextId),
            sourceType = members.constructor.returnTypeRef.coneType,
            fields = listOf(renamed), contextFields = listOf(renamed),
        )
        KronosProjectionRegistry.register(session, derived)
        for (classId in listOf(id, contextId)) {
            val result = requireNotNull(KronosProjectionRegistry.generatedMembers(session, classId))
            assertEquals(first.classId, result.sourceId)
            assertEquals(members.tableId, result.tableId)
            assertEquals(original, result.storage.single().sourceName)
        }
    }

    @Test
    fun `nested alias refinement updates the nearest occurrence and invalidates its members once`() = withSource { source ->
        val owner = session()
        KronosProjectionDeclarationGenerationExtension(owner)
        val base = model(owner, source)
        val alias = Name.identifier("value")
        val fields = listOf(
            base.fields.single().copy(aliasOccurrence = ProjectionAliasOccurrence(1, 0, 100)),
            base.fields.single().copy(name = Name.identifier("value_2"), requestedName = alias,
                aliasOccurrence = ProjectionAliasOccurrence(1, 20, 40)),
        )
        val model = base.copy(fields = fields, contextFields = fields)
        KronosProjectionRegistry.register(owner, model)
        KronosProjectionDeclarationGenerationExtension.ensureProjectionClassBound(owner, model)
        KronosProjectionDeclarationGenerationExtension.ensureContextClassBound(owner, model)
        val original = KronosProjectionDeclarationGenerationExtension.projectionMembers(owner, model.symbol, model)
        val originalContext = KronosProjectionDeclarationGenerationExtension.projectionMembers(owner, model.contextSymbol, model)
        val occurrence = ProjectionAliasOccurrence(1, 25, 30)
        KronosProjectionRegistry.refineAliasFieldType(owner, "value", occurrence, owner.builtinTypes.intType.coneType)
        val refined = requireNotNull(KronosProjectionRegistry.find(owner, model.classId))
        assertEquals(listOf(owner.builtinTypes.stringType.coneType, owner.builtinTypes.intType.coneType),
            refined.fields.map { it.type })
        assertEquals(refined.fields, refined.contextFields)
        val updated = KronosProjectionDeclarationGenerationExtension.projectionMembers(owner, refined.symbol, refined)
        val updatedContext = KronosProjectionDeclarationGenerationExtension.projectionMembers(owner, refined.contextSymbol, refined)
        assertNotSame(original, updated)
        assertNotSame(originalContext, updatedContext)
        assertEquals(owner.builtinTypes.intType.coneType, updated.properties.last().returnTypeRef.coneType)
        KronosProjectionRegistry.refineAliasFieldType(owner, "value", occurrence, owner.builtinTypes.intType.coneType)
        KronosProjectionRegistry.refineAliasFieldType(owner, "value", occurrence.copy(scopeId = 2), owner.builtinTypes.longType.coneType)
        assertSame(refined, KronosProjectionRegistry.find(owner, model.classId))
        assertSame(updated, KronosProjectionDeclarationGenerationExtension.projectionMembers(owner, refined.symbol, refined))
    }

    @OptIn(SessionConfiguration::class, PrivateSessionConstructor::class)
    private fun session(): FirSession = object : FirSession(FirSession.Kind.Source) {}.also {
        it.register(FirModuleData::class, moduleData(it))
        it.register(FirCachesFactory::class, FirThreadUnsafeCachesFactory)
        // Model a batch compilation, where even unread fields must be generated for row mapping.
        it.register(FirLazyDeclarationResolver::class, FirDummyCompilerLazyDeclarationResolver)
    }

    private fun model(session: FirSession, source: KtSourceElement): KronosProjectionModel {
        val classId = ClassId.topLevel(FqName("com.kotlinorm.generated.projection.LifetimeProjection"))
        val contextId = ClassId.topLevel(FqName("com.kotlinorm.generated.projection.LifetimeContext"))
        val fields = listOf(KronosProjectionField(Name.identifier("value"), session.builtinTypes.stringType.coneType, source))
        return KronosProjectionModel(
            classId, classId.shortClassName, FirRegularClassSymbol(classId),
            contextId, contextId.shortClassName, FirRegularClassSymbol(contextId),
            session.builtinTypes.anyType.coneType, fields, fields, emptySet(), source, source, FirFileSymbol(),
        )
    }

    private fun generatedProjectionSession(): WeakReference<FirSession> = withSource { source ->
        val session = session()
        KronosProjectionDeclarationGenerationExtension(session)
        val model = model(session, source)
        KronosProjectionRegistry.register(session, model)
        KronosProjectionDeclarationGenerationExtension.ensureProjectionClassBound(session, model)
        val members = KronosProjectionDeclarationGenerationExtension.projectionMembers(session, model.symbol, model)
        System.gc()
        assertSame(model, KronosProjectionRegistry.find(session, model.classId))
        assertSame(members, KronosProjectionRegistry.generatedMembers(session, model.classId))
        WeakReference(session)
    }

    private fun <T> withSource(block: (KtSourceElement) -> T): T =
        withDeclarations { declarations -> block(declarations[1]) }

    /** Keep the PSI and its source offsets alive only for the duration of the assertion block. */
    @OptIn(CompilerConfiguration.Internals::class, ExperimentalCompilerApi::class)
    private fun <T> withDeclarations(block: (List<KtSourceElement>) -> T): T {
        KronosCompilerTestEnvironment.prepare()
        val create = KotlinCoreEnvironment::class.java.methods.single {
            it.name == "createForTests" && it.parameterTypes.firstOrNull()?.simpleName == "Disposable"
        }
        val disposableType = create.parameterTypes.first()
        val disposer = Class.forName(disposableType.packageName + ".util.Disposer")
        val disposable = disposer.getMethod("newDisposable").invoke(null)
        try {
            val configuration = CompilerConfiguration().apply {
                extensionsStorage = CompilerPluginRegistrar.ExtensionStorage()
            }
            val environment = create.invoke(null, disposable, configuration, EnvironmentConfigFiles.JVM_CONFIG_FILES)
            val project = KotlinCoreEnvironment::class.java.getMethod("getProject").invoke(environment)
            val factory = KtPsiFactory::class.java.constructors.single {
                it.parameterCount == 1 && it.parameterTypes.single().simpleName == "Project"
            }.newInstance(project) as KtPsiFactory
            val source = KtRealPsiSourceElement::class.java.constructors.single { it.parameterCount == 1 }
            val file = factory.createFile("class Before\nclass Source\nclass After")
            return block(file.declarations.map { source.newInstance(it) as KtSourceElement })
        } finally {
            val manager = Class.forName(disposableType.packageName + ".application.ApplicationManager")
            val application = manager.getMethod("getApplication").invoke(null)
            val applicationType = Class.forName(disposableType.packageName + ".application.Application")
            applicationType.getMethod("runWriteAction", Runnable::class.java).invoke(application, Runnable {
                disposer.getMethod("dispose", disposableType).invoke(null, disposable)
            })
        }
    }

    private fun moduleData(owner: FirSession): FirModuleData = object : FirModuleData() {
        override val name = Name.special("<projection-lifetime>")
        override val dependencies = emptyList<FirModuleData>()
        override val dependsOnDependencies = emptyList<FirModuleData>()
        override val allDependsOnDependencies = emptyList<FirModuleData>()
        override val friendDependencies = emptyList<FirModuleData>()
        override val platform = JvmPlatforms.defaultJvmPlatform
        override val isCommon = false
        override val session = owner
        override val stableModuleName = "projection-lifetime"
        override val areRedeclarationsEquivalent = false
    }
}
