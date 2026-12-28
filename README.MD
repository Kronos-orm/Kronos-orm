<p align="center">
    <a href="https://www.kotlinorm.com">
        <img src="assets/kronos-readme.svg" alt="Kronos" width="100%">
    </a>
</p>

<h1 align="center">
    Kronos-ORM
</h1>

<p align="center">
Type-safe Kotlin ORM with compiler-generated mappings<br>Share models and queries across JVM, Android and Kotlin/Native
</p>

<p align="center">
  <a href="https://www.kotlinorm.com">Home</a>&ensp;
  <a href="https://kotlinorm.com/#/documentation/en/getting-started/quick-start">Docs</a>&ensp;
  <a href="#installation">Install</a>&ensp;
  <a href="#version-compatibility">Versions</a>&ensp;
  <a href="https://kotlinorm.com/#/documentation/en/resources/benchmark">Benchmarks</a>&ensp;
  <a href="README-zh_CN.MD">简体中文</a>
</p>

<p align="center">
  <a href="https://github.com/Kronos-orm/Kronos-orm"><img src="assets/github-star-zoom.svg" alt="Star Kronos on GitHub" width="540"></a>
</p>

```kotlin
val users = User().select {
    [it.id, it.username to "name"]
}
    .where { it.age >= 18 }
    .orderBy { it.id }
    .toList()

users.forEach { println(it.name) }
```

## Why Kronos

