{% import "../../../macros/macros-en.njk" as $ %}

## How Kronos chooses a name

`@Table` and `@Column` accept the same arguments. Their defaults are `name = ""`, `naming = NamingStrategy.INHERIT` and `namingWith = KronosNamingStrategy::class`. By default, the annotation supplies neither an explicit name nor a custom strategy.

1. A nonempty `name` fixes that table or column name. For example, `@Table("accounts")` only names the table.
2. A strategy on `@Column` applies to that property.
3. A strategy on `@Table` supplies the table name and the default for its columns.
4. Kronos uses `Kronos.tableNamingStrategy` for remaining table names and `Kronos.fieldNamingStrategy` for remaining column names.

## Fix a built-in strategy at compile time

`INHERIT` continues to the next applicable strategy. `NONE` keeps the declared Kotlin name, even if the enclosing strategy would change it.

```kotlin
import com.kotlinorm.annotations.Column
import com.kotlinorm.annotations.Table
import com.kotlinorm.beans.config.NamingStrategy
import com.kotlinorm.interfaces.KPojo

@Table(naming = NamingStrategy.LINE_HUMP)
data class UserProfile(
    val displayName: String? = null,
    @Column(naming = NamingStrategy.NONE) val externalId: Long? = null,
    @Column("login") val loginName: String? = null
) : KPojo
```

The compiler maps `UserProfile` to `user_profile` and `displayName` to `display_name`. The column override preserves `externalId`. The explicit column name for `loginName` is `login`.

## Define a custom strategy

Use `namingWith` to reference a Kotlin `object` implementing `KronosNamingStrategy`. The generated initializer calls this object directly. `k2db` converts Kotlin names to database identifiers and `db2k` converts them back.

```kotlin
import com.kotlinorm.annotations.Column
import com.kotlinorm.annotations.Table
import com.kotlinorm.beans.config.NamingStrategy
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.KronosNamingStrategy

object TenantNaming : KronosNamingStrategy {
    override fun k2db(name: String): String = "tenant_" + name
    override fun db2k(name: String): String = name.removePrefix("tenant_")
}

@Table(namingWith = TenantNaming::class)
data class AuditLog(
    val eventId: Long? = null,
    @Column(naming = NamingStrategy.LINE_HUMP) val eventType: String? = null
) : KPojo
```

The table is `tenant_AuditLog`. Its columns are `tenant_eventId` and `event_type`. To apply the prefix to just one property, place `@Column(namingWith = TenantNaming::class)` on that property and omit the table strategy.

## Set global defaults

Both settings default to `NamingStrategy.NONE`. Configure them independently before using your models. This example converts table names to lowercase with underscores and preserves property names.

```kotlin
import com.kotlinorm.Kronos
import com.kotlinorm.beans.config.NamingStrategy

Kronos.tableNamingStrategy = NamingStrategy.LINE_HUMP
Kronos.fieldNamingStrategy = NamingStrategy.NONE
```

`Kronos.lineHumpNamingStrategy` and `Kronos.noneNamingStrategy` refer to `NamingStrategy.LINE_HUMP` and `NamingStrategy.NONE` respectively.

Entities that inherit global settings read them at creation. Changing a setting affects new instances. Existing instances keep their mappings.
