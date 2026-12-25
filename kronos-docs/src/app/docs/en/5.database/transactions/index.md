{% import "../../../macros/macros-en.njk" as $ %}
{{ NgDocActions.demo("AnimateLogoComponent", {container: false}) }}

## Transaction

Use `Kronos.transact` to run multiple database operations in one transaction. The block returns its last expression, commits when it completes, and rolls back when an exception leaves the block.

## {{ $.title("Kronos.transact")}} transaction entry

`Kronos.transact` uses an explicit wrapper first, then the Kotlin context at the call site, then the global `Kronos.dataSource`. Passing a wrapper to `transact(wrapper)` only selects the transaction wrapper. Pass the same instance to each operation or enclose the entire transaction in `with(wrapper)`.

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

Kotlin infers the result type from the last expression, including nullable results.

```kotlin group="Transaction 2" name="return value" icon="kotlin"
fun createUser(): String {
    return transact {
        User(name = "Ada").insert().execute()
        "ok"
    }
}
```

## JDBC transactions in coroutines

`KronosJdbcWrapper` stores its transaction connection in a `ThreadLocal`. Switch to `Dispatchers.IO` before opening the transaction and run the whole block synchronously. Finish suspending network calls beforehand. Do not launch child coroutines for SQL that must commit together.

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

## Spring @Transactional

Give Spring’s `DataSourceTransactionManager` the underlying data source. Configure Kronos once at startup with a `TransactionAwareDataSourceProxy` for that same data source.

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

Call the synchronous method through the Spring proxy. In a coroutine use `withContext(Dispatchers.IO) { userService.createUsers() }`. Let Spring commit or roll back. If you also need nested `Kronos.transact` calls, use a {{ $.keyword("database/custom-wrapper", ["custom wrapper"]) }} that delegates to `TransactionTemplate` so the plain JDBC wrapper cannot commit early.

## Roll back on exception

When the block throws, the JDBC wrapper rolls back the transaction and rethrows the exception.

```kotlin group="Rollback" name="kotlin" icon="kotlin"
Kronos.transact {
    User(name = "Ada").insert().execute()
    error("stop this transaction")
}
```

## Nested transactions reuse the connection

Nested `Kronos.transact` blocks on `KronosJdbcWrapper` reuse the active transaction connection. The outer transaction owns the final commit or rollback.

```kotlin group="Nested" name="kotlin" icon="kotlin"
Kronos.transact {
    User(name = "Ada").insert().execute()

    Kronos.transact {
        User(id = 1).update().set { it.name = "Ada Lovelace" }.where().execute()
    }
}
```

## Isolation and timeout

Pass `TransactionIsolation` and `timeout` to configure the transaction. The timeout value is in seconds.

The JDBC wrapper checks the deadline before preparing a statement and before committing. Expiration raises an exception and triggers a rollback attempt. A transaction timeout of zero expires immediately. Use `null` for no deadline. Setting `queryTimeoutSeconds = 0` leaves the transaction deadline in effect. If rollback fails, the wrapper skips state restoration and calls `discardConnection`, which defaults to JDBC `abort`. You can configure this hook to evict the connection through your pool.

```kotlin group="Options" name="kotlin" icon="kotlin"
import com.kotlinorm.enums.TransactionIsolation

Kronos.transact(
    isolation = TransactionIsolation.READ_COMMITTED,
    timeout = 30
) {
    User(name = "Ada").insert().execute()
}
```

Available isolation values are `READ_UNCOMMITTED`, `READ_COMMITTED`, `REPEATABLE_READ`, and `SERIALIZABLE`.

> **Note**
> Android/JVM SQLite transaction behavior is documented in {{ $.keyword("database/android-sqlite", ["Android SQLite"]) }}.

## Savepoints

`TransactionScope` is the transaction block receiver. JDBC wrappers can expose the active connection to `TransactionScope`, which enables `savepoint`, `rollbackToSavepoint`, and `releaseSavepoint`.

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
> Savepoints require a `TransactionScope` backed by a JDBC connection. `KronosJdbcWrapper` provides that connection; custom wrappers should pass their transaction connection when they run the block.
