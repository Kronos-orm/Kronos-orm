{% import "../../../macros/macros-en.njk" as $ %}
{{ NgDocActions.demo("AnimateLogoComponent", {container: false}) }}

## Use Built-In Functions

Import the function and call it directly in a query block. Calls require a compatible query DSL receiver. To avoid a naming conflict, use `import com.kotlinorm.functions.bundled.exts.MathFunctions.abs as sqlAbs` and call `sqlAbs(it.score)`.

Use scalar functions in projections and filters. Filter rows with `where` and groups with `having { count() > 1 }`. The compiler rejects same-level `sum(count())`, `count(count())` and bare `rowNumber()`. To sum group sizes, alias the count and sum it in an outer query. To keep each group as a separate row, use `sum(count()).over { }`.

On continuous chains that build or execute a query, the compiler also flags missing grouping keys and DISTINCT ordering issues. Check the rendered SQL for dynamic queries and chains split across variables.

| Family | Import from an object under `com.kotlinorm.functions.bundled.exts` | Example |
|---|---|---|
| Math and strings | `MathFunctions`, `StringFunctions` | `abs(it.score)`, `upper(it.name)` |
| Aggregates | `PolymerizationFunctions` | `sum(it.amount)`, `count()` |
| Windows | `WindowFunctions` | `rowNumber().over { orderBy(it.id) }` |
| PostgreSQL arrays | `PostgresFunctions` | `it.id == any(ids)` |

When both projections are known, the compiler checks column counts and obvious numeric, text and boolean mismatches by position in `union` and `unionAll`. A scalar subquery in a condition should select one column and return at most one row through aggregation or a row limit.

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

Function expressions in `select { ... }` should usually use `.alias("name")`. The alias becomes the `toMapList()` map key, the generated projection property name, and a field that same-layer `orderBy` can read. See {{ $.keyword("query/projection", ["Projection"]) }} for result shapes.

```kotlin group="Function entry 2" name="consume result" icon="kotlin"
val first = rows.first()
val nameLength: Int? = first.nameLength
val absoluteScore: Number? = first.absoluteScore
```

Function SQL is rendered by the active database dialect. The complete built-in dialect list is covered in {{ $.keyword("database/dialect-support", ["Dialect Support"]) }}.

## Function modifiers

In `select`, apply each modifier at most once in the order shown. Put `alias` last. Brackets mark optional calls.

| Function | Allowed sequence |
|---|---|
| Scalar functions | None |
| Ordinary aggregates such as `count`, `sum`, `avgDouble`, `min` and `max` | [`filter`] → [`over`] |
| `groupConcat` | [`orderBy` / `orderByDesc`] → [`filter`] |
| `percentileCont` | `withinGroup` → [`filter`] |
| `rowNumber` | `over` |

Inside aggregates and windows, `orderBy` defaults to ascending order and `orderByDesc` to descending order. An explicit `asc()` or `desc()` overrides that default for one field.

`filter` restricts rows for one aggregate. Use `orderBy` or `orderByDesc` to sort concatenated values. `withinGroup` supplies the percentile sort key. Ordering inside `over` controls the window. The compiler rejects duplicates, reversed order, missing required modifiers and unsupported combinations such as `count().withinGroup(it.id)`.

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

The dialect is resolved at rendering time. MySQL, Oracle and SQL Server reject `filter`. MySQL, SQLite and SQL Server reject this ordered-set form of `percentileCont`. Aggregate ordering requires a SQLite version that supports it.

## Aggregate Functions

Aggregate functions can be used with `groupBy` and `having`. Alias aggregate expressions when they are returned as selected columns.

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

| Function | Kotlin entry | Common use |
|----------|--------------|------------|
| `count` | `count()`, `count(x)` | COUNT(*) counts rows. COUNT(x) skips nulls. |
| `sum` | `sum(x)` | Sum numeric values. |
| `avgDouble` | `avgDouble(x)` | Double? |
| `avg` | `avg(x)` (JVM, BigDecimal?) | Average value. |
| `max` | `max(x)` | Maximum value. |
| `min` | `min(x)` | Minimum value. |
| `groupConcat` | `groupConcat(x)` | Concatenate grouped values; SQL rendering is dialect-specific. |

Use `groupConcat` for grouped display values when their sequence is not part of the result contract. Do not rely on a cross-database result order; Oracle and DM8 order the supported simple form by the aggregated expression in ascending order.

## Math Functions And Operators

Use Kotlin operators for addition, subtraction, multiplication, division, and modulo. Call other math functions by name.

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

