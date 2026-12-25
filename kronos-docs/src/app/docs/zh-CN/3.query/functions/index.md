{% import "../../../macros/macros-zh-CN.njk" as $ %}
{{ NgDocActions.demo("AnimateLogoComponent", {container: false}) }}

## 使用内置函数

导入函数后，在查询 DSL 中直接调用。函数依赖当前查询 DSL 的接收者。遇到同名函数时，可以使用 Kotlin 导入别名，例如 `import com.kotlinorm.functions.bundled.exts.MathFunctions.abs as sqlAbs`，再调用 `sqlAbs(it.score)`。

标量函数可以用于投影和过滤。把分组前的条件放在 `where`，把 `count() > 1` 这样的聚合条件放在 `having`。编译器会拒绝同层的 `sum(count())`、`count(count())` 和缺少 `over` 的 `rowNumber()`。要汇总各组的行数，可以先给计数起别名，再用外层查询求和。要保留每组一行，可以使用 `sum(count()).over { }`。

对于直接构建或执行的连续查询链，编译器还会提示分组遗漏和 DISTINCT 排序列问题。拆成变量或动态拼接时，无法静态判断的部分仍需核对生成的 SQL。

| 函数类别 | 从 `com.kotlinorm.functions.bundled.exts` 下的对象导入 | 示例 |
|---|---|---|
| 数学和字符串 | `MathFunctions`、`StringFunctions` | `abs(it.score)`、`upper(it.name)` |
| 聚合 | `PolymerizationFunctions` | `sum(it.amount)`、`count()` |
| 窗口 | `WindowFunctions` | `rowNumber().over { orderBy(it.id) }` |
| PostgreSQL 数组 | `PostgresFunctions` | `it.id == any(ids)` |

`union` 和 `unionAll` 两侧的投影都可推断时，编译器会检查列数，并按位置检查明显不兼容的数字、文本和布尔类型。条件中的标量子查询应只选一列，并用聚合或行数限制保证最多返回一行。

```kotlin group="Function entry 1" name="kotlin" icon="kotlin"
import com.kotlinorm.functions.bundled.exts.MathFunctions.abs
import com.kotlinorm.functions.bundled.exts.StringFunctions.length
import com.kotlinorm.functions.bundled.exts.PolymerizationFunctions.count
import com.kotlinorm.functions.bundled.exts.PolymerizationFunctions.sum

val rows = User()
    .select {
        [
            it.id,
            length(it.name).alias("nameLength"),
            abs(it.score).alias("absoluteScore")
        ]
    }
    .where { length(it.name) > 3 && abs(it.score) > 10 }
    .orderByDesc { it.nameLength }
    .toList()
```

```sql group="Function entry 1" name="MySQL" icon="mysql"
SELECT `id`,
       LENGTH(`name`) AS `nameLength`,
       ABS(`score`) AS `absoluteScore`
FROM `user`
WHERE LENGTH(`name`) > :nameLength
  AND ABS(`score`) > :absoluteScore
ORDER BY `nameLength` DESC
```

函数表达式出现在 `select { ... }` 中时，通常要使用 `.alias("name")`。alias 会成为 `toMapList()` 的 Map key、生成投影的属性名，也可以被同层 `orderBy` 读取。投影结果形态见 {{ $.keyword("query/projection", ["投影"]) }}。

```kotlin group="Function entry 2" name="consume result" icon="kotlin"
val first = rows.first()
val nameLength: Int? = first.nameLength
val absoluteScore: Number? = first.absoluteScore
```

函数 SQL 由当前数据库方言渲染。完整内置方言列表见 {{ $.keyword("database/dialect-support", ["方言支持"]) }}。

## 函数修饰符

在 `select` 中按表中顺序组合，每个修饰符最多使用一次，最后再加 `alias`。方括号表示可选。

| 函数 | 允许的调用顺序 |
|---|---|
| 标量函数 | 不接受修饰符 |
| `count`、`sum`、`avgDouble`、`min`、`max` 等普通聚合 | [`filter`] → [`over`] |
| `groupConcat` | [`orderBy` / `orderByDesc`] → [`filter`] |
| `percentileCont` | `withinGroup` → [`filter`] |
| `rowNumber` | `over` |

聚合和窗口内，`orderBy` 默认升序，`orderByDesc` 默认降序。单个字段显式指定的 `asc()` 或 `desc()` 优先。

`filter` 只筛选当前聚合的输入行。`orderBy` 或 `orderByDesc` 排列拼接值，`withinGroup` 指定计算分位数的排序列，`over` 内的排序决定窗口顺序。编译器会拒绝重复、逆序、缺少必需修饰符或函数不支持的组合，例如 `count().withinGroup(it.id)`。

