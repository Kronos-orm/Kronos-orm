# Kronos Native build plugin

The root `project.yaml` registers this local Kotlin Toolchain plugin.
Its `generateNativeMetadata` task generates main and test entry points for Native
and JVM service descriptors for the corresponding source sets. The main entry
collects providers from `dependencyMetadata`. The test entry calls the main
aggregate before registering its own provider.

The release scripts package Core's generated `META-INF/kronos/native-metadata-v1.tsv`
in the root metadata JAR. JVM service descriptors are already attached to their
respective resource fragments by `plugin.yaml`.

`native-targets.json` lists the Native targets declared by the Core, Syntax and
Logging modules. Kotlin Toolchain compiles and publishes their platform artifacts.
Only modules that generate provider metadata need to enable this plugin.

Shared Kotlin, JDK and publishing settings live in `templates/common.module-template.yaml`.
Runtime consumer modules declare the compiler dependency and module coordinate through
`settings.kotlin.compilerPlugins.options`; provider names are derived automatically.
`templates/kronos-runtime.module-template.yaml` keeps compilation-wide provider emission non-incremental.
Run repository commands through `scripts/run build`, and stage releases through `scripts/run release`.

See the official [local plugin structure](https://kotlin-toolchain.org/latest/user-guide/plugins/topics/structure/).
