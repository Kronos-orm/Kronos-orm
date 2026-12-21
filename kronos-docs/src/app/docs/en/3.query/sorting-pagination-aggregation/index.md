{% import "../../../macros/macros-en.njk" as $ %}
{{ NgDocActions.demo("AnimateLogoComponent", {container: false}) }}

## Sorting, pagination, and aggregation

Kronos keeps ordering, paging, grouping, aggregate functions, and aggregate filters on the query builder. These APIs work after normal `map()` calls, generated projections, and join queries.

Projection aliases and generated result shapes are covered in {{ $.keyword("query/projection", ["Projection"]) }}. Function details are covered in {{ $.keyword("query/functions", ["Functions"]) }}.

## Sort with {{ $.title("sortedBy") }}

Use `sortedBy { ... }` with `asc()` or `desc()`. Multiple sort items are written with `[]`.
Use `sortedByDescending { ... }` when bare fields should default to descending order. Explicit `asc()` and `desc()` directions still take precedence for individual items.

```kotlin group="Sort 1" name="kotlin" icon="kotlin"
val users = User()
    .map { [it.id, it.name, it.age] }
    .where { it.age >= 18 }
    .sortedBy { [it.age.desc(), it.name.asc()] }
    .toList()
```

```sql group="Sort 1" name="Mysql" icon="mysql"
SELECT `id`, `name`, `age`
FROM `user`
WHERE `user`.`age` >= :ageMin
ORDER BY `age` DESC, `name` ASC
```

When no direction helper is used, the field sorts ascending.

```kotlin group="Sort 2" name="default asc" icon="kotlin"
User()
    .map()
    .sortedBy { it.id }
    .toList()
```

## Sort by selected aliases

`sortedBy { ... }` can read the current query context, including selected aliases.

```kotlin group="Alias sort" name="kotlin" icon="kotlin"
val rows = User()
    .map { [it.id, length(it.name).alias("nameLength")] }
    .sortedBy { it.nameLength.desc() }
    .toList()
```

```sql group="Alias sort" name="Mysql" icon="mysql"
SELECT `id`, LENGTH(`name`) AS `nameLength`
FROM `user`
ORDER BY `nameLength` DESC
```

Use `filter` when a predicate should read the selected alias through a derived query; see {{ $.keyword("query/subqueries", ["Subqueries"]) }}.

## Sort by a window alias

Window functions are selected expressions. Alias the window result, then sort by that alias in the same query.

```kotlin group="Window sort" name="kotlin" icon="kotlin"
val rows = Order()
    .map {
        [
            it.id,
            it.userId,
            rowNumber()
                .over {
                    partitionBy(it.userId)
                    sortedBy(it.status.desc())
                }
                .alias("rn")
        ]
    }
    .sortedBy { it.rn.asc() }
    .toList()
```

```sql group="Window sort" name="Mysql" icon="mysql"
SELECT `id`,
       `user_id` AS `userId`,
       ROW_NUMBER() OVER (PARTITION BY `user_id` ORDER BY `status` DESC) AS rn
FROM `order`
ORDER BY `rn` ASC
```

Filtering a window alias uses `filter` and a derived query; see {{ $.keyword("query/subqueries", ["Subqueries"]) }}. The function entry point is covered in {{ $.keyword("query/functions", ["Functions"]) }}.

## Limit rows

Use `take(count)` when only the first rows are needed. Use `skip(count)` to move past rows while keeping the query composable.

```kotlin group="Limit" name="kotlin" icon="kotlin"
val users = User()
    .map()
    .sortedBy { it.id.asc() }
    .take(10)
    .toList()
```

```sql group="Limit" name="Mysql" icon="mysql"
SELECT `id`, `name`, `age`
FROM `user`
ORDER BY `id` ASC
LIMIT 10
```

`first()` and `toMap()` also apply a single-row limit for single-row results.

## Page rows

Use `page(pageIndex, pageSize)` for an offset page. Page indexes start at `1`. The returned `OffsetPageQuery` executes one SELECT and `toList()` returns only the records.

