{% import "../../../macros/macros-en.njk" as $ %}
{{ NgDocActions.demo("AnimateLogoComponent", {container: false}) }}

Make sure each `KPojo` has the table, column, primary key, index, and strategy annotations required by the table operation.

> **Note**
> Table operations can be invoked through `Kronos.dataSource.schema` after configuring the default data source, or through a concrete `KronosDataSourceWrapper.schema`.
> Schema sync and CTAS have dedicated guides: {{ $.keyword("database/schema-sync", ["Schema Sync"]) }} and {{ $.keyword("database/create-table-as-select", ["Create Table As Select"]) }}.

## Build DDL statements and preview SQL

`TableOperation` exposes build APIs for dry-run review. Use statement builders when you need a syntax object, and task builders when you need the rendered SQL and parameters for the active dialect.

```kotlin group="Dry Run 1" name="statement" icon="kotlin"
import com.kotlinorm.orm.ddl.schema

val table = Kronos.dataSource.schema

val createStatement = table.buildCreateTableStatement(User())
val dropStatement = table.buildDropTableStatement("user", ifExists = true)
val truncateStatement = table.buildTruncateTableStatement("user", restartIdentity = false)
```

```kotlin group="Dry Run 1" name="task" icon="kotlin"
val dropTask = table.buildDropTableTask("user")
val truncateTask = table.buildTruncateTableTask("user", restartIdentity = false)

val (sql, params, atomicTasks) = truncateTask

println(sql)
println(params)
println(atomicTasks.map { it.operationType })
```

```text group="Dry Run 1" name="SQLite output"
DELETE FROM "user"
{}
[TRUNCATE]
```

CTAS can also be built before execution.

```kotlin group="Dry Run 2" name="ctas task" icon="kotlin"
val paidOrders = Order()
    .select { [it.id, it.userId, it.status] }
    .where { it.status == 1 }

val task = table.buildCreateTableAsSelectTask(OrderArchive(), paidOrders)
val (ctasSql, ctasParams) = task
```

## 1. {{ $.title("exists(tableName)")}} whether the table exists

Check if the table exists by table name.

- **Function declaration**

    ```kotlin
    fun exists(tableName: String): Boolean
    ```

- **Usage Example**

    ```kotlin
    val exists = wrapper.schema.exists("user")
    ```

- **Parameters**

  {{ $.params([['tableName', 'Table name', 'String']]) }}

- **Return value**

  `Boolean` - Whether the table exists

{{ $.hr() }}

## 2. {{ $.title("exists<T>(instance)")}} whether the table exists

- **Generic parameters**： `<T>` Entity object type, inherited from `KPojo`

{{ $.hr(50) }}

Check if the table exists by KPojo.

- **Function declaration**
    
    ```kotlin
    inline fun <reified T : KPojo> exists(instance: T = createKPojo<T>()): Boolean
    ```

<small>_{{ $.keyword("advanced/kpojo-dynamic-instantiate", ["How does Kronos create KPojo from KType without reflective construction?"])}}_</small>

- **Usage Example**

    ```kotlin
    val exists = wrapper.schema.exists(User())
    // or
    val exists = wrapper.schema.exists<User>()
    ```

- **Parameters**

  {{ $.params([['instance', 'Entity object. The generic overload uses the generated or registered factory for `T`.', 'T', 'createKPojo<T>()']]) }}

- **Return value**

  `Boolean` - Whether the table exists

{{ $.hr() }}

## 3. {{ $.title("createTable(instance)")}} Create a table

- **Generic parameters**： `<T>` Entity object type, inherited from `KPojo`

{{ $.hr(50) }}

Create a table by KPojo.

- **Function declaration**
    
    ```kotlin
    inline fun <reified T : KPojo> createTable(instance: T = createKPojo<T>())
    ```

<small>_{{ $.keyword("advanced/kpojo-dynamic-instantiate", ["How does Kronos create KPojo from KType without reflective construction?"])}}_</small>

- **Usage Example**

    ```kotlin
    wrapper.schema.createTable(User())
    // or
    wrapper.schema.createTable<User>()
    ```

- **Parameters**

  {{ $.params([['instance', 'Entity object. The generic overload uses the generated or registered factory for `T`.', 'T', 'createKPojo<T>()']]) }}

{{ $.hr() }}

## 4. {{ $.title("createTable(target, query)")}} Create table as select

Create a table from a `KSelectable` or `UnionClause` query by passing the target KPojo and the source query to `wrapper.schema.createTable(target, query)`.

- **Function declaration**

    ```kotlin
    inline fun <reified T : KPojo> createTable(
        instance: T = createKPojo<T>(),
        query: KSelectable<*>
    )

    inline fun <reified T : KPojo> createTable(
        instance: T = createKPojo<T>(),
        query: UnionClause<*>
    )
    ```

- **Usage Example**

    ```kotlin
    val paidOrders = Order()
        .select { [it.id, it.userId, it.status] }
        .where { it.status == 1 }

    wrapper.schema.createTable(OrderArchive(), paidOrders)
    ```

- **Generated SQL**

    ```sql
    CREATE TABLE IF NOT EXISTS `order_archive` AS
    SELECT `id`, `user_id` AS `userId`, `status`
    FROM `order`
    WHERE `order`.`status` = :status
    ```

