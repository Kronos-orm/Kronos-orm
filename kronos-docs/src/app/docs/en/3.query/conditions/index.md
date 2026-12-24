{% import "../../../macros/macros-en.njk" as $ %}

## Conditions for {{ $.title("where") }}, {{ $.title("having") }}, and {{ $.title("on") }}

Use the condition DSL in `where`, `having` and join predicates such as `leftJoin { user.id == order.userId }`. The join predicate becomes the SQL `ON` clause.

```kotlin group="Condition entry" name="kotlin" icon="kotlin"
val users = User()
    .select { [it.id, it.name, it.age] }
    .where { (it.age >= 18 && it.name like "Ada%") || it.id == 1 }
    .toList()
```

```sql group="Condition entry" name="Mysql" icon="mysql"
SELECT `id`, `name`, `age`
FROM `user`
WHERE (`user`.`age` >= :ageMin AND `user`.`name` LIKE :name) OR `user`.`id` = :id
```

## Choose the filtering layer

Calling `select` before `where` selects fields and filters the source in one SQL layer. Calling `where` before `select` puts the filtered full-row query in the outer `FROM`. IDEA shows an informational hint on this `select`.

```kotlin
val users = User().select { [it.id, it.name] }.where { it.id == 7 }.toList()

// These two expressions generate the same derived query
val filtered = User().where { it.id == 7 }.select { [it.name] }
val explicit = User().select().where { it.id == 7 }.select { [it.name] }
```

| Predicate | Visible fields | Evaluation |
|---|---|---|
| `where` | Current source fields | Before grouping and window evaluation |
| `having` | Group keys and aggregate expressions | After grouping |
| `qualify` | Selected fields and aliases | After the inner projection and window evaluation |

## Filter window results with {{ $.title("qualify") }}

```kotlin group="Result filter" name="kotlin" icon="kotlin"
import com.kotlinorm.functions.bundled.exts.WindowFunctions.rowNumber
import com.kotlinorm.orm.select.qualify

val rows = Order()
    .select {
        [
            it.id,
            rowNumber()
                .over { orderBy(it.id.asc()) }
                .alias("rn")
        ]
    }
    .qualify { it.rn > 1 }
    .toList()
```

```sql group="Result filter" name="Mysql" icon="mysql"
SELECT `q`.`id`, `q`.`rn`
FROM (
    SELECT `id`,
           ROW_NUMBER() OVER (ORDER BY `id` ASC) AS rn
    FROM `order`
) AS `q`
WHERE `q`.`rn` > :rnMin
```

`qualify { it.rn > 1 }` is equivalent to `select().where { it.rn > 1 }`. Kronos filters the projected rows with an outer `WHERE` in a single SQL statement. Only `id` and `rn` are visible here. Apply `orderBy`, `take` and `skip` after `qualify` to sort and page the filtered rows. A limit applied earlier stays inside the derived table.

## Choose the {{ $.title("where") }} call

`select()` creates a query for the current table. Object property values enter the condition when you call `where()` or `by { ... }`.

```kotlin group="Where calls 1" name="select" icon="kotlin"
val users = User(id = 1)
    .select()
    .toList()
```

```sql group="Where calls 1" name="select sql" icon="mysql"
SELECT `id`, `name`, `age`
FROM `user`
```

An empty `where()` uses the current KPojo's queryable non-null fields as equality conditions.

```kotlin group="Where calls 2" name="empty where" icon="kotlin"
val users = User(id = 1)
    .select()
    .where()
    .toList()
```

```sql group="Where calls 2" name="empty where sql" icon="mysql"
SELECT `id`, `name`, `age`
FROM `user`
WHERE `user`.`id` = :id
```

Multiple queryable non-null fields participate in the same query-by-example condition.

```kotlin group="Where calls 3" name="dynamic example" icon="kotlin"
val users = User(id = 1, name = "A", email = null)
    .select()
    .where()
    .toList()
```

```sql group="Where calls 3" name="dynamic sql" icon="mysql"
SELECT `id`, `name`, `age`, `email`
FROM `user`
WHERE `user`.`id` = :id
  AND `user`.`name` = :name
```

Use `== null` or `isNull` in a lambda when the target value is SQL `NULL`.

```kotlin group="Where calls 4" name="null value" icon="kotlin"
val users = User()
    .select()
    .where { it.email == null }
    .toList()
```