```kotlin group="Page 1" name="kotlin" icon="kotlin"
val query = User()
    .map()
    .where { it.age >= 18 }
    .sortedBy { it.id.asc() }

val rows: List<User> = query
    .page(pageIndex = 2, pageSize = 20)
    .toList()
```

```sql group="Page 1" name="Mysql page" icon="mysql"
SELECT `id`, `name`, `age`
FROM `user`
WHERE `user`.`age` >= :ageMin
ORDER BY `id` ASC
LIMIT 20 OFFSET 20
```

Call `withTotal()` on the offset page when the result also needs the total count. `toList()` returns a named `PageResult` with `total`, `records`, `totalPages`, `pageIndex`, and `pageSize`.

```kotlin group="Page 2" name="kotlin" icon="kotlin"
val page: PageResult<User> = query
    .page(pageIndex = 2, pageSize = 20)
    .withTotal()
    .toList()

val total = page.total
val records = page.records
val totalPages = page.totalPages
```

```sql group="Page 2" name="Mysql total" icon="mysql"
SELECT COUNT(*)
FROM (
    SELECT 1
    FROM `user`
    WHERE `user`.`age` >= :ageMin
) AS total_count
```

An offset page remains a finite `KSelectable`, so it can become a derived source with its inner LIMIT/OFFSET intact. A total-page stage is execution-only and cannot be selected, joined, paged, or cursored again.

```kotlin group="Page 3" name="derived page" icon="kotlin"
val finiteSource = query.page(pageIndex = 2, pageSize = 20)

val outerRows = finiteSource
    .map { [it.id, it.name] }
    .where { it.name != null }
    .toList()
```

## Cursor rows

Use `cursor(pageSize, after)` for cursor pagination. Pass the returned `nextCursor` as `after` on the next call. `toList()` returns a named `CursorResult` with `hasNext`, `nextCursor`, and `records`.

```kotlin group="Cursor" name="kotlin" icon="kotlin"
val query = User()
    .map { [it.id, it.name, it.age] }
    .where { it.age >= 18 }
    .sortedBy { it.id.asc() }

val firstPage: CursorResult<User> = query
    .cursor(pageSize = 20)
    .toList<User>()

val nextPage: CursorResult<User> = query
    .cursor(pageSize = 20, after = firstPage.nextCursor)
    .toList<User>()
```

```sql group="Cursor" name="Mysql next page" icon="mysql"
SELECT `id`, `name`, `age`
FROM `user`
WHERE `user`.`age` >= :ageMin AND `id` > :cursor_id
ORDER BY `id` ASC
LIMIT 21
```

Cursor ordering must use selected fields. If the requested order is not unique, the selected output must retain a complete primary or unique key so Kronos can append a stable tie-breaker. A cursor page is execution-only: it cannot call `page`, `withTotal`, or become a derived source. Creating page and cursor views does not mutate the reusable base query.

## Select aggregate values

Use aggregate functions in `map { ... }`. Add aliases when the result has more than one value or when the aggregate should be returned as a named property.

```kotlin group="Aggregate" name="kotlin" icon="kotlin"
val rows = User()
    .map {
        [
            count(1).alias("count"),
            sum(it.score).alias("scoreSum"),
            avg(it.score).alias("scoreAvg"),
            min(it.score).alias("scoreMin"),
            max(it.score).alias("scoreMax")
        ]
    }
    .toList()
```

```sql group="Aggregate" name="Mysql" icon="mysql"
SELECT COUNT(1) AS count,
       SUM(`score`) AS `scoreSum`,
       AVG(`score`) AS `scoreAvg`,
       MIN(`score`) AS `scoreMin`,
       MAX(`score`) AS `scoreMax`
FROM `user`
```

```kotlin group="Aggregate" name="result shape" icon="kotlin"
data class UserScoreStats(
    val count: Number?,
    val scoreSum: Number?,
    val scoreAvg: Number?,
    val scoreMin: Number?,
    val scoreMax: Number?
)
```

## Group and filter aggregate rows

