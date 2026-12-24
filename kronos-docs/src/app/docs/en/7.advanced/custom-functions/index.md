{% import "../../../macros/macros-en.njk" as $ %}
{{ NgDocActions.demo("AnimateLogoComponent", {container: false}) }}

## Custom Functions

Extend `SqlScalarScope` for scalar shorthand, `SqlAggregateScope` for aggregates or `SqlWindowScope` for functions requiring `over`.

The declared extension receiver determines modifier support. Choose `SqlOrderedAggregateScope` for optional ordering (`orderBy` or `orderByDesc`) and `filter`, or `SqlOrderedSetScope` for mandatory `withinGroup` followed by optional `filter`. Both reject `over`. The target database must support the SQL emitted for your custom function.

### Step 1: Declare a Custom Function

The extension function only describes the function name, parameter types, and return type. The body is not executed at runtime, so it normally returns `null`.

```kotlin
package example

import com.kotlinorm.annotations.KronosFunction

import com.kotlinorm.functions.SqlScalarScope

@Suppress("unused")
object CustomerFunctions {
    @KronosFunction("json_extract")
    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun SqlScalarScope.jsonExtract(payload: String?, path: String?): String? = null

    @KronosFunction("regexp_replace")
    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun SqlScalarScope.regexpReplace(value: String?, pattern: String?, replacement: String?): String? = null
}
```

### Step 2: Use the Custom Function

```kotlin
import example.CustomerFunctions.jsonExtract
import example.CustomerFunctions.regexpReplace

User().select {
    [
        it.id,
        jsonExtract(it.payload, "$.name").alias("nameValue"),
        regexpReplace(it.name, "\\s+", "_").alias("normalizedName")
    ]
}.where {
    jsonExtract(it.payload, "$.status") == "enabled"
}.toList()
```

```sql group="Custom function" name="mysql" icon="mysql"
SELECT `id`, json_extract(`payload`, '$.name') AS `nameValue`, regexp_replace(`name`, '\\s+', '_') AS `normalizedName`
FROM `user`
WHERE json_extract(`payload`, '$.status') = :param1
```

`@KronosFunction` sets the SQL function identifier. Unannotated extensions use the Kotlin function name. Built-in functions cover common aggregate, string, math, window, and PostgreSQL array functions.

Custom functions fit ordinary `name(arg1, arg2, ...)` SQL. For special SQL fragments, keyword functions, or database-specific syntax, use `asSql()` with `patch(...)` in conditions, or contribute built-in dialect support to Kronos.
