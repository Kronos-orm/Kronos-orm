{% import "../../../macros/macros-zh-CN.njk" as $ %}
{{ NgDocActions.demo("AnimateLogoComponent", {container: false}) }}

## 按租户选择数据源

Kronos 会从 `Kronos.dataSource` 读取默认数据源。该属性是一个返回 `KronosConnector` 的函数。多租户应用可以在启动阶段为每个租户注册一个 wrapper，并在请求进入时解析当前租户对应的 wrapper。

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

`KronosJdbcConnector` 接收 JDBC `DataSource`，并从数据库元数据推断数据库类型。如果项目已经有自己的 `KronosConnector` 实现，也可以直接放入同一个注册表。

## Spring 请求路由

在 servlet 请求中，可以让 `Kronos.dataSource` 从当前请求上下文读取租户 ID。没有显式传入 wrapper 的 Kronos 调用随后会使用默认 wrapper。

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

## 在异步任务中使用租户数据源

在请求线程上确认当前用户有权访问目标租户，再调用 `Kronos.dataSource()` 取得对应的包装器。把这个实例交给异步任务，避免在工作线程上读取请求对象。只传包装器，不传正在使用的 JDBC 连接或事务。

`KronosConnector` 是 `KronosDataSourceWrapper` 的 Kotlin 类型别名。用 `with(wrapper)` 包住一组操作，就能省去每次调用的包装器参数。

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

## 哪个数据源会生效

Kotlin 在调用位置解析上下文参数。普通函数不会继承调用方的 `with` 作用域。下面的 `findGlobalUsers()` 仍会访问全局数据源，如果全局路由依赖请求对象，在异步线程上就可能失败。

```kotlin group="Routing" name="kotlin" icon="kotlin"
fun findGlobalUsers() = User().select().toList()

with(wrapper) {
    User().select().toList()         // 当前租户
    findUsers()                      // 通过上下文参数传入当前租户
    findGlobalUsers()                // 全局数据源
    User().select().toList(archive)  // 显式参数优先
}
```

查询、分页、构造器投影、写入和事务都支持这种写法。表结构操作在 `with(wrapper)` 内直接使用 `schema`。如果需要事务，在工作线程内开启并完成它。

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

在 `with(wrapper)` 中如需明确选择全局路由，使用具名参数 `wrapper = null`。例如 `query.toList<User>(wrapper = null)`。泛型重载还可以接收类型描述，单独传位置参数 `null` 可能产生歧义。

## 在协程中选择租户

在请求线程上先调用 `Kronos.dataSource()`，再将返回的包装器传入下面的函数。Kotlin 在调用处提供上下文参数，所以挂起后即使换了线程，`findTenantUsers()` 仍会使用同一包装器。普通的 `suspend fun` 如果省略 `context` 声明，内部无参查询仍会使用全局路由。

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

包装器可以跨线程传递，已经打开的 JDBC 事务连接仍绑定在原线程上。需要原子读写时，请在切换线程后再开启{{ $.keyword("database/transactions", ["事务"]) }}。

## Solon 请求路由

Solon 应用可以使用同一模式：从 `Context` 读取租户 ID，解析 wrapper，并在 handler 中传给操作。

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

其他框架也遵循同一规则：应用启动时创建或注册 wrapper，从请求信息解析租户 wrapper，然后从 `Kronos.dataSource` 返回它，或显式传给本次操作。
