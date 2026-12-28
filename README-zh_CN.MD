<p align="center">
    <a href="https://www.kotlinorm.com">
        <img src="assets/kronos-readme.svg" alt="Kronos" width="100%">
    </a>
</p>

<h1 align="center">
    Kronos-ORM
</h1>

<p align="center">
Kotlin 类型安全 ORM，编译期生成实体读写代码<br>在 JVM、Android 和 Kotlin/Native 共享模型与查询
</p>

<p align="center">
  <a href="https://www.kotlinorm.com">官网</a>&ensp;
  <a href="https://kotlinorm.com/#/documentation/zh-CN/getting-started/quick-start">文档</a>&ensp;
  <a href="#安装">安装</a>&ensp;
  <a href="#版本对照">版本对照</a>&ensp;
  <a href="https://kotlinorm.com/#/documentation/zh-CN/resources/benchmark">性能</a>&ensp;
  <a href="README.MD">English</a>
</p>

<p align="center">
  <a href="https://github.com/Kronos-orm/Kronos-orm"><img src="assets/github-star-zoom.svg" alt="在 GitHub 上点击 Star 收藏 Kronos" width="540"></a>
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

## 为什么选择 Kronos

- **双向建模**　用 Kotlin `data class` 定义表、列和索引，按模型[创建或同步表结构](https://kotlinorm.com/#/documentation/zh-CN/database/schema-sync)。已有数据库也能[从表生成实体](https://kotlinorm.com/#/documentation/zh-CN/resources/database-first)。
- **无反射映射**　编译器为 [KPojo](https://kotlinorm.com/#/documentation/zh-CN/mapping/kpojo) 生成字段读写和 Map 互转代码。枚举、JSON 和自定义类型可配置[序列化](https://kotlinorm.com/#/documentation/zh-CN/mapping/serialization)与[类型转换](https://kotlinorm.com/#/documentation/zh-CN/configuration/value-codec)。
- **类型安全的查询**　用 Kotlin 表达式组合条件，编译器[检查字段与别名](https://kotlinorm.com/#/documentation/zh-CN/query/projection)。原生 SQL 支持[命名参数](https://kotlinorm.com/#/documentation/zh-CN/query/native-sql)。
- **级联读写**　无需外键即可映射一对一、一对多和多对多关系，按需[加载关联](https://kotlinorm.com/#/documentation/zh-CN/advanced/cascade)或配置[级联删除策略](https://kotlinorm.com/#/documentation/zh-CN/advanced/cascade-delete-action)。
- **批量写入与事务**　支持批量增删改和 [Upsert](https://kotlinorm.com/#/documentation/zh-CN/mutation/upsert)。多次操作可以放在[同一事务](https://kotlinorm.com/#/documentation/zh-CN/database/transactions)中，JDBC 支持通过保存点局部回滚。
- **写入保护**　内置逻辑删除、乐观锁和自动时间戳。启用 [DataGuard](https://kotlinorm.com/#/documentation/zh-CN/advanced/data-guard) 后可拦截无条件更新、删除和危险表操作。
- **多数据源**　复用连接池、[按租户路由](https://kotlinorm.com/#/documentation/zh-CN/advanced/multi-tenant)，在支持的数据库上跨库查询。通过[任务事件](https://kotlinorm.com/#/documentation/zh-CN/advanced/task-event)记录 SQL 或拦截执行。
- **Kotlin Multiplatform**　在 [`commonMain`](https://kotlinorm.com/#/documentation/zh-CN/getting-started/kmp) 共享模型与查询。JVM 使用 JDBC，Android 和 Kotlin/Native 可接入 SQLite。

## 支持的数据库

<picture>
  <source media="(max-width: 720px)" srcset="assets/databases-compact.svg">
  <img src="assets/databases.svg" alt="MySQL, PostgreSQL, SQLite, H2, SQL Server, Oracle, 达梦 DM8" width="100%">
</picture>

## 性能对比

<picture>
  <source media="(max-width: 720px) and (prefers-color-scheme: dark)" srcset="assets/postgres-en-compact.svg">
  <source media="(max-width: 720px)" srcset="assets/postgres-en-compact-light.svg">
  <source media="(prefers-color-scheme: dark)" srcset="assets/postgres-en.svg">
  <img src="assets/postgres-en-light.svg" alt="PostgreSQL benchmark results for Kronos, Ktorm, Jimmer and Exposed across 27 workloads, relative to JDBC" width="100%">
</picture>

## 版本对照

| Kronos | 构建所用 Kotlin |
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

0.5.1-SNAPSHOT 的 OpenIDEA 原生支持面向 [Kotlin LSP 271.6135.0](https://github.com/Kotlin/kotlin-lsp/releases/tag/kotlin-lsp%2Fv271.6135.0)。

## IDE 支持

- **IntelliJ IDEA** 安装 [Kotlin External FIR Support（KEFS）](https://plugins.jetbrains.com/plugin/26480-kotlin-external-fir-support) 并[启用 Kronos 编译器插件](https://kotlinorm.com/#/documentation/zh-CN/resources/kefs)，即可获得投影字段补全、类型推断和 DSL 错误提示。
- **OpenIDEA** 按照[安装指南](https://kotlinorm.com/#/documentation/zh-CN/resources/openidea)加载 [Kronos ORM for Kotlin](https://github.com/Kronos-orm/Kronos-openidea-plugin)，可补全投影别名、查看字段类型并跳转到字段来源。

## 安装

在 Kotlin/JVM 项目的 `build.gradle.kts` 中添加 Kronos 插件和运行库。以下示例使用 MySQL，连接其他数据库时请替换 JDBC 驱动。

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

使用 Gradle Groovy DSL、Maven 或 Kotlin Toolchain 的项目，请参阅[安装指南](https://kotlinorm.com/#/documentation/zh-CN/getting-started/installation)。

## 快速示例

在本地 MySQL 中创建空数据库 `kronos_demo`，设置环境变量 `DB_USER` 和 `DB_PASSWORD`。将下面的代码保存为 `src/main/kotlin/Main.kt`，运行 `main()`。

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

## 使用

### 连接池

```kotlin
Kronos.dataSource = KronosJdbcWrapper(pool)
```

### 模型定义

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

### 表操作

```kotlin
val schema = Kronos.dataSource().schema
if (!schema.exists<Movie>()) {
    schema.createTable<Movie>()
}
```

**[表结构同步](https://kotlinorm.com/#/documentation/zh-CN/database/schema-sync)**

```kotlin
schema.diff<Movie>().toSql().forEach(::println)
schema.syncTable<Movie>()
```

**[修改列](https://kotlinorm.com/#/documentation/zh-CN/database/table-operations)**

```kotlin
val plan = schema.alterTable<Movie> {
    addColumn(Movie::summary)
    modifyColumn(Movie::name)
}
plan.toSql().forEach(::println)
plan.execute()
```

**清空与删表**

```kotlin
schema.truncateTable<Movie>()
schema.dropTable<Movie>()
```

### 查询

**[分页](https://kotlinorm.com/#/documentation/zh-CN/query/sorting-pagination-aggregation)**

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

**[JOIN](https://kotlinorm.com/#/documentation/zh-CN/query/join)**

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

**[分组统计](https://kotlinorm.com/#/documentation/zh-CN/query/sorting-pagination-aggregation)**

```kotlin
val filmsByDirector = Movie()
    .select { [it.directorId, count(1).alias("filmCount")] }
    .where { it.directorId != null }
    .groupBy { it.directorId }
    .having { count(1) >= 3 }
    .orderBy { it.directorId }
    .toList()
```

**[构造器投影](https://kotlinorm.com/#/documentation/zh-CN/query/projection)**

```kotlin
data class UserSummary(val id: Long?, val username: String?)

val summaries: List<UserSummary> = User()
    .select { UserSummary(it.id, it.username) }
    .toList()
```

### 插入

```kotlin
user.insert().execute()
newUsers.insert().execute()
```

### 更新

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

### 删除

```kotlin
user.delete()
    .where { it.id == 1L }
    .execute()
```

### 事务与级联

```kotlin
val inserted = Kronos.transact {
    newUsers.insert().execute().affectedRows
}

val movies = Movie().select()
    .cascade { [Movie::director] }
    .toList()
```

### KPojo 提供的方法

```kotlin
val dataMap: Map<String, Any?> = movie.toDataMap()
val copy = dataMap.mapperTo<Movie>()
val columns = movie.__columns
val indexes = movie.__tableIndexes
```

## 框架集成

| 框架 | 示例 |
|------|------|
| Spring Boot | [kronos-example-spring-boot](https://github.com/Kronos-orm/kronos-example-spring-boot) |
| Ktor | [kronos-example-ktor](https://github.com/Kronos-orm/kronos-example-ktor) |
| Vert.x | [kronos-example-vertx](https://github.com/Kronos-orm/kronos-example-vertx) |
| Solon | [kronos-example-solon](https://github.com/Kronos-orm/kronos-example-solon) |
| [Android/JVM + SQLite](https://kotlinorm.com/#/documentation/zh-CN/database/android-sqlite) | [kronos-example-android](https://github.com/Kronos-orm/kronos-example-android) |
| [iOS + SQLite](https://kotlinorm.com/#/documentation/zh-CN/database/native-sqlite) | [SwiftUI 示例](https://github.com/Kronos-orm/kronos-example-ios#run-the-ios-app) |
| [Kotlin/Native + SQLite](https://kotlinorm.com/#/documentation/zh-CN/database/native-sqlite) | [kronos-example-ios](https://github.com/Kronos-orm/kronos-example-ios) |

## AI 编程助手集成

```sh
npx degit Kronos-orm/Kronos-orm/.agents/skills/kronos-orm-guide#main .agents/skills/kronos-orm-guide
```

[Claude、Codex 与 Cursor 配置](https://kotlinorm.com/#/documentation/zh-CN/resources/using-kronos-with-ai)

## 贡献

提交代码前请阅读[贡献指南](CONTRIBUTING.md)。编辑器相关改动请参考 [IDE 集成测试](kronos-testing/ide/README.md)。

使用 JDK 21 和仓库自带的 Kotlin Toolchain。在 Windows 下使用 `scripts\run.cmd`。

```sh
scripts/run build bootstrap
scripts/run build build -m kronos-core -p jvm
scripts/run build test -m kronos-syntax -p jvm
scripts/run build test -m kronos-compiler-plugin -p jvm
scripts/run build test -m kronos-core -p jvm
```

提交后可在 [GitHub Actions](https://github.com/Kronos-orm/Kronos-orm/actions/workflows/kronos-kmp-testing.yml) 查看构建结果，在 [Codacy](https://app.codacy.com/gh/Kronos-orm/Kronos-orm/dashboard) 查看代码质量报告。

项目采用 [Apache 2.0 许可证](LICENSE)。

## 贡献者

<a href="https://github.com/Kronos-orm/Kronos-orm/graphs/contributors">
  <img alt="contributors" src="https://contrib.rocks/image?repo=Kronos-orm/Kronos-orm"/>
</a>

## 社区

欢迎加入 [QQ 群 991790071](https://qm.qq.com/q/V821JzFUcM) 或 [Discord](https://discord.gg/Vn8EzxRX) 交流。反馈问题请提交 [Issue](https://github.com/Kronos-orm/Kronos-orm/issues)。

<a href="https://qm.qq.com/q/V821JzFUcM"><img src="assets/invitation_qrcode.jpg" alt="Kronos QQ 群二维码" width="140"></a>
