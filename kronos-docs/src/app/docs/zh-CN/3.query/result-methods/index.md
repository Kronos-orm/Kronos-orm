{% import "../../../macros/macros-zh-CN.njk" as $ %}
{{ NgDocActions.demo("AnimateLogoComponent", {container: false}) }}

## 查询结果方法

`select` 和 `join` 查询使用同一组终端方法。根据需要接收的结果形态选择方法。

投影字段和 alias 见 {{ $.keyword("query/projection", ["投影"]) }}。命名分页结果见 {{ $.keyword("query/sorting-pagination-aggregation", ["排序、分页与聚合"]) }}。

## {{ $.title("toMapList") }} 返回 Map 列表

需要把每行作为 `Map<String, Any?>` 接收时，使用 `toMapList()`；它等价于 `toList<Map<String, Any?>>()`。

```kotlin group="toMapList" name="kotlin" icon="kotlin"
val rows: List<Map<String, Any?>> = User()
    .select { [it.id, it.name] }
    .where { it.age >= 18 }
    .toMapList()
```

```sql group="toMapList" name="Mysql" icon="mysql"
SELECT `id`, `name`
FROM `user`
WHERE `user`.`age` >= :ageMin
```

返回结果是 Map 列表。

```kotlin group="toMapList result" name="kotlin" icon="kotlin"
listOf(
    mapOf("id" to 1, "name" to "Ada"),
    mapOf("id" to 2, "name" to "Grace")
)
```

## {{ $.title("toList") }} 返回类型列表

当查询列可以映射到目标类型时，使用 `toList()`。

```kotlin group="toList" name="kotlin" icon="kotlin"
val users: List<User> = User()
    .select()
    .where { it.age >= 18 }
    .toList()
```

```sql group="toList" name="Mysql" icon="mysql"
SELECT `id`, `name`, `age`
FROM `user`
WHERE `user`.`age` >= :ageMin
```

查询单列或自定义行类型时，显式传入泛型。

```kotlin group="toList generic" name="kotlin" icon="kotlin"
val ids: List<Int> = User()
    .select { it.id }
    .toList<Int>()

val rows: List<UserSummary> = User()
    .select { [it.id, it.name] }
    .toList<UserSummary>()
```

生成投影也可以直接作为返回类型使用。

```kotlin group="toList projection 1" name="kotlin" icon="kotlin"
val rows = User()
    .select { [it.id, length(it.name).alias("nameLength")] }
    .toList()

val firstLength = rows.first().nameLength
```

上面的无参调用返回编译器生成的投影类型。使用 `select { UserDTO(it.id, it.name) }.toList()` 时，结果类型推断为 `List<UserDTO>`。对实现了 `KPojo` 的 DTO，也可以使用 `select<User, UserSummary> { ... }`。

```kotlin group="toList projection 2" name="dto" icon="kotlin"
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.select

data class UserSummary(
    var id: Int? = null,
    var nameLength: Int? = null
) : KPojo

val summaries: List<UserSummary> = User()
    .select<User, UserSummary> {
        [it.id, length(it.name).alias("nameLength")]
    }
    .toList()
```

投影 alias 规则和生成结果形态见 {{ $.keyword("query/projection", ["投影"]) }}。

## {{ $.title("toMap") }} 返回一条 Map

期望返回一行 Map 时，使用 `toMap()`，也可以写成 `first<Map<String, Any?>>()`。Kronos 会为查询加上 `LIMIT 1`。

```kotlin group="toMap" name="kotlin" icon="kotlin"
val row: Map<String, Any?> = User()
    .select { [it.id, it.name] }
    .where { it.id == 1 }
    .toMap()
```

```sql group="toMap" name="Mysql" icon="mysql"
SELECT `id`, `name`
FROM `user`
WHERE `user`.`id` = :id
LIMIT 1
```

`toMap()` 返回第一行 Map。

```kotlin group="toMap result" name="kotlin" icon="kotlin"
mapOf("id" to 1, "name" to "Ada")
```

## {{ $.title("toMapOrNull") }} 返回可空 Map

查询结果为空也属于预期情况时，使用 `toMapOrNull()`，也可以写成 `firstOrNull<Map<String, Any?>>()` 或 `first<Map<String, Any?>?>()`。一般情况下，`firstOrNull<T>()` 等价于 `first<T?>()`。

```kotlin group="toMapOrNull" name="kotlin" icon="kotlin"
val row: Map<String, Any?>? = User()
    .select { [it.id, it.name] }
    .where { it.id == 404 }
    .toMapOrNull()
```

```kotlin group="toMapOrNull result" name="kotlin" icon="kotlin"
null
```

## {{ $.title("first") }} 返回一条类型结果

期望返回一行并映射到目标类型时，使用 `first()`。Kronos 会为查询加上 `LIMIT 1`。

```kotlin group="first" name="kotlin" icon="kotlin"
val user: User = User()
    .select()
    .where { it.id == 1 }
    .first()
```