```sql group="Where calls 4" name="null value sql" icon="mysql"
SELECT `id`, `name`, `age`, `email`
FROM `user`
WHERE `user`.`email` IS NULL
```

In `where`, dynamic nullable values follow the no-value strategy. When `email` is `null`, the default `SELECT` behavior omits this condition.

```kotlin group="Where calls 4b" name="dynamic null" icon="kotlin"
val email: String? = null

val users = User()
    .select()
    .where { it.email == email }
    .toList()
```

A `where { ... }` call uses the lambda expression for that condition.

```kotlin group="Where calls 5" name="lambda where" icon="kotlin"
val users = User(id = 1)
    .select()
    .where { it.name == "A" }
    .toList()
```

```sql group="Where calls 5" name="lambda where sql" icon="mysql"
SELECT `id`, `name`, `age`
FROM `user`
WHERE `user`.`name` = :name
```

Multiple `where` calls append conditions with `AND`.

```kotlin group="Where calls 6" name="append where" icon="kotlin"
val users = User(id = 1)
    .select()
    .where()
    .where { it.name == "A" }
    .toList()
```

```sql group="Where calls 6" name="append where sql" icon="mysql"
SELECT `id`, `name`, `age`
FROM `user`
WHERE `user`.`id` = :id
  AND `user`.`name` = :name
```

Put complex `OR`, grouping, and function predicates in the same lambda.

```kotlin group="Where calls 7" name="grouped where" icon="kotlin"
val users = User(id = 1)
    .select()
    .where()
    .where { it.name == "A" || it.age > 18 }
    .toList()
```

```sql group="Where calls 7" name="grouped where sql" icon="mysql"
SELECT `id`, `name`, `age`
FROM `user`
WHERE `user`.`id` = :id
  AND (`user`.`name` = :name OR `user`.`age` > :ageMin)
```

`select().where()` keeps the query unconditional when the object has no queryable non-null fields.

```kotlin group="Where calls 8" name="empty object" icon="kotlin"
val users = User()
    .select()
    .where()
    .toList()
```

```sql group="Where calls 8" name="empty object sql" icon="mysql"
SELECT `id`, `name`, `age`
FROM `user`
```

`update().where()` and `delete().where()` use the same query-by-example rule to select target rows. Write operations with no queryable fields enter write-safety checks, and DataGuard can reject full-table writes consistently.

```kotlin group="Where calls 9" name="write where" icon="kotlin"
User(id = 1)
    .update()
    .set { it.name = "Kronos ORM" }
    .where()
    .execute()

User(id = 1)
    .delete()
    .where()
    .execute()
```

```sql group="Where calls 9" name="write where sql" icon="mysql"
UPDATE `user`
SET `name` = :nameNew
WHERE `user`.`id` = :id

DELETE FROM `user`
WHERE `user`.`id` = :id
```

Logic-delete fields, cascade properties, ignored fields, and non-column properties are handled by their own strategies. Empty `where()` reads queryable database columns for query-by-example conditions.

## Equality inside a safe call

```kotlin
val value = "ada@example.org"
val users = User().select { it.id }.where { row -> row.email?.let { it == value } }
```

For a non-null string `value`, `email?.let { it == value }` translates to `email = ?`. A missing email produces `null`, so the filter excludes that row.

When `value` is null, a missing email still yields `null`, while a present email yields `false` for `==` and `true` for `!=`. In contrast, plain `email == value` yields `true` when both are null.

## Compare field values

Use Kotlin comparison operators for equality and range comparisons.

```kotlin group="Compare" name="kotlin" icon="kotlin"
val users = User()
    .select()
    .where {
        it.name == "Ada" &&
            it.age >= 18 &&
            it.score < 100
    }
    .toList()
```

```sql group="Compare" name="Mysql" icon="mysql"
SELECT `id`, `name`, `age`, `score`
FROM `user`
WHERE `user`.`name` = :name
  AND `user`.`age` >= :ageMin
  AND `user`.`score` < :scoreMax
```

Use the no-argument condition properties when the value comes from the current KPojo instance.

```kotlin group="Compare from object" name="kotlin" icon="kotlin"
val probe = User(name = "Ada", age = 18)

val users = probe
    .select()
    .where { it.name.eq && it.age.ge }
    .toList()
```

```sql group="Compare from object" name="Mysql" icon="mysql"
SELECT `id`, `name`, `age`
FROM `user`
WHERE `user`.`name` = :name
  AND `user`.`age` >= :ageMin
```

