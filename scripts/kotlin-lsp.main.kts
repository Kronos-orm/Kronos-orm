@file:Import("common.main.kts")

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import java.util.zip.ZipEntry
import kotlin.io.path.extension
import kotlin.io.path.isRegularFile

// Kotlin LSP exposes its own FIR ABI. Only its JVM libraries are compile inputs, on all hosts.
val lspBuild = catalog().path("versions").path("kotlinLsp").asText().also {
    require(it.matches(Regex("""\d+\.\d+\.\d+"""))) { "Missing or invalid versions.kotlinLsp" }
}
val lspFirPackage = "com.kotlinorm.compiler.lsp.fir"
val lspFirPath = lspFirPackage.replace('.', '/')
val lspRegistrar = "$lspFirPath/KronosFirExtensionRegistrar.class"
val lspSourceRoot = repositoryRoot.resolve("kronos-compiler-plugin/src")

/** Pin the SDK content as well as the build. Never execute an SDK binary during publication. */
fun languageServerLibraries(): List<Path> {
    val cache = Path.of(System.getenv("XDG_CACHE_HOME") ?: "${System.getProperty("user.home")}/.cache")
        .resolve("kronos/kotlin-lsp/$lspBuild")
    val name = "kotlin-server-$lspBuild"
    val archive = downloadVerified(
        "https://download.jetbrains.com/language-server/kotlin-server/$lspBuild/$name.tar.gz",
        cache.resolve("$name.tar.gz"),
        pinnedDigest = "e0407b58bd94622dad6ceb8752cb146b970fdaa12ee6ea8d34d36a1b1f9fd08d",
    )
    val home = cache.resolve("sdk")
    val libraries = listOf("plugins/kotlin/lib", "plugins/java/lib", "lib")
    extractVerifiedArchive(archive, home) {
        run(listOf("tar", "-xzf", archive.toString(), "-C", home.toString(), "--strip-components=1") +
            (libraries + "build.txt").map { "$name/$it" })
    }
    require(home.resolve("build.txt").text().trim() == "ILS-$lspBuild")
    return libraries.flatMap { relative ->
        val directory = home.resolve(relative)
        tree(directory).filter { it.extension == "jar" && (relative == "plugins/kotlin/lib" || it.parent == directory) }
    }
}

/**
 * Compile the same extensions twice. Replace only ABI-specific source files, then move
 * the server packages and imports together so Kotlin metadata preserves class identity.
 * A stale override or a qualified reference to the CLI FIR must fail the publication.
 */
fun stageLanguageServerSources(destination: Path) {
    val fir = "kotlin/com/kotlinorm/compiler/fir"
    val shared = lspSourceRoot.resolve("main/$fir")
    val overrides = lspSourceRoot.resolve("kotlinLsp/$fir")
    val replacements = tree(overrides).filter { it.extension == "kt" }.associateBy { overrides.relativize(it) }
    require(replacements.isNotEmpty() && replacements.keys.all { shared.resolve(it).isRegularFile() })
    val directive = Regex("""(?m)^(package |import )com\.kotlinorm\.compiler\.fir\b""")
    for (file in tree(shared).filter { it.extension == "kt" }) {
        val relative = shared.relativize(file)
        val source = (replacements[relative] ?: file).text()
        val relocated = directive.replace(source) { it.groupValues[1] + lspFirPackage }
        require("com.kotlinorm.compiler.fir" !in relocated) { "Unrelocated FIR reference in $relative" }
        destination.resolve(relative).write(relocated)
    }
}

/** Use the catalogued compiler with the server SDK first and the shared plugin utilities last. */
fun compileLanguageServerFir(jar: Path, sources: Path, output: Path, libraries: List<Path>) {
    val compiler = Path.of(requireNotNull(System.getProperty("kotlin.home")), "lib")
    val classpath = (listOf(compiler.resolve("kotlin-stdlib.jar")) + libraries + listOf(jar))
        .joinToString(File.pathSeparator)
    val language = versions().getValue("kotlin").substringBeforeLast('.')
    val java = Path.of(System.getProperty("java.home"), "bin", if (windows) "java.exe" else "java")
    run(listOf(java.toString(), "-Xmx2200m", "-cp", compiler.resolve("*").toString(),
        "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-reflect", "-no-stdlib",
        "-module-name", "kronos_lsp", "-Xjdk-release=8", "-language-version", language, "-api-version", language,
        "-Xcollection-literals", "-Xcontext-sensitive-resolution", "-Xexpect-actual-classes",
        "-classpath", classpath, "-Xfriend-paths=$jar", "-d", output.toString(), sources.toString()))
    require(output.resolve(lspRegistrar).isRegularFile()) { "Missing Kotlin LSP registrar" }
}

