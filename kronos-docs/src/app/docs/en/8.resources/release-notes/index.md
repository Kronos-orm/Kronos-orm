{% import "../../../macros/macros-en.njk" as $ %}
{{ NgDocActions.demo("AnimateLogoComponent", {container: false}) }}

`Kronos` strictly adheres to the Semantic Versioning 2.0.0 specification.

- **Current Version:** `{{ $.kronosVersion() }}`

## Update Logs

### 0.5.0 (in development)

- On `@Table` and `@Column`, use `naming` for a built-in `Naming` enum value or `namingWith` for a Kotlin object implementing `NamingStrategy`. Explicit names take priority. Use `Kronos.naming.table` and `Kronos.naming.column` for global defaults. The code generator accepts `"NONE"` and `"LINE_HUMP"` for the TOML keys `tableNaming` and `columnNaming`.
- Replace `limit(n, m)` with `skip(m).take(n)` and `limit(n)` with `take(n)` in queries.
- Upgrade the project to Kotlin `2.5.0` and Kronos `0.5.0`.
- **Breaking change** Kronos no longer publishes `macosX64`, `tvosX64` or `watchosX64`. The 12 Native targets include `iosX64`. Kotlin/Native 2.5.0 cannot run on an Intel Mac as a build host. Move macOS Native builds to Apple Silicon. JVM builds and applications are unaffected.
- In a projection, `firstOrNull()` is lowered to a nullable scalar subquery while outer result methods execute the query.
- `find { ... }` returns the first matching row outside a projection and becomes a nullable scalar subquery inside a projection. Use `take` and `skip` to compose row limits and offsets.
- `first()` in a scalar projection is rejected at compile time because SQL cannot guarantee a matching row.
- In queries, windows and aggregates, `orderBy` defaults to ascending order and `orderByDesc` to descending order. An explicit `asc()` or `desc()` overrides the default for that field.
- Choose columns with `select` and restrict rows with `where`. Use `select().where { ... }` on a projection to filter its aliases in an outer query. Aggregate `filter` remains available.
- Constructor projections infer the result type. `User().select { UserDTO(it.id, it.name) }.toList()` returns `List<UserDTO>`.
- `Kronos.codec.mode` replaces `strictSetValue`. The old `false` setting corresponds to the default `CodecMode.AUTO` and `true` to `CodecMode.STRICT`. Two additional modes are available, `CUSTOM_ONLY` and `DISABLED`.
- **Breaking change** Replace `dataSource.table` with `dataSource.schema` and import `com.kotlinorm.orm.ddl.schema`.
- Aggregate filters, input ordering, ordered sets and window functions share compile-time modifier checks.
- **Breaking change** SQL functions no longer use the `f.` receiver. Keep the built-in imports and change `f.sum(it.amount)` to `sum(it.amount)`. Replace the `FunctionHandler` receiver on custom extensions with `SqlScalarScope`, `SqlAggregateScope` or `SqlWindowScope` according to the function kind, then recompile.
- Use `count()` to count all rows. Compiler checks cover nested aggregates at the same query level, window placement and statically known union projections.

### 0.4.0

- Fix the SLF4J adapter API class name and verify levels, messages, exceptions and the global switch against the real SLF4J facade and Logback backend.

