{% import "../../../macros/macros-zh-CN.njk" as $ %}
{{ NgDocActions.demo("AnimateLogoComponent", {container: false}) }}

`Kronos` 严格遵循 Semantic Versioning 2.0.0 语义化版本规范。

- **当前版本:** `{{ $.kronosVersion() }}`

## 📝 更新日志

### 0.5.0

Kronos 0.5.0 使用 Kotlin 2.5.0。查询可以直接返回 DTO，把关联子查询作为一列，或用 `qualify` 筛选窗口函数结果。编译器会提前检查 SQL 表达式和赋值。运行时复用结构相同的 SQL，每次执行独立绑定参数。

[从 0.4.0 升级到 0.5.0](#upgrade-040-050)

> **从 0.4.0 升级**
> 现有的 `select`、`where`、`orderBy`、`toList`、`first` 和 `firstOrNull` 可以保留。重点检查 `limit`、以 `f` 调用的 SQL 函数、命名和转换配置、表结构操作及自定义事务实现。重新编译所有使用编译器插件的模块。

<a id="upgrade-040-050"></a>

#### 1. 统一构建版本和平台目标

把 Kotlin 从 `2.4.21` 升到 `2.5.0`。Kronos 编译器插件、运行库、数据库适配模块和代码生成器使用同一版本。声明实体或编译 DSL 调用的模块都要启用插件。

```kotlin name="build.gradle.kts" icon="kotlin"
plugins {
    kotlin("jvm") version "2.5.0"
    id("com.kotlinorm.kronos-gradle-plugin") version "{{ $.kronosVersion() }}"
}

kotlin {
    compilerOptions {
        freeCompilerArgs.addAll("-Xcollection-literals", "-Xcontext-sensitive-resolution")
    }
}

dependencies {
    implementation("com.kotlinorm:kronos-core:{{ $.kronosVersion() }}")
    implementation("com.kotlinorm:kronos-jdbc-wrapper:{{ $.kronosVersion() }}")
}
```

- **Maven** — 将 `kotlin-maven-plugin` 升到 `2.5.0`，在 `compilerPlugins` 启用 `kronos-maven-plugin`，并将插件依赖设为 `com.kotlinorm:kronos-maven-plugin:{{ $.kronosVersion() }}`。通过 `args` 传入相同的编译参数。
- **Kotlin Toolchain** — 在 `module.yaml` 中更新 `settings.kotlin.version` 和 `com.kotlinorm:kronos-compiler-plugin:{{ $.kronosVersion() }}`。JVM 模块的生成提供者全限定名要与 `META-INF/services/com.kotlinorm.utils.GeneratedTypeProvider` 中的条目一致。参见 {{ $.keyword("getting-started/installation", ["安装"]) }}。
- **KMP** — 从目标声明、源集和 CI 矩阵移除 `macosX64`、`tvosX64` 和 `watchosX64`。12 个 Native 目标仍包含 `iosX64`。在 macOS 上构建 Kotlin/Native 需要 Apple Silicon，Intel Mac 仍可运行 JVM 应用。参见 {{ $.keyword("getting-started/kmp", ["KMP 配置"]) }} 和 {{ $.keyword("resources/kefs", ["编辑器支持"]) }}。

#### 2. 更新分页与结果读取

| 0.4.0 | 0.5.0 | 效果 |
|---|---|---|
| `query.limit(20)` | `query.take(20)` | 最多返回 20 行 |
| `union(a, b).limit(20, 40)` | `union(a, b).skip(40).take(20)` | 跳过联合结果的前 40 行，再取最多 20 行 |
| `query.orderBy { it.id.desc() }` | `query.orderByDesc { it.id }` | 两种写法都可用，字段显式方向优先 |

双参数 `limit` 原本用于联合查询。`take` 和 `skip` 都要求非负数。若原来用 `limit(-1)` 表示不限制行数，构建查询时省略该调用。重复调用 `take` 取较小上限，重复调用 `skip` 累加偏移量。分页时请用唯一键保证排序稳定。

```kotlin
import com.kotlinorm.orm.select.select

val page = User().select().orderBy { it.id }
    .page(2, 20).withTotal().toList()
val rows = page.records
val total = page.total
```

列表用 `toList()`，必须命中一行用 `first()`，允许查不到用 `firstOrNull()`，需要 Map 列表用 `toMapList()`。页码从 1 开始。参见 {{ $.keyword("query/result-methods", ["结果函数"]) }} 和 {{ $.keyword("query/sorting-pagination-aggregation", ["分页"]) }}。

#### 3. 选择结果类型和查询层级

需要编译器生成投影类型时，继续使用 `select { [it.id, it.name] }`。对外返回固定类型时，可以将 SQL 表达式传给 Kotlin 构造器。Kronos 按位置映射列，普通 DTO 无需默认参数或实现 `KPojo`。外连接中可能缺失的列要用可空参数。

```kotlin
import com.kotlinorm.orm.select.select

data class UserSummary(val id: Int?, val name: String?)

val summaries: List<UserSummary> = User()
    .select { UserSummary(it.id, it.name) }
    .where { it.age >= 18 }
    .toList()
```

这里 `where` 读取原实体的字段，`age` 无需出现在结果中。连续调用两次 `select` 时，第二次从派生表查询。`User().where { ... }.select { ... }` 也会进入外层查询，等价于 `User().select().where { ... }.select { ... }`。

```kotlin
import com.kotlinorm.functions.bundled.exts.WindowFunctions.rowNumber
import com.kotlinorm.orm.select.qualify
import com.kotlinorm.orm.select.select

val latest = Order().select {
    [
        it.id, it.userId,
        rowNumber().over {
            partitionBy(it.userId)
            orderByDesc(it.id)
        }.alias("rn")
    ]
}.qualify { it.rn == 1 }.toList()
```

`qualify` 在外层 SQL 中用 `WHERE` 筛选投影结果。上例用一条 SQL 取出每位用户 ID 最大的订单。这个条件只能访问投影中的字段。参见 {{ $.keyword("query/projection", ["投影"]) }}。

字段参与的表达式由数据库计算。下例的安全调用和 Elvis 表达式生成 `COALESCE(LOWER(...), ...)`，`if` 生成 `CASE WHEN`。多分支判断也可写成 `when`。

```kotlin
import com.kotlinorm.orm.select.select

val profiles = User().select {
    [
        (it.name?.lowercase() ?: "guest") to "displayName",
        (if (it.age == null) 0 else 1).alias("hasAge")
    ]
}.toList()
```

#### 4. 在投影中使用标量子查询

```kotlin
import com.kotlinorm.orm.select.select

val orders = Order().select { order ->
    [
        order.id,
        User().select { it.name }
            .where { it.id == order.userId }
            .firstOrNull() to "username"
    ]
}.toList()
```

投影中的 `firstOrNull()` 生成单列可空子查询。找不到用户时仍保留订单，`username` 为 `null`。投影外调用它会执行查询。空子查询返回空值，因此在标量投影中使用 `first()` 会编译报错。导入 `com.kotlinorm.orm.select.find` 后，可以用 `find { ... }` 在投影字段上筛选并返回可空结果。参见 {{ $.keyword("query/subqueries", ["子查询"]) }}。

#### 5. 替换 SQL 函数接收者

保留内置函数导入，移除 `f.`。统计所有行用 `count()`，只统计年龄不为空的行用 `count(it.age)`。

```kotlin group="Aggregate migration" name="0.4.0" icon="kotlin"
import com.kotlinorm.functions.bundled.exts.PolymerizationFunctions.sum
import com.kotlinorm.orm.select.select

val totals = Order().select { f.sum(it.amount).alias("total") }.toList()
```
```kotlin group="Aggregate migration" name="0.5.0" icon="kotlin"
import com.kotlinorm.functions.bundled.exts.PolymerizationFunctions.sum
import com.kotlinorm.orm.select.select

val totals = Order().select { sum(it.amount).alias("total") }.toList()
```

编译器会拒绝 `sum(count())` 这类同层嵌套聚合。需要再次聚合时，对第一层结果发起外层查询。投影中的 `count().filter { it.age >= 18 }` 只筛选当前聚合函数的输入。筛选整个查询的输入行用 `where`。

自定义函数原来的接收者 `com.kotlinorm.functions.FunctionHandler` 需按 SQL 语义替换为对应作用域。重新编译函数库及其调用方。

```kotlin
package example

import com.kotlinorm.annotations.KronosFunction
import com.kotlinorm.functions.SqlScalarScope

object TextFunctions {
    @KronosFunction("lower")
    fun SqlScalarScope.lowerText(value: String?): String? = null
}
```

```kotlin
import com.kotlinorm.orm.select.select
import example.TextFunctions.lowerText

val names = User().select { lowerText(it.name).alias("normalized") }.toList()
```

| 接收者 | 按调用顺序排列的修饰符 |
|---|---|
| `SqlScalarScope` | 无 |
| `SqlAggregateScope` | 可选 `filter`，再接可选 `over` |
| `SqlOrderedAggregateScope` | 可选 `orderBy` 或 `orderByDesc`，再接可选 `filter` |
| `SqlOrderedSetScope` | 必填 `withinGroup`，再接可选 `filter` |
| `SqlWindowScope` | 必填 `over` |

将 `alias` 放在最后，并确认目标数据库支持所用函数。参见 {{ $.keyword("query/functions", ["内置函数"]) }} 和 {{ $.keyword("advanced/custom-functions", ["自定义函数"]) }}。

#### 6. 明确更新和删除条件

原有的 `update().set { ... }.where { ... }` 仍可使用。希望先声明条件再写入时，直接从实体调用 `where`。

```kotlin
import com.kotlinorm.orm.select.where

User().where { it.id == userId }
    .update { it.age = nextAge }
    .execute()

User().where { it.id == expiredUserId }.delete().execute()
```

`user.update { it.age }` 选择要从实体写出的字段。指定新值时，在 `set` 或带条件的 `update` 块中赋值。编译器会诊断静态可知的空赋值块。带条件的写入还会在运行时确认动态条件处理后仍有谓词，更新操作还必须有赋值。

在 `update().where { ... }.patch(...)` 中，与原生 SQL 占位符同名的键绑定条件，其他合法字段名用于赋值。请检查未知键以及未指定更新字段的补丁。冲突更新只允许写入 `current`，例如 `user.upsert().onConflict { it.username }.update { current, incoming -> current.age = incoming.age }.execute()`。

直接构建批任务时，各项展开后的 SQL 和参数顺序必须一致。驱动无法报告部分条目行数时，除 `affectedRows` 外还要检查 `unknownRowCountEntries`。参见 {{ $.keyword("mutation/update", ["更新"]) }}、{{ $.keyword("mutation/upsert", ["冲突更新"]) }} 和 {{ $.keyword("mutation/batch-operations", ["批量操作"]) }}。

查询结果直接写入另一张表时，原有的 `query.insert<OrderArchive>()` 仍可用，也可以用 `insertInto` 明确目标类型。省略赋值列表时，请核对投影列与目标可插入字段的顺序。

```kotlin
import com.kotlinorm.orm.select.select

Order().select { [it.id, it.userId, it.status] }
    .where { it.status == 1 }
    .insertInto<OrderArchive>()
    .execute()
```

#### 7. 迁移命名与类型转换配置

```kotlin group="Configuration migration" name="0.4.0" icon="kotlin"
import com.kotlinorm.Kronos

Kronos.tableNamingStrategy = Kronos.lineHumpNamingStrategy
Kronos.fieldNamingStrategy = Kronos.lineHumpNamingStrategy
Kronos.strictSetValue = true
```
```kotlin group="Configuration migration" name="0.5.0" icon="kotlin"
import com.kotlinorm.Kronos
import com.kotlinorm.beans.config.CodecMode
import com.kotlinorm.beans.config.Naming

Kronos.naming.table = Naming.LINE_HUMP
Kronos.naming.column = Naming.LINE_HUMP
Kronos.codec.mode = CodecMode.STRICT
```

显式表名和列名优先。列策略依次取 `@Column`、`@Table` 和全局设置。固定策略可写成 `@Table(naming = Naming.LINE_HUMP)`，单列保留 Kotlin 名用 `@Column(naming = Naming.NONE)`。自定义单例将 `KronosNamingStrategy` 改为实现 `com.kotlinorm.interfaces.NamingStrategy`，再通过 `@Table(namingWith = TenantNaming::class)` 指定。

代码生成器的 TOML 键 `tableNamingStrategy`、`fieldNamingStrategy` 分别改为 `tableNaming`、`columnNaming`。值 `"lineHumpNamingStrategy"`、`"noneNamingStrategy"` 分别改成 `"LINE_HUMP"`、`"NONE"`。参见 {{ $.keyword("configuration/naming-strategy", ["命名策略"]) }} 和 {{ $.keyword("resources/codegen", ["代码生成器"]) }}。

| `CodecMode` | 原 `strictSetValue` | 已注册的转换器 | 内置转换 |
|---|---|---|---|
| `AUTO` | `false` | 优先使用 | 标量、枚举和时间类型 |
| `STRICT` | `true` | 优先使用 | 限制读取转换，保留无损数字转换和枚举映射。允许写入时编码时间类型 |
| `CUSTOM_ONLY` | — | 启用 | 关闭 |
| `DISABLED` | — | 关闭 | 关闭 |

关闭内置转换后，未匹配的普通值必须已经符合目标类型。非空的 `@Serialize` 值需要匹配已注册的转换器，在 `DISABLED` 下会报错。切换模式会保留已有注册。参见 {{ $.keyword("configuration/value-codec", ["类型转换"]) }}。

#### 8. 指定事务数据源并更新自定义包装器

`Kronos.dataSource = { resolveTenant() }` 仍可动态选择数据源。固定数据源可以直接写 `Kronos.dataSource = wrapper`。在调用点用 `with(wrapper)` 提供上下文，显式传入的包装器优先。

```kotlin
import com.kotlinorm.Kronos
import com.kotlinorm.interfaces.KronosConnector
import com.kotlinorm.orm.insert.insert

fun save(user: User, wrapper: KronosConnector): Int = with(wrapper) {
    Kronos.transact {
        user.insert().execute().affectedRows
    }
}
```

`KronosConnector` 是 `KronosDataSourceWrapper` 的类型别名。`transact` 返回事务块的实际类型，原来的 `as Int` 可以删除。自定义包装器需要同时替换原先返回 `Any?` 的方法和回调签名。

```kotlin
import com.kotlinorm.beans.task.TransactionScope
import com.kotlinorm.enums.TransactionIsolation

override fun <T> transact(
    isolation: TransactionIsolation?,
    timeout: Int?,
    block: TransactionScope.() -> T
): T = delegate.transact(isolation, timeout, block)
```

自定义 JDBC 包装器要支持构造器投影，需实现 `com.kotlinorm.interfaces.KronosRowMappingDataSourceWrapper`。JDBC 事务超时设为 `0` 会立即到期，`null` 表示不设期限。协程中也要在同一工作线程内完成事务。Spring 的 `@Transactional` 方法请使用事务感知的数据源。参见 {{ $.keyword("database/custom-wrapper", ["自定义包装器"]) }}、{{ $.keyword("advanced/multi-tenant", ["多租户"]) }} 和 {{ $.keyword("database/transactions", ["事务"]) }}。

#### 9. 修改 DDL 导入并检查变更计划

```kotlin group="Schema migration" name="0.4.0" icon="kotlin"
import com.kotlinorm.orm.ddl.table

val exists = wrapper.table.exists<User>()
```
```kotlin group="Schema migration" name="0.5.0" icon="kotlin"
import com.kotlinorm.orm.ddl.schema

val exists = wrapper.schema.exists<User>()
val changes = wrapper.schema.diff<User>()
changes.toSql().forEach(::println)
```

`diff` 会读取当前表结构。检查 SQL 后再调用 `changes.execute()`。若只需规划指定变更，可以使用 `wrapper.schema.alterTable<User> { addColumn(User::status) }`。参见 {{ $.keyword("database/table-operations", ["表操作"]) }} 和 {{ $.keyword("database/schema-sync", ["表结构同步"]) }}。

#### 下游升级检查清单

1. 统一各模块的插件和运行库版本。重新生成实体，编译自定义 SQL 函数和包装器，刷新 IDE 工程及 KEFS 插件配置。
2. 核对生成的列名，在表结构副本上检查 DDL。覆盖空值、枚举与时间转换、缺失关联行、分页及构造器投影。
3. 在各目标数据库和平台上运行集成测试，覆盖空写入条件、长度不同的批量参数、自增主键、回滚及租户隔离。

### 0.4.0

- 修复 SLF4J 适配器的运行时 API 类名，通过真实 SLF4J 与 Logback 验证日志级别、消息、异常以及总开关。

- 统一日志配置为 `Kronos.logging`，通过 `enabled = false` 关闭所有 Kronos 日志，保留默认 `["console"]` 输出；移除 `KLoggerType.NONE`，并增加共享的最低级别过滤（[#292](https://github.com/Kronos-orm/Kronos-orm/issues/292)）。

- 通过 Kotlin Multiplatform `commonMain` 共享 KPojo 模型、SQL 构建、查询、写操作、表操作和 ValueCodec，发布 JVM 及 Apple、Linux、Windows 的 Kotlin/Native 构件。
- 通过 `KronosExecutionDataSource` 和 `KronosExecutionWrapper` 接入平台数据库驱动。补充 [KMP 配置](/documentation/zh-CN/getting-started/kmp) 与 [Native SQLite](/documentation/zh-CN/database/native-sqlite) 指南，与 Android/JVM SQLite 指南共同覆盖平台接入。
- 跨 Native 模块依赖生成并聚合 KPojo 工厂和枚举元数据，通过 `initializeKronosMetadata()` 初始化最终应用的元数据图。
- 使用 Kotlin `2.4.21`，通过版本目录统一管理测试使用的序列化依赖。
- 增加 JVM、Android/JVM、Apple、Linux 和 Windows 的 GitHub Actions 门禁，运行参考应用中的真实 SQLite 连接与 ORM 操作。

#### 升级说明

- 将 `Kronos.logPath`、`Kronos.loggerType` 和 `Kronos.defaultLogger` 分别改为 `Kronos.logging.path`、`Kronos.logging.type` 和 `Kronos.logging.factory`；关闭日志使用 `Kronos.logging.enabled = false`。

- 将 Kronos 库、编译插件和 Gradle 插件统一升级到 `0.4.0`，并使用 Kotlin `2.4.21`。
- 共享时区配置使用 IANA 标识符，例如 `Kronos.timeZone = "Asia/Shanghai"`。JVM 代码已有 `java.time.ZoneId` 值时，将其 `.id` 字符串赋给该配置。
- 将可移植模型和查询代码放到 `commonMain`，Java 与 JDBC 类型保留在 JVM source set。在最终 Kotlin 应用或 framework 执行数据库操作前调用 `initializeKronosMetadata()`。

### 0.3.1

- ✨ 新增 H2 和达梦（DM8）内置方言，可用于查询、表操作、表结构元数据、分页和 upsert。将 `databaseType` 设为 `DBType.H2` 或 `DBType.DM8`；H2 使用 `MERGE` 完成 upsert，DM8 支持原生 identity 列（[#288](https://github.com/Kronos-orm/Kronos-orm/pull/288)、[#289](https://github.com/Kronos-orm/Kronos-orm/pull/289)）。
- ✨ 新增 JDBC 连接和结果映射工具：`Kronos.connect(...)`、`DriverManagerDataSource` 和 `KronosRow`。查询结果和原生 SQL 都可以通过 `KronosRow` lambda 逐行映射。
- ✨ projection、条件和 insert-select 表达式中可使用 `.length`、`.count()`、`.replace(...)`、`.substring(...)`、`.subSequence(...)`、`.take(...)`、`.takeLast(...)` 等 Kotlin `String` 调用。
- ✨ 完善七种内置方言的 SQL 函数支持，`log`、`trunc`、`right`、`groupConcat`、`repeat` 等常用调用会生成当前数据库支持的 SQL 形式。

#### 升级说明

- 本版本为增量发布。请将 Kronos 模块和编译器插件一并升级到 `0.3.1`。

### 0.3.0

- ✨ 新增面向 `KType` 的 `ValueCodec` 转换与序列化链路、生成 KPojo factory 和 enum metadata。`ValueTransformer` 与 `KronosSerializeProcessor` 统一替换为 `Kronos.registerValueCodec(...)`（[#283](https://github.com/Kronos-orm/Kronos-orm/pull/283)）。
- ✨ 新增 `KSelectable<Selected>.filter { ... }`，可通过明确的派生查询边界继续筛选已选择的结果（[#282](https://github.com/Kronos-orm/Kronos-orm/pull/282)）。
- ✨ 新增 Android/JVM SQLite 接入：使用 Gradle 插件、`kronos-core` 和 Android `SQLiteDatabase` wrapper。[Android SQLite](/documentation/zh-CN/database/android-sqlite) 指南与 [kronos-example-android](https://github.com/Kronos-orm/kronos-example-android) 参考应用覆盖 `AndroidSQLiteDataSourceWrapper`、配置、事务和日志（[#284](https://github.com/Kronos-orm/Kronos-orm/pull/284)）。
- ✨ 扩展 iterable predicate 和 SQL 字符串函数的条件 lowering（[#284](https://github.com/Kronos-orm/Kronos-orm/pull/284)）。
- 🐛 通过归一化 schema 列类型、索引定义和默认访问方法，提升 `syncTable()` 的跨方言稳定性；自动生成的 `Long` 时间字段会以 epoch milliseconds 绑定（[#270](https://github.com/Kronos-orm/Kronos-orm/pull/270)、[#276](https://github.com/Kronos-orm/Kronos-orm/pull/276)）。
- 🐛 级联插入会将 assigned、custom、UUID 和 Snowflake 主键继续传递到子节点外键（[#274](https://github.com/Kronos-orm/Kronos-orm/pull/274)）。
- 🐛 在编译期诊断条件中未注册的捕获 KPojo 字段，同时保留普通 Kotlin 捕获值，并新增 `takeUnless` 条件 gate（[#271](https://github.com/Kronos-orm/Kronos-orm/pull/271)、[#272](https://github.com/Kronos-orm/Kronos-orm/pull/272)）。
- 🐛 在 FIR 分析阶段报告不支持的泛型 KPojo 声明，避免后续 IR 生成阶段失败（[#278](https://github.com/Kronos-orm/Kronos-orm/pull/278)）。
- 🧩 为重复 projection 输出新增 source alias override opt-in，并为映射、生成和派生字段使用 `id_1` 这类稳定的 `_N` 名称（[#279](https://github.com/Kronos-orm/Kronos-orm/pull/279)）。
- 📚 补充方言相关的 `@Default` 表达式、逻辑删除默认值（[#275](https://github.com/Kronos-orm/Kronos-orm/pull/275)、[#277](https://github.com/Kronos-orm/Kronos-orm/pull/277)）。
- 🔧 在 CI 中使用当前 Maven Local 构件检查外部 Ktor、Spring Boot、Solon、Vert.x 和 Android 示例（[#285](https://github.com/Kronos-orm/Kronos-orm/pull/285)）。

#### 升级说明

- 将 `ValueTransformer` 和 `KronosSerializeProcessor` 注册替换为 `Kronos.registerValueCodec(...)` 与 `ValueCodec` API。
- 当前条件 source 之外的捕获 KPojo 读取 Kotlin 属性时需要通过 `.value`。泛型 KPojo 需要改为使用具体属性类型，而不是类类型参数。
- 重复 projection 输出需要使用 `@OptIn(UnsafeProjectionOverride::class)`。自动消歧名称改为 `_N`，读取 `id@1` 这类 key 的代码需要改用 `id_1` 或显式 alias。

### 0.2.4

- 🐛 修复 identity-source select 的生成投影类型，并在 alias、生成投影、window 派生查询与嵌套投影中保留包括 `@Serialize` 在内的源字段元数据 ([#246](https://github.com/Kronos-orm/Kronos-orm/issues/246))。
- 🐛 修复普通 Kotlin `if` / `when` 条件的编译器 lowering，只生成实际选中分支的 SQL 与参数；`contains`、`startsWith`、`endsWith` 会转义 LIKE 字面量通配符 ([#249](https://github.com/Kronos-orm/Kronos-orm/issues/249))。
- 🐛 通过运行时 source identity 绑定与参数重命名，修复自连接、同表多次连接、关联子查询和嵌套查询层 ([#252](https://github.com/Kronos-orm/Kronos-orm/issues/252))。
- 🐛 修复命名参数绑定：只在显式列表位置展开集合，`ByteArray` 及其他数组作为单个 JDBC 参数绑定；为空时间和二进制值增加 JDBC 类型提示 ([#251](https://github.com/Kronos-orm/Kronos-orm/issues/251))。
- 🐛 游标分页会自动追加主键或唯一键 tie-breaker，为 Map 结果传递并隐藏内部游标字段，避免非唯一排序值上的同值行丢失；同时修复 `limit(0)` ([#248](https://github.com/Kronos-orm/Kronos-orm/issues/248))。
- 🐛 修复自定义生成主键的 upsert 冲突目标推断，并将聚合存在性检查改为 `SELECT 1`，使 PostgreSQL 行锁可正常使用 ([#247](https://github.com/Kronos-orm/Kronos-orm/issues/247))。
- 🐛 改进时间类型转换、DDL/默认值渲染、布尔谓词、CREATE TABLE AS SELECT、schema sync、codegen 数据源 setter 与多方言 mutation SQL ([#250](https://github.com/Kronos-orm/Kronos-orm/issues/250))。

#### 升级说明

- 将条件中的 `ifNoValue(...)` 改为普通 Kotlin 控制流：用 `.takeIf(...)` 跳过条件，或用 `if` / `else` 搭配 `true.asSql()` / `false.asSql()` 设置显式 fallback。
- 当排序本身不唯一时，游标分页现在要求模型存在主键或唯一索引。Map 结果会隐藏自动追加的 tie-breaker 列；类型化投影必须选出构造下一个 cursor token 所需的全部字段。

### 0.2.3

- ✨ 使用类型化游标分页 `cursor(pageSize, after)`，返回执行阶段 `CursorResult(hasNext, nextCursor, records)`。
- ✨ 使用 `page(...).withTotal().toList()` / `toMapList()` 返回命名的 `PageResult(total, records, totalPages, pageIndex, pageSize)`；offset page 仍可作为派生 source。
- 🐛 修复派生 source 与 window alias 投影 SQL，确保 `rn`、`userName`、`createTime` 等逻辑输出名可继续用于后续查询层。
- 🧩 改进投影补全体验，包括 `it.` 上的生成投影字段补全，以及 IntelliJ 取消异常的安全处理。
- 📚 将 README、文档宏、发布片段和 AI skill 指南同步到 `0.2.3`。

### 0.2.2

- ✨ 新增基于 metadata 的 KPojo 运行时属性，并刷新生成列访问相关的公开 metadata 使用说明 ([#240](https://github.com/Kronos-orm/Kronos-orm/pull/240))。
- 🐛 修复 compiler/core DSL 对 null-safe 条件、Elvis/selectable set 值、生成键、级联与策略边界场景，以及 DDL metadata 大小写的处理 ([#240](https://github.com/Kronos-orm/Kronos-orm/pull/240))。
- 🐛 将 `kronos-syntax` 作为 `kronos-core` 的 API 依赖发布，使下游项目在未直接声明 `kronos-syntax` 时也能编译暴露 syntax 类型的 DSL 调用 ([#241](https://github.com/Kronos-orm/Kronos-orm/pull/241))。
- 🎨 刷新文档 UI 细节，包括暗色主题语言切换器、Logo 资源和响应式文档布局 ([#238](https://github.com/Kronos-orm/Kronos-orm/pull/238), [#239](https://github.com/Kronos-orm/Kronos-orm/pull/239), [#240](https://github.com/Kronos-orm/Kronos-orm/pull/240))。
- 🔧 为 Ktor、Spring Boot 和 Solon 示例项目加入 smoke test，在 CI 中发布当前构件到 Maven local，对本地发布的 release 版本跳过签名，并将示例同步到当前 metadata API ([#240](https://github.com/Kronos-orm/Kronos-orm/pull/240), [#241](https://github.com/Kronos-orm/Kronos-orm/pull/241))。
- 💪 扩充 projection、condition、set、工具函数、SQL Server 和策略边界场景的 compiler、core、integration 与 example 覆盖 ([#240](https://github.com/Kronos-orm/Kronos-orm/pull/240))。
- 📦 准备稳定版 `0.2.2` 发布，并同步安装片段、文档宏、插件 README 和 AI skill 指南。

### 0.2.1

- ✨ 支持在投影 `[]` 中使用 `it - [it.id, it.age]`，包括 `[it - [it.id, it.age], it.id.alias("sourceId")]` 这类混合投影列表。
- 🔧 将发布流程中的 next SNAPSHOT PR 步骤改为幂等；重复运行时已有版本 PR 会直接跳过，不再因为同名分支失败。
- 📚 将 README、文档宏、用户示例和 AI skill 引用同步到 `0.2.1`。

### 0.2.0

> **Warning**
> `0.2.0` 包含源码和二进制不兼容的公开 API 变更。升级依赖后需要重新编译项目，并按下面的迁移说明更新调用点和自定义扩展。

#### 破坏性 API 变更

查询终结方法统一使用集合转换和单行读取语义：

| `0.1.x` | `0.2.0` |
| --- | --- |
| `query()` | `toMapList()` / `toList<Map<String, Any?>>()` |
| `queryList<T>()` | `toList<T>()` |
| `queryMap()` | `toMap()` / `first<Map<String, Any?>>()` |
| `queryMapOrNull()` | `toMapOrNull()` / `firstOrNull<Map<String, Any?>>()` / `first<Map<String, Any?>?>()` |
| `queryOne<T>()` | `first<T>()` |
| `queryOneOrNull<T>()` | `firstOrNull<T>()` / `first<T?>()` |
| `PagedClause.query()` | `PagedClause.toMapList()` |
| `PagedClause.queryList()` | `PagedClause.toList()` |

`toMapList()`、`toMap()` 和 `toMapOrNull()` 是对应泛型写法的便捷方法；一般情况下，`firstOrNull<T>()` 也等价于 `first<T?>()`。Map 查询结果类型由 `Map<String, Any>` 改为 `Map<String, Any?>`，被选中的 SQL `NULL` 会保留在结果中。`QueryType` 同步精简为 `ToMapList`、`ToList`、`ToMap` 和 `First`；使用查询事件回调的项目需要更新枚举分支。原生 SQL 扩展改由 `com.kotlinorm.database.SqlExecutor` 提供，原 `SqlHandler` 对象已删除。

内置 JDBC wrapper 已统一为 `KronosJdbcWrapper`。从更早版本升级、仍在使用旧 `KronosBasicWrapper` 的项目需要替换类名和包名：

```kotlin
// 旧 API
import com.kotlinorm.KronosBasicWrapper
val wrapper = KronosBasicWrapper(dataSource)

// 0.2.0
import com.kotlinorm.wrappers.KronosJdbcWrapper
val wrapper = KronosJdbcWrapper(dataSource)
```

自定义 `KronosDataSourceWrapper` 实现需要移除 `forList`、`forMap`、`forObject`，改为实现以下两个查询入口；结果映射目标从 `task.targetType` 读取：

```kotlin
override fun toList(task: KAtomicQueryTask): List<Any?>
override fun first(task: KAtomicQueryTask): Any?
```

查询任务和类型转换链路改用完整 Kotlin `KType`：

- `KAtomicQueryTask` 新增必需的 `targetType: KType`；直接构造 `KronosAtomicQueryTask` 时需要传入 `typeOf<T>()`。
- 旧 transformer 与 serialization processor API 被一个双向 `ValueCodec` 注册表取代。通过 `Kronos.registerValueCodec` 注册；匹配和转换从 `ValueCodecContext` 获得完整的源类型与目标类型元数据。
- `serializedValueCodec` 将一组编码/解码函数适配到所有 `@Serialize` 字段，包括泛型和嵌套集合类型；不再存在独立的序列化注册表。
- `Field` 构造参数中的 `cascadeIsCollectionOrArray`、`kClass` 和 `superTypes` 合并为 `kType`。现在只有 `kType` 是声明类型身份；`elementKType` 和 `cascadeIsCollectionOrArray` 仍是派生辅助属性，而 `Field.kClass` 已不再属于 API。

#### 功能与修复

- ✨ 在字段、查询任务、序列化字段和 ValueCodec 链路中保留完整 Kotlin `KType`，支持 `List<List<String>>` 等嵌套泛型集合 ([#232](https://github.com/Kronos-orm/Kronos-orm/pull/232))
- 🐛 修复 Kotlinx Serialization 对泛型集合和 data class 字段的反序列化，并在 Map 与标量查询结果中保留被选中的 `null` 值 ([#232](https://github.com/Kronos-orm/Kronos-orm/pull/232))
- 🐛 修复 `select { it }`、`select { [it] }`、KPojo 排除投影，以及使用 `[]` 混合完整行与 alias 时的生成类型 ([#232](https://github.com/Kronos-orm/Kronos-orm/pull/232))
- 🐛 修复 SQLite UNION 渲染、SQLite 表结构同步、字符串默认值及扩展测试发现的其他 ORM 边缘问题 ([#232](https://github.com/Kronos-orm/Kronos-orm/pull/232))
- 💪 扩充投影、序列化、空值结果、表结构同步和跨数据库回归测试，并将 README、用户文档、AI skill和 Gradle 插件同步到 `0.2.0` ([#232](https://github.com/Kronos-orm/Kronos-orm/pull/232))

### 0.1.2

- 🐛 修复 `syncTable()` 表结构差异比较：数据库 metadata 回读的普通主键与 KPojo 中的 `@PrimaryKey(custom = true)` 自定义主键会按同一种数据库主键模式处理 ([#229](https://github.com/Kronos-orm/Kronos-orm/pull/229))
- 🐛 修复 SQLite 在 `ADD COLUMN` 后重复执行表结构同步的问题；SQLite 只能把新增列追加到表尾，因此同步时会忽略仅由列顺序造成的差异，避免生成不支持的 `ALTER COLUMN` ([#229](https://github.com/Kronos-orm/Kronos-orm/pull/229))
- 💪 新增跨数据库集成回归测试：先创建 V1 表，再用新增 `age` 字段的 V2 执行 `syncTable()`，校验主键 metadata，并再次同步验证幂等；覆盖 MySQL、PostgreSQL、SQLite、SQL Server 和 Oracle ([#229](https://github.com/Kronos-orm/Kronos-orm/pull/229))
- 💪 简化 AI skill 安装文档，并统一覆盖 Claude、Codex、Cursor 和通用 agent 的 `main` 分支安装路径 ([#228](https://github.com/Kronos-orm/Kronos-orm/pull/228))
- 🔧 修复新版 JDK 下的文档部署，并在 docs 部署 workflow 中补充 Java 环境初始化 ([#226](https://github.com/Kronos-orm/Kronos-orm/pull/226), [#227](https://github.com/Kronos-orm/Kronos-orm/pull/227))

### 0.1.1

- ✨ 补全投影和子查询 DSL 能力，包括生成结果行类、标量子查询、谓词子查询、INSERT SELECT 和窗口函数 alias 的使用说明 ([#222](https://github.com/Kronos-orm/Kronos-orm/pull/222))
- 💪 重新整理用户文档结构，覆盖起步、映射、查询、修改、数据库、配置、高级主题和资源页；刷新表映射、内置函数、投影、方言行为和 codegen 工作流示例 ([#222](https://github.com/Kronos-orm/Kronos-orm/pull/222))
- 💪 改进正式发版自动化：发布 Maven 构件，构建 JVM jar，附加到 GitHub Release，并自动生成 release notes ([#222](https://github.com/Kronos-orm/Kronos-orm/pull/222))
- 🐛 修复编译器插件对 `SelectFrom10` 到 `SelectFrom16` 查询函数的类型参数处理，并补充 query return type 和投影行为的官方编译器测试 ([#222](https://github.com/Kronos-orm/Kronos-orm/pull/222))
- 🔧 所有 Gradle wrapper 改用官方分发地址，避免镜像下载超时导致 CI 失败 ([#222](https://github.com/Kronos-orm/Kronos-orm/pull/222))

### 0.1.0

- ✨ 发布 `0.1.0`，完成核心模块、构建配置和 README 版本引用更新 ([#204](https://github.com/Kronos-orm/Kronos-orm/pull/204), [#207](https://github.com/Kronos-orm/Kronos-orm/pull/207), [#208](https://github.com/Kronos-orm/Kronos-orm/pull/208))
- ✨ 新增 K2 编译器插件实现，替换旧版编译器插件实现，并将 K2 插件作为唯一主插件发布 ([#204](https://github.com/Kronos-orm/Kronos-orm/pull/204))
- ✨ 新增类型安全 SQL AST 与多数据库方言渲染器，覆盖 select、insert、update、delete、upsert、DDL、union 和函数渲染 ([#204](https://github.com/Kronos-orm/Kronos-orm/pull/204))
- ✨ 新增事务 DSL 能力，支持隔离级别、超时、保存点以及嵌套事务复用连接；JDBC wrapper 增加 ThreadLocal 事务连接共享 ([#204](https://github.com/Kronos-orm/Kronos-orm/pull/204))
- 💪 改进级联查询、跨模块测试基础设施、代码生成测试、核心 ORM/方言函数测试和覆盖率 CI ([#204](https://github.com/Kronos-orm/Kronos-orm/pull/204))
- 💪 重构文档站点首页、文档页主题切换、侧栏折叠、复制 Markdown、页脚、AI 文档章节和模块 README ([#204](https://github.com/Kronos-orm/Kronos-orm/pull/204))
- 🐛 修复 upsert `criteriaParams` 注入、`.set {}` 赋值、逻辑删除存在性检查、PostgreSQL `ANY(ARRAY[...])` 类型不匹配以及 PostgreSQL 并发索引建表事务问题 ([#204](https://github.com/Kronos-orm/Kronos-orm/pull/204))
- 🔧 更新 `__tableName` 属性相关文档和插件配置，并调整 detekt 抑制项 ([#206](https://github.com/Kronos-orm/Kronos-orm/pull/206))

### 0.0.7

- 🔧 升级 Gradle 至 9.4.1，Kotlin 至 2.3.0 ([#201](https://github.com/Kronos-orm/Kronos-orm/pull/201))
- 🐛 修复 PostgreSQL 自增主键对 BIGINT 列使用 BIGSERIAL ([#201](https://github.com/Kronos-orm/Kronos-orm/pull/201))
- 💪 重构表名和表注释从函数改为属性（`__tableName`、`__tableComment`）([#198](https://github.com/Kronos-orm/Kronos-orm/pull/198))
- 🔧 修复 bump-version.sh 在 Linux CI 环境下的 sed 语法问题 ([#197](https://github.com/Kronos-orm/Kronos-orm/pull/197))

### 0.0.6

- ✨ 更新 Kotlin 版本至 `2.2.21`，添加对 `kotlin.time.Instant` 的支持 ([#191](https://github.com/Kronos-orm/Kronos-orm/pull/191))
- ✨ 为 select 子句添加 patch 功能 ([#192](https://github.com/Kronos-orm/Kronos-orm/pull/192))
- ✨ 添加 `takeIf` 条件支持，用于条件查询处理 ([#178](https://github.com/Kronos-orm/Kronos-orm/pull/178))
- 💪 增强 upsert 逻辑，支持空值处理和逻辑删除策略 ([#188](https://github.com/Kronos-orm/Kronos-orm/pull/188))
- 🐛 修复 join with on 子句时 criteria 丢失的问题 ([#194](https://github.com/Kronos-orm/Kronos-orm/pull/194))
- 🐛 修复 `java.sql.Date` 转换逻辑，并为 `LocalDate` 类型解析添加测试用例 ([#185](https://github.com/Kronos-orm/Kronos-orm/pull/185))
- 🐛 修复 jdbc wrapper `getObject(position)` 空指针异常 ([#184](https://github.com/Kronos-orm/Kronos-orm/pull/184))
- 🐛 处理列定义中的空默认值 ([#175](https://github.com/Kronos-orm/Kronos-orm/pull/175))

### 0.0.5

- ✨ 为 DeleteClauseInfo 和 InsertClauseInfo 添加 kClass 属性 ([#152](https://github.com/Kronos-orm/Kronos-orm/pull/152))
- 💪 优化查询参数处理，修复无效参数映射 ([#150](https://github.com/Kronos-orm/Kronos-orm/pull/150))

### 0.0.4

- ✨ 添加默认布尔值处理方法 `getDefaultBoolean` ([#147](https://github.com/Kronos-orm/Kronos-orm/pull/147))
- 💪 修改缓存实现，使用现有实例而不是每次创建新实例 ([#145](https://github.com/Kronos-orm/Kronos-orm/pull/145))
- 🐛 确保 PostgreSQL SQL 语句中的表名被正确引用 ([#142](https://github.com/Kronos-orm/Kronos-orm/pull/142))

### 0.0.3

- ✨ 添加新的 CodeGen 模块用于代码生成 ([#130](https://github.com/Kronos-orm/Kronos-orm/pull/130))
- ✨ 添加 DataGuardPlugin，防止对表进行删除、更新和清空操作
- ✨ 添加 LastInsertIdPlugin，支持获取最后插入的 ID
- ✨ 添加任务事件钩子支持，包括 QueryEvent 和 ActionEvent ([#123](https://github.com/Kronos-orm/Kronos-orm/pull/123))
- ✨ 添加缓存和标识配置 ([#122](https://github.com/Kronos-orm/Kronos-orm/pull/122))
- ✨ 添加命名 SQL 解析缓存 ([#116](https://github.com/Kronos-orm/Kronos-orm/pull/116))
- 💪 重构 jdbc wrapper ([#117](https://github.com/Kronos-orm/Kronos-orm/pull/117))
- 💪 重构 LastInsertIdPlugin 启用逻辑，使用插件注册/注销方式 ([#125](https://github.com/Kronos-orm/Kronos-orm/pull/125))
- 💪 更新日志 DSL ([#137](https://github.com/Kronos-orm/Kronos-orm/pull/137))
- 🐛 修复 InsertClause 中的空值处理逻辑以适配 SpringData
- 🐛 修复覆盖率计算中的字段索引 ([#133](https://github.com/Kronos-orm/Kronos-orm/pull/133))
- 🔧 移除 KronosKClassMapperTransformer ([#131](https://github.com/Kronos-orm/Kronos-orm/pull/131))

### 0.0.2

- 🐛 修复 `@CreateTime`、`@Update` 表级注解参数 `enable` 为 `false` 时不生效的问题，
  修复全局表创建时间、更新时间、逻辑删除字段设置，使其仅在 KPojo 包含该字段时生效。([#92](https://github.com/Kronos-orm/Kronos-orm/pull/92))
- 💪 优化实例化性能，取消转换时使用 `map` 作为中间变量。([#94](https://github.com/Kronos-orm/Kronos-orm/pull/92))
- 💪 添加默认数据源的事务创建函数
  `fun transact(wrapper: KronosDataSourceWrapper? = null, block: () -> Any?)`。([#94](https://github.com/Kronos-orm/Kronos-orm/pull/95))
- 💪 为 insert 语句添加缓存支持，性能提升 20%，详细性能数据请查看 kronos-benchmark。([#100](https://github.com/Kronos-orm/Kronos-orm/pull/100))
- ✨ 为 `Field` 添加 `scale` 属性，用于指定小数类型的精度，并重构从 kotlin 类型到 Column 类型的默认映射，将 `java.math.BigDecimal` 更改为 `decimal`（原为 `NUMERIC`），将 `kotlin.ByteArray` 更改为 `BLOB`（原为 `BINARY`）。([#106](https://github.com/Kronos-orm/Kronos-orm/pull/106))

### 0.0.1

- Kronos 的第一个版本发布，提供了 ORM 的所有功能。
- 提供 `Kronos-core`、`Kronos-compiler-plugin`、`Kronos-jdbc-wrapper`、`Kronos-logging`、`Kronos-gradle-plugin`、
  `Kronos-maven-plugin` 等官方库，可直接使用。
- 最低支持的 Kotlin 版本为 `2.2.0`。

## 使用快照版本

快照版本提供下一稳定版之前的功能，可用于开发和验证。

[![Maven Central Snapshots](https://img.shields.io/badge/Maven%20Central%20Snapshots-v{{ $.kronosSnapshotBadgeVersion() }}-blue?link=https%3A%2F%2Fcentral.sonatype.com%2Fservice%2Frest%2Frepository%2Fbrowse%2Fmaven-snapshots%2Fcom%2Fkotlinorm%2F)](https://central.sonatype.com/service/rest/repository/browse/maven-snapshots/com/kotlinorm/)

在插件和依赖解析中加入快照仓库，再使用快照坐标。

```groovy name="gradle(groovy)" icon="gradle" group="snapshot dependency"
// settings.gradle
pluginManagement {
    repositories {
        mavenCentral()
        maven {
            url "https://central.sonatype.com/repository/maven-snapshots/"
        }
    }
}

// build.gradle
repositories {
    mavenCentral()
    maven {
        url "https://central.sonatype.com/repository/maven-snapshots/"
    }
}

plugins {
    id 'com.kotlinorm.kronos-gradle-plugin' version '{{ $.kronosSnapshotVersion() }}'
}

dependencies {
    implementation "com.kotlinorm:kronos-core:{{ $.kronosSnapshotVersion() }}"
    implementation "com.kotlinorm:kronos-jdbc-wrapper:{{ $.kronosSnapshotVersion() }}"
}
```

```kotlin name="gradle(kts)" icon="gradlekts" group="snapshot dependency"
// settings.gradle.kts
pluginManagement {
    repositories {
        mavenCentral()
        maven {
            name = "Maven Central Snapshots"
            url = uri("https://central.sonatype.com/repository/maven-snapshots/")
        }
    }
}

// build.gradle.kts
repositories {
    mavenCentral()
    maven {
        name = "Maven Central Snapshots"
        url = uri("https://central.sonatype.com/repository/maven-snapshots/")
    }
}

plugins {
    id("com.kotlinorm.kronos-gradle-plugin") version "{{ $.kronosSnapshotVersion() }}"
}

dependencies {
    implementation("com.kotlinorm:kronos-core:{{ $.kronosSnapshotVersion() }}")
    implementation("com.kotlinorm:kronos-jdbc-wrapper:{{ $.kronosSnapshotVersion() }}")
}
```

```xml name="maven" icon="maven" group="snapshot dependency"
<project>
  <properties>
    <kronos.version>{{ $.kronosSnapshotVersion() }}</kronos.version>
  </properties>

  <repositories>
    <repository>
      <id>maven-central-snapshots</id>
      <url>https://central.sonatype.com/repository/maven-snapshots/</url>
      <releases>
        <enabled>false</enabled>
      </releases>
      <snapshots>
        <enabled>true</enabled>
      </snapshots>
    </repository>
  </repositories>

  <dependencies>
    <dependency>
      <groupId>com.kotlinorm</groupId>
      <artifactId>kronos-core</artifactId>
      <version>${kronos.version}</version>
    </dependency>
    <dependency>
      <groupId>com.kotlinorm</groupId>
      <artifactId>kronos-jdbc-wrapper</artifactId>
      <version>${kronos.version}</version>
    </dependency>
  </dependencies>

  <pluginRepositories>
    <pluginRepository>
      <id>maven-central-snapshots</id>
      <url>https://central.sonatype.com/repository/maven-snapshots/</url>
      <releases>
        <enabled>false</enabled>
      </releases>
      <snapshots>
        <enabled>true</enabled>
      </snapshots>
    </pluginRepository>
  </pluginRepositories>

  <build>
    <plugins>
      <plugin>
        <groupId>org.jetbrains.kotlin</groupId>
        <artifactId>kotlin-maven-plugin</artifactId>
        <extensions>true</extensions>
        <configuration>
          <compilerPlugins>
            <plugin>all-open</plugin>
            <plugin>kronos-maven-plugin</plugin>
          </compilerPlugins>
        </configuration>
        <dependencies>
          <dependency>
            <groupId>org.jetbrains.kotlin</groupId>
            <artifactId>kotlin-maven-allopen</artifactId>
            <version>${kotlin.version}</version>
          </dependency>
          <dependency>
            <groupId>com.kotlinorm</groupId>
            <artifactId>kronos-maven-plugin</artifactId>
            <version>${kronos.version}</version>
          </dependency>
        </dependencies>
      </plugin>
    </plugins>
  </build>
</project>
```

## Kotlin 版本兼容性

| Kronos 版本 | 支持的 Kotlin 版本 | 说明 |
|-------------|--------------------|------|
| `0.5.0` | `2.5.0` | 构造器投影、SQL 函数作用域与 12 个 Native 目标 |
| `0.4.0` | `2.4.21` | Kotlin Multiplatform：JVM、Android/JVM 和 Kotlin/Native |
| `0.3.1` | `2.4.0+` | H2 和达梦方言、JDBC 连接与行映射，以及 Kotlin `String` 和跨方言 SQL 函数 |
| `0.3.0` | `2.4.0+` | 支持 Android/JVM SQLite，见 [Android SQLite 指南](https://kotlinorm.com/#/documentation/zh-CN/database/android-sqlite) |
| `0.2.0` - `0.2.4` | `2.4.0+` | Kotlin 2.4.0 版本线 |
| `0.1.2` | `2.4.0+` | 修复表结构同步边缘场景并扩充跨数据库集成测试 |
| `0.1.1` | `2.4.0+` | 补充投影文档与发版自动化改进 |
| `0.1.0` | `2.3.0+` | 基于 Kotlin 2.3.0 的正式发布版本 |
| `0.0.7` | `2.3.0+` | 在 0.0.7 中升级 Gradle 和 Kotlin |
| `0.0.6` | `2.2.21+` | 添加 `kotlin.time.Instant` 支持 |
| `0.0.2` - `0.0.5` | `2.2.0+` | 2.2.21 升级前的早期开发版本 |
| `0.0.1` | `2.1.0+` | 初始公开发布版本线 |
