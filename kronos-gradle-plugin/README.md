# Module kronos-gradle-plugin

Gradle plugin that wires the Kronos compiler plugin into Kotlin compilation.

## Usage

```kotlin
plugins {
    kotlin("jvm") version "2.5.0"
    id("com.kotlinorm.kronos-gradle-plugin") version "0.5.0"
}

kotlin {
    compilerOptions {
        freeCompilerArgs.addAll("-Xcollection-literals", "-Xcontext-sensitive-resolution")
    }
}
```

Collection literals enable DSL forms such as `select { [it.id, it.name] }`.

## How It Works

The Gradle plugin registers `kronos-compiler-plugin` for Kotlin compilations. FIR resolves DSL calls and declares entity members. The backend emits the platform provider.

For Native, the shared source task emits the module entry and the list of dependencies it registers. Each target compilation generates a Kotlin function for the remaining dependencies, including associated compilations. Gradle supplies the function name to the compiler, which links it into the shared entry before local registration. Dependency manifests are read during task execution.

The Kotlin Toolchain plugin has its own Native source generator. Maven JVM builds register their provider through `META-INF/services`. Neither invokes these Gradle tasks.

## Build

Kotlin Toolchain builds this JVM library with the Gradle plugin descriptor and compiler version resource from `src/main/resources`. The release script adds the standard Maven plugin marker.

```sh
scripts/run build test -m kronos-gradle-plugin -p jvm
```

Gradle consumption is verified through the [Android](https://github.com/Kronos-orm/kronos-example-android), [Spring Boot](https://github.com/Kronos-orm/kronos-example-spring-boot), [Ktor](https://github.com/Kronos-orm/kronos-example-ktor), and [Vert.x](https://github.com/Kronos-orm/kronos-example-vertx) applications. Their CI builds consume the staged publications. The [Solon](https://github.com/Kronos-orm/kronos-example-solon) and Spring Boot Maven applications verify Maven integration.

## Version Sync

Use `scripts/run version set <version>` to update `libs.versions.toml`, the shared publication template and the compiler version resource together.