Use `groupBy { ... }` for group keys and `having { ... }` for aggregate filters. `having` uses the same condition DSL as `where`.

```kotlin group="Group having 1" name="kotlin" icon="kotlin"
val rows = User()
    .map {
        [
            it.gender,
            count(1).alias("count"),
            avg(it.score).alias("scoreAvg")
        ]
    }
    .groupBy { it.gender }
    .having { count(1) > 5 && avg(it.score) > 50 }
    .sortedBy { it.scoreAvg.desc() }
    .toList()
```

```sql group="Group having 1" name="Mysql" icon="mysql"
SELECT `gender`,
       COUNT(1) AS count,
       AVG(`score`) AS `scoreAvg`
FROM `user`
GROUP BY `gender`
HAVING COUNT(1) > :countMin AND AVG(`score`) > :avgMin
ORDER BY `scoreAvg` DESC
```

The returned rows contain the group key and aggregate aliases.

```kotlin group="Group having 2" name="result shape" icon="kotlin"
listOf(
    mapOf("gender" to 1, "count" to 12, "scoreAvg" to 86.5),
    mapOf("gender" to 0, "count" to 9, "scoreAvg" to 79.0)
)
```

Use `filter` when the next predicate should read an aggregate alias instead of repeating the aggregate expression in the same-layer `having` clause.

```kotlin group="Aggregate result filter" name="kotlin" icon="kotlin"
val scoredGroups = User()
    .map {
        [
            it.gender,
            count(1).alias("count"),
            avg(it.score).alias("scoreAvg")
        ]
    }
    .groupBy { it.gender }
    .having { count(1) > 5 }

val rows = scoredGroups
    .filter { it.scoreAvg > 80 }
    .toList()
```

```sql group="Aggregate result filter" name="Mysql" icon="mysql"
SELECT `q`.`gender`, `q`.`count`, `q`.`scoreAvg`
FROM (
    SELECT `gender`,
           COUNT(1) AS count,
           AVG(`score`) AS `scoreAvg`
    FROM `user`
    GROUP BY `gender`
    HAVING COUNT(1) > :countMin
) AS `q`
WHERE `q`.`scoreAvg` > :scoreAvgMin
```

`having` filters groups in the inner aggregation layer. `filter` always establishes the outer derived query, and its receiver exposes only `scoredGroups`'s `Selected` fields: `gender`, `count`, and `scoreAvg`. Unlike the query-by-example `where()`, `filter` has no no-argument form; pass a predicate lambda.

Use `[]` for multiple group keys.

```kotlin group="Group having 3" name="multiple keys" icon="kotlin"
User()
    .map { [it.gender, it.age, count(1).alias("count")] }
    .groupBy { [it.gender, it.age] }
    .toMapList()
```

## Use the same APIs after joins

After JOIN `map`, use the same `sortedBy`, `page`, `withTotal`, `groupBy`, and `having` APIs.

```kotlin group="Join aggregate" name="kotlin" icon="kotlin"
val rows = User().join(Order()) { user, order ->
    leftJoin { user.id == order.userId }
        .map {
            [
                user.id.alias("userId"),
                count(order.id).alias("orderCount")
            ]
        }
        .groupBy { user.id }
        .having { count(order.id) > 0 }
        .sortedBy { it.userId.asc() }
}.page(1, 20).withTotal().toMapList().records
```

```sql group="Join aggregate" name="Mysql" icon="mysql"
SELECT `user`.`id` AS `userId`,
       COUNT(`order`.`id`) AS `orderCount`
FROM `user`
LEFT JOIN `order`
ON `user`.`id` = `order`.`user_id`
GROUP BY `user`.`id`
HAVING COUNT(`order`.`id`) > :countMin
ORDER BY `user`.`id` ASC
LIMIT 20 OFFSET 0
```

## Skip rows and take a range

Use `User().map().sortedBy { it.id.asc() }.skip(20).take(10).toList()` to read rows 21 through 30 in ID order. Both counts must be nonnegative. `take(0)` returns no rows.