- **Start with Kotlin or an existing database.** Define tables, columns and indexes on Kotlin data classes and [sync the schema](https://kotlinorm.com/#/documentation/en/database/schema-sync), or [generate entities from existing tables](https://kotlinorm.com/#/documentation/en/resources/database-first).
- **Reflection-free mapping.** The compiler generates field accessors and Map conversions for [KPojo](https://kotlinorm.com/#/documentation/en/mapping/kpojo) entities. Customize [serialization](https://kotlinorm.com/#/documentation/en/mapping/serialization) and [type conversion](https://kotlinorm.com/#/documentation/en/configuration/value-codec) for enums, JSON and domain types.
- **Type-safe queries.** Compose predicates with Kotlin’s `==`, `in` and `&&`. The compiler [checks fields and aliases](https://kotlinorm.com/#/documentation/en/query/projection) across joins, subqueries and unions. You can also [bind named parameters in SQL](https://kotlinorm.com/#/documentation/en/query/native-sql).
- **Cascades without foreign keys.** Declare one-to-one, one-to-many and many-to-many relationships on the model. Choose which relations to [load or write](https://kotlinorm.com/#/documentation/en/advanced/cascade) and [how to handle dependent rows](https://kotlinorm.com/#/documentation/en/advanced/cascade-delete-action) on deletion.
- **Batch writes and transactions.** Batch inserts, updates and deletes, or use [upsert](https://kotlinorm.com/#/documentation/en/mutation/upsert). Group operations in [a transaction](https://kotlinorm.com/#/documentation/en/database/transactions) and roll back to a savepoint on JDBC.
- **Write safeguards.** Configure soft deletes, optimistic locking and timestamps. Enable [DataGuard](https://kotlinorm.com/#/documentation/en/advanced/data-guard) to block unfiltered updates, deletes and destructive schema operations.
- **Multiple data sources.** Reuse a pool, [route queries by tenant](https://kotlinorm.com/#/documentation/en/advanced/multi-tenant) or query across databases where supported. Use [task events](https://kotlinorm.com/#/documentation/en/advanced/task-event) to log SQL, inspect parameters or intercept execution.
- **Kotlin Multiplatform.** Share models and queries in [`commonMain`](https://kotlinorm.com/#/documentation/en/getting-started/kmp). Use JDBC on the JVM and SQLite on Android or Kotlin/Native.

## Supported databases

<picture>
  <source media="(max-width: 720px)" srcset="assets/databases-compact.svg">
  <img src="assets/databases.svg" alt="MySQL, PostgreSQL, SQLite, H2, SQL Server, Oracle, DM8" width="100%">
</picture>

## Benchmarks

<picture>
  <source media="(max-width: 720px) and (prefers-color-scheme: dark)" srcset="assets/postgres-en-compact.svg">
  <source media="(max-width: 720px)" srcset="assets/postgres-en-compact-light.svg">
  <source media="(prefers-color-scheme: dark)" srcset="assets/postgres-en.svg">
  <img src="assets/postgres-en-light.svg" alt="PostgreSQL benchmark results for Kronos, Ktorm, Jimmer and Exposed across 27 workloads, relative to JDBC" width="100%">
</picture>

## Version compatibility

| Kronos | Kotlin build version |
| --- | --- |
| 0.5.1-SNAPSHOT | 2.5.0 |
| **[0.5.0](https://central.sonatype.com/artifact/com.kotlinorm/kronos-core/0.5.0)** | **2.5.0** |
| 0.4.0 | 2.4.21 |
| 0.3.1 | 2.4.0 |
| 0.3.0 | 2.4.0 |
| 0.2.0–0.2.4 | 2.4.0 |
| 0.1.1–0.1.2 | 2.4.0 |
| 0.1.0 | 2.3.0 |
| 0.0.7 | 2.3.0 |
| 0.0.6 | 2.2.21 |
| 0.0.3–0.0.5 | 2.1.21 |
| 0.0.1–0.0.2 | 2.1.0 |

The 0.5.1-SNAPSHOT build targets [Kotlin LSP 271.6135.0](https://github.com/Kotlin/kotlin-lsp/releases/tag/kotlin-lsp%2Fv271.6135.0) for native OpenIDEA support.

## IDE support

- **IntelliJ IDEA** supports projection completion, type inference and DSL diagnostics through [Kotlin External FIR Support (KEFS)](https://plugins.jetbrains.com/plugin/26480-kotlin-external-fir-support). [Configure KEFS for Kronos](https://kotlinorm.com/#/documentation/en/resources/kefs).
- **OpenIDEA** uses [Kronos ORM for Kotlin](https://github.com/Kronos-orm/Kronos-openidea-plugin) to complete projection aliases, show field types and navigate to their source. [Install the plugin](https://kotlinorm.com/#/documentation/en/resources/openidea).

## Installation

Add the Kronos plugin and runtime to your Kotlin/JVM project’s `build.gradle.kts`. This example uses MySQL. For another database, replace the JDBC driver.

```kotlin
plugins {
    kotlin("jvm") version "2.5.0"
    id("com.kotlinorm.kronos-gradle-plugin") version "0.5.0"
}

repositories {
    mavenCentral()
}

kotlin {
    compilerOptions {
        freeCompilerArgs.addAll(
            "-Xcollection-literals",
            "-Xcontext-sensitive-resolution"
        )
    }
}

dependencies {
    implementation("com.kotlinorm:kronos-core:0.5.0")
    implementation("com.kotlinorm:kronos-jdbc-wrapper:0.5.0")
    runtimeOnly("com.mysql:mysql-connector-j:9.7.0")
}
```

For Gradle Groovy DSL, Maven or Kotlin Toolchain, see the [installation guide](https://kotlinorm.com/#/documentation/en/getting-started/installation).

## Quick Example

Create an empty MySQL database named `kronos_demo` on localhost and set `DB_USER` and `DB_PASSWORD`. Save this code as `src/main/kotlin/Main.kt` and run `main()`.

```kotlin
import com.kotlinorm.Kronos
import com.kotlinorm.annotations.PrimaryKey
import com.kotlinorm.annotations.Table
import com.kotlinorm.connect
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.ddl.schema
import com.kotlinorm.orm.delete.delete
import com.kotlinorm.orm.insert.insert
import com.kotlinorm.orm.select.select
import com.kotlinorm.orm.update.update

@Table("kronos_demo_users")
data class User(
    @PrimaryKey(identity = true) val id: Long? = null,
    val username: String? = null,
    val age: Int? = null
) : KPojo

fun main() {
    Kronos.connect(
        url = "jdbc:mysql://localhost:3306/kronos_demo",
        userName = System.getenv("DB_USER"),
        password = System.getenv("DB_PASSWORD"),
        driverClassName = "com.mysql.cj.jdbc.Driver"
    )

    Kronos.dataSource().schema.createTable<User>()
    val inserted = User(username = "Ada", age = 18)
        .insert().withId().execute()
    val id = checkNotNull(inserted.lastInsertId)

    val ada = User().select().where { it.id == id }.first()
    println(ada.username)

    User(id = id, age = 19).update().by { it.id }.execute()
    User(id = id).delete().by { it.id }.execute()
}
```

## Usage

### Connection pool

```kotlin
Kronos.dataSource = KronosJdbcWrapper(pool)
```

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
    @Default("0")
    val deleted: Boolean? = null,
    @DateTimeFormat("yyyy-MM-dd HH:mm:ss")
    @UpdateTime val updateTime: String? = null,
    @CreateTime val createTime: LocalDateTime? = null
) : KPojo {
    var actors: List<Actor>? by manyToMany(::relations)
}
```

### Table Operations

```kotlin
val schema = Kronos.dataSource().schema
if (!schema.exists<Movie>()) {
    schema.createTable<Movie>()
}
```

**[Schema synchronization](https://kotlinorm.com/#/documentation/en/database/schema-sync)**

```kotlin
schema.diff<Movie>().toSql().forEach(::println)
schema.syncTable<Movie>()
```

**[Column changes](https://kotlinorm.com/#/documentation/en/database/table-operations)**

```kotlin
val plan = schema.alterTable<Movie> {
    addColumn(Movie::summary)
    modifyColumn(Movie::name)
}
plan.toSql().forEach(::println)
plan.execute()
```

**Truncate and drop**

```kotlin
schema.truncateTable<Movie>()
schema.dropTable<Movie>()
```

### Query

**[Pagination](https://kotlinorm.com/#/documentation/en/query/sorting-pagination-aggregation)**

```kotlin
val page = User()
    .select { [it.id, it.username] }
    .where { it.id < 10 && it.username like "a%" }
    .page(1, 10)
    .withTotal()
    .toList()
println(page.records)
println(page.total)
```

**[JOIN](https://kotlinorm.com/#/documentation/en/query/join)**

```kotlin
val usersWithRoles = User().join(UserRelation(), UserRole()) { user, relation, role ->
    leftJoin { user.id == relation.userId }
        .leftJoin { user.id == role.userId }
        .select {
            [user.id, user.username, relation.id.alias("relationId"), role.role]
        }
        .where { user.id < 10 }
}.toList()
```

**[Grouped counts](https://kotlinorm.com/#/documentation/en/query/sorting-pagination-aggregation)**

```kotlin
val filmsByDirector = Movie()
    .select { [it.directorId, count(1).alias("filmCount")] }
    .where { it.directorId != null }
    .groupBy { it.directorId }
    .having { count(1) >= 3 }
    .orderBy { it.directorId }
    .toList()
```

**[Constructor projections](https://kotlinorm.com/#/documentation/en/query/projection)**

```kotlin
data class UserSummary(val id: Long?, val username: String?)

val summaries: List<UserSummary> = User()
    .select { UserSummary(it.id, it.username) }
    .toList()
```

### Insert

```kotlin
user.insert().execute()
newUsers.insert().execute()
```

### Update

```kotlin
user.update()
    .set {
        it.username = "Ada"
        it.age += 1
    }
    .by { it.id }
    .execute()
```

### Upsert

```kotlin
user.upsert { it.username }
    .on { it.id }
    .execute()
```

### Delete

```kotlin
user.delete()
    .where { it.id == 1L }
    .execute()
```

### Transactions and cascades

```kotlin
val inserted = Kronos.transact {
    newUsers.insert().execute().affectedRows
}

val movies = Movie().select()
    .cascade { [Movie::director] }
    .toList()
```

### KPojo Utilities

```kotlin
val dataMap: Map<String, Any?> = movie.toDataMap()
val copy = dataMap.mapperTo<Movie>()
val columns = movie.__columns
val indexes = movie.__tableIndexes
```

## Framework Integration

| Framework | Example |
|-----------|---------|
| Spring Boot | [kronos-example-spring-boot](https://github.com/Kronos-orm/kronos-example-spring-boot) |
| Ktor | [kronos-example-ktor](https://github.com/Kronos-orm/kronos-example-ktor) |
| Vert.x | [kronos-example-vertx](https://github.com/Kronos-orm/kronos-example-vertx) |
| Solon | [kronos-example-solon](https://github.com/Kronos-orm/kronos-example-solon) |
| [Android/JVM + SQLite](https://kotlinorm.com/#/documentation/en/database/android-sqlite) | [kronos-example-android](https://github.com/Kronos-orm/kronos-example-android) |
| [iOS + SQLite](https://kotlinorm.com/#/documentation/en/database/native-sqlite) | [SwiftUI example](https://github.com/Kronos-orm/kronos-example-ios#run-the-ios-app) |
| [Kotlin/Native + SQLite](https://kotlinorm.com/#/documentation/en/database/native-sqlite) | [kronos-example-ios](https://github.com/Kronos-orm/kronos-example-ios) |

## AI Coding Assistant Integration

```sh
npx degit Kronos-orm/Kronos-orm/.agents/skills/kronos-orm-guide#main .agents/skills/kronos-orm-guide
```

[Claude, Codex and Cursor setup](https://kotlinorm.com/#/documentation/en/resources/using-kronos-with-ai)

## Contributing

Read the [contributing guide](CONTRIBUTING.md) before opening a pull request. For editor changes, see the [IDE integration tests](kronos-testing/ide/README.md).

Use JDK 21 and the bundled Kotlin Toolchain wrapper. On Windows, use `scripts\run.cmd`.

```sh
scripts/run build bootstrap
scripts/run build build -m kronos-core -p jvm
scripts/run build test -m kronos-syntax -p jvm
scripts/run build test -m kronos-compiler-plugin -p jvm
scripts/run build test -m kronos-core -p jvm
```

Check build results in [GitHub Actions](https://github.com/Kronos-orm/Kronos-orm/actions/workflows/kronos-kmp-testing.yml) and review the [Codacy report](https://app.codacy.com/gh/Kronos-orm/Kronos-orm/dashboard).

Kronos is licensed under the [Apache License 2.0](LICENSE).

## Contributors

<a href="https://github.com/Kronos-orm/Kronos-orm/graphs/contributors">
  <img alt="contributors" src="https://contrib.rocks/image?repo=Kronos-orm/Kronos-orm"/>
</a>

## Community

Join [Discord](https://discord.gg/Vn8EzxRX) or [QQ group 991790071](https://qm.qq.com/q/V821JzFUcM) for discussions. Report bugs in [GitHub Issues](https://github.com/Kronos-orm/Kronos-orm/issues).

<a href="https://qm.qq.com/q/V821JzFUcM"><img src="assets/invitation_qrcode.jpg" alt="Kronos QQ group QR code" width="140"></a>