`eq`, `neq`, `lt`, `gt`, `le`, and `ge` read the property value from the object that starts the operation.

## Combine conditions

Use `&&`, `||`, `!`, and parentheses to control boolean composition.

```kotlin group="Boolean" name="kotlin" icon="kotlin"
val users = User()
    .select()
    .where {
        (it.status == 1 || it.status == 2) &&
            !(it.name like "test%")
    }
    .toList()
```

```sql group="Boolean" name="Mysql" icon="mysql"
SELECT `id`, `name`, `status`
FROM `user`
WHERE (`user`.`status` = :status OR `user`.`status` = :status@1)
  AND `user`.`name` NOT LIKE :name
```

Kronos keeps the same expression order and parameterizes repeated field values with suffixes such as `status@1`.

## Match a collection

Use `in` and `!in` with lists, arrays, or selectable subqueries.

```kotlin group="In list" name="kotlin" icon="kotlin"
val users = User()
    .select()
    .where { it.id in listOf(1, 2, 3) }
    .toList()
```

```sql group="In list" name="Mysql" icon="mysql"
SELECT `id`, `name`, `age`
FROM `user`
WHERE `user`.`id` IN (:idList)
```

Arrays use the same `IN` predicate shape.

```kotlin group="In array" name="kotlin" icon="kotlin"
val users = User()
    .select()
    .where { it.id in arrayOf(1, 2, 3) }
    .toList()
```

Use a selectable query on the right side when the set comes from another table.

```kotlin group="In subquery" name="kotlin" icon="kotlin"
val users = User()
    .select()
    .where { user ->
        user.id in Order()
            .select { order -> order.userId }
            .where { order -> order.status == 1 }
    }
    .toList()
```

```sql group="In subquery" name="Mysql" icon="mysql"
SELECT `id`, `name`, `age`
FROM `user`
WHERE `user`.`id` IN (
    SELECT `user_id` AS `userId`
    FROM `order`
    WHERE `order`.`status` = :status
)
```

More subquery predicates, row-value tuples, and quantified comparisons are covered in {{ $.keyword("query/subqueries", ["Subqueries"]) }}.

## Build conditions from an Iterable

Use Kotlin `Iterable.any`, `Iterable.all`, and `Iterable.none` predicate calls inside a condition block. The lambda builds one condition for each iterable element.

```kotlin group="Iterable conditions" name="kotlin" icon="kotlin"
val keywords = listOf("Ada", "Grace")
val minimumAges = listOf(18, 21)
val excludedFragments = listOf("test", "archive")

val users = User()
    .select()
    .where {
        keywords.any { keyword -> it.name.contains(keyword) } &&
            minimumAges.all { minimumAge -> it.age >= minimumAge } &&
            excludedFragments.none { fragment -> it.name.contains(fragment) }
    }
    .toList()
```

For a non-empty iterable, Kronos combines the generated conditions in iterable order:

| Kotlin call | Generated condition |
|-------------|---------------------|
| `values.any { p(it) }` | `p(v1) OR p(v2) OR ...` |
| `values.all { p(it) }` | `p(v1) AND p(v2) AND ...` |
| `values.none { p(it) }` | `NOT p(v1) AND NOT p(v2) AND ...` |

With `!`, `!values.any { p(it) }` combines `NOT p(...)` with `AND`; `!values.all { p(it) }` combines `NOT p(...)` with `OR`; `!values.none { p(it) }` combines `p(...)` with `OR`.

An empty iterable, or an iterable whose generated child conditions all have no value, produces a `FALSE` condition for `any`, `all`, and `none`.

`!` retains the `FALSE` condition. This keeps the predicate present for `select`, `update`, and `delete` operations.

## Match a range

For a non-null `Int` column, `in` with a closed range emits `BETWEEN`. Both bounds are inclusive. Use `!in` for `NOT BETWEEN`.

```kotlin
val lower = 18
val upper = 40
val users = User().select { it.id }.where { it.age in lower..upper }.toList()
```

Use `between` and `notBetween` with Kotlin ranges.

```kotlin group="Between" name="kotlin" icon="kotlin"
val users = User()
    .select()
    .where { it.age between 18..40 }
    .toList()
```

```sql group="Between" name="Mysql" icon="mysql"
SELECT `id`, `name`, `age`
FROM `user`
WHERE `user`.`age` BETWEEN 18 AND 40
```

```kotlin group="Not between" name="kotlin" icon="kotlin"
val users = User()
    .select()
    .where { it.age notBetween 1..17 }
    .toList()
```