```kotlin
import com.kotlinorm.functions.bundled.exts.PolymerizationFunctions.count
import com.kotlinorm.functions.bundled.exts.PolymerizationFunctions.groupConcat
import com.kotlinorm.functions.bundled.exts.OrderedSetFunctions.percentileCont

User().select {
    count().filter { it.age == 18 }.over { orderBy(it.id) }.alias("runningCount")
}
User().select {
    groupConcat(it.username).orderByDesc(it.id).alias("names")
}
User().select {
    percentileCont(0.5).withinGroup(it.age).alias("medianAge")
}
```

数据库方言在渲染时确定。MySQL、Oracle 和 SQL Server 拒绝 `filter`，MySQL、SQLite 和 SQL Server 拒绝此处的有序集 `percentileCont`。使用 SQLite 聚合排序需要数据库版本支持。

## 聚合函数

聚合函数可以和 `groupBy`、`having` 一起使用。聚合表达式作为返回列时，也要设置 alias。

```kotlin group="Aggregate functions" name="kotlin" icon="kotlin"
val rows = Order()
    .select {
        [
            it.userId,
            count(it.id).alias("orderCount"),
            sum(it.amount).alias("totalAmount")
        ]
    }
    .groupBy { it.userId }
    .having { count(it.id) > 1 }
    .toList()
```

```sql group="Aggregate functions" name="MySQL" icon="mysql"
SELECT `user_id` AS `userId`,
       COUNT(`id`) AS `orderCount`,
       SUM(`amount`) AS `totalAmount`
FROM `order`
GROUP BY `user_id`
HAVING COUNT(`id`) > :orderCount
```

```kotlin group="Aggregate functions" name="consume result" icon="kotlin"
val first = rows.first()
val userId: Int? = first.userId
val orderCount: Long? = first.orderCount
val totalAmount: java.math.BigDecimal? = first.totalAmount
```

| 函数 | Kotlin 入口 | 常见用途 |
|------|-------------|----------|
| `count` | `count()`, `count(x)` | 前者生成 COUNT(*)，后者只统计非空值。 |
| `sum` | `sum(x)` | 数值求和。 |
| `avgDouble` | `avgDouble(x)` | Double? |
| `avg` | `avg(x)` (JVM, BigDecimal?) | 平均值。 |
| `max` | `max(x)` | 最大值。 |
| `min` | `min(x)` | 最小值。 |
| `groupConcat` | `groupConcat(x)` | 分组后拼接值，具体 SQL 按方言渲染。 |

`groupConcat` 适合生成分组展示值，结果顺序不应作为跨数据库契约；Oracle 和 DM8 的受支持简单形式会按聚合表达式升序排列。

## 数学函数和运算符

加、减、乘、除和取模优先使用 Kotlin 运算符。其他数学函数直接使用函数名。

```kotlin group="Math functions" name="kotlin" icon="kotlin"
val rows = User()
    .select {
        [
            it.id,
            (it.score + 10).alias("scorePlus"),
            (it.score % 2).alias("scoreMod"),
            ceil(it.score).alias("scoreCeil"),
            trunc(it.score, 2).alias("scoreTrunc")
        ]
    }
    .toList()
```

```sql group="Math functions" name="MySQL" icon="mysql"
SELECT `id`,
       (`score` + 10) AS `scorePlus`,
       MOD(`score`, 2) AS `scoreMod`,
       CEIL(`score`) AS `scoreCeil`,
       TRUNCATE(`score`, 2) AS `scoreTrunc`
FROM `user`
```

| 函数 | Kotlin 入口 |
|------|-------------|
| 加法 | `it.score + 1` 或 `add(...)` |
| 减法 | `it.score - 1` 或 `sub(...)` |
| 乘法 | `it.score * 2` 或 `mul(...)` |
| 除法 | `it.score / 2` 或 `div(...)` |
| 取模 | `it.score % 2` 或 `mod(x, y)` |
| 绝对值 | `abs(x)` |
| 二进制表示 | `bin(x)`（MySQL） |
| 向上取整 | `ceil(x)` |
| 指数 | `exp(x)` |
| 向下取整 | `floor(x)` |
| 多值最大 | `greatest(x, y, ...)` |
| 多值最小 | `least(x, y, ...)` |
| 自然对数 | `ln(x)` |
| 指定底数对数 | `log(value, base)` |
| 圆周率 | `pi()` |
| 随机数 | `rand()` |
| 四舍五入 | `round(x, scale)` |
| 符号 | `sign(x)` |
| 平方根 | `sqrt(x)` |
| 截断 | `trunc(x, scale)` |

