@file:Import("../../scripts/common.main.kts")

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.jar.JarFile
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

if (args.singleOrNull() in setOf("--help", "-h")) {
    println("Usage: verify-gradle-incremental.main.kts --repository PATH [--gradle EXECUTABLE] [--maven EXECUTABLE]")
    kotlin.system.exitProcess(0)
}

val servicePath = "META-INF/services/com.kotlinorm.utils.GeneratedTypeProvider"

/**
 * Use an isolated consumer so each transition goes through the real Gradle plugin and KGP.
 * Exclusive repositories prevent missing candidate artifacts from resolving from Central.
 * Run the packaged jar, so deleted service entries cannot hide in a classes-only classpath.
 */
fun writeConsumer(root: Path) {
    val catalog = versions()
    val exclusive = """
        exclusiveContent {
            forRepository { maven { url = uri(System.getenv("KRONOS_PROBE_REPOSITORY")) } }
            filter {
                includeGroup("com.kotlinorm")
                includeGroup("com.kotlinorm.kronos-gradle-plugin")
            }
        }
    """.trimIndent()
    root.resolve("settings.gradle").writeText("""
        pluginManagement {
            repositories {
                $exclusive
                gradlePluginPortal()
                mavenCentral()
            }
        }
        rootProject.name = "fragment-probe"
    """.trimIndent())
    root.resolve("build.gradle").writeText("""
        plugins {
            id 'org.jetbrains.kotlin.jvm' version '${catalog.getValue("kotlin")}'
            id 'com.kotlinorm.kronos-gradle-plugin' version '${catalog.getValue("version")}'
        }
        group = "probe"
        repositories {
            $exclusive
            mavenCentral()
        }
        dependencies { implementation("com.kotlinorm:kronos-core:${catalog.getValue("version")}") }
        tasks.named('jar') { archiveFileName.set("probe.jar") }
        tasks.register("verifyProvider", JavaExec) {
            dependsOn tasks.named('jar')
            classpath = files(tasks.named('jar'), configurations.runtimeClasspath)
            mainClass.set("probe.ProbeKt")
            args(System.getenv("KRONOS_PROBE_EXPECTED"))
        }
    """.trimIndent())
    writeRuntimeProbe(root)
}

/**
 * Verify provider discovery at runtime without relying on Gradle or Maven provider IDs.
 * Only providers loaded from the same jar as this entry point belong to the fixture.
 */
fun writeRuntimeProbe(root: Path) {
    root.resolve("src/main/kotlin/probe/Probe.kt").writeText("""
        @file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)
        package probe

        import com.kotlinorm.utils.*
        import java.util.ServiceLoader
        import kotlin.reflect.KType

        private object Marker

        /** Ensure each entity factory is registered exactly once in the packaged application. */
        fun main(args: Array<String>) {
            val owners = mutableListOf<String>()
            val registrar = object : GeneratedTypeRegistrar {
                override fun registerKPojo(type: KType, ownerId: String, constructorSignature: String, factory: KPojoFactory) {
                    owners += ownerId
                }
                override fun registerEnum(type: KType, entryNames: List<String>, factory: EnumFactory) = Unit
            }
            // Dependencies can expose their own providers via the same class loader.
            val application = Marker::class.java.protectionDomain.codeSource.location
            ServiceLoader.load(GeneratedTypeProvider::class.java)
                .filter { it.javaClass.protectionDomain.codeSource.location == application }
                .forEach { it.contributeTo(registrar) }
            val expected = args.single().removePrefix("owners=").split(',').filter { it.isNotEmpty() }.map { "probe." + it }
            check(owners.sorted() == expected.sorted()) { "Unexpected runtime registrations " + owners }
        }
    """.trimIndent())
}

/**
 * Compare the service descriptor with all physical source fragments, including stale
 * classes that the ServiceLoader might never discover. A last-source deletion must
 * remove the descriptor itself instead of packaging a file with no entries.
 */
fun fragments(jarPath: Path, expectedCount: Int): Set<String> = JarFile(jarPath.toFile()).use { jar ->
    val service = jar.getJarEntry(servicePath)
    val names = service?.let { jar.getInputStream(it).bufferedReader().use { reader -> reader.readLines() } }.orEmpty()
    check((service == null) == (expectedCount == 0)) { "Unexpected service file for $expectedCount fragments" }
    check(names == names.distinct().sorted() && names.size == expectedCount) { "Unexpected service entries $names" }
    // Synthetic lambda classes carry a suffix and must never be service providers.
    val pattern = Regex("com/kotlinorm/generated/factory/KronosGeneratedTypeProvider_[0-9a-f]{16}_[0-9a-f]{16}\\.class")
    val physical = jar.entries().asSequence().map { it.name }.filter(pattern::matches)
        .map { it.removeSuffix(".class").replace('/', '.') }.toSet()
    check(physical == names.toSet()) { "Service $names does not match packaged providers $physical" }
    physical
}

/**
 * Keep one entity unchanged across builds. Its class timestamp detects an accidental
 * full rebuild, while fragment identities distinguish an edit from a source rename.
 * Every step also resolves and executes the packaged providers in a fresh JVM.
 */
