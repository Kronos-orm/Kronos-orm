{% import "../../../macros/macros-en.njk" as $ %}

## How Kronos chooses a name

Kronos resolves the table and each column separately, in this order.

1. `@Table("accounts")` fixes the table name. `@Column("login")` fixes only that column.
2. The entity's `@Naming` or `@NamingWith` applies to the remaining names. Using both annotations on one class is a compile-time error.
3. Without an entity strategy, Kronos uses `Kronos.tableNamingStrategy` for tables and `Kronos.fieldNamingStrategy` for columns.

## Fix a built-in strategy at compile time

Use `@Naming` when a model should keep its database names even if another application changes the global settings.

```kotlin
import com.kotlinorm.annotations.Column
import com.kotlinorm.annotations.Naming
import com.kotlinorm.beans.config.NamingStrategy
import com.kotlinorm.interfaces.KPojo

@Naming(NamingStrategy.LINE_HUMP)
data class UserProfile(
    val displayName: String? = null,
    @Column("login") val loginName: String? = null
) : KPojo
```

The compiler maps `UserProfile` to `user_profile` and `displayName` to `display_name`. The explicit column stays `login`. Use `@Naming(NamingStrategy.NONE)` to keep implicit names exactly as declared, even with a global underscore strategy.

## Define a custom strategy

Pass a Kotlin `object` implementing `KronosNamingStrategy` to `@NamingWith`. The generated initializer calls the object directly. `k2db` converts Kotlin names to database identifiers and `db2k` converts them back.

```kotlin
import com.kotlinorm.annotations.NamingWith
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.KronosNamingStrategy

object PrefixedNames : KronosNamingStrategy {
    override fun k2db(name: String): String = "app_" + name
    override fun db2k(name: String): String = name.removePrefix("app_")
}

@NamingWith(PrefixedNames::class)
data class AuditLog(val eventId: Long? = null) : KPojo
```

This maps `AuditLog` to `app_AuditLog` and `eventId` to `app_eventId`.

## Set global defaults

Both settings default to `NamingStrategy.NONE`. Configure them independently before using your models. This example converts table names to lowercase with underscores and preserves property names.

```kotlin
import com.kotlinorm.Kronos
import com.kotlinorm.beans.config.NamingStrategy

Kronos.tableNamingStrategy = NamingStrategy.LINE_HUMP
Kronos.fieldNamingStrategy = NamingStrategy.NONE
```

`Kronos.lineHumpNamingStrategy` and `Kronos.noneNamingStrategy` refer to `NamingStrategy.LINE_HUMP` and `NamingStrategy.NONE` respectively.

Entities read the global settings when you create them, even when you choose a built-in enum value. Changing a setting affects new instances. Existing instances keep their mappings. Use `@Naming` on the entity to have the compiler generate fixed names.
