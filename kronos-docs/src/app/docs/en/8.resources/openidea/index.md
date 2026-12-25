{% import "../../../macros/macros-en.njk" as $ %}

**Kronos ORM for Kotlin** lets OpenIDEA recognize the fields returned by `select`. If you give `id` the alias `uid`, completion after `row.` offers `uid: Int?`.

<a id="download"></a>

## Download and install

[Plugin downloads and release notes](https://github.com/Kronos-orm/Kronos-openidea-plugin/releases) · [GitHub project](https://github.com/Kronos-orm/Kronos-openidea-plugin) · {{ $.keyword("resources/kefs", ["KEFS for IntelliJ IDEA"]) }}

Follow {{ $.keyword("getting-started/installation", ["Installation"]) }} to configure Kronos `{{ $.kronosVersion() }}` and Kotlin `2.5.0` in your Kotlin/JVM module. Enable `-Xcollection-literals` in that module for the bracket syntax below.

For a local development package, follow the bundled instructions to set up JDK 21, Python 3.10 or later, and the `kronos-openidea` launcher. Configure the launcher with the compiler plugin and dependencies for your module. Then open OpenIDEA.

1. Go to **Settings → Plugins → Install Plugin from Package File…** and select `plugin/plugin.toml` in the installation directory.
2. Check the launcher path for `process:kronos-openidea`. Grant permission only for projects you trust.
3. Open a Kotlin file in the module. Under **Settings → Languages & Frameworks → Language Servers**, check that `kronos-openidea` is running.

## Try projection completion

Paste this example into a Kotlin source file. You can inspect the inferred types without connecting to a database or calling the function.

```kotlin name="ProjectionTypes.kt" icon="kotlin"
import com.kotlinorm.annotations.Table
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.select

@Table("people")
data class Person(var id: Int? = null, var name: String? = null) : KPojo

fun projection() {
    val row = Person().select { [it.id.alias("uid"), it.name] }.first()
    val uid: Int? = row.uid
    val name: String? = row.name
    println(uid to name)
}
```

| In the editor | Expected result |
| --- | --- |
| Invoke completion after `row.` | The projected properties are `uid` and `name`. The alias replaces `id`. |
| Assign `val uid: Int? = row.uid` | `uid` retains the `Int?` type of `Person.id`. |
| Use Go to Declaration on `uid` in `row.uid` | The target identifies the source of `uid`. The location depends on the language server. |
| Change the alias from `uid` to `personId` | The editor flags `row.uid` as unresolved. Change it to `row.personId`. |

For more examples, see {{ $.keyword("query/select", ["Select"]) }}.

## The build succeeds but the editor infers Person for row

Check that the plugin is active for this module and that the launcher uses the same dependencies as the project. If the development package starts the JetBrains Kotlin language server through `KRONOS_KOTLIN_LSP`, choose **None** only under **This project → Kotlin** and keep `kronos-openidea` enabled to avoid duplicate diagnostics. If the variable is unset, keep the regular Kotlin service enabled. Restore **Auto** for this project before removing the development package.