- Consolidate logging under `Kronos.logging`: disable every Kronos logger with `enabled = false`, retain the default `["console"]` destination, remove `KLoggerType.NONE`, and add shared minimum-level filtering ([#292](https://github.com/Kronos-orm/Kronos-orm/issues/292)).

- Share KPojo models, SQL construction, queries, mutations, table operations and value codecs through Kotlin Multiplatform `commonMain`. Publish JVM and Kotlin/Native variants for Apple, Linux and Windows targets.
- Connect platform database drivers through `KronosExecutionDataSource` and `KronosExecutionWrapper`. Add the [KMP setup](/documentation/en/getting-started/kmp) and [Native SQLite](/documentation/en/database/native-sqlite) guides alongside the Android/JVM SQLite guide.
- Generate and aggregate KPojo factories and enum metadata across Native module dependencies. Initialize the final application metadata graph with `initializeKronosMetadata()`.
- Use Kotlin `2.4.21` and manage test serialization dependencies with the version catalog.
- Add GitHub Actions gates for JVM, Android/JVM, Apple, Linux and Windows, including real SQLite execution in the reference applications.

#### Upgrade notes

- Replace `Kronos.logPath`, `Kronos.loggerType` and `Kronos.defaultLogger` with `Kronos.logging.path`, `Kronos.logging.type` and `Kronos.logging.factory`. Disable logging with `Kronos.logging.enabled = false`.

- Update Kronos libraries and compiler/Gradle plugins together to `0.4.0`, and use Kotlin `2.4.21`.
- Set the shared time zone with an IANA identifier, for example `Kronos.timeZone = "Asia/Shanghai"`. For a JVM `java.time.ZoneId` value, assign its `.id` string.
- Put portable models and query code in `commonMain`; keep Java and JDBC types in JVM source sets. Call `initializeKronosMetadata()` in the final Kotlin application or framework before database operations.

### 0.3.1

- ✨ Add built-in H2 and DM8 dialects for queries, table operations, schema metadata, pagination, and upserts. Set `databaseType` to `DBType.H2` or `DBType.DM8`; H2 uses `MERGE` for upserts and DM8 supports native identity columns ([#288](https://github.com/Kronos-orm/Kronos-orm/pull/288), [#289](https://github.com/Kronos-orm/Kronos-orm/pull/289)).
- ✨ Add JDBC connection and result-mapping helpers: `Kronos.connect(...)`, `DriverManagerDataSource`, and `KronosRow`. Query results and raw SQL can be mapped one row at a time with a `KronosRow` lambda.
- ✨ Use Kotlin `String` expressions such as `.length`, `.count()`, `.replace(...)`, `.substring(...)`, `.subSequence(...)`, `.take(...)`, and `.takeLast(...)` in projections, conditions, and insert-select expressions.
- ✨ Improve built-in SQL function support across the seven built-in dialects, so common calls such as `log`, `trunc`, `right`, `groupConcat`, and `repeat` use the SQL form supported by the selected database.

#### Upgrade notes

- This release is additive. Update Kronos modules and the compiler-plugin to `0.3.1` together.

### 0.3.0

- ✨ Add a `KType`-aware `ValueCodec` pipeline for custom conversion and serialization, generated KPojo factories, and enum metadata. `ValueTransformer` and `KronosSerializeProcessor` are replaced by `Kronos.registerValueCodec(...)` ([#283](https://github.com/Kronos-orm/Kronos-orm/pull/283)).
- ✨ Add `KSelectable<Selected>.filter { ... }` for querying a selected result through an explicit derived-query boundary ([#282](https://github.com/Kronos-orm/Kronos-orm/pull/282)).
- ✨ Add Android/JVM SQLite integration through the Gradle plugin, `kronos-core`, and an Android `SQLiteDatabase` wrapper. The [Android SQLite](/documentation/en/database/android-sqlite) guide and [kronos-example-android](https://github.com/Kronos-orm/kronos-example-android) reference application cover `AndroidSQLiteDataSourceWrapper`, setup, transactions, and logging ([#284](https://github.com/Kronos-orm/Kronos-orm/pull/284)).
- ✨ Expand condition lowering for iterable predicates and SQL string functions ([#284](https://github.com/Kronos-orm/Kronos-orm/pull/284)).
- 🐛 Make `syncTable()` stable across dialects by normalizing schema column types, index definitions, and default access methods. Automatically generated `Long` temporal values now bind as epoch milliseconds ([#270](https://github.com/Kronos-orm/Kronos-orm/pull/270), [#276](https://github.com/Kronos-orm/Kronos-orm/pull/276)).
- 🐛 Cascade inserts now carry assigned, custom, UUID, and Snowflake primary keys through child foreign keys ([#274](https://github.com/Kronos-orm/Kronos-orm/pull/274)).
- 🐛 Diagnose unregistered captured KPojo fields in conditions at compile time while preserving ordinary captured Kotlin values, and add `takeUnless` condition gates ([#271](https://github.com/Kronos-orm/Kronos-orm/pull/271), [#272](https://github.com/Kronos-orm/Kronos-orm/pull/272)).
- 🐛 Report unsupported generic KPojo declarations during FIR analysis instead of failing later in IR generation ([#278](https://github.com/Kronos-orm/Kronos-orm/pull/278)).
- 🧩 Add opt-in source alias overrides for duplicate projection outputs and use stable `_N` names such as `id_1` for mapped, generated, and derived fields ([#279](https://github.com/Kronos-orm/Kronos-orm/pull/279)).
- 📚 Document dialect-specific `@Default` expressions, logic-delete defaults ([#275](https://github.com/Kronos-orm/Kronos-orm/pull/275), [#277](https://github.com/Kronos-orm/Kronos-orm/pull/277)).
- 🔧 Check the external Ktor, Spring Boot, Solon, Vert.x, and Android examples against the current Maven Local artifacts in CI ([#285](https://github.com/Kronos-orm/Kronos-orm/pull/285)).

#### Upgrade notes

- Replace `ValueTransformer` and `KronosSerializeProcessor` registrations with `Kronos.registerValueCodec(...)` and the `ValueCodec` APIs.
- A captured KPojo that is not a source of the current condition must read a Kotlin property through `.value`. Generic KPojo declarations need concrete property types instead of class type parameters.
- Duplicate projection outputs require `@OptIn(UnsafeProjectionOverride::class)`. Automatically disambiguated output names now use `_N`, so code that reads keys such as `id@1` should use `id_1` or an explicit alias.

### 0.2.4

- 🐛 Fix generated projection typing for identity-source selections and preserve source metadata, including `@Serialize`, across aliased, generated, window-derived, and nested projections ([#246](https://github.com/Kronos-orm/Kronos-orm/issues/246)).
- 🐛 Fix ordinary Kotlin `if` / `when` condition lowering so only the selected SQL branch and its parameters are emitted; make `contains`, `startsWith`, and `endsWith` escape literal LIKE wildcards ([#249](https://github.com/Kronos-orm/Kronos-orm/issues/249)).
- 🐛 Fix self-joins, repeated-table joins, correlated subqueries, and nested query layers by binding fields to runtime source identities and renaming colliding parameters ([#252](https://github.com/Kronos-orm/Kronos-orm/issues/252)).
- 🐛 Fix named-parameter binding so collections expand only at explicit list occurrences, while `ByteArray` and other array values remain single JDBC parameters; add JDBC type hints for null temporal and binary values ([#251](https://github.com/Kronos-orm/Kronos-orm/issues/251)).
- 🐛 Make cursor pagination deterministic by appending a primary or unique-key tie-breaker, carrying hidden cursor fields for map results, and preserving rows tied on a non-unique order value. Also fix `limit(0)` ([#248](https://github.com/Kronos-orm/Kronos-orm/issues/248)).
- 🐛 Fix upsert conflict-target inference for generated custom primary keys and replace aggregate existence probes with `SELECT 1`, allowing PostgreSQL row locking ([#247](https://github.com/Kronos-orm/Kronos-orm/issues/247)).
- 🐛 Improve temporal conversion, DDL/default rendering, boolean predicates, CREATE TABLE AS SELECT, schema synchronization, codegen data-source setters, and mutation SQL across MySQL, PostgreSQL, SQLite, SQL Server, and Oracle ([#250](https://github.com/Kronos-orm/Kronos-orm/issues/250)).

#### Upgrade notes

- Replace condition-level `ifNoValue(...)` calls with ordinary Kotlin control flow. Use `.takeIf(...)` to omit a predicate, or `if` / `else` with `true.asSql()` / `false.asSql()` for an explicit fallback.
- Cursor pagination now requires a primary key or unique index when the requested ordering is not already unique. Map results hide automatically added tie-breaker columns; typed projections must select every cursor field needed to construct the next token.

### 0.2.3

- ✨ Use typed cursor pagination through `cursor(pageSize, after)`, returning `CursorResult(hasNext, nextCursor, records)` as an execution-only stage.
- ✨ Use `page(...).withTotal().toList()` / `toMapList()` for named `PageResult(total, records, totalPages, pageIndex, pageSize)` values; offset pages remain selectable.
- 🐛 Fix derived-source and window-alias projection SQL so logical output names such as `rn`, `userName`, and `createTime` remain available in later query layers.
- 🧩 Improve projection completion, including generated projection completion for `it.` and safer handling of IntelliJ cancellation exceptions.
- 📚 Refresh README, documentation macros, release snippets, and AI skill guidance for `0.2.3`.

### 0.2.2

- ✨ Add metadata-backed KPojo runtime properties and refresh the public metadata guidance for generated column access ([#240](https://github.com/Kronos-orm/Kronos-orm/pull/240)).
- 🐛 Fix compiler/core DSL handling for null-safe conditions, Elvis/selectable set values, generated keys, cascade and strategy edge cases, and DDL metadata casing ([#240](https://github.com/Kronos-orm/Kronos-orm/pull/240)).
- 🐛 Publish `kronos-syntax` as an API dependency of `kronos-core` so downstream projects can compile DSL calls that expose syntax types without declaring `kronos-syntax` directly ([#241](https://github.com/Kronos-orm/Kronos-orm/pull/241)).
- 🎨 Refresh documentation UI details, including the dark-theme language switcher, logo assets, and responsive docs layout ([#238](https://github.com/Kronos-orm/Kronos-orm/pull/238), [#239](https://github.com/Kronos-orm/Kronos-orm/pull/239), [#240](https://github.com/Kronos-orm/Kronos-orm/pull/240)).
- 🔧 Add example-project smoke tests for Ktor, Spring Boot, and Solon, publish current artifacts to Maven local in CI, skip signing for local release-version publishing, and update examples for the current metadata API ([#240](https://github.com/Kronos-orm/Kronos-orm/pull/240), [#241](https://github.com/Kronos-orm/Kronos-orm/pull/241)).
- 💪 Expand compiler, core, integration, and example coverage for projection, condition, set, utility, SQL Server, and strategy edge cases ([#240](https://github.com/Kronos-orm/Kronos-orm/pull/240)).
- 📦 Prepare the stable `0.2.2` release and update install snippets, documentation macros, plugin README files, and AI skill guidance.

### 0.2.1

- ✨ Support `it - [it.id, it.age]` inside projection `[]`, including mixed projection lists such as `[it - [it.id, it.age], it.id.alias("sourceId")]`.
- 🔧 Make the release workflow's next SNAPSHOT PR step idempotent so reruns skip an already-open version PR instead of failing on an existing branch.
- 📚 Refresh README, documentation macros, user-facing examples, and AI skill references for `0.2.1`.

### 0.2.0

> **Warning**
> `0.2.0` contains source- and binary-incompatible public API changes. Recompile the project after upgrading and update call sites and custom integrations as described below.

#### Breaking API changes

Query terminal operations now use collection-conversion and single-row terminology consistently:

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

`toMapList()`, `toMap()`, and `toMapOrNull()` are convenience methods for the corresponding generic forms; in general, `firstOrNull<T>()` is also equivalent to `first<T?>()`. Map query results now use `Map<String, Any?>`, preserving selected SQL `NULL` values. `QueryType` is reduced to `ToMapList`, `ToList`, `ToMap`, and `First`; projects that inspect query events must update their enum branches. Raw SQL extensions now come from `com.kotlinorm.database.SqlExecutor`, and the former `SqlHandler` object has been removed.

The built-in JDBC wrapper is now consistently exposed as `KronosJdbcWrapper`. Projects upgrading from older releases that still use the legacy `KronosBasicWrapper` must update both the class and package name:

```kotlin
// Legacy API
import com.kotlinorm.KronosBasicWrapper
val wrapper = KronosBasicWrapper(dataSource)

// 0.2.0
import com.kotlinorm.wrappers.KronosJdbcWrapper
val wrapper = KronosJdbcWrapper(dataSource)
```

Custom `KronosDataSourceWrapper` implementations must replace `forList`, `forMap`, and `forObject` with the following two query entry points. Read the result mapping target from `task.targetType`:

```kotlin
override fun toList(task: KAtomicQueryTask): List<Any?>
override fun first(task: KAtomicQueryTask): Any?
```

Query tasks and the conversion pipeline now carry complete Kotlin `KType` metadata:

- `KAtomicQueryTask` requires `targetType: KType`; direct `KronosAtomicQueryTask` construction must provide `typeOf<T>()`.
- The legacy transformer and serialization-processor APIs have been replaced by one bidirectional `ValueCodec` registry. Register codecs with `Kronos.registerValueCodec`; matching and conversion receive complete source and target type metadata through `ValueCodecContext`.
- `serializedValueCodec` adapts one pair of encode/decode functions to all `@Serialize` fields, including generic and nested collection types. There is no separate serializer registry.
- The `Field` constructor replaces `cascadeIsCollectionOrArray`, `kClass`, and `superTypes` parameters with `kType`. `kType` is now the only declaration type identity; `elementKType` and `cascadeIsCollectionOrArray` remain derived helpers, while `Field.kClass` is no longer part of the API.

#### Features and fixes

- ✨ Preserve complete Kotlin `KType` metadata across fields, query tasks, serialized fields, and value codecs, including nested generic collections such as `List<List<String>>` ([#232](https://github.com/Kronos-orm/Kronos-orm/pull/232))
- 🐛 Fix Kotlinx Serialization deserialization for generic collection and data-class fields, and preserve selected `null` values in map and scalar query results ([#232](https://github.com/Kronos-orm/Kronos-orm/pull/232))
- 🐛 Fix generated projection types for `select { it }`, `select { [it] }`, KPojo-minus projections, and mixed full-row plus alias projections using `[]` ([#232](https://github.com/Kronos-orm/Kronos-orm/pull/232))
- 🐛 Fix SQLite UNION rendering, SQLite schema synchronization, default string values, and other ORM edge cases found by expanded compiler, core, and integration tests ([#232](https://github.com/Kronos-orm/Kronos-orm/pull/232))
- 💪 Expand projection, serialization, nullable-result, schema-sync, and cross-database regression coverage; update the README, user docs, AI skill guide, and Gradle plugin for `0.2.0` ([#232](https://github.com/Kronos-orm/Kronos-orm/pull/232))

### 0.1.2

- 🐛 Fix `syncTable()` schema diffing for custom string primary keys so database metadata primary keys and KPojo `@PrimaryKey(custom = true)` definitions are treated as the same database primary-key mode ([#229](https://github.com/Kronos-orm/Kronos-orm/pull/229))
- 🐛 Fix SQLite repeated schema sync after `ADD COLUMN` by ignoring column-order-only diffs that SQLite cannot apply with `ALTER COLUMN` ([#229](https://github.com/Kronos-orm/Kronos-orm/pull/229))
- 💪 Add cross-database integration regression coverage for create V1 table, sync V2 with a new `age` column, verify primary-key metadata, and run a second idempotent sync across MySQL, PostgreSQL, SQLite, SQL Server, and Oracle ([#229](https://github.com/Kronos-orm/Kronos-orm/pull/229))
- 💪 Simplify AI skill installation docs and keep Claude, Codex, Cursor, and generic agent installation paths on the `main` branch ([#228](https://github.com/Kronos-orm/Kronos-orm/pull/228))
- 🔧 Fix docs deployment on newer JDKs and bootstrap Java for the docs deployment workflow ([#226](https://github.com/Kronos-orm/Kronos-orm/pull/226), [#227](https://github.com/Kronos-orm/Kronos-orm/pull/227))

### 0.1.1

- ✨ Add projection and subquery DSL coverage for generated result-row classes, scalar subqueries, predicate subqueries, INSERT SELECT, and window-function aliases ([#222](https://github.com/Kronos-orm/Kronos-orm/pull/222))
- 💪 Reorganize user documentation around getting started, mapping, query, mutation, database, configuration, advanced topics, and resources; refresh examples for table mapping, functions, projection, dialect behavior, and codegen workflows ([#222](https://github.com/Kronos-orm/Kronos-orm/pull/222))
- 💪 Improve release automation so formal releases publish Maven artifacts, build JVM jars, attach them to a GitHub Release, and generate release notes automatically ([#222](https://github.com/Kronos-orm/Kronos-orm/pull/222))
- 🐛 Fix compiler-plugin type-parameter handling for `SelectFrom10` through `SelectFrom16` query functions and add official compiler tests for query return types and projection behavior ([#222](https://github.com/Kronos-orm/Kronos-orm/pull/222))
- 🔧 Use the official Gradle distribution URL for all wrappers to avoid CI failures caused by mirror download timeouts ([#222](https://github.com/Kronos-orm/Kronos-orm/pull/222))

### 0.1.0

- ✨ Release `0.1.0` with core module, build configuration, and README version reference updates ([#204](https://github.com/Kronos-orm/Kronos-orm/pull/204), [#207](https://github.com/Kronos-orm/Kronos-orm/pull/207), [#208](https://github.com/Kronos-orm/Kronos-orm/pull/208))
- ✨ Add the K2 compiler plugin implementation, replace the old compiler plugin implementation, and publish the K2 plugin as the only main compiler plugin ([#204](https://github.com/Kronos-orm/Kronos-orm/pull/204))
- ✨ Add type-safe SQL AST and dialect renderers covering select, insert, update, delete, upsert, DDL, union, and function rendering ([#204](https://github.com/Kronos-orm/Kronos-orm/pull/204))
- ✨ Add transaction DSL support for isolation levels, timeout, savepoints, and nested transaction connection reuse; add ThreadLocal transaction connection sharing to the JDBC wrapper ([#204](https://github.com/Kronos-orm/Kronos-orm/pull/204))
- 💪 Improve cascade select, cross-module test infrastructure, codegen tests, core ORM/dialect function tests, and coverage CI ([#204](https://github.com/Kronos-orm/Kronos-orm/pull/204))
- 💪 Redesign the docs homepage and documentation UI with theme sync, collapsible sidebar, copy-as-markdown, footer, AI docs chapter, and module READMEs ([#204](https://github.com/Kronos-orm/Kronos-orm/pull/204))
- 🐛 Fix upsert `criteriaParams` injection, `.set {}` assignment, logic-delete existence checks, PostgreSQL `ANY(ARRAY[...])` type mismatches, and PostgreSQL concurrent index creation inside transactions ([#204](https://github.com/Kronos-orm/Kronos-orm/pull/204))
- 🔧 Update `__tableName` property documentation and plugin configuration, and adjust detekt suppressions ([#206](https://github.com/Kronos-orm/Kronos-orm/pull/206))

### 0.0.7

- 🔧 Upgrade Gradle to 9.4.1 and Kotlin to 2.3.0 ([#201](https://github.com/Kronos-orm/Kronos-orm/pull/201))
- 🐛 Fix PostgreSQL identity primary key to use BIGSERIAL for BIGINT columns ([#201](https://github.com/Kronos-orm/Kronos-orm/pull/201))
- 💪 Refactor table name and comment from functions to properties (`__tableName`, `__tableComment`) ([#198](https://github.com/Kronos-orm/Kronos-orm/pull/198))
- 🔧 Fix bump-version.sh sed syntax for Linux CI environments ([#197](https://github.com/Kronos-orm/Kronos-orm/pull/197))

### 0.0.6

- ✨ Update Kotlin version to `2.2.21`, add support for `kotlin.time.Instant` ([#191](https://github.com/Kronos-orm/Kronos-orm/pull/191))
- ✨ Add patch functionality to select clause ([#192](https://github.com/Kronos-orm/Kronos-orm/pull/192))
- ✨ Add `takeIf` condition support for conditional query handling ([#178](https://github.com/Kronos-orm/Kronos-orm/pull/178))
- 💪 Enhance upsert logic with null value handling and logic delete strategy ([#188](https://github.com/Kronos-orm/Kronos-orm/pull/188))
- 🐛 Fix criteria missing when join with on clause ([#194](https://github.com/Kronos-orm/Kronos-orm/pull/194))
- 🐛 Fix `java.sql.Date` conversion logic and add test case for `LocalDate` type parsing ([#185](https://github.com/Kronos-orm/Kronos-orm/pull/185))
- 🐛 Fix jdbc wrapper `getObject(position)` NPE ([#184](https://github.com/Kronos-orm/Kronos-orm/pull/184))
- 🐛 Handle empty default values in column definitions ([#175](https://github.com/Kronos-orm/Kronos-orm/pull/175))

### 0.0.5

- ✨ Add kClass attribute to DeleteClauseInfo and InsertClauseInfo ([#152](https://github.com/Kronos-orm/Kronos-orm/pull/152))
- 💪 Optimize query parameter processing, fix invalid parameter mapping ([#150](https://github.com/Kronos-orm/Kronos-orm/pull/150))

### 0.0.4

- ✨ Add default boolean value handling method `getDefaultBoolean` ([#147](https://github.com/Kronos-orm/Kronos-orm/pull/147))
- 💪 Modify cache implementation to use existing instance instead of creating new instance each time ([#145](https://github.com/Kronos-orm/Kronos-orm/pull/145))
- 🐛 Ensure table names are properly quoted in PostgreSQL SQL statements ([#142](https://github.com/Kronos-orm/Kronos-orm/pull/142))

### 0.0.3

- ✨ Add new CodeGen module for code generation ([#130](https://github.com/Kronos-orm/Kronos-orm/pull/130))
- ✨ Add DataGuardPlugin to prevent deletion, update, and truncation operations on tables
- ✨ Add LastInsertIdPlugin to support retrieving the last inserted ID
- ✨ Add task event hooks support with QueryEvent and ActionEvent ([#123](https://github.com/Kronos-orm/Kronos-orm/pull/123))
- ✨ Add cache and identity configuration ([#122](https://github.com/Kronos-orm/Kronos-orm/pull/122))
- ✨ Add named SQL parse cache ([#116](https://github.com/Kronos-orm/Kronos-orm/pull/116))
- 💪 Refactor jdbc wrapper ([#117](https://github.com/Kronos-orm/Kronos-orm/pull/117))
- 💪 Refactor LastInsertIdPlugin enable logic using plugin registration/unregistration ([#125](https://github.com/Kronos-orm/Kronos-orm/pull/125))
- 💪 Update logging DSL ([#137](https://github.com/Kronos-orm/Kronos-orm/pull/137))
- 🐛 Fix null value handling logic in InsertClause to adapt SpringData
- 🐛 Fix field index in coverage calculation ([#133](https://github.com/Kronos-orm/Kronos-orm/pull/133))
- 🔧 Remove KronosKClassMapperTransformer ([#131](https://github.com/Kronos-orm/Kronos-orm/pull/131))

### 0.0.2

- 🐛 Fix the problem that `@CreateTime`, `@Update` table-level annotation parameter `enable` is not effective when
  `false`.
  Fix global table create time, update time, logical delete field settings so that they only take effect when KPojo
  contains the field. ([#92](https://github.com/Kronos-orm/Kronos-orm/pull/92))
- 💪 Optimize instantiation performance by removing the use of `map` as an intermediate variable when
  converting ([#94](https://github.com/Kronos-orm/Kronos-orm/pull/92))
- 💪 Add default data source transaction creation function
  `fun transact(wrapper: KronosDataSourceWrapper? = null, block: () -> Any?)` ([#94](https://github.com/Kronos-orm/Kronos-orm/pull/95))
- 💪 Add cache support for insert statements, 20% performance improvement, see kronos-benchmark for detailed performance
  data ([#100](https://github.com/Kronos-orm/Kronos-orm/pull/100))
- ✨ Add `scale` property for `Field`, which is used to specify the scale of the decimal type, and refactor default mapping from kotlin type to Column type, change `java.math.BigDecimal` -> `decimal`(from `NUMERIC`), `kotlin.ByteArray` -> `BLOB`(from `BINARY`) ([#106](https://github.com/Kronos-orm/Kronos-orm/pull/106))

### 0.0.1

- The first version of Kronos was released, providing all the features described in the ORM documentation.
- Upgraded the minimum supported Kotlin version to `2.1.0`.

## Use Snapshot Versions

Snapshot versions provide early access to the next release for development and evaluation.

[![Maven Central Snapshots](https://img.shields.io/badge/Maven%20Central%20Snapshots-v{{ $.kronosSnapshotBadgeVersion() }}-blue?link=https%3A%2F%2Fcentral.sonatype.com%2Fservice%2Frest%2Frepository%2Fbrowse%2Fmaven-snapshots%2Fcom%2Fkotlinorm%2F)](https://central.sonatype.com/service/rest/repository/browse/maven-snapshots/com/kotlinorm/)

Add the snapshot repository to plugin and dependency resolution, then use the snapshot coordinate.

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

## Kotlin Compatibility

| Kronos version | Supported Kotlin version | Notes |
|----------------|--------------------------|-------|
| `0.5.0` | `2.5.0` | FIR query DSL (in development) |
| `0.4.0` | `2.4.21` | Kotlin Multiplatform: JVM, Android/JVM and Kotlin/Native |
| `0.3.1` | `2.4.0+` | H2 and DM8 dialects, JDBC connection and row mapping, and Kotlin `String` / cross-dialect SQL functions |
| `0.3.0` | `2.4.0+` | Android/JVM SQLite support; see the [Android SQLite guide](https://kotlinorm.com/#/documentation/en/database/android-sqlite) |
| `0.2.0` - `0.2.4` | `2.4.0+` | Kotlin 2.4.0 release line |
| `0.1.2` | `2.4.0+` | Fixes schema synchronization edge cases and expands cross-database integration coverage |
| `0.1.1` | `2.4.0+` | Adds projection docs and release automation improvements |
| `0.1.0` | `2.3.0+` | Stable release line based on Kotlin 2.3.0 |
| `0.0.7` | `2.3.0+` | Upgraded Gradle and Kotlin in the 0.0.7 release |
| `0.0.6` | `2.2.21+` | Added `kotlin.time.Instant` support |
| `0.0.2` - `0.0.5` | `2.2.0+` | Early development releases before the 2.2.21 upgrade |
| `0.0.1` | `2.1.0+` | Initial public release line |