CTAS uses the query output as the table shape. Use normal `createTable(Target())` and then `KSelectable.insertInto<Target>()` when the table needs KPojo schema metadata such as indexes, comments, defaults, or primary key definitions.

{{ $.hr() }}

## 5. {{ $.title("truncateTable(vararg tableName, restartIdentity)")}} Clear the table

Clear one or more tables by table name.

- **Function declaration**

    ```kotlin
    fun truncateTable(vararg tableName: String, restartIdentity: Boolean = true)
    ```

- **Usage Example**

    ```kotlin
    wrapper.schema.truncateTable("user")
    wrapper.schema.truncateTable("user", "audit_log", restartIdentity = false)
    ```

- **Parameters**

  {{ $.params([['tableName', 'Table name list', 'vararg String'], ['restartIdentity', 'Whether to reset the auto-increment value. PostgreSQL and SQLite have explicit reset behavior; other dialects keep their native truncate behavior.', 'Boolean', 'true']]) }}

{{ $.hr() }}

## 6. {{ $.title("truncateTable(instance, restartIdentity)")}} Clear the table

- **Generic parameters**： `<T>` Entity object type, inherited from `KPojo`

{{ $.hr(50) }}

Clear the table by KPojo.

- **Function declaration**

    ```kotlin
    inline fun <reified T : KPojo> truncateTable(
        instance: T = createKPojo<T>(),
        restartIdentity: Boolean = true
    )
    ```

<small>_{{ $.keyword("advanced/kpojo-dynamic-instantiate", ["How does Kronos create KPojo from KType without reflective construction?"])}}_</small>

- **Usage Example**

    ```kotlin
    wrapper.schema.truncateTable(User())
    // or
    wrapper.schema.truncateTable<User>()
    ```

- **Parameters**

  {{ $.params([['instance', 'Entity object. The generic overload uses the generated or registered factory for `T`.', 'T', 'createKPojo<T>()'], ['restartIdentity', 'Whether to reset the auto-increment value. PostgreSQL and SQLite have explicit reset behavior; other dialects keep their native truncate behavior.', 'Boolean', 'true']]) }}

{{ $.hr() }}

## 7. {{ $.title("dropTable(vararg tableNames)")}} Delete the table

Delete one or more tables by table name.

- **Function declaration**

    ```kotlin
    fun dropTable(vararg tableNames: String)
    ```

- **Usage Example**

    ```kotlin
    wrapper.schema.dropTable("user")
    wrapper.schema.dropTable("user", "audit_log")
    ```

- **Parameters**

  {{ $.params([['tableNames', 'Table name list', 'vararg String']]) }}

{{ $.hr() }}

## 8. {{ $.title("dropTable(instance)")}} Delete the table

- **Generic parameters**： `<T>` Entity object type, inherited from `KPojo`

{{ $.hr(50) }}

- **Function declaration**

    ```kotlin
    inline fun <reified T : KPojo> dropTable(instance: T = createKPojo<T>())
    ```

<small>_{{ $.keyword("advanced/kpojo-dynamic-instantiate", ["How does Kronos create KPojo from KType without reflective construction?"])}}_</small>

- **Usage Example**

    ```kotlin
    wrapper.schema.dropTable(User())
    // or
    wrapper.schema.dropTable<User>()
    ```

- **Parameters**
  
  {{ $.params([['instance', 'Entity object. The generic overload uses the generated or registered factory for `T`.', 'T', 'createKPojo<T>()']]) }}

{{ $.hr() }}

## 9. {{ $.title("syncTable(instance)")}} Synchronize table structure

- **Generic parameters**： `<T>` Entity object type, inherited from `KPojo`

{{ $.hr(50) }}

- **Function declaration**
    
    ```kotlin
    inline fun <reified T : KPojo> syncTable(instance: T = createKPojo<T>()): Boolean
    ```

<small>_{{ $.keyword("advanced/kpojo-dynamic-instantiate", ["How does Kronos create KPojo from KType without reflective construction?"])}}_</small>

- **Usage Example**

    ```kotlin
    wrapper.schema.syncTable(User())
    // or
    wrapper.schema.syncTable<User>()
    ```

- **Parameters**

  {{ $.params([['instance', 'Entity object. The generic overload uses the generated or registered factory for `T`.', 'T', 'createKPojo<T>()']]) }}

- **Return value**

  `Boolean` - `false` means Kronos created the target table. `true` means Kronos synchronized an existing table.

{{ $.hr() }}

> **Note**
> When several table operations use the same object in sequence, keep that object in a local variable and pass it to `exists(instance)`, `createTable(instance)`, `dropTable(instance)`, or `syncTable(instance)`.

## 10. {{ $.title("alterTable(instance, block)")}} Plan explicit column changes

If an existing table lacks the `status` column, select just that column with a property reference. Kronos resolves its database name and type from the model.

```kotlin
val plan = wrapper.schema.alterTable<User> {
    addColumn(User::status)
}
plan.toSql().forEach(::println)
```

Review the SQL, then call `plan.execute()`. Operations run in declaration order without inspecting the table or skipping previously applied changes. Use `diff<User>()` to compare the model with the current database.

- `modifyColumn(User::status)` follows dialect rules. PostgreSQL changes only the type. SQLite cannot modify a column in place.
- `dropColumn(User::status)` deletes the column and its data. Keep the property on the model while planning the change.
- Property references must apply to the target entity. Planning rejects empty blocks, unmapped properties, primary keys and repeated operations on a column.
