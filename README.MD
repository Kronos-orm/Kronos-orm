<p align="center">
    <a href="https://www.kotlinorm.com">
        <img src="assets/logo_dark.png" alt="logo" height="256" width="256">
    </a>
</p>

---------

<h1 align="center">
    Kronos-ORM
</h1>

English | [简体中文](https://github.com/Kronos-orm/Kronos-orm/blob/main/README-zh_CN.MD)

<h3 align="center">
A modern ORM framework designed for Kotlin.
</h3>
<div align="center">

Kronos is a compiler-plugin-powered ORM framework for Kotlin. Zero reflection, strong typing, multi-database support. Share models and queries across JVM, Android/JVM and Kotlin/Native applications.

[![Kotlin](https://img.shields.io/badge/kotlin-2.5.0-%237f52ff.svg?logo=kotlin)](http://kotlinlang.org)
[![Awesome Kotlin Badge](https://kotlin.link/awesome-kotlin.svg)](https://github.com/Heapy/awesome-kotlin)
[![License](https://img.shields.io/:license-apache_2.0-green.svg)](https://www.apache.org/licenses/LICENSE-2.0.html)

[![Codacy Badge](https://app.codacy.com/project/badge/Grade/eb64ca7cb21949c4a469c8a4bc095938)](https://app.codacy.com/gh/Kronos-orm/Kronos-orm/dashboard?utm_source=gh&utm_medium=referral&utm_content=&utm_campaign=Badge_grade)
[![Coverage](https://github.com/Kronos-orm/Kronos-orm/raw/coverage/coverage-compiler-plugin.svg)](https://coverage.kotlinorm.com/kronos-compiler-plugin)
[![Coverage](https://github.com/Kronos-orm/Kronos-orm/raw/coverage/coverage-core.svg)](https://coverage.kotlinorm.com/kronos-core)
[![Coverage](https://github.com/Kronos-orm/Kronos-orm/raw/coverage/coverage-syntax.svg)](https://coverage.kotlinorm.com/kronos-syntax)
[![Coverage](https://github.com/Kronos-orm/Kronos-orm/raw/coverage/coverage-codegen.svg)](https://coverage.kotlinorm.com/kronos-codegen)

[![CI](https://github.com/Kronos-orm/Kronos-orm/actions/workflows/kronos-kmp-testing.yml/badge.svg)](https://github.com/Kronos-orm/Kronos-orm/actions/workflows/kronos-kmp-testing.yml)

[![Maven Central](https://img.shields.io/maven-central/v/com.kotlinorm/kronos-core.svg?label=Maven%20Central)](https://search.maven.org/search?q=g:com.kotlinorm)
[![Maven Central Snapshots](https://img.shields.io/badge/Maven%20Central%20Snapshots-browse-blue?link=https%3A%2F%2Fcentral.sonatype.com%2Fservice%2Frest%2Frepository%2Fbrowse%2Fmaven-snapshots%2Fcom%2Fkotlinorm%2F)](https://central.sonatype.com/service/rest/repository/browse/maven-snapshots/com/kotlinorm/)

[Official Website](https://www.kotlinorm.com) | [Documentation](https://kotlinorm.com/#/documentation/en/getting-started/quick-start) | [Discord](https://discord.gg/Vn8EzxRX) | [QQ群](https://qm.qq.com/q/V821JzFUcM)
</div>

<p align="center">
  <a href="https://github.com/Kronos-orm/Kronos-orm/stargazers">
    <img src="assets/github-star-zoom.svg" alt="Star Kronos ORM on GitHub" width="820">
  </a>
</p>

--------

## Why Kronos

- **Generated entity access** — The compiler plugin generates field readers and writers for KPojo entities.
- **Kotlin-native DSL** — Write conditions with `==`, `>`, `<`, `in`, `like` directly. No `.eq()`, `.gt()`, `.lt()` boilerplate.
- **Multi-database** — Built-in dialects for MySQL, PostgreSQL, SQLite, H2, SQL Server, Oracle, and DM8 (Dameng).
- **Full-featured** — Transactions, cascading (1:1 / 1:N / M:N), schema sync, serialization, cross-database joins.
- **Built-in strategies** — Logical deletion, optimistic lock, create/update timestamps. All configurable.
- **Framework and platform integration** — Spring Boot, Ktor, Vert.x, Solon, Android/JVM SQLite, and Native SQLite on Apple, Linux and Windows.
- **Kotlin Multiplatform** — Share models and ORM operations in `commonMain`; see the [KMP guide](https://kotlinorm.com/#/documentation/en/getting-started/kmp).
- **Coroutine-friendly** — Designed for structured concurrency from the ground up.
- **Compile-time mappers** — Generated methods convert between KPojo and Map.
- **Compile-time typed projections** — `select`, `join`, and `union` expose generated result types whose fields and aliases are checked by Kotlin.
- **Composable queries** — Projection types flow through derived subqueries, scalar and predicate subqueries, INSERT SELECT, CTAS, and Union query layers.

## For Contributors

Build the repository with JDK 21 and the checked-in Kotlin Toolchain wrapper. `scripts/run` downloads and verifies the Kotlin script SDK selected by `libs.versions.toml`; use `scripts\run.cmd` on Windows:

```sh
scripts/run build bootstrap
scripts/run build build -m kronos-core -p jvm
scripts/run build test -m kronos-syntax -p jvm
scripts/run build test -m kronos-compiler-plugin -p jvm
scripts/run build test -m kronos-core -p jvm
```

`scripts/build.main.kts` builds the compiler plugin from source and prepares the local Maven repository before running the requested Kotlin Toolchain command. For Native, select a target such as `-p iosArm64`.

The multi-module build is declared in `project.yaml`. Shared configuration lives in `templates/`, local Toolchain plugins in `plugins/`, repository commands in `scripts/`, and editor integration tests in `kronos-testing/ide/`. Each production module keeps its own `module.yaml` and tests.

Install the official [Kotlin Toolchain IDE plugin](https://kotlin-toolchain.org/latest/getting-started/ide-setup/) and KEFS, then open this repository's `project.yaml`. The Toolchain plugin imports the build model; KEFS loads Kronos compiler extensions for editor analysis. Bootstrap prepares the ordinary compiler coordinate in Maven Local for import and keeps KEFS compatibility artifacts in `build/repository/bootstrap`. The shared `.idea/kotlin-plugins.xml` configures the local bootstrap, Maven Central and snapshot repositories. See [IDE integration tests](kronos-testing/ide/README.md) for editor verification.

AI coding assistants can use the skill guide under `.agents/skills/` for architecture and workflow context.

--------

## Quick Example

Configure the default data source, then call `runExample()` to create the table and exercise CRUD operations.

```kotlin
import com.kotlinorm.Kronos
import com.kotlinorm.annotations.PrimaryKey
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.ddl.schema
import com.kotlinorm.orm.delete.delete
import com.kotlinorm.orm.insert.insert
import com.kotlinorm.orm.select.select
import com.kotlinorm.orm.update.update

data class User(
    @PrimaryKey(identity = true) val id: Long? = null,
    val username: String? = null,
    val age: Int? = null
) : KPojo

fun runExample() {
    Kronos.dataSource().schema.createTable<User>()
    val inserted = User(username = "test", age = 18).insert().withId().execute()
    val id = checkNotNull(inserted.lastInsertId)
    val users = User().select().where { it.age == 18 }.toList()
    println(users)
    User(id = id, age = 19).update().by { it.id }.execute()
    User(id = id).delete().by { it.id }.execute()
}
```

## Projection and Subquery Example

Kronos adds compiler-generated projection types to Kotlin queries, so selected aliases can be consumed by the next query layer.

The database computes the display name with `COALESCE` and the age indicator with `CASE WHEN`.

```kotlin
val profiles = User().select {
    [
        (it.username?.lowercase() ?: "guest") to "displayName",
        (if (it.age == null) 0 else 1).alias("hasAge")
    ]
}.toList()
```

For a named result, call a plain Kotlin data class constructor inside `select`.

```kotlin
data class UserSummary(val id: Long?, val username: String?)

val summaries: List<UserSummary> = User()
    .select { UserSummary(it.id, it.username) }
    .toList()
```

Use `qualify` to filter a window result. This query returns the latest order for each user in one SQL statement.

```kotlin
import com.kotlinorm.functions.bundled.exts.PolymerizationFunctions.count
import com.kotlinorm.functions.bundled.exts.WindowFunctions.rowNumber
import com.kotlinorm.orm.select.qualify
import com.kotlinorm.orm.union.union

val rankedOrders = Order()
    .select {
        [
            it.id,
            it.userId,
            it.amount,
            rowNumber()
                .over {
                    partitionBy(it.userId)
                    orderByDesc(it.createTime)
                }
                .alias("rn")
        ]
    }
// projection: { id: Int?, userId: Int?, amount: BigDecimal?, rn: Int? }

val latestOrders = rankedOrders
    .qualify { it.rn == 1 }
    .toList()
// result: List<{ id: Int?, userId: Int?, amount: BigDecimal?, rn: Int? }>

val orderCounts = Order()
    .select { [it.userId, count(it.id).alias("orderCount")] }
    .groupBy { it.userId }
// projection: { userId: Int?, orderCount: Long? }

orderCounts
    .insertInto<UserOrderSummary> { [it.userId, it.orderCount] }
    .execute()

val adultUsers = User()
    .select { [it.id, it.username, it.age] }
    .where { it.age >= 18 }
// projection: { id: Long?, username: String?, age: Int? }

Kronos.dataSource().schema.createTable(UserArchive(), adultUsers)

val currentUsers = User().select { [it.id, it.username] }.where { it.age >= 18 }
// projection: { id: Long?, username: String? }

val archivedUsers = ArchivedUser().select { [it.id, it.username] }
// projection: { id: Long?, username: String? }

val users = union(currentUsers, archivedUsers)
    .select { [it.id, it.username] }
    .toList()
// result: List<{ id: Long?, username: String? }>
```

## Requirements

| Dependency | Version |
|------------|---------|
| JDK | 8+ |
| Kotlin | 2.5.0 |
| Kotlin Toolchain | 0.13.0 |
| Gradle | A version supported by Kotlin 2.5.0 |
| Maven | 3.9+ |

For IntelliJ IDEA, install [Kotlin External FIR Support (KEFS)](https://plugins.jetbrains.com/plugin/26480-kotlin-external-fir-support) by [Mr3zee](https://github.com/Mr3zee) and configure the Kronos compiler bundle. See [IDE support](https://kotlinorm.com/#/documentation/en/resources/kefs) for setup.

--------

## Installation

[Kronos 0.5.0 migration guide](https://kotlinorm.com/#/documentation/en/resources/release-notes#upgrade-040-050)

The installation snippets below target `0.5.0` (in development). To run the `where`, `select` and `schema` examples on this branch, use the `0.5.0` plugins and runtime built from the same revision.

<details>
<summary><b>Kotlin Toolchain</b></summary>

```yaml
product: jvm/app

dependencies:
  - com.kotlinorm:kronos-core:0.5.0
  - com.kotlinorm:kronos-jdbc-wrapper:0.5.0

settings:
  kotlin:
    version: 2.5.0
    compileIncrementally: false
    freeCompilerArgs:
      - -Xcollection-literals
      - -Xcontext-sensitive-resolution
    compilerPlugins:
      - id: kronos-compiler-plugin
        dependency: com.kotlinorm:kronos-compiler-plugin:0.5.0
        options:
          generated-provider-id: com.example:app:main
          generated-provider-fq-name: com.kotlinorm.generated.factory.AppGeneratedTypeProvider
```

Add `resources/META-INF/services/com.kotlinorm.utils.GeneratedTypeProvider`:

```text
com.kotlinorm.generated.factory.AppGeneratedTypeProvider
```

Place Kotlin sources in `src/` and run `./kotlin run`. [Installation](https://kotlinorm.com/#/documentation/en/getting-started/installation) · [KMP setup](https://kotlinorm.com/#/documentation/en/getting-started/kmp)

</details>

<details>
<summary><b>Gradle (Kotlin DSL)</b></summary>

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

dependencies {
    implementation("com.kotlinorm:kronos-core:0.5.0")
    implementation("com.kotlinorm:kronos-jdbc-wrapper:0.5.0")
    implementation("com.mysql:mysql-connector-j:9.7.0")
}
```

</details>

<details>
<summary><b>Gradle (Groovy)</b></summary>

```groovy
plugins {
    id 'org.jetbrains.kotlin.jvm' version '2.5.0'
    id 'com.kotlinorm.kronos-gradle-plugin' version '0.5.0'
}

kotlin {
    compilerOptions {
        freeCompilerArgs.addAll("-Xcollection-literals", "-Xcontext-sensitive-resolution")
    }
}

dependencies {
    implementation 'com.kotlinorm:kronos-core:0.5.0'
    implementation 'com.kotlinorm:kronos-jdbc-wrapper:0.5.0'
    implementation 'com.mysql:mysql-connector-j:9.7.0'
}
```

</details>

<details>
<summary><b>Maven</b></summary>

```xml
<project>
    <dependencies>
        <dependency>
            <groupId>com.kotlinorm</groupId>
            <artifactId>kronos-core</artifactId>
            <version>0.5.0</version>
        </dependency>
        <dependency>
            <groupId>com.kotlinorm</groupId>
            <artifactId>kronos-jdbc-wrapper</artifactId>
            <version>0.5.0</version>
        </dependency>
        <dependency>
            <groupId>com.mysql</groupId>
            <artifactId>mysql-connector-j</artifactId>
            <version>9.7.0</version>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <plugin>
                <groupId>org.jetbrains.kotlin</groupId>
                <artifactId>kotlin-maven-plugin</artifactId>
                <version>2.5.0</version>
                <extensions>true</extensions>
                <configuration>
                    <args>
                        <arg>-Xcollection-literals</arg>
                        <arg>-Xcontext-sensitive-resolution</arg>
                    </args>
                    <compilerPlugins>
                        <plugin>kronos-maven-plugin</plugin>
                    </compilerPlugins>
                </configuration>
                <dependencies>
                    <dependency>
                        <groupId>com.kotlinorm</groupId>
                        <artifactId>kronos-maven-plugin</artifactId>
                        <version>0.5.0</version>
                    </dependency>
                </dependencies>
            </plugin>
        </plugins>
    </build>
</project>
```

</details>

### Android/JVM and SQLite

Android/JVM applications use `kronos-core`, the Gradle plugin, and a `KronosDataSourceWrapper` around Android `SQLiteDatabase`. The [Android SQLite guide](https://kotlinorm.com/#/documentation/en/database/android-sqlite) covers setup and wrapper integration; the [Android example](https://github.com/Kronos-orm/kronos-example-android) provides a complete application.

### Kotlin Multiplatform and Native SQLite

Share KPojo models and queries in `commonMain`, then provide a platform connection through `KronosExecutionWrapper`. The [KMP guide](https://kotlinorm.com/#/documentation/en/getting-started/kmp) covers setup and initialization. The [Native SQLite guide](https://kotlinorm.com/#/documentation/en/database/native-sqlite) and [Native reference application](https://github.com/Kronos-orm/kronos-example-ios) cover Apple, Linux and Windows connections.

## Supported Databases

MySQL | PostgreSQL | SQLite | H2 | SQL Server | Oracle | DM8 (Dameng)

> Kronos selects SQL rendering and table-structure statements from the active database dialect.

--------

## Usage

### Connect to Database

```kotlin
import com.kotlinorm.Kronos
import com.kotlinorm.connect

Kronos.connect(
    url = "jdbc:mysql://localhost:3306/kronos",
    userName = "root",
    password = "******",
    driverClassName = "com.mysql.cj.jdbc.Driver"
)
```

`Kronos.connect(...)` returns a `KronosJdbcWrapper` and registers it as the default data source.

For a fixed JDBC pool, create one wrapper during startup. For tenant routing, use `Kronos.dataSource = { currentTenantWrapper() }` to resolve a wrapper per operation.

```kotlin
import com.kotlinorm.Kronos
import com.kotlinorm.wrappers.KronosJdbcWrapper

Kronos.dataSource = KronosJdbcWrapper(pool)
```

`KronosJdbcWrapper` also accepts `databaseType = DBType.Mysql` and a configuration block. For multiple or dynamic data sources, create independent wrappers with `DriverManagerDataSource`. See [Data Source Wrapper](https://kotlinorm.com/#/documentation/en/database/datasource-wrapper) for examples.

### Android/JVM SQLite

Android applications configure an `SQLiteDatabase` wrapper as their Kronos data source. See the [Android SQLite guide](https://kotlinorm.com/#/documentation/en/database/android-sqlite) for the complete setup and the [reference wrapper](https://github.com/Kronos-orm/kronos-example-android/blob/main/app/src/main/java/com/kotlinorm/example/android/AndroidSQLiteDataSourceWrapper.kt) for an implementation starting point.

### Model Definition

```kotlin
@Table("tb_movie")
@TableIndex("idx_name", ["name"], "UNIQUE", "BTREE")
data class Movie(
    @PrimaryKey(identity = true)
    val id: Long? = null,
    @NonNull val name: String? = null,
    val directorId: Long? = null,
    @Cascade(["directorId"], ["id"])
    val director: Director? = null,
    val relations: List<MovieActorRelation>? = null,
    @Serialize
    val type: List<String>? = null,
    @Column("movie_summary")
    val summary: String? = null,
    @Version val version: Long? = null,
    @LogicDelete
    @Default("0") // @Default("false") for Postgres
    val deleted: Boolean? = null,
    @DateTimeFormat("yyyy-MM-dd HH:mm:ss")
    @UpdateTime val updateTime: String? = null,
    @CreateTime val createTime: LocalDateTime? = null
) : KPojo {
    var actors: List<Actor>? by manyToMany(::relations)
}
```

`@Serialize` fields use the declaration `KType` for both directions. Register one serialized `ValueCodec` for the application; the same registration handles objects, `List<String>`, nested lists, and `List<Enum>` without per-class rules.

```kotlin
import com.kotlinorm.Kronos
import com.kotlinorm.interfaces.serializedValueCodec
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer

val json = Json {
    encodeDefaults = true
    ignoreUnknownKeys = true
}

val serializationRegistration = Kronos.registerValueCodec(
    serializedValueCodec(
        encode = { value, type ->
            @Suppress("UNCHECKED_CAST")
            val valueSerializer = serializer(type) as KSerializer<Any>
            json.encodeToString(valueSerializer, value)
        },
        decode = { text, type -> json.decodeFromString(serializer(type), text) }
    )
)
```

Later codec registrations have higher priority. `serializationRegistration.close()` removes only this registration, which is mainly useful in tests or hot reload. Kotlin data classes handled by Kotlinx Serialization must use `@kotlinx.serialization.Serializable`. See [Serialization](https://kotlinorm.com/#/documentation/en/mapping/serialization) for complete Gson and Kotlinx examples.

### KPojo Factory Overrides

Compiler-generated KPojo factories are used automatically. When an integration needs to replace the constructor, register one exact complete `KType`; the factory only creates a fresh object and does not convert field values.

```kotlin
import com.kotlinorm.Kronos
import com.kotlinorm.utils.KPojoFactory
import kotlin.reflect.typeOf

val factoryRegistration = Kronos.registerKPojoFactory(
    typeOf<Movie>(),
    KPojoFactory { _ -> Movie() }
)

// Later registrations for Movie take priority. Tests or hot reload can restore
// the generated factory by closing only this registration.
factoryRegistration.close()
```

The registration key is the exact `KType`, and generic KPojo types are not supported in this release. `close()` is idempotent and restores the previous user or generated factory.

### Table Operations

```kotlin
dataSource.schema.exists<Movie>()
dataSource.schema.createTable<Movie>()
dataSource.schema.syncTable<Movie>()
dataSource.schema.dropTable<Movie>()
```

### Query

```kotlin
import com.kotlinorm.database.SqlExecutor.query

val users = User()
    .select { [it.id, it.username] }
    .where { it.id < 10 && it.age >= 18 }
    .orderByDesc { it.username }
    .toList()
// result: List<{ id: Long?, username: String? }>

// Pagination with a named PageResult
val page = User()
    .select { [it.id, it.username] }
    .where { it.id < 10 && it.username like "a%" }
    .page(1, 10)
    .withTotal()
    .toList()
val total = page.total
val list = page.records
val totalPages = page.totalPages

// Join
val usersWithRoles = User().join(UserRelation(), UserRole()) { user, relation, role ->
    leftJoin { user.id == relation.userId }
        .leftJoin { user.id == role.userId }
        .select {
            [user.id, user.username, relation.id.alias("relationId"), role.role]
        }
        .where { user.id < 10 }
}.toList()
// result: List<{ id: Long?, username: String?, relationId: Long?, role: String? }>

// Union
val currentUsers = User()
    .select { [it.id, it.username] }
    .where { it.age >= 18 }
// projection: { id: Long?, username: String? }

val archivedUsers = ArchivedUser()
    .select { [it.id, it.username] }
// projection: { id: Long?, username: String? }

val allUsers = union(currentUsers, archivedUsers).toList()
// result: List<{ id: Long?, username: String? }>

// Native SQL with named parameters
val result = dataSource.query("select * from tb_user where id = :id", mapOf("id" to 1))
```

### Insert

```kotlin
user.insert().execute()
listOfUser.insert().execute()
```

### Update

```kotlin
user.update()
    .set {
        it.username = "123"
        it.age += 1
    }
    .by { it.id }
    .execute()

user.update { [it.username, it.age] }
    .by { it.id }
    .execute()
```

### Upsert

```kotlin
user.upsert { it.username }
    .on { it.id }
    .execute()

user.upsert { it.username }
    .onConflict()
    .execute()
```

### Delete

```kotlin
user.delete()
    .where { it.id == 1 }
    .execute()
```

--------

### KPojo Utilities

```kotlin
val instance = Movie::class.newInstance()

val dataMap: Map<String, Any?> = movie.toDataMap()
val movie2: Movie = dataMap.mapperTo<Movie>()

val tableName = movie.__tableName // readable and writable
val tableComment = movie.__tableComment
val columns = movie.__columns
val indexes = movie.__tableIndexes
val createTime = movie.__createTime
val updateTime = movie.__updateTime
val logicDelete = movie.__logicDelete
val optimisticLock = movie.__optimisticLock

instance["fieldName"]
instance["fieldName"] = "value"
```

All operations are resolved at compile time. No reflection.

--------

## Framework Integration

| Framework | Example |
|-----------|---------|
| Spring Boot | [kronos-example-spring-boot](https://github.com/Kronos-orm/kronos-example-spring-boot) |
| Ktor | [kronos-example-ktor](https://github.com/Kronos-orm/kronos-example-ktor) |
| Vert.x | [kronos-example-vertx](https://github.com/Kronos-orm/kronos-example-vertx) |
| Solon | [kronos-example-solon](https://github.com/Kronos-orm/kronos-example-solon) |
| Android/JVM + SQLite | [Android SQLite guide](https://kotlinorm.com/#/documentation/en/database/android-sqlite) · [kronos-example-android](https://github.com/Kronos-orm/kronos-example-android) |
| iOS + SQLite | [iOS SQLite guide](https://kotlinorm.com/#/documentation/en/database/native-sqlite) · [SwiftUI example](https://github.com/Kronos-orm/kronos-example-ios#run-the-ios-app) |
| Kotlin/Native + SQLite | [Native SQLite guide](https://kotlinorm.com/#/documentation/en/database/native-sqlite) · [kronos-example-ios](https://github.com/Kronos-orm/kronos-example-ios) |

## AI Coding Assistant Integration

Kronos provides an AI skill guide that helps coding assistants understand and generate Kronos code. Install the skill directly from the `main` branch:

| Tool | Command |
|------|---------|
| **Claude** | `npx degit Kronos-orm/Kronos-orm/.agents/skills/kronos-orm-guide#main .claude/skills/kronos-orm-guide` |
| **Codex** | `npx degit Kronos-orm/Kronos-orm/.agents/skills/kronos-orm-guide#main .codex/skills/kronos-orm-guide` |
| **Cursor** | `npx degit Kronos-orm/Kronos-orm/.agents/skills/kronos-orm-guide#main .cursor/skills/kronos-orm-guide` |
| **Default / Generic** | `npx degit Kronos-orm/Kronos-orm/.agents/skills/kronos-orm-guide#main .agents/skills/kronos-orm-guide` |

If the target directory already exists, add `--force` after `degit`.

Claude Code loads project skills from `.claude/skills/`; Codex loads project skills from `.codex/skills/`. Use the default command for Windsurf and other tools that read agent skills from `.agents/skills/`.

--------

## Documentation

For full documentation, visit the [official website](https://www.kotlinorm.com) or the [documentation portal](https://kotlinorm.com/#/documentation/en/getting-started/quick-start).

## License

Kronos-ORM is released under the [Apache 2.0 License](https://www.apache.org/licenses/LICENSE-2.0.html).

## Contributing

See [CONTRIBUTING.md](https://github.com/Kronos-orm/Kronos-orm/blob/main/CONTRIBUTING.md).

## Contributors

<a href="https://github.com/Kronos-orm/Kronos-orm/graphs/contributors">
  <img alt="contributors" src="https://contrib.rocks/image?repo=Kronos-orm/Kronos-orm"/>
</a>

-------------------

[![discord](https://img.shields.io/badge/Discord-Kronos_ORM-blue?logo=discord&logoColor=white)](https://discord.gg/Vn8EzxRX)
[![QQ群](https://img.shields.io/badge/QQ%E7%BE%A4-991790071-red?logo=qq)](https://qm.qq.com/q/V821JzFUcM)

![QRCode](https://github.com/Kronos-orm/Kronos-orm/blob/main/assets/invitation_qrcode.jpg?raw=true)
