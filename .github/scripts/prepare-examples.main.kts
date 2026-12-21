@file:Import("../../scripts/common.main.kts")

import java.nio.file.Path
import kotlin.io.path.readText

fun replaceOne(path: Path, pattern: String, replacement: String) {
    val source = path.readText()
    val regex = Regex(pattern, RegexOption.MULTILINE)
    require(regex.findAll(source).count() == 1) { "Expected one match in $path: $pattern" }
    path.write(regex.replace(source) { replacement })
}

fun alignDependency(path: Path, artifact: String, version: String) = replaceOne(
    path, "implementation\\(\"com\\.kotlinorm:$artifact:[^\"]+\"\\)",
    "implementation(\"com.kotlinorm:$artifact:$version\")"
)

fun alignPlugin(path: Path, plugin: String, version: String) = replaceOne(
    path, "id\\(\"${Regex.escape(plugin)}\"\\) version \"[^\"]+\"", "id(\"$plugin\") version \"$version\""
)

fun verifySqliteSource(workspace: Path) {
    val source = workspace.resolve("kronos-example-ios/shared/src/nativeInterop/sqlite")
    val lock = jsonMapper.readTree(source.resolve("source-lock.json").toFile())
    val hashes = lock.path("sha256")
    require(hashes.isObject && hashes.fieldNames().asSequence().toSet() == setOf("sqlite3.c", "sqlite3.h")) {
        "SQLite source lock must identify sqlite3.c and sqlite3.h"
    }
    for ((name, expected) in hashes.fields().asSequence()) {
        require(expected.isTextual && expected.asText().matches(Regex("[0-9a-f]{64}"))) {
            "Invalid locked SHA-256: $name"
        }
        require(digest(source.resolve(name)) == expected.asText()) { "SQLite source SHA-256 mismatch: $name" }
    }
    println("SQLite ${lock.path("version").asText()}: source and header match source-lock.json")
}

/**
 * Both modules at f9d5386 declare the pre-2.5 Apple target set. Check the pinned files
 * before editing either module so an upstream change cannot silently drop another target.
 * Keep the iOS x64 simulator and both Linux architectures in the consumer graph.
 */
fun alignNativeTargets(example: Path) {
    val shared = example.resolve("shared/build.gradle.kts")
    val entities = example.resolve("platform-entities/build.gradle.kts")
    require(digest(shared) == "70846076cc05f9696ae7addba900944bf45c87f0c21527143484772202a4ecb9" &&
        digest(entities) == "8acacddd45afaa2071f3e46f52c0ae0d9f65bc4967289e929c563a82fa2d7ed0") {
        "Native example build changed since f9d5386. Review the Kotlin 2.5 target declarations."
    }
    // The shared module uses a desktop list and standalone calls. The entity module
    // separates targets with semicolons, so the surrounding syntax must be removed too.
    replaceOne(shared, """macosX64\(\), """, "")
    replaceOne(shared, """^    tvosX64\(\)\n""", "")
    replaceOne(shared, """^    watchosX64\(\)\n""", "")
    replaceOne(shared, """^    val hostTargetName = .+$""", "    val hostTargetName = \"macosArm64\"")
    for (target in listOf("macosX64", "tvosX64", "watchosX64")) {
        replaceOne(entities, Regex.escape("$target(); "), "")
    }
}

fun alignNative(workspace: Path, version: String, kotlin: String) {
    val example = workspace.resolve("kronos-example-ios")
    alignNativeTargets(example)
    val catalog = example.resolve("gradle/libs.versions.toml")
    for ((key, value) in mapOf("kotlin" to kotlin, "kronos" to version)) {
        replaceOne(catalog, "^$key\\s*=\\s*\"[^\"]+\"", "$key = \"$value\"")
    }
}

