{% import "../../../macros/macros-zh-CN.njk" as $ %}

**Kronos ORM for Kotlin** 让 OpenIDEA 识别 `select` 返回的字段。把 `id` 命名为 `uid` 后，在 `row.` 后调用补全，可以找到 `uid: Int?`。

<a id="download"></a>

## 下载与安装

[插件下载与版本说明](https://github.com/Kronos-orm/Kronos-openidea-plugin/releases) · [GitHub 项目](https://github.com/Kronos-orm/Kronos-openidea-plugin) · {{ $.keyword("resources/kefs", ["IntelliJ IDEA 用户请看 KEFS"]) }}

先按 {{ $.keyword("getting-started/installation", ["安装"]) }} 为 Kotlin/JVM 模块配置 Kronos `{{ $.kronosVersion() }}` 和 Kotlin `2.5.0`。使用下方的方括号语法时，在该模块启用 `-Xcollection-literals`。

使用本地开发包时，先按包内说明准备 JDK 21、Python 3.10 或更高版本及 `kronos-openidea` 启动器，并为目标模块配置匹配的编译器插件和依赖。然后在 OpenIDEA 中完成以下操作。

1. 打开 **Settings → Plugins → Install Plugin from Package File…**，选择安装目录下的 `plugin/plugin.toml`。
2. 核对 `process:kronos-openidea` 指向的启动器路径，只对信任的项目授权。
3. 打开模块中的 Kotlin 文件，在 **Settings → Languages & Frameworks → Language Servers** 中确认 `kronos-openidea` 正在运行。

## 试试投影补全

把下面的代码放进 Kotlin 源文件。只需打开文件即可检查类型，无需连接数据库或调用函数。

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

| 在编辑器中操作 | 应看到的结果 |
| --- | --- |
| 在 `row.` 后调用补全 | 投影属性有 `uid` 和 `name`，原名 `id` 已由别名取代 |
| 写下 `val uid: Int? = row.uid` | `uid` 保留 `Person.id` 的类型 `Int?` |
| 对 `row.uid` 中的 `uid` 使用“转到声明” | 定位到 `uid` 的来源，具体打开的位置取决于语言服务实现 |
| 将别名从 `uid` 改为 `personId` | 原来的 `row.uid` 标出未解析引用，改用 `row.personId` 即可 |

更多示例见 {{ $.keyword("query/select", ["查询"]) }}。

## 编译通过，编辑器却把 row 推断成 Person

检查当前模块是否加载了插件，并确认启动器使用的依赖与项目一致。若开发包已通过 `KRONOS_KOTLIN_LSP` 启动 JetBrains Kotlin 语言服务，请只在 **This project → Kotlin** 中选择 **None**，保留 `kronos-openidea`，避免两个服务同时报告诊断。未配置该变量时，保持常规 Kotlin 服务开启。移除开发包前，将该项目的 Kotlin 服务恢复为 **Auto**。