| Function | Kotlin entry |
|----------|--------------|
| Addition | `it.score + 1` or `add(...)` |
| Subtraction | `it.score - 1` or `sub(...)` |
| Multiplication | `it.score * 2` or `mul(...)` |
| Division | `it.score / 2` or `div(...)` |
| Modulo | `it.score % 2` or `mod(x, y)` |
| Absolute value | `abs(x)` |
| Binary representation | `bin(x)` (MySQL) |
| Ceiling | `ceil(x)` |
| Exponent | `exp(x)` |
| Floor | `floor(x)` |
| Greatest value | `greatest(x, y, ...)` |
| Least value | `least(x, y, ...)` |
| Natural logarithm | `ln(x)` |
| Logarithm | `log(value, base)` |
| Pi | `pi()` |
| Random value | `rand()` |
| Round | `round(x, scale)` |
| Sign | `sign(x)` |
| Square root | `sqrt(x)` |
| Truncate | `trunc(x, scale)` |

`log(value, base)` keeps the value-first Kotlin call shape across the supported dialects. `bin(x)` is available for MySQL expressions.

## String Functions

String functions can be selected as result fields or used in conditions.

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

| Function | Kotlin entry |
|----------|--------------|
| Length | `length(x)` |
| Uppercase | `upper(x)` |
| Lowercase | `lower(x)` |
| Substring | `substr(x, start, length)` |
| Replace | `replace(x, old, new)` |
| Left substring | `left(x, length)` |
| Right substring | `right(x, length)` |
| Repeat | `repeat(x, times)` |
| Reverse | `reverse(x)` |
| Trim | `trim(x)` |
| Left trim | `ltrim(x)` |
| Right trim | `rtrim(x)` |
| Concatenate | `concat(x, y, ...)` |
| Join with separator | `join(separator, x, y, ...)` |

`join(separator, x, y, ...)` joins the provided values and skips null arguments. H2 applications that need reverse text can expose a custom database function; the built-in H2 dialect reports `reverse` as unavailable.

## Function Availability

| API | Supported use |
|-----|---------------|
| `log(value, base)`, `trunc(x, scale)`, `right(x, length)` | The same Kotlin call works across MySQL, PostgreSQL, SQLite, H2, SQL Server, Oracle, and DM8. |
| `join(separator, x, y, ...)` | Joins present values across the seven built-in dialects. |
| `groupConcat(x)` | Available across the seven built-in dialects. Do not depend on one result order across dialects; Oracle and DM8 order the supported simple form by the aggregated expression in ascending order. |
| `bin(x)` | MySQL only. |
| `repeat(x, 0)` | Oracle and DM8 return `NULL`; other dialects use their native database semantics. |
| `reverse(x)` | The built-in H2 dialect does not support it. For other databases, use it only when the target database supports `REVERSE`. |
| `any(...)`, `all(...)` | PostgreSQL array comparisons. |

### Native Kotlin case calls in conditions

For a source `String` field in a condition, the no-argument Kotlin calls `lowercase()` and `uppercase()` use the same SQL `LOWER` and `UPPER` expressions as `lower(...)` and `upper(...)`.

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

`contains` keeps its escaped `%value%` matching behavior, while `like` accepts the pattern you provide.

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

The captured `name.lowercase()` value is evaluated by Kotlin and bound as a parameter.

### Native Kotlin String receiver calls

Non-null source `String` fields can also use these Kotlin calls directly in `select` projections, conditions, and `KSelectable.insert` mappings:

| Kotlin call | SQL expression |
|-------------|----------------|
| `field.length`, `field.count()` | text length |
| `field.replace(old, new)` | replace every exact occurrence |
| `field.substring(start)`, `field.substring(start, end)`, `field.subSequence(start, end)` | substring |
| `field.take(count)`, `field.takeLast(count)` | left or right substring |

`field.count()` measures string length. A standalone `count()` counts rows. `substring` keeps Kotlin indexing: `start` is zero-based and `end` is exclusive.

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

Use the normal two-argument `replace` form, or `ignoreCase = false`. The case-insensitive `ignoreCase = true` form is not a native SQL receiver call. Captured arguments such as `old` and `new` are evaluated by Kotlin and bound as parameters.

Source fields and normal variables use their direct form. When a KPojo property's actual value is required, end that property chain with `.value`, for example `probe.userName.value`.

See {{ $.keyword("query/conditions", ["Conditions"]) }} for condition matching rules.

## Use Window Functions

Kronos currently exposes `rowNumber()` for window queries. Import `com.kotlinorm.functions.bundled.exts.WindowFunctions.rowNumber` before using it and include a `orderBy(...)` or `orderByDesc(...)` clause in `over { ... }`.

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

Window aliases can be sorted in the same query. When a predicate needs a window alias, select it first and use `qualify` to apply the predicate through a derived query; see {{ $.keyword("query/subqueries", ["Subqueries"]) }}.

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

## PostgreSQL Array Helpers

Use `any(...)` and `all(...)` for PostgreSQL array comparisons. Import the helpers before using them.

These functions render PostgreSQL array comparison expressions.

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

The condition renders PostgreSQL `ANY (...)` and `ALL (...)` array predicates.

## Custom Functions

Use custom function extensions for project-specific or dialect-specific functions. See {{ $.keyword("advanced/custom-functions", ["Custom Functions"]) }}.