fun alignAndroid(workspace: Path, version: String, kotlin: String) {
    val example = workspace.resolve("kronos-example-android")
    // Kotlin 2.5 requires Gradle 8.14 or newer. Preserve the distribution mirror.
    val wrapper = example.resolve("gradle/wrapper/gradle-wrapper.properties")
    if ("gradle-8.13-bin.zip" in wrapper.readText()) {
        replaceOne(wrapper, """gradle-8\.13-bin\.zip""", "gradle-8.14.3-bin.zip")
    }
    val build = example.resolve("build.gradle.kts")
    alignPlugin(build, "org.jetbrains.kotlin.android", kotlin)
    alignPlugin(build, "com.kotlinorm.kronos-gradle-plugin", version)
    for (artifact in listOf("kronos-core", "kronos-logging")) {
        alignDependency(example.resolve("app/build.gradle.kts"), artifact, version)
    }
}

/** Align every Kotlin plugin in a JVM build, including Vert.x serialization. */
fun alignKotlinPlugin(build: Path, plugin: String, version: String) {
    replaceOne(
        build, """kotlin\s*\("${Regex.escape(plugin)}"\) version "[^"]+"""",
        "kotlin(\"$plugin\") version \"$version\""
    )
}

/**
 * Align applications that declare Kotlin directly in their plugin blocks.
 * Ktor also reads a project property while Vert.x applies the serialization plugin.
 */
fun alignKotlinApplications(workspace: Path, version: String, kotlin: String) {
    for (name in listOf("ktor", "vertx")) {
        val project = workspace.resolve("kronos-example-$name")
        val build = project.resolve("build.gradle.kts")
        alignKotlinPlugin(build, "jvm", kotlin)
        if (name == "vertx") alignKotlinPlugin(build, "plugin.serialization", kotlin)
        else replaceOne(project.resolve("gradle.properties"), "^kotlin_version=.*$", "kotlin_version=$kotlin")
        alignPlugin(build, "com.kotlinorm.kronos-gradle-plugin", version)
        for (artifact in listOf("kronos-core", "kronos-jdbc-wrapper")) alignDependency(build, artifact, version)
    }
}

/**
 * Match both the producer and the consuming compiler. Ktor reads a second version
 * from gradle.properties, Spring uses a catalog plus project properties, and both
 * Maven projects derive compiler and library dependencies from their POM properties.
 */
fun alignJvm(workspace: Path, version: String, kotlin: String) {
    alignKotlinApplications(workspace, version, kotlin)
    // Keep plugin aliases and independent version properties in sync.
    val spring = workspace.resolve("kronos-example-spring-boot")
    val gradle = spring.resolve("gradle-project")
    for ((key, value) in mapOf("kotlin" to kotlin, "kronos" to version)) {
        replaceOne(gradle.resolve("libs.versions.toml"), "^$key = \"[^\"]+\"", "$key = \"$value\"")
    }
    for ((key, value) in mapOf("version" to version, "kronosVersion" to version, "kotlinVersion" to kotlin)) {
        replaceOne(gradle.resolve("gradle.properties"), "^$key=.*$", "$key=$value")
    }
    for (pom in listOf(spring.resolve("maven-project/pom.xml"), workspace.resolve("kronos-example-solon/pom.xml"))) {
        replaceOne(pom, "<kronos.version>[^<]+</kronos.version>", "<kronos.version>$version</kronos.version>")
        replaceOne(pom, "<kotlin.version>[^<]+</kotlin.version>", "<kotlin.version>$kotlin</kotlin.version>")
    }
}

cli {
    if (args.isEmpty() || args.any { it in setOf("--help", "-h") }) {
        println("Usage: prepare-examples.main.kts android|native|jvm --workspace PATH")
    } else {
        val options = Options(args)
        options.validate(setOf("--workspace"))
        require(options.positional.size == 1) { "Expected one example family" }
        val workspace = Path.of(requireNotNull(options.one("--workspace"))).toAbsolutePath()
        val current = versions()
        val version = current.getValue("version")
        val kotlin = current.getValue("kotlin")
        when (options.positional.single()) {
            "android" -> alignAndroid(workspace, version, kotlin)
            "native" -> {
                verifySqliteSource(workspace)
                alignNative(workspace, version, kotlin)
            }
            "jvm" -> alignJvm(workspace, version, kotlin)
            else -> error("Unknown example family: ${options.positional.single()}")
        }
        println("Example versions aligned: Kronos $version, Kotlin $kotlin")
    }
}