/** Retain the original service files, resources and manifest. Never rewrite a signed JAR. */
fun appendLanguageServerFiles(jar: Path, root: Path, sources: Boolean) {
    val temporary = Files.createTempFile(jar.parent, "kronos-ils-", ".jar")
    try {
        JarFile(jar.toFile()).use { input ->
            val manifest = input.manifest ?: Manifest().apply { mainAttributes.putValue("Manifest-Version", "1.0") }
            if (!sources) {
                manifest.mainAttributes.putValue("Kotlin-Compiler-Plugin-Since-Build", lspBuild)
                manifest.mainAttributes.putValue("Kotlin-Compiler-Plugin-Until-Build", lspBuild)
            }
            JarOutputStream(Files.newOutputStream(temporary), manifest).use { output ->
                for (entry in input.entries().asSequence()) {
                    if (entry.isDirectory || entry.name == JarFile.MANIFEST_NAME) continue
                    require(entry.name.substringAfterLast('.').uppercase() !in setOf("SF", "RSA", "EC", "DSA"))
                    output.putNextEntry(ZipEntry(entry.name).apply { time = entry.time })
                    input.getInputStream(entry).use { it.copyTo(output) }
                    output.closeEntry()
                }
                for (file in tree(root).filter { it.isRegularFile() }) {
                    val relative = root.relativize(file).joinToString("/")
                    val path = if (sources) "$lspFirPath/$relative" else relative
                    require(path.startsWith("$lspFirPath/") || path == "META-INF/kronos_lsp.kotlin_module")
                    output.putNextEntry(ZipEntry(path).apply { time = 0L })
                    Files.copy(file, output)
                    output.closeEntry()
                }
            }
        }
        Files.move(temporary, jar, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(temporary)
    }
}

/** Run before KEFS staging, Gradle metadata checksums and signing, once per JVM candidate. */
fun packageLanguageServerFir(directory: Path, version: String) {
    val base = directory.resolve("kronos-compiler-plugin-$version")
    val jar = Path.of("$base.jar")
    val work = Files.createTempDirectory("kronos-ils-")
    try {
        val sources = work.resolve("sources")
        val classes = work.resolve("classes")
        val libraries = languageServerLibraries()
        stageLanguageServerSources(sources)
        compileLanguageServerFir(jar, sources, classes, libraries)
        appendLanguageServerFiles(jar, classes, sources = false)
        appendLanguageServerFiles(Path.of("$base-sources.jar"), sources, sources = true)
        val java = Path.of(System.getProperty("java.home"), "bin", if (windows) "java.exe" else "java")
        // Java source launch discovers file system providers on its classpath. The IDE's
        // remote file system requires its own JBR and is unrelated to compiler analysis.
        val analysis = libraries.filterNot { it.fileName.toString() == "intellij.platform.ijent.community.impl.jar" }
        // Match the properties set by the SDK after startup, including IDEA's shared prefix.
        run(listOf(java.toString(), "-Didea.platform.prefix=idea", "-Dintellij.platform.product.mode=language_server", "-cp",
            (listOf(jar) + analysis).joinToString(File.pathSeparator),
            repositoryRoot.resolve("kronos-testing/ide/lsp/LanguageServerContract.java").toString(), jar.toString()))
    } finally {
        deleteTree(work)
    }
}

/** Check the actual staged artifact, including after candidate transfer between CI workers. */
fun verifyLanguageServerFir(jar: Path) {
    JarFile(jar.toFile()).use { archive ->
        val attributes = archive.manifest.mainAttributes
        for (bound in listOf("Since", "Until")) {
            require(attributes.getValue("Kotlin-Compiler-Plugin-$bound-Build") == lspBuild) {
                "Wrong Kotlin LSP $bound build in $jar"
            }
        }
        require(archive.getEntry(lspRegistrar) != null) { "Missing Kotlin LSP FIR in $jar" }
    }
}
