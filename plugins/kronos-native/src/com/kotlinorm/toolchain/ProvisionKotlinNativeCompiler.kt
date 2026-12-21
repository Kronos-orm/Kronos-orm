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

package com.kotlinorm.toolchain

import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

private const val SDK_CONNECT_TIMEOUT_MILLIS = 30_000
private const val SDK_READ_TIMEOUT_MILLIS = 300_000
private const val CHECKSUM_BUFFER_BYTES = 65_536

/** The verified macOS ARM64 distribution for the compiler used by this branch. */
private const val NATIVE_COMPILER_VERSION = "2.5.0"
private const val NATIVE_COMPILER_CHECKSUM = "70c5e9fd067b3f687ab9f176842b353972cbd675945cf2ed4a1f298c21112d19"

/**
 * Provision the exact SDK for watchos_x64 in the declared task output.
 * Validate the host and requested version before using the cache so a stale compiler
 * cannot silently change the ABI of the KLIB published by this task.
 */
internal fun provisionKotlinNativeCompiler(directory: Path, version: String): Path {
    require(version == NATIVE_COMPILER_VERSION) { "Expected Kotlin/Native $NATIVE_COMPILER_VERSION, got $version" }
    require(System.getProperty("os.name").startsWith("Mac")) { "watchos_x64 requires a macOS build host" }
    val host = System.getProperty("os.arch")
    require(host == "aarch64" || host == "arm64") { "No official Kotlin/Native $version distribution for macOS $host" }
    // Only reuse an unpacked SDK whose marker matches the verified archive.
    val compiler = directory.resolve("bin/konanc")
    val marker = directory.resolve(".kronos-distribution-sha256").toFile()
    if (Files.isRegularFile(compiler) && marker.isFile && marker.readText().trim() == NATIVE_COMPILER_CHECKSUM) return compiler
    Files.createDirectories(directory.parent)
    val name = "kotlin-native-prebuilt-macos-aarch64-$version.tar.gz"
    val archive = directory.parent.resolve(name)
    if (!Files.isRegularFile(archive) || archiveChecksum(archive) != NATIVE_COMPILER_CHECKSUM) {
        val download = archive.resolveSibling("$name.part")
        Files.deleteIfExists(download)
        val connection = URI("https://github.com/JetBrains/kotlin/releases/download/v$version/$name").toURL().openConnection()
        connection.connectTimeout = SDK_CONNECT_TIMEOUT_MILLIS
        connection.readTimeout = SDK_READ_TIMEOUT_MILLIS
        connection.setRequestProperty("User-Agent", "Kronos-Kotlin-Toolchain")
        try {
            connection.getInputStream().use { input -> Files.newOutputStream(download).use { output -> input.copyTo(output) } }
            check(archiveChecksum(download) == NATIVE_COMPILER_CHECKSUM) { "Kotlin/Native $version SDK checksum mismatch" }
            Files.move(download, archive, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(download)
        }
    }
    directory.toFile().apply { deleteRecursively(); mkdirs() }
    check(ProcessBuilder("tar", "-xzf", archive.toString(), "--strip-components", "1", "-C", directory.toString())
        .inheritIO().start().waitFor() == 0) { "Cannot unpack Kotlin/Native $version SDK" }
    check(Files.isRegularFile(compiler)) { "Kotlin/Native distribution does not contain bin/konanc" }
    marker.writeText("$NATIVE_COMPILER_CHECKSUM\n")
    return compiler
}

private fun archiveChecksum(path: Path): String {
    val digest = MessageDigest.getInstance("SHA-256")
    Files.newInputStream(path).use { input ->
        val buffer = ByteArray(CHECKSUM_BUFFER_BYTES)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().hexDigestString()
}
