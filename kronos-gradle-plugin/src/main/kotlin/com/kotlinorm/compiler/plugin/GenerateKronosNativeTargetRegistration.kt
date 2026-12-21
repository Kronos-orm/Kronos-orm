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

import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

/**
 * Emit one function per Native compilation, for example installAppTargetDependencies.
 * The common entry cannot import symbols that exist only in an iOS or Linux dependency.
 * Gradle owns the dependency graph and the compiler only needs the local function name.
 */
@CacheableTask
abstract class GenerateKronosNativeTargetRegistration : DefaultTask() {
    @get:Input
    abstract val providerId: Property<String>

    @get:Input
    abstract val functionFqName: Property<String>

    @get:Input
    abstract val additionalEntries: ListProperty<String>

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val dependencyMetadata: ConfigurableFileCollection

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val commonRegistrations: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    init { additionalEntries.convention(emptyList()) }

    /**
     * Resolve manifests only at task execution. Exclude self and calls already emitted
     * by the common source task before producing a deterministic list of registry calls.
     * Always write the function, even after the last target dependency is removed.
     */
    @TaskAction
    fun generate() {
        val function = functionFqName.get()
        val common = commonRegistrations.get().asFile.readLines(Charsets.UTF_8).toSet()
        val dependencies = readNativeMetadataManifests(dependencyMetadata.files)
            .filter { it.providerId != providerId.get() }.map { it.entryFqName }
        val entries = (dependencies + additionalEntries.get()).toSortedSet() - common
        // Manifest input is data. Accept qualified identifiers only before emitting Kotlin.
        require(function.matches(EntryFqName)) { "Invalid Native registration function: $function" }
        val localEntry = function.removeSuffix("TargetDependencies")
        val localCalls = setOf(function, localEntry, "${localEntry}Dependencies")
        val calls = entries.joinToString("\n") { entry ->
            require(entry.matches(EntryFqName) && entry !in localCalls) { "Invalid Kronos Native metadata entry: $entry" }
            "    $entry(registry)"
        }
        val source = outputDirectory.file("KronosNativeTargetRegistration.kt").get().asFile
        source.parentFile.mkdirs()
        source.writeText(
            """
            @file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)
            @file:Suppress("UNUSED_PARAMETER")

            package ${function.substringBeforeLast('.')}

            import com.kotlinorm.utils.GeneratedTypeMetadataRegistry

            internal fun ${function.substringAfterLast('.')}(registry: GeneratedTypeMetadataRegistry) {
            @@CALLS@@
            }
            """.trimIndent().replace("@@CALLS@@", calls) + "\n",
            Charsets.UTF_8
        )
    }
}

private val EntryFqName = Regex("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)+")