fun verifyTransitions(root: Path, repository: Path, gradle: String) {
    val sources = root.resolve("src/main/kotlin/probe").createDirectories()
    writeConsumer(root)
    fun writeEntity(file: String, name: String) = sources.resolve(file).writeText(
        "package probe\nclass $name(val id: Long = 0) : com.kotlinorm.interfaces.KPojo\n"
    )
    fun verify(vararg entities: String): Set<String> {
        val command = listOf(gradle, "verifyProvider", "--console=plain", "--no-build-cache", "-Pkotlin.incremental=true")
        run(command, root, mapOf("KRONOS_PROBE_REPOSITORY" to repository.toUri().toString(),
            "KRONOS_PROBE_EXPECTED" to entities.joinToString(",", prefix = "owners=")))
        return fragments(root.resolve("build/libs/probe.jar"), entities.size)
    }

    writeEntity("Stable.kt", "Stable")
    val stable = verify("Stable")
    val unchanged = root.resolve("build/classes/kotlin/main/probe/Stable.class")
    // A fixed past date is reliable even on filesystems with coarse timestamp precision.
    Files.setLastModifiedTime(unchanged, FileTime.fromMillis(1_700_000_000_000L))
    val stamp = Files.getLastModifiedTime(unchanged)
    writeEntity("Mutable.kt", "First")
    val added = verify("Stable", "First")
    check(added.containsAll(stable)) { "Adding a source replaced the stable fragment" }
    writeEntity("Mutable.kt", "Second")
    check(verify("Stable", "Second") == added) { "Editing a source changed its fragment identity" }
    Files.move(sources.resolve("Mutable.kt"), sources.resolve("Moved.kt"))
    val moved = verify("Stable", "Second")
    check(moved.intersect(added) == stable) { "Renaming a source retained its old fragment" }
    Files.delete(sources.resolve("Moved.kt"))
    check(verify("Stable") == stable) { "Deleted source still contributes a provider" }
    check(Files.getLastModifiedTime(unchanged) == stamp) { "Unrelated Stable.kt was recompiled" }
    Files.delete(sources.resolve("Stable.kt"))
    verify()
}

/**
 * Keep the Maven fixture independent of the Gradle plugin marker and generated sources.
 * Pin both plugins to the staged project and compiler versions.
 */
fun writeMavenProject(root: Path) {
    val current = versions()
    root.resolve("pom.xml").writeText("""
        <project xmlns="http://maven.apache.org/POM/4.0.0">
          <modelVersion>4.0.0</modelVersion>
          <groupId>probe</groupId><artifactId>maven-probe</artifactId><version>1</version>
          <dependencies>
            <dependency>
              <groupId>com.kotlinorm</groupId><artifactId>kronos-core</artifactId>
              <version>${current.getValue("version")}</version>
            </dependency>
            <dependency>
              <groupId>org.jetbrains.kotlin</groupId><artifactId>kotlin-stdlib</artifactId>
              <version>${current.getValue("kotlin")}</version>
            </dependency>
          </dependencies>
          <build>
            <sourceDirectory>src/main/kotlin</sourceDirectory>
            <plugins><plugin>
              <groupId>org.jetbrains.kotlin</groupId><artifactId>kotlin-maven-plugin</artifactId>
              <version>${current.getValue("kotlin")}</version>
              <executions><execution><id>compile</id><goals><goal>compile</goal></goals></execution></executions>
              <configuration><compilerPlugins><plugin>kronos-maven-plugin</plugin></compilerPlugins></configuration>
              <dependencies><dependency>
                <groupId>com.kotlinorm</groupId><artifactId>kronos-maven-plugin</artifactId>
                <version>${current.getValue("version")}</version>
              </dependency></dependencies>
            </plugin></plugins>
          </build>
        </project>
    """.trimIndent())
}

/**
 * Consume the same staged artifacts in an independent Maven build. A private local
 * repository prevents accidental reuse of installed snapshots. The application must
 * contribute two factories through a single execution-level service provider.
 */
fun verifyMaven(root: Path, repository: Path, maven: String) {
    val sources = root.resolve("src/main/kotlin/probe").createDirectories()
    writeRuntimeProbe(root)
    for (name in listOf("First", "Second")) {
        sources.resolve("$name.kt").writeText("package probe\nclass $name : com.kotlinorm.interfaces.KPojo\n")
    }
    writeMavenProject(root)
    val local = root.resolve("maven-local")
    copyTree(repository.resolve("com/kotlinorm"), local.resolve("com/kotlinorm"))
    run(listOf(maven, "-B", "-Dmaven.repo.local=$local", "package",
        "org.apache.maven.plugins:maven-dependency-plugin:3.9.0:build-classpath",
        "-Dmdep.outputFile=classpath.txt"), root)
    val artifact = root.resolve("target/maven-probe-1.jar")
    JarFile(artifact.toFile()).use { jar ->
        val service = requireNotNull(jar.getJarEntry(servicePath)) { "Missing Maven service descriptor" }
        val provider = jar.getInputStream(service).bufferedReader().use { it.readLines().single() }
        check(jar.getJarEntry(provider.replace('.', '/') + ".class") != null) { "Missing provider $provider" }
    }
    val classpath = artifact.toString() + java.io.File.pathSeparator + Files.readString(root.resolve("classpath.txt")).trim()
    run(listOf(java(), "-cp", classpath, "probe.ProbeKt", "owners=First,Second"), root)
}

cli {
    val options = Options(args)
    require(options.positional.isEmpty()) { "Unexpected arguments: ${options.positional}" }
    options.validate(setOf("--repository", "--gradle", "--maven"))
    val repository = Path.of(requireNotNull(options.one("--repository"))).toAbsolutePath().normalize()
    require(Files.isDirectory(repository.resolve("com/kotlinorm"))) { "No staged artifacts in $repository" }
    val root = Files.createTempDirectory(repositoryRoot.resolve("build").createDirectories(), "gradle-incremental-")
    println("Isolated Gradle consumer: $root")
    verifyTransitions(root, repository, requireNotNull(options.one("--gradle", "gradle")))
    options.one("--maven")?.let { verifyMaven(root.resolve("maven"), repository, it) }
    println("Verified provider addition, replacement, rename, deletion and removal of the final descriptor.")
}