```sql group="first" name="Mysql" icon="mysql"
SELECT `id`, `name`, `age`
FROM `user`
WHERE `user`.`id` = :id
LIMIT 1
```

查询单列或自定义行类型时，显式传入泛型。

```kotlin group="first generic" name="kotlin" icon="kotlin"
val name: String = User()
    .select { it.name }
    .where { it.id == 1 }
    .first<String>()
```

生成投影也可以用于单行结果方法。

```kotlin group="first projection" name="kotlin" icon="kotlin"
val row = User()
    .select { [it.id, it.name.alias("username")] }
    .where { it.id == 1 }
    .first()

val username = row.username
```

生成行可以像一个小结果对象一样使用，属性来自选中的字段和 alias。

## {{ $.title("firstOrNull") }} 返回可空类型结果

查询结果为空时需要返回 `null`，使用 `firstOrNull()`。

```kotlin group="firstOrNull" name="kotlin" icon="kotlin"
val user: User? = User()
    .select()
    .where { it.id == 404 }
    .firstOrNull()
```

```kotlin group="firstOrNull result" name="kotlin" icon="kotlin"
null
```

```kotlin group="DSL row mapper" name="kotlin" icon="kotlin"
data class UserRow(
    val id: Int?,
    val displayName: String?
)

val query = User()
    .select { [it.id, it.name.alias("displayName")] }
    .where { it.age >= 18 }

val users: List<UserRow> = query.toList<UserRow> { row ->
    UserRow(
        id = row.get<Int?>(1),
        displayName = row.get<String?>("displayName")
    )
}

val first: UserRow = query.first<UserRow> { row ->
    UserRow(row.get<Int?>("id"), row.get<String?>("displayName"))
}

val missing: UserRow? = query.firstOrNull<UserRow> { row ->
    UserRow(row.get<Int?>("id"), row.get<String?>("displayName"))
}
```

`row.get<T>("label")` 按列名或 alias 读取，`row.get<T>(field)` 使用 `Field` 的投影输出名，名称为空时回退到数据库列名，`row.get<T>(position)` 按 JDBC 列位置读取，位置从 `1` 开始；值按目标 `KType` 经过当前结果映射和 `ValueCodec` 转换。`rowNumber` 从 `0` 开始，`row` 在映射回调执行期间有效。`KronosJdbcWrapper` 支持该行映射能力。

## 在 join 后使用结果方法

Join 查询使用和 `select` 相同的结果方法。

```kotlin group="Join result" name="kotlin" icon="kotlin"
val rows: List<UserOrderRow> = User().join(Order()) { user, order ->
    leftJoin { user.id == order.userId }
        .select { [user.id, user.name, order.status] }
}.toList<UserOrderRow>()
```

```sql group="Join result" name="Mysql" icon="mysql"
SELECT `user`.`id`, `user`.`name`, `order`.`status`
FROM `user`
LEFT JOIN `order`
ON `user`.`id` = `order`.`user_id`
```

## 在分页后使用结果方法

`page(pageIndex, pageSize).toList()` 直接返回当前页记录。需要总数时，在 `page(...)` 后调用 `withTotal()`，得到包含命名元数据的 `PageResult<T>`。

```kotlin group="Page query" name="kotlin" icon="kotlin"
val mapPage: PageResult<Map<String, Any?>> = User()
    .select { [it.id, it.name] }
    .page(1, 20)
    .withTotal()
    .toMapList()

val typedPage: PageResult<User> = User()
    .select()
    .page(1, 20)
    .withTotal()
    .toList()

val users = typedPage.records
val total = typedPage.total
```

游标执行返回 `CursorResult<T>`，包含 `hasNext`、`nextCursor` 和 `records`。

```kotlin group="Cursor query" name="kotlin" icon="kotlin"
val cursorPage: CursorResult<User> = User()
    .select()
    .orderBy { it.id.asc() }
    .cursor(pageSize = 20)
    .toList()
```

## 使用指定数据源

当本次查询需要使用指定数据源时，把 `KronosDataSourceWrapper` 传给任意终端方法。

```kotlin group="Wrapper" name="kotlin" icon="kotlin"
val customWrapper = CustomWrapper()

val users: List<User> = User()
    .select()
    .where { it.age >= 18 }
    .toList(customWrapper)
```

Wrapper 配置见 {{ $.keyword("database/datasource-wrapper", ["Kronos Data Source Wrapper"]) }}。

## 查找首个匹配行

`take(n)` 和 `skip(n)` 只构造查询。`find { ... }` 在查询末尾按投影字段过滤并执行，返回首行或 `null`。在 `select` 里给单列查询的 `firstOrNull()` 或 `find { ... }` 加上别名，外层查询执行时才读取该值。

导入 `com.kotlinorm.orm.select.find`。在下面的查询中，`find` 的参数只能访问投影中的 `id` 和 `name`。

```kotlin
val user = User().select { [it.id, it.name] }.find { it.id == 42 }
val name = user?.name
```