`log(value, base)` 在已支持方言中保持 value 在前、base 在后的 Kotlin 调用顺序。`bin(x)` 用于 MySQL 表达式。

## 字符串函数

字符串函数可以用于返回列，也可以用于条件。

```kotlin group="String functions" name="kotlin" icon="kotlin"
val users = User()
    .select {
        [
            it.id,
            upper(it.name).alias("upperName"),
            concat(it.name, "-", it.status).alias("displayName")
        ]
    }
    .where { length(it.name) > 3 }
    .toList()
```

```sql group="String functions" name="MySQL" icon="mysql"
SELECT `id`,
       UPPER(`name`) AS `upperName`,
       CONCAT(`name`, '-', `status`) AS `displayName`
FROM `user`
WHERE LENGTH(`name`) > :nameLength
```

| 函数 | Kotlin 入口 |
|------|-------------|
| 长度 | `length(x)` |
| 大写 | `upper(x)` |
| 小写 | `lower(x)` |
| 截取 | `substr(x, start, length)` |
| 替换 | `replace(x, old, new)` |
| 左截取 | `left(x, length)` |
| 右截取 | `right(x, length)` |
| 重复 | `repeat(x, times)` |
| 反转 | `reverse(x)` |
| 去除两端空白 | `trim(x)` |
| 去除左侧空白 | `ltrim(x)` |
| 去除右侧空白 | `rtrim(x)` |
| 拼接 | `concat(x, y, ...)` |
| 使用分隔符拼接 | `join(separator, x, y, ...)` |

`join(separator, x, y, ...)` 会拼接传入值并跳过 `null` 参数。H2 应用需要文本反转时，可以注册自定义数据库函数；内置 H2 方言会明确提示 `reverse` 不可用。

## 函数可用范围

| API | 可用范围 |
|-----|----------|
| `log(value, base)`、`trunc(x, scale)`、`right(x, length)` | MySQL、PostgreSQL、SQLite、H2、SQL Server、Oracle 和 DM8 使用相同的 Kotlin 调用方式。 |
| `join(separator, x, y, ...)` | 七种内置方言都会拼接存在的值。 |
| `groupConcat(x)` | 七种内置方言均可使用，但不要依赖统一结果顺序；Oracle 和 DM8 的受支持简单形式会按聚合表达式升序排列。 |
| `bin(x)` | 仅 MySQL。 |
| `repeat(x, 0)` | Oracle 和 DM8 返回 `NULL`；其他方言使用各自数据库的原生语义。 |
| `reverse(x)` | 内置 H2 方言不支持。其他数据库仅在目标数据库支持 `REVERSE` 时使用。 |
| `any(...)`、`all(...)` | PostgreSQL 数组比较。 |

### 条件中的 Kotlin 原生大小写调用

在条件中，source `String` 字段的无参 Kotlin `lowercase()` 和 `uppercase()` 与 `lower(...)`、`upper(...)` 一样生成 SQL `LOWER` 和 `UPPER`。

```kotlin group="Native string case equality" name="kotlin" icon="kotlin"
val name = "Ada"

val users = User()
    .select()
    .where { it.userName?.lowercase() == name.lowercase() }
    .toList()
```

```sql group="Native string case equality" name="MySQL" icon="mysql"
SELECT `id`, `user_name` AS `userName`
FROM `user`
WHERE LOWER(`user_name`) = :userName
```

`contains` 保持自动转义并添加 `%value%` 的匹配语义；`like` 则直接使用调用方提供的模式。

```kotlin group="Native string case match" name="kotlin" icon="kotlin"
val name = "Ada"

val users = User()
    .select()
    .where {
        it.userName?.lowercase().contains(name.lowercase()) ||
            it.userName?.uppercase() like "ADA%"
    }
    .toList()
```

```sql group="Native string case match" name="MySQL" icon="mysql"
SELECT `id`, `user_name` AS `userName`
FROM `user`
WHERE LOWER(`user_name`) LIKE :userName ESCAPE '\\'
   OR UPPER(`user_name`) LIKE :userName@1
```

捕获变量 `name.lowercase()` 由 Kotlin 先求值，再作为参数绑定。

### Kotlin 原生 String 接收者调用

非空 source `String` 字段还可以直接在 `select` 投影、条件和 `KSelectable.insert` 映射中使用这些 Kotlin 调用：

