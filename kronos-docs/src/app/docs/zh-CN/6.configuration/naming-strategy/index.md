{% import "../../../macros/macros-zh-CN.njk" as $ %}

## 表名和列名的优先级

Kronos 按以下顺序分别确定表名和每一列的名称。

1. `@Table("accounts")` 指定表名，`@Column("login")` 只指定所在列的名称。
2. 其余名称遵循实体上的 `@Naming` 或 `@NamingWith`。同一实体同时使用这两个注解会触发编译错误。
3. 实体没有指定策略时，表名使用 `Kronos.tableNamingStrategy`，列名使用 `Kronos.fieldNamingStrategy`。

## 在编译期固定内置策略

多个应用共享实体时，可以用 `@Naming` 固定映射，避免应用的全局配置改变该实体的表名和列名。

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

编译器将 `UserProfile` 映射为 `user_profile`，将 `displayName` 映射为 `display_name`。显式指定的列名仍为 `login`。如果全局配置使用下划线命名，而这个实体需要保留原名，可以使用 `@Naming(NamingStrategy.NONE)`。

## 自定义命名策略

给 `@NamingWith` 传入实现 `KronosNamingStrategy` 的 Kotlin `object`。生成的初始化代码直接调用该对象。`k2db` 将 Kotlin 名称转为数据库名称，`db2k` 负责反向转换。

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

这里的表名为 `app_AuditLog`，列名为 `app_eventId`。

## 设置全局默认值

两项配置默认为 `NamingStrategy.NONE`。在使用实体前可以分别设置表名和列名策略。例如，让表名使用小写加下划线，列名保留属性原名。

```kotlin
import com.kotlinorm.Kronos
import com.kotlinorm.beans.config.NamingStrategy

Kronos.tableNamingStrategy = NamingStrategy.LINE_HUMP
Kronos.fieldNamingStrategy = NamingStrategy.NONE
```

`Kronos.lineHumpNamingStrategy` 和 `Kronos.noneNamingStrategy` 分别对应 `NamingStrategy.LINE_HUMP` 和 `NamingStrategy.NONE`。

即使全局配置选择了内置枚举，实体也会在创建时读取当前配置。切换全局策略会影响随后创建的实例。已有实例保留原来的映射。要让编译器直接生成固定名称，请在实体上使用 `@Naming`。
