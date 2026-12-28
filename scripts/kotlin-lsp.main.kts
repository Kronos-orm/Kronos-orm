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
/** Each editor gets the shared FIR sources compiled against its own host API. */
enum class EditorFir(val sourceSet: String, val namespace: String) {
    LSP("kotlinLsp", "lsp"),
    KEFS("kefs", "kefs");

    val packageName = "com.kotlinorm.compiler.$namespace.fir"
    val path = packageName.replace('.', '/')
    val registrar = "$path/KronosFirExtensionRegistrar.class"
    val moduleName = "kronos_$namespace"
}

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
 * Replace only ABI-specific source files, then move
 * the server packages and imports together so Kotlin metadata preserves class identity.
 * A stale override or a qualified reference to the CLI FIR must fail the publication.
 */
fun stageEditorSources(host: EditorFir, destination: Path) {
    val root = repositoryRoot.resolve("kronos-compiler-plugin/src")
    val fir = "kotlin/com/kotlinorm/compiler/fir"
    val shared = root.resolve("main/$fir")
    val overrides = root.resolve("${host.sourceSet}/$fir")
    val replacements = tree(overrides).filter { it.extension == "kt" }.associateBy { overrides.relativize(it) }
    require(replacements.isNotEmpty() && replacements.keys.all { shared.resolve(it).isRegularFile() })
    val directive = Regex("""(?m)^(package |import )com\.kotlinorm\.compiler\.fir\b""")
    for (file in tree(shared).filter { it.extension == "kt" }) {
        val relative = shared.relativize(file)
        val source = (replacements[relative] ?: file).text()
        val relocated = directive.replace(source) { it.groupValues[1] + host.packageName }
        require("com.kotlinorm.compiler.fir" !in relocated) { "Unrelocated FIR reference in $relative" }
        destination.resolve(relative).write(relocated)
    }
}

/** Use the catalogued compiler with the host API first and the shared plugin utilities last. */
fun compileEditorFir(host: EditorFir, jar: Path, sources: Path, output: Path, libraries: List<Path>) {
    val compiler = Path.of(requireNotNull(System.getProperty("kotlin.home")), "lib")
    val classpath = (listOf(compiler.resolve("kotlin-stdlib.jar")) + libraries + listOf(jar))
        .joinToString(File.pathSeparator)
    val language = versions().getValue("kotlin").substringBeforeLast('.')
    val java = Path.of(System.getProperty("java.home"), "bin", if (windows) "java.exe" else "java")
    run(listOf(java.toString(), "-Xmx2200m", "-cp", compiler.resolve("*").toString(),
        "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-reflect", "-no-stdlib",
        "-module-name", host.moduleName, "-Xjdk-release=8", "-language-version", language, "-api-version", language,
        "-Xcollection-literals", "-Xcontext-sensitive-resolution", "-Xexpect-actual-classes",
        "-classpath", classpath, "-Xfriend-paths=$jar", "-d", output.toString(), sources.toString()))
    require(output.resolve(host.registrar).isRegularFile()) { "Missing $host registrar" }
}

/** Retain the original service files, resources and manifest. Never rewrite a signed JAR. */
fun appendEditorFiles(host: EditorFir, jar: Path, root: Path, sources: Boolean) {
    val temporary = Files.createTempFile(jar.parent, "kronos-ils-", ".jar")
    try {
        JarFile(jar.toFile()).use { input ->
            val manifest = input.manifest ?: Manifest().apply { mainAttributes.putValue("Manifest-Version", "1.0") }
            if (!sources && host == EditorFir.LSP) {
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
                    val path = if (sources) "${host.path}/$relative" else relative
                    require(path.startsWith("${host.path}/") || path == "META-INF/${host.moduleName}.kotlin_module")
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

/** Keep the build and editor coordinates byte-identical, including on local bootstrap. */
fun packageEditorFir(host: EditorFir, jar: Path, sourceJar: Path?, libraries: List<Path>) {
    val work = Files.createTempDirectory("kronos-${host.namespace}-")
    try {
        val sources = work.resolve("sources")
        val classes = work.resolve("classes")
        stageEditorSources(host, sources)
        compileEditorFir(host, jar, sources, classes, libraries)
        appendEditorFiles(host, jar, classes, sources = false)
        if (sourceJar != null) appendEditorFiles(host, sourceJar, sources, sources = true)
    } finally {
        deleteTree(work)
    }
}

/** IDEA uses the earlier unified declaration status API. Never bundle that compiler itself. */
fun packageKefsFir(jar: Path, sourceJar: Path? = null) {
    if (JarFile(jar.toFile()).use { it.getEntry(EditorFir.KEFS.registrar) != null }) return
    packageEditorFir(EditorFir.KEFS, jar, sourceJar, listOf(catalogMavenJar("kefs-compiler-api")))
}

/** Assemble and exercise the editor front ends before computing publication checksums. */
fun packageEditorFrontends(directory: Path, version: String) {
    val base = directory.resolve("kronos-compiler-plugin-$version")
    val jar = Path.of("$base.jar")
    val sources = Path.of("$base-sources.jar")
    packageKefsFir(jar, sources)
    val libraries = languageServerLibraries()
    packageEditorFir(EditorFir.LSP, jar, sources, libraries)
    val java = Path.of(System.getProperty("java.home"), "bin", if (windows) "java.exe" else "java")
    // Java source launch discovers file system providers on its classpath. The IDE's
    // remote file system requires its own JBR and is unrelated to compiler analysis.
    val analysis = libraries.filterNot { it.fileName.toString() == "intellij.platform.ijent.community.impl.jar" }
    // Match the properties set by the SDK after startup, including IDEA's shared prefix.
    run(listOf(java.toString(), "-Didea.platform.prefix=idea", "-Dintellij.platform.product.mode=language_server", "-cp",
        (listOf(jar) + analysis).joinToString(File.pathSeparator),
        repositoryRoot.resolve("kronos-testing/ide/lsp/LanguageServerContract.java").toString(), jar.toString()))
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
        for (host in EditorFir.entries) {
            require(archive.getEntry(host.registrar) != null) { "Missing $host FIR in $jar" }
        }
    }
}
