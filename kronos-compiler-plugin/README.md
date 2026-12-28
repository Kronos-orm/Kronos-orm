# Module kronos-compiler-plugin

The Kronos Kotlin compiler plugin uses FIR for SQL expression resolution, generated declarations and diagnostics. The backend emits platform metadata and completes declarations that depend on final storage or output symbols.

## Architecture

| Source directory | Responsibility |
| --- | --- |
| `fir/transformers` | Dispatch resolved callbacks for predicates, projections, sorting, references, assignments and insert-select |
| `fir/dsl` and `fir/resolvers` | Preserve callback control flow, resolve column ownership, validate SQL operations and interpret entity annotations |
| `fir/entity` and `fir/generators` | Declare KPojo members, build their bodies and descriptors, and supply omitted result metadata for typed query functions |
| `fir/projection` and `fir/ide` | Infer result and context types, refine calls and expose navigation sources |
| `fir/platform` | Resolve direct Native initialization calls against the generated aggregate |
| `model` and `utils` | Share column mapping rules, runtime symbol identities and Kotlin API names |
| `backend/transformers` | Collect final type roots by file, handle direct query task construction, bind physical storage and link generated projection symbols |
| `backend/generators` and `backend/resolvers` | Materialize dynamic projections, complete unresolved members, emit JVM provider fragments and link Native target dependencies |

For example, `User().filter { it.age >= 18 }.map { it.name }` resolves the predicate and selector while FIR still has the original lambda scopes. The generated projection gets its physical class and accessor symbols when the backend knows the output file. A typed call such as `task.firstOrNull<User>()` receives a nullable descriptor unless the caller already supplied metadata.

### Entity implementation timing

Member lookup declares signatures without resolving field initializers. During batch compilation, the resolved class checker looks up Kotlin’s generated members and fills the bodies and initializers owned by Kronos. This is a per-class operation. IDE diagnostics leave generated declarations unchanged. The `resolvedEntityMembers` fixture checks the members before the Kronos backend can complete them.

### Native registration

Gradle emits target-specific dependency calls as Kotlin source. The common aggregate receives one local registration call from the backend. Other compiler clients can supply explicit dependency entry names. Kotlin Toolchain generates its shared registration source independently.

## Build And Test

```sh
scripts/run build build -m kronos-compiler-plugin -p jvm
scripts/run build test -m kronos-compiler-plugin -p jvm
scripts/run build test -m kronos-compiler-plugin -p jvm --include-classes='*KPojoGeneratedBodiesBoxTest'
```

Production code uses the Kotlin compiler API as a compile-only dependency. Kotlinx Serialization is a cross-platform test dependency managed by the root version catalog. The registrar and command-line processor use static `META-INF/services` entries.

## Editor Integration

[Kotlin External FIR Support (KEFS)](https://github.com/Mr3zee/kotlin-external-fir-support), by Mr3zee, loads this compiler plugin into Kotlin IDE analysis. The shared `.idea/kotlin-plugins.xml` configures the Kronos bundle. The official Kotlin Toolchain IDE plugin imports the repository's `project.yaml` build model.

Run `scripts/run build bootstrap` to prepare the ordinary compiler coordinate for import and its IDE compatibility coordinate. The complete CLI JAR is reused byte-for-byte; `kronos-testing/ide` verifies actual editor types, completion, syntax and diagnostics against the loaded class bytes.