```sql group="Not between" name="Mysql" icon="mysql"
SELECT `id`, `name`, `age`
FROM `user`
WHERE `user`.`age` NOT BETWEEN 1 AND 17
```

## Match strings

Use `like` and `notLike` when the pattern is already prepared.

```kotlin group="Like" name="kotlin" icon="kotlin"
val users = User()
    .select()
    .where { it.name like "Ada%" }
    .toList()
```

```sql group="Like" name="Mysql" icon="mysql"
SELECT `id`, `name`, `age`
FROM `user`
WHERE `user`.`name` LIKE :name
```

Use `startsWith`, `endsWith`, and `contains` to let Kronos build the `%` pattern.

```kotlin group="String helpers" name="kotlin" icon="kotlin"
val users = User()
    .select()
    .where {
        it.name.startsWith("A") ||
            it.name.endsWith("son") ||
            it.name.contains("ron")
    }
    .toList()
```

```sql group="String helpers" name="Mysql" icon="mysql"
SELECT `id`, `name`, `age`
FROM `user`
WHERE `user`.`name` LIKE :name
   OR `user`.`name` LIKE :name@1
   OR `user`.`name` LIKE :name@2
```

Use `regexp` and `notRegexp` for database regular-expression predicates.

```kotlin group="Regexp" name="kotlin" icon="kotlin"
val users = User()
    .select()
    .where { it.name regexp "^A.*" }
    .toList()
```

```sql group="Regexp" name="Mysql" icon="mysql"
SELECT `id`, `name`, `age`
FROM `user`
WHERE `user`.`name` REGEXP :namePattern
```

Kronos renders the same predicate with each database's regular-expression syntax.

| Database | `regexp` | `notRegexp` |
|----------|----------|-------------|
| MySQL, H2 | `name REGEXP pattern` | `name NOT REGEXP pattern` |
| PostgreSQL | `name ~ pattern` | `name !~ pattern` |
| Oracle, DM8 | `REGEXP_LIKE(name, pattern)` | `NOT REGEXP_LIKE(name, pattern)` |

SQLite applications can register a regular-expression function through {{ $.keyword("advanced/custom-functions", ["Custom Functions"]) }}. SQL Server applications can expose their chosen regular-expression implementation through the same extension point.

## Match normalized text

`lower(x)` and `upper(x)` return nullable `String?` expressions. Use them with equality, `contains`, `like`, `startsWith`, `endsWith`, and membership conditions.

```kotlin group="Normalized string functions" name="kotlin" icon="kotlin"
import com.kotlinorm.functions.bundled.exts.StringFunctions.lower
import com.kotlinorm.functions.bundled.exts.StringFunctions.upper

val normalizedName = "ADA".lowercase()
val allowedNames = listOf("ada", "grace")

val users = User()
    .select()
    .where {
        lower(it.userName) == normalizedName ||
            lower(it.userName).contains(normalizedName) ||
            normalizedName in lower(it.userName) ||
            lower(it.userName) like "ada%" ||
            lower(it.userName).startsWith("a") ||
            lower(it.userName).endsWith("a") ||
            lower(it.userName) in allowedNames
    }
    .toList()
```

`upper(...)` accepts the same condition helpers with uppercase values. `in` supports text containment, collection membership, and single-column subqueries.

### Use native Kotlin case calls

Kronos maps no-argument `lowercase()` and `uppercase()` calls on source `String` fields to SQL `LOWER` and `UPPER` inside a condition. The generated expressions use the same condition operators.

```kotlin group="Native normalized string conditions" name="kotlin" icon="kotlin"
val normalizedName = "Ada".lowercase()

val users = User()
    .select()
    .where {
        it.userName?.lowercase() == normalizedName ||
            it.userName?.uppercase().contains("AD") ||
            it.userName?.lowercase() like "ada%"
    }
    .toList()
```

Other native `String` receiver calls use the same source-field rule in a condition:

```kotlin group="Native string receiver conditions" name="kotlin" icon="kotlin"
val users = User()
    .select()
    .where {
        it.userName?.length == 3 ||
            it.userName?.take(3) == "VIP" ||
            it.userName?.replace("-", "") == "Ada"
    }
    .toList()
```

Use `substring(start, end)` with Kotlin's zero-based, end-exclusive indices. The full list of `length`, `count()`, `replace`, `substring`, `subSequence`, `take`, and `takeLast` calls is in {{ $.keyword("query/functions", ["Built-in Functions"]) }}.

