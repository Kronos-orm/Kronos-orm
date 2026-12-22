{% import "../../../macros/macros-zh-CN.njk" as $ %}

## 表名和列名的优先级

`@Table` 和 `@Column` 的参数相同，默认值为 `name = ""`、`naming = NamingStrategy.INHERIT` 和 `namingWith = KronosNamingStrategy::class`。默认情况下，注解没有指定名称或自定义策略。

1. 非空的 `name` 直接指定表名或列名。例如，`@Table("accounts")` 只指定表名。
2. `@Column` 的策略只作用于当前属性。
3. `@Table` 的策略作用于表名，也作为各列的默认策略。
4. 仍未确定的表名使用 `Kronos.tableNamingStrategy`，列名使用 `Kronos.fieldNamingStrategy`。

## 在编译期固定内置策略

`INHERIT` 继续查找下一层策略。`NONE` 直接保留 Kotlin 原名，即使上层策略会转换名称。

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

编译器将 `UserProfile` 映射为 `user_profile`，将 `displayName` 映射为 `display_name`。列策略让 `externalId` 保留原名，`loginName` 则使用显式列名 `login`。

## 自定义命名策略

通过 `namingWith` 引用实现 `KronosNamingStrategy` 的 Kotlin `object`。生成的初始化代码直接调用该对象。`k2db` 将 Kotlin 名称转为数据库名称，`db2k` 负责反向转换。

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

表名为 `tenant_AuditLog`，两列分别为 `tenant_eventId` 和 `event_type`。如果只想为某一列加前缀，可省略表策略，在对应属性上使用 `@Column(namingWith = TenantNaming::class)`。

## 设置全局默认值

两项配置默认为 `NamingStrategy.NONE`。在使用实体前可以分别设置表名和列名策略。例如，让表名使用小写加下划线，列名保留属性原名。

```kotlin
import com.kotlinorm.Kronos
import com.kotlinorm.beans.config.NamingStrategy

Kronos.tableNamingStrategy = NamingStrategy.LINE_HUMP
Kronos.fieldNamingStrategy = NamingStrategy.NONE
```

`Kronos.lineHumpNamingStrategy` 和 `Kronos.noneNamingStrategy` 分别对应 `NamingStrategy.LINE_HUMP` 和 `NamingStrategy.NONE`。

继承全局策略的实体在创建时读取当前配置。切换全局策略会影响随后创建的实例。已有实例保留原来的映射。
