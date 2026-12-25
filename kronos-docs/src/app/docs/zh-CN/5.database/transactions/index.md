{% import "../../../macros/macros-zh-CN.njk" as $ %}
{{ NgDocActions.demo("AnimateLogoComponent", {container: false}) }}

## 事务

使用 `Kronos.transact` 可以把多次数据库操作放入同一个事务。block 返回最后一个表达式，正常结束时提交，异常离开 block 时回滚。

## {{ $.title("Kronos.transact")}}事务入口

`Kronos.transact` 优先使用显式参数，其次使用调用处的 Kotlin 上下文，最后才解析全局 `Kronos.dataSource`。给 `transact(wrapper)` 传参只指定了事务使用的包装器。内部操作也要传入同一个实例，或用 `with(wrapper)` 包住整个事务。

```kotlin group="Transaction 1" name="kotlin" icon="kotlin"
import com.kotlinorm.Kronos.transact

val result = transact {
    User(name = "Ada").insert().execute()
    User(id = 1).update().set { it.name = "Ada Lovelace" }.where().execute()
    "committed"
}

val customResult = transact(wrapper) {
    User(name = "Grace").insert().execute(wrapper)
    "committed on wrapper"
}
```

```kotlin group="Transaction 1" name="signature" icon="kotlin"
fun <T> transact(
    wrapper: KronosDataSourceWrapper? = null,
    isolation: TransactionIsolation? = null,
    timeout: Int? = null,
    block: TransactionScope.() -> T
): T
```

Kotlin 根据最后一个表达式推断返回类型，也支持可空结果。

```kotlin group="Transaction 2" name="return value" icon="kotlin"
fun createUser(): String {
    return transact {
        User(name = "Ada").insert().execute()
        "ok"
    }
}
```

## 协程中的 JDBC 事务

`KronosJdbcWrapper` 通过 `ThreadLocal` 保存当前事务连接。先切到 `Dispatchers.IO`，再同步执行整个事务。请在进入事务前完成需要挂起的网络请求。事务中不要另起协程执行需要共同提交的 SQL。

```kotlin group="Coroutine transaction" name="kotlin" icon="kotlin"
import com.kotlinorm.Kronos
import com.kotlinorm.interfaces.KronosConnector
import com.kotlinorm.orm.insert.insert
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

suspend fun createUsers(wrapper: KronosConnector): Int =
    withContext(Dispatchers.IO) {
        with(wrapper) {
            Kronos.transact {
                val first = User(name = "Ada").insert().execute()
                val second = User(name = "Grace").insert().execute()
                first.affectedRows + second.affectedRows
            }
        }
    }
```

## Spring 的 @Transactional

让 Spring 的 `DataSourceTransactionManager` 使用原始数据源，给 Kronos 传入同一数据源的 `TransactionAwareDataSourceProxy`。在应用启动时配置一次。

```kotlin group="Spring transaction" name="kotlin" icon="kotlin"
import com.kotlinorm.Kronos
import com.kotlinorm.orm.insert.insert
import com.kotlinorm.wrappers.KronosJdbcConnector
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import javax.sql.DataSource

fun configureKronos(pool: DataSource) {
    Kronos.dataSource = KronosJdbcConnector(TransactionAwareDataSourceProxy(pool))
}

@Service
open class UserService {
    @Transactional
    open fun createUsers() {
        User(name = "Ada").insert().execute()
        User(name = "Grace").insert().execute()
    }
}
```

通过 Spring 代理调用上面的同步方法。协程中使用 `withContext(Dispatchers.IO) { userService.createUsers() }`。由 Spring 统一提交或回滚。若还需要在方法内嵌套 `Kronos.transact`，请使用委托给 `TransactionTemplate` 的{{ $.keyword("database/custom-wrapper", ["自定义包装器"]) }}，避免原生 JDBC 包装器提前提交。

## 异常时回滚

block 抛出异常时，JDBC wrapper 会回滚事务，并继续抛出该异常。

```kotlin group="Rollback" name="kotlin" icon="kotlin"
Kronos.transact {
    User(name = "Ada").insert().execute()
    error("stop this transaction")
}
```

## 嵌套事务复用连接

`KronosJdbcWrapper` 上的嵌套 `Kronos.transact` 会复用当前事务连接。最终提交或回滚由外层事务负责。

```kotlin group="Nested" name="kotlin" icon="kotlin"
Kronos.transact {
    User(name = "Ada").insert().execute()

    Kronos.transact {
        User(id = 1).update().set { it.name = "Ada Lovelace" }.where().execute()
    }
}
```

## 隔离级别和超时

通过 `TransactionIsolation` 和 `timeout` 配置事务。`timeout` 的单位是秒。

JDBC 在准备语句和提交前检查事务期限。到期后抛出异常并尝试回滚。事务的 `timeout = 0` 表示立即到期，`null` 表示不设期限。语句的 `queryTimeoutSeconds = 0` 不会取消事务期限。回滚失败时，框架跳过连接状态恢复，并调用 `discardConnection`（默认使用 JDBC `abort`）。使用连接池时可将其配置为连接池的废弃连接操作。

```kotlin group="Options" name="kotlin" icon="kotlin"
import com.kotlinorm.enums.TransactionIsolation

Kronos.transact(
    isolation = TransactionIsolation.READ_COMMITTED,
    timeout = 30
) {
    User(name = "Ada").insert().execute()
}
```

可用隔离级别包括 `READ_UNCOMMITTED`、`READ_COMMITTED`、`REPEATABLE_READ` 和 `SERIALIZABLE`。

> **Note**
> Android/JVM SQLite 的事务行为统一见 {{ $.keyword("database/android-sqlite", ["Android SQLite"]) }}。

## 保存点

`TransactionScope` 是事务 block 的 receiver。JDBC wrapper 可以把当前事务连接传给 `TransactionScope`，从而使用 `savepoint`、`rollbackToSavepoint` 和 `releaseSavepoint`。

```kotlin group="Savepoint" name="kotlin" icon="kotlin"
Kronos.transact {
    User(name = "Ada").insert().execute()
    val point = savepoint("before_status_update")

    try {
        User(id = 1).update().set { it.status = "ACTIVE" }.where().execute()
        releaseSavepoint(point)
    } catch (e: Exception) {
        rollbackToSavepoint(point)
        throw e
    }
}
```

> **Note**
> 保存点需要 `TransactionScope` 持有 JDBC connection。`KronosJdbcWrapper` 会提供该 connection；自定义 wrapper 执行 block 时也应传入自己的事务 connection。
