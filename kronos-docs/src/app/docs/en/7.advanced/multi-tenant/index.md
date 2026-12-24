{% import "../../../macros/macros-en.njk" as $ %}
{{ NgDocActions.demo("AnimateLogoComponent", {container: false}) }}

## Choose a data source per tenant

Kronos reads the default data source from `Kronos.dataSource`, a function that returns a `KronosConnector`. In a multi-tenant application, register one wrapper for each tenant during application startup and resolve the wrapper that matches the current request.

```kotlin group="Tenant source" name="kotlin" icon="kotlin"
import com.kotlinorm.Kronos
import com.kotlinorm.wrappers.KronosJdbcConnector
import com.kotlinorm.interfaces.KronosConnector
import javax.sql.DataSource

val dataSourceMap = mutableMapOf<String, KronosConnector>()

fun registerTenantDataSources(tenant1: DataSource, tenant2: DataSource) {
    dataSourceMap["tenant1"] = KronosJdbcConnector(tenant1)
    dataSourceMap["tenant2"] = KronosJdbcConnector(tenant2)
}

fun tenantWrapper(tenantId: String): KronosConnector =
    dataSourceMap[tenantId]
        ?: throw IllegalArgumentException("No data source found for tenant: $tenantId")
```

`KronosJdbcConnector` takes a JDBC `DataSource` and infers the database type from metadata. If your project already implements `KronosConnector`, store that implementation in the same registry.

## Spring request routing

In a servlet request, set `Kronos.dataSource` to read the tenant ID from the current request context. Kronos calls without an explicit wrapper can then use the default wrapper.

```kotlin group="Spring tenant" name="kotlin" icon="kotlin"
import com.kotlinorm.Kronos
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes

fun configureKronosTenantSource() {
    Kronos.dataSource = {
        val request = (RequestContextHolder.getRequestAttributes() as ServletRequestAttributes).request
        val tenantId = request.getHeader("tenantId") ?: error("Missing tenantId header")
        tenantWrapper(tenantId)
    }
}

@RestController
class UserController {
    @GetMapping("/users")
    fun getUsers(pi: Int, ps: Int): PageResult<User> {
        return User().select().page(pi, ps).withTotal().toList()
    }
}
```

## Use a tenant data source in asynchronous work

On the request thread, verify that the caller may access the tenant and resolve the wrapper with `Kronos.dataSource()`. Capture that instance in the task so the worker does not need the request. Pass only the wrapper, never an active JDBC connection or transaction.

`KronosConnector` is a Kotlin type alias for `KronosDataSourceWrapper`. Use `with(wrapper)` to share one wrapper across multiple calls.

```kotlin group="Tenant context" name="kotlin" icon="kotlin"
import com.kotlinorm.Kronos
import com.kotlinorm.interfaces.KronosConnector
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor

context(_: KronosConnector)
fun findUsers() = User().select().toList()

fun loadUsersAsync(executor: Executor): CompletableFuture<List<User>> {
    val wrapper = Kronos.dataSource()
    return CompletableFuture.supplyAsync({
        with(wrapper) {
            findUsers()
        }
    }, executor)
}
```

## Which data source does a call use?

Kotlin resolves context parameters at the call site. An ordinary function does not inherit its caller’s `with` scope. Here, `findGlobalUsers()` still uses the global provider and may fail on a worker thread if that provider needs a request.

```kotlin group="Routing" name="kotlin" icon="kotlin"
fun findGlobalUsers() = User().select().toList()

with(wrapper) {
    User().select().toList()         // Current tenant
    findUsers()                      // Current tenant via a context parameter
    findGlobalUsers()                // Global provider
    User().select().toList(archive)  // Explicit argument wins
}
```

Queries, pagination, constructor projections, writes and transactions all support this syntax. For DDL, use `schema` directly inside `with(wrapper)`. Start and finish any transaction on the worker thread.

```kotlin group="Tenant transaction" name="kotlin" icon="kotlin"
fun renameUser(wrapper: KronosConnector, id: Int, name: String) =
    with(wrapper) {
        Kronos.transact {
            User(id = id).update()
                .set { it.name = name }
                .by { it.id }
                .execute()
        }
    }
```

To explicitly use the global route inside `with(wrapper)`, name the argument, as in `query.toList<User>(wrapper = null)`. A positional `null` can be ambiguous because the generic overload also accepts a type descriptor.

## Select a tenant in a coroutine

Resolve `Kronos.dataSource()` on the request thread and pass the wrapper to the function below. Kotlin supplies the context argument at the call site. Even if the coroutine resumes on another thread, `findTenantUsers()` still uses that wrapper. A regular `suspend fun` without a `context` declaration still uses the global route for queries without an explicit wrapper.

```kotlin group="Coroutine routing" name="kotlin" icon="kotlin"
import com.kotlinorm.interfaces.KronosConnector
import com.kotlinorm.orm.select.select
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

context(_: KronosConnector)
suspend fun findTenantUsers(): List<User> =
    withContext(Dispatchers.IO) {
        User().select().toList()
    }

suspend fun loadUsers(wrapper: KronosConnector): List<User> =
    with(wrapper) { findTenantUsers() }
```

A wrapper can cross threads. An active JDBC transaction stays on its original thread. For atomic operations, start the {{ $.keyword("database/transactions", ["transaction"]) }} after switching dispatchers.

## Solon request routing

Solon applications can use the same pattern. Read the tenant ID from `Context`, resolve the wrapper, and pass it to the operation inside the handler.

```kotlin group="Solon tenant" name="kotlin" icon="kotlin"
import org.noear.solon.Solon

fun main(args: Array<String>) {
    Solon.start(DemoApp::class.java, args) { app ->
        app.get("/users") { ctx ->
            val tenantId = ctx.header("tenantId") ?: error("Missing tenantId header")
            val wrapper = tenantWrapper(tenantId)
            val pi = ctx.param("pi").toInt()
            val ps = ctx.param("ps").toInt()

            User()
                .select()
                .page(pi, ps)
                .withTotal()
                .toList(wrapper)
        }
    }
}
```

The same rule applies in other frameworks: create or register wrappers during application startup, resolve the tenant wrapper from request data, and either return it from `Kronos.dataSource` or pass it to the operation.
