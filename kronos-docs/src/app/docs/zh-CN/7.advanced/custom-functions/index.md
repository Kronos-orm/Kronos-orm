{% import "../../../macros/macros-zh-CN.njk" as $ %}
{{ NgDocActions.demo("AnimateLogoComponent", {container: false}) }}

## 自定义函数

将标量函数声明为 `SqlScalarScope` 的扩展即可使用简写。聚合函数用 `SqlAggregateScope`，需要搭配 `over` 的窗口函数用 `SqlWindowScope`。

编译器根据扩展函数声明的接收者判断允许的修饰符。使用 `SqlOrderedAggregateScope` 支持可选的排序（`orderBy` 或 `orderByDesc`）和 `filter`，使用 `SqlOrderedSetScope` 要求先指定 `withinGroup`，再按需添加 `filter`。这两种接收者都不接受 `over`。自定义函数需要目标数据库支持对应的 SQL 语法。

### 步骤一：声明自定义函数

扩展函数只需要描述函数名、参数类型和返回值类型。函数体不会在运行时执行，通常返回 `null`。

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

### 步骤二：使用自定义函数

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

`@KronosFunction` 可以指定 SQL 函数标识，未标注时使用 Kotlin 扩展函数名。内置函数包含常用聚合、字符串、数学、窗口函数和 PostgreSQL 数组函数。

自定义函数适合普通 `name(arg1, arg2, ...)` 形式。需要特殊 SQL 片段、关键字函数或数据库专属语法时，可以在条件中使用 `asSql()` 和 `patch(...)`，或向 Kronos 提交内置方言支持。