Captured values such as `normalizedName` are evaluated by Kotlin and bound as condition parameters. {{ $.keyword("query/functions", ["Built-in Functions"]) }} includes function and dialect examples.

## Read values from the current object

No-argument match helpers read the value from the object that starts the operation.

```kotlin group="Object string value" name="kotlin" icon="kotlin"
val probe = User(name = "Ada")

val users = probe
    .select()
    .where { it.name.startsWith }
    .toList()
```

```sql group="Object string value" name="Mysql" icon="mysql"
SELECT `id`, `name`, `age`
FROM `user`
WHERE `user`.`name` LIKE :name
```

The bound value is `Ada%`.

## Test null values

Use `== null` / `!= null` or `isNull` / `notNull` for SQL null checks.

```kotlin group="Null" name="kotlin" icon="kotlin"
val users = User()
    .select()
    .where { it.deletedAt == null || it.email != null }
    .toList()
```

```sql group="Null" name="Mysql" icon="mysql"
SELECT `id`, `name`, `email`, `deleted_at` AS `deletedAt`
FROM `user`
WHERE `user`.`deleted_at` IS NULL OR `user`.`email` IS NOT NULL
```

## Compare fields and object values

Use a field on the right side to compare two columns.

```kotlin group="Field value" name="kotlin" icon="kotlin"
val users = User()
    .select()
    .where { it.age == it.otherAge }
    .toList()
```

```sql group="Field value" name="Mysql" icon="mysql"
SELECT `id`, `age`, `other_age` AS `otherAge`
FROM `user`
WHERE `user`.`age` = `user`.`other_age`
```

Relationship field chains should use a safe call. Kronos reads the related field metadata and compares columns; it does not read the runtime `director` object.

```kotlin group="Related field" name="kotlin" icon="kotlin"
val movies = Movie()
    .select()
    .where { it.directorId == it.director?.id }
    .toList()

// it.director!!.id is also supported.
```

```sql group="Related field" name="Mysql" icon="mysql"
SELECT `id`, `director_id` AS `directorId`, `title`
FROM `movie`
WHERE `movie`.`director_id` = `director`.`id`
```

Use `.value` as the final access when you need the actual Kotlin value of a KPojo property from another object.

Ordinary variables and current source fields use their direct form.

```kotlin group="Kotlin value" name="kotlin" icon="kotlin"
val probe = User(otherAge = 40)

val users = User()
    .select()
    .where { it.age == probe.otherAge.value }
    .toList()
```

```sql group="Kotlin value" name="Mysql" icon="mysql"
SELECT `id`, `age`
FROM `user`
WHERE `user`.`age` = :age
```

## Use functions and arithmetic

Built-in functions and arithmetic expressions can appear inside conditions.

```kotlin group="Expression" name="kotlin" icon="kotlin"
val users = User()
    .select { [it.id, it.name] }
    .where {
        it.score + 10 > it.score - 10 &&
            length(it.name) > 5
    }
    .toList()
```

```sql group="Expression" name="Mysql" icon="mysql"
SELECT `id`, `name`
FROM `user`
WHERE (`score` + 10) > (`score` - 10)
  AND LENGTH(`name`) > :lengthMin
```

Function details are covered in {{ $.keyword("query/functions", ["Built-in Functions"]) }}.

Window functions are selected expressions. Use them in `select { ... }`, then use `qualify` to apply a predicate to their aliases through a derived query; see {{ $.keyword("query/subqueries", ["Subqueries"]) }}.

## Expand object equality

Use `it.eq` to expand all non-empty fields of the current object into equality conditions.

```kotlin group="KPojo eq" name="kotlin" icon="kotlin"
val probe = User(id = 1, name = "Ada", age = 36)

val users = probe
    .select()
    .where { it.eq }
    .toList()
```

```sql group="KPojo eq" name="Mysql" icon="mysql"
SELECT `id`, `name`, `age`
FROM `user`
WHERE `user`.`id` = :id
  AND `user`.`name` = :name
  AND `user`.`age` = :age
```

Use `-` before `.eq` to exclude fields from the expansion.

```kotlin group="KPojo eq exclude" name="kotlin" icon="kotlin"
val probe = User(id = 1, name = "Ada", age = 36)

val users = probe
    .select()
    .where { (it - it.age).eq }
    .toList()
```

