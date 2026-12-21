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

package com.kotlinorm.compiler.plugin

import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.gradle.api.artifacts.Configuration
import org.gradle.testfixtures.ProjectBuilder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GenerateKronosNativeTargetRegistrationTest {
    /** A consumer must obtain the producer edge without touching another project's artifacts. */
    @Test
    fun configuringCrossProjectCompileInputsDoesNotResolveDependenciesOrRequireAnExistingOutput() {
        val directory = Files.createTempDirectory("kronos-native-target-lazy")
        try {
            val root = ProjectBuilder.builder().withProjectDir(directory.toFile()).build()
            val project = ProjectBuilder.builder().withParent(root).withName("shared")
                .withProjectDir(Files.createDirectories(directory.resolve("shared")).toFile()).build()
            var resolutions = 0
            val configuration = project.configurations.create("nativeManifests") {
                it.isCanBeResolved = true
                it.isCanBeConsumed = false
                it.incoming.beforeResolve { resolutions++ }
            }
            val location = project.layout.buildDirectory.dir("target")
            val generator = project.tasks.register("generateTarget", GenerateKronosNativeTargetRegistration::class.java) {
                it.providerId.set("fixture:main")
                it.dependencyMetadata.from(configuration.incoming.artifactView { }.files)
                it.outputDirectory.set(location)
            }
            val output = generator.flatMap { it.outputDirectory }
            val compile = root.tasks.register("compileFixture") { it.inputs.dir(output) }
            assertEquals(Configuration.State.UNRESOLVED, configuration.state)
            assertEquals(0, resolutions)
            assertFalse(location.get().asFile.exists())
            assertTrue(generator.get() in compile.get().inputs.files.buildDependencies.getDependencies(compile.get()))
            assertEquals(0, resolutions)
        } finally { directory.toFile().deleteRecursively() }
    }

    /**
     * Common calls are already emitted in commonMain. Only the associated compilation
     * and the target-specific dependency belong in this source, in a stable order.
     */
    @Test
    fun materializesTargetOnlyAndAssociatedEntriesInStableOrderWithoutItsOwnProvider() {
        val directory = Files.createTempDirectory("kronos-native-target")
        try {
            val project = ProjectBuilder.builder().withProjectDir(directory.toFile()).build()
            val first = archive(directory.resolve("target-only.jar"), "platform\tfixture.installPlatformDependencies\n")
            val second = archive(directory.resolve("common.jar"), "common\tfixture.installCommonDependencies\nfixture:main\tfixture.installOwnDependencies\n")
            val duplicate = archive(directory.resolve("diamond.jar"), "common\tfixture.installCommonDependencies\n")
            // Consume the actual common producer output to exercise the cross-task contract.
            val common = project.tasks.create("generateCommon", GenerateKronosNativeMetadataEntry::class.java).apply {
                entryFqName.set("fixture.app")
                providerId.set("fixture:main")
                dependencyMetadata.from(second)
                outputDirectory.set(directory.resolve("common").toFile())
                generate()
            }
            val task = project.tasks.create("generateTarget", GenerateKronosNativeTargetRegistration::class.java).apply {
                providerId.set("fixture:main")
                dependencyMetadata.from(first, second, duplicate)
                additionalEntries.set(listOf("fixture.installMainDependencies", "fixture.installCommonDependencies"))
                functionFqName.set("fixture.appTargetDependencies")
                commonRegistrations.set(common.outputDirectory.file(COMMON_REGISTRATIONS))
                outputDirectory.set(directory.resolve("out").toFile())
            }
            task.generate()
            assertEquals(listOf("fixture.installMainDependencies", "fixture.installPlatformDependencies"), task.calls())

            // Regeneration must replace the previous association without retaining stale Kotlin calls.
            task.additionalEntries.set(listOf("fixture.installDifferentMainDependencies"))
            task.generate()
            assertEquals(listOf("fixture.installDifferentMainDependencies", "fixture.installPlatformDependencies"), task.calls())
        } finally { directory.toFile().deleteRecursively() }
    }

    @Test
    fun emptyGraphStillDeclaresTheCompilerEntry() {
        val directory = Files.createTempDirectory("kronos-native-target-empty")
        try {
            val project = ProjectBuilder.builder().withProjectDir(directory.toFile()).build()
            val task = project.tasks.create("generateTarget", GenerateKronosNativeTargetRegistration::class.java).apply {
                providerId.set("fixture:main")
                configureOutput(directory)
            }
            task.generate()
            assertTrue(task.source().readText().contains("internal fun appTargetDependencies("))
            assertTrue(task.calls().isEmpty())
        } finally { directory.toFile().deleteRecursively() }
    }

    /** Reject malformed artifacts and invalid identifiers before emitting executable source. */
    @Test
    fun malformedManifestOrAssociatedEntryFailsBeforeWritingCompilerInput() {
        val directory = Files.createTempDirectory("kronos-native-target-invalid")
        try {
            val project = ProjectBuilder.builder().withProjectDir(directory.toFile()).build()
            val task = project.tasks.create("generateTarget", GenerateKronosNativeTargetRegistration::class.java).apply {
                providerId.set("fixture:main")
                configureOutput(directory)
            }
            task.dependencyMetadata.from(archive(directory.resolve("invalid.jar"), "missing-entry\n"))
            assertFailsWith<IllegalArgumentException> { task.generate() }
            assertFalse(task.source().exists())
            task.dependencyMetadata.setFrom(emptyList<java.io.File>())
            task.additionalEntries.set(listOf("fixture.appDependencies"))
            assertFailsWith<IllegalArgumentException> { task.generate() }
            assertFalse(task.source().exists())
            task.additionalEntries.set(listOf("fixture.install();error(1)"))
            assertFailsWith<IllegalArgumentException> { task.generate() }
            assertFalse(task.source().exists())
        } finally { directory.toFile().deleteRecursively() }
    }

    /**
     * commonTest calls the production aggregate and a test-only dependency. Its leaf target
     * sees both dependency manifests, but must not emit either of those calls again.
     */
    @Test
    fun commonTestCoversMainCallsForTheLeafCompilation() {
        val directory = Files.createTempDirectory("kronos-test-coverage")
        try {
            val project = ProjectBuilder.builder().withProjectDir(directory.toFile()).build()
            val production = archive(directory.resolve("main.jar"), "prod\tfixture.installProd\n")
            val tests = archive(directory.resolve("tests.jar"), "test\tfixture.installExtra\n")
            val commonMain = project.tasks.create("commonMain", GenerateKronosNativeMetadataEntry::class.java).apply {
                entryFqName.set("fixture.app")
                providerId.set("app")
                dependencyMetadata.from(production)
                outputDirectory.set(directory.resolve("main").toFile())
                generate()
            }
            val commonTest = project.tasks.create("commonTest", GenerateKronosNativeMetadataEntry::class.java).apply {
                entryFqName.set("fixture.test")
                providerId.set("app-test")
                dependencyMetadata.from(production, tests)
                inheritedRegistrations.from(commonMain.outputDirectory.file(COMMON_REGISTRATIONS))
                additionalEntries.set(listOf("fixture.appDependencies"))
                outputDirectory.set(directory.resolve("test").toFile())
                generate()
            }
            // Verify the actual generated calls as well as the list consumed by the leaf task.
            val source = commonTest.outputDirectory.file("fixture/test.kt").get().asFile.readText()
            assertFalse("fixture.installProd(registry)" in source)
            assertTrue("fixture.installExtra(registry)" in source)
            assertTrue("fixture.appDependencies(registry)" in source)
            val leaf = project.tasks.create("leaf", GenerateKronosNativeTargetRegistration::class.java).apply {
                functionFqName.set("fixture.testTargetDependencies")
                providerId.set("app-test")
                dependencyMetadata.from(production, tests)
                additionalEntries.set(listOf("fixture.appDependencies"))
                commonRegistrations.set(commonTest.outputDirectory.file(COMMON_REGISTRATIONS))
                outputDirectory.set(directory.resolve("leaf").toFile())
                generate()
            }
            assertTrue(leaf.calls().isEmpty())
        } finally { directory.toFile().deleteRecursively() }
    }

    private fun GenerateKronosNativeTargetRegistration.configureOutput(root: Path) {
        functionFqName.set("fixture.appTargetDependencies")
        commonRegistrations.set(root.resolve(COMMON_REGISTRATIONS).toFile().apply { writeText("") })
        outputDirectory.set(root.resolve("out").toFile())
    }

    private fun GenerateKronosNativeTargetRegistration.source() =
        outputDirectory.file("KronosNativeTargetRegistration.kt").get().asFile

    private fun GenerateKronosNativeTargetRegistration.calls() =
        source().readLines().filter { it.endsWith("(registry)") }.map { it.trim().removeSuffix("(registry)") }

    private fun archive(path: Path, text: String): java.io.File = path.toFile().also { file ->
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry(NATIVE_METADATA_MANIFEST_PATH))
            zip.write(text.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
    }
}