| Kotlin 调用 | SQL 表达式 |
|-------------|------------|
| `field.length`、`field.count()` | 文本长度 |
| `field.replace(old, new)` | 替换全部精确匹配内容 |
| `field.substring(start)`、`field.substring(start, end)`、`field.subSequence(start, end)` | 截取文本 |
| `field.take(count)`、`field.takeLast(count)` | 左侧或右侧截取 |

`field.count()` 计算字符串长度，`count()` 统计行数。`substring` 保留 Kotlin 下标规则：`start` 从零开始，`end` 为排他位置。

```kotlin group="Native string receiver functions" name="kotlin" icon="kotlin"
val rows = User()
    .select {
        [
            it.name.length.alias("nameLength"),
            it.name.replace("-", " ").alias("displayName"),
            it.name.substring(0, 8).alias("prefix"),
            it.name.takeLast(4).alias("suffix")
        ]
    }
    .where { it.name.take(3) == "VIP" }
    .toList()
```

使用普通的双参数 `replace`，或者显式传入 `ignoreCase = false`。`ignoreCase = true` 的忽略大小写形式不属于原生 SQL 接收者调用。`old`、`new` 等捕获参数先由 Kotlin 求值，再作为参数绑定。

source 字段和普通变量直接使用即可。需要读取 KPojo 属性实际值时，将 `.value` 放在该属性链的末端，例如 `probe.userName.value`。

条件匹配规则见 {{ $.keyword("query/conditions", ["条件"]) }}。

## 使用窗口函数

Kronos 当前提供 `rowNumber()` 作为窗口函数入口。需要导入 `com.kotlinorm.functions.bundled.exts.WindowFunctions.rowNumber`，并在 `over { ... }` 中提供 `orderBy(...)` 或 `orderByDesc(...)`。

```kotlin group="Window function 1" name="kotlin" icon="kotlin"
import com.kotlinorm.functions.bundled.exts.WindowFunctions.rowNumber

val ranked = Order()
    .select {
        [
            it.id,
            it.userId,
            it.status,
            rowNumber()
                .over {
                    partitionBy(it.userId)
                    orderByDesc(it.status)
                }
                .alias("rn")
        ]
    }

val rows = ranked
    .orderBy { it.rn.asc() }
    .toList()
```

```sql group="Window function 1" name="MySQL" icon="mysql"
SELECT `id`,
       `user_id` AS `userId`,
       `status`,
       ROW_NUMBER() OVER (PARTITION BY `user_id` ORDER BY `status` DESC) AS rn
FROM `order`
ORDER BY `rn` ASC
```

窗口函数 alias 可以在同一层用于排序。谓词需要读取窗口 alias 时，先选出窗口结果，再用 `qualify` 通过派生查询进行筛选；示例见 {{ $.keyword("query/subqueries", ["子查询"]) }}。

```kotlin group="Window function 2" name="consume result" icon="kotlin"
val first = rows.first()
val rowNumber: Int? = first.rn
```

```kotlin group="Window function 2" name="filter alias" icon="kotlin"
import com.kotlinorm.orm.select.qualify

val firstPerUser = ranked
    .qualify { it.rn == 1 }
    .toList()
```

```sql group="Window function 2" name="filter sql" icon="mysql"
SELECT `q`.`id`, `q`.`userId`, `q`.`status`, `q`.`rn`
FROM (
    SELECT `id`,
           `user_id` AS `userId`,
           `status`,
           ROW_NUMBER() OVER (PARTITION BY `user_id` ORDER BY `status` DESC) AS rn
    FROM `order`
) AS `q`
WHERE `q`.`rn` = :rn
```

## PostgreSQL 数组辅助函数

PostgreSQL 数组比较使用 `any(...)` 和 `all(...)`。使用前导入对应函数。

这些函数会渲染 PostgreSQL 数组比较表达式。

```kotlin group="PostgreSQL functions" name="kotlin" icon="kotlin"
import com.kotlinorm.functions.bundled.exts.PostgresFunctions.all
import com.kotlinorm.functions.bundled.exts.PostgresFunctions.any

val acceptedIds = intArrayOf(1, 2, 3)
val blockedIds = intArrayOf(8, 9)

val rows = User()
    .select()
    .where {
        it.id == any(acceptedIds) &&
            it.id != all(blockedIds)
    }
    .toList()
```

该条件会生成 PostgreSQL `ANY (...)` 和 `ALL (...)` 数组谓词。

## 自定义函数

需要项目内函数或方言专用函数时，可以使用自定义函数扩展。写法见 {{ $.keyword("advanced/custom-functions", ["自定义函数"]) }}。