```sql group="KPojo eq exclude" name="Mysql" icon="mysql"
SELECT `id`, `name`, `age`
FROM `user`
WHERE `user`.`id` = :id
  AND `user`.`name` = :name
```

## Add raw SQL predicates

Use `.asSql()` when a predicate must be written as SQL text.

```kotlin group="Raw SQL" name="kotlin" icon="kotlin"
val users = User()
    .select()
    .where { "`name` = :name AND `age` > :age".asSql() }
    .patch("name" to "Ada", "age" to 18)
    .toList()
```

```sql group="Raw SQL" name="Mysql" icon="mysql"
SELECT `id`, `name`, `age`
FROM `user`
WHERE `name` = :name AND `age` > :age
```

`patch` supplies named parameters that are not read from the current KPojo object.

## Build dynamic predicates

Use `.takeIf(...)` to keep a predicate when a Kotlin condition is `true`, or `.takeUnless(...)` to keep it when the condition is `false`.

```kotlin group="No value" name="kotlin" icon="kotlin"
val minAge: Int? = null
val includeInactive = false

val users = User()
    .select()
    .where {
        (it.age >= minAge).takeIf(minAge != null) &&
            (it.status == 0).takeUnless(includeInactive)
    }
    .toList()
```

```sql group="No value" name="Mysql" icon="mysql"
SELECT `id`, `name`, `age`
FROM `user`
WHERE `status` = :status
```

Ordinary Kotlin `if` and `when` expressions can select complete SQL predicate branches:

```kotlin group="Dynamic branches" name="kotlin" icon="kotlin"
data class UserFilter(val id: Int? = null, val name: String? = null)

val filter = UserFilter(id = 7)
val users = User()
    .select()
    .where {
        when {
            filter.id != null -> it.id == filter.id
            filter.name != null -> it.name == filter.name
            else -> it.active == true
        }
    }
    .toList()
```

The Boolean arguments of `takeIf` and `takeUnless` are evaluated in Kotlin. An `if` or `when` whose test depends only on captured values also chooses its branch in Kotlin. When the test reads a query column, Kronos emits a SQL `CASE` expression.

Update and delete reject a supplied `where` callback if it fails to record a SQL predicate. Explicitly returning `null` or disabling a condition with a supported gate still follows the configured no-value strategy.

For `where { ... }.update { ... }` and `where { ... }.delete()`, Kronos requires a remaining predicate. If `takeIf(false)` removes the only condition, the operation fails before execution. A filtered update also requires at least one assignment.

Properties of ordinary Kotlin objects are runtime values in SQL comparisons, so `it.id == filter.id` uses the direct form. This includes regular classes, data classes, objects, companion or `@JvmStatic` properties, and top-level properties. Current source fields also participate directly in condition expressions.

For a captured KPojo outside the current query source, end the property chain with `.value` to read its actual Kotlin value, for example `it.id == probe.id.value`.

Default no-value handling for `null` values and empty collections is described in {{ $.keyword("configuration/no-value-strategy", ["No Value Strategy"]) }}.

## Use conditions in {{ $.title("having") }}

`having` uses the same condition DSL as `where`.

```kotlin group="Having" name="kotlin" icon="kotlin"
val rows: List<Map<String, Any?>> = Order()
    .select { [it.userId, count(1).alias("orderCount")] }
    .groupBy { it.userId }
    .having { count(1) > 3 }
    .toMapList()
```

```sql group="Having" name="Mysql" icon="mysql"
SELECT `user_id` AS `userId`, COUNT(1) AS orderCount
FROM `order`
GROUP BY `user_id`
HAVING COUNT(1) > :countMin
```

## Use conditions in {{ $.title("on") }}

`leftJoin`, `rightJoin`, `innerJoin`, and `fullJoin` use the same condition DSL for join predicates. Equality in `ON` uses standard SQL equality, so two null column values do not match. `crossJoin()` is conditionless.

```kotlin group="On" name="kotlin" icon="kotlin"
val rows = User().join(Order()) { user, order ->
    leftJoin { user.id == order.userId && order.status == 1 }
        .select { [user.id, user.name, order.status] }
}.toList()
```

```sql group="On" name="Mysql" icon="mysql"
SELECT `user`.`id`, `user`.`name`, `order`.`status`
FROM `user`
LEFT JOIN `order`
ON `user`.`id` = `order`.`user_id` AND `order`.`status` = :status
```

Join syntax is covered in {{ $.keyword("query/join", ["Select Join Tables"]) }}.
