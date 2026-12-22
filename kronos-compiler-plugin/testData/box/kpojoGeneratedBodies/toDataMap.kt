import com.kotlinorm.annotations.Ignore
import com.kotlinorm.enums.IgnoreAction
import com.kotlinorm.interfaces.KPojo

data class MapUser(
    var id: Int? = null,
    var name: String? = null,
    var age: Int? = null,
    @Ignore([IgnoreAction.TO_MAP])
    var internalNote: String? = null,
    val active: Boolean = true,
) : KPojo

class EmptyExport(@Ignore([IgnoreAction.TO_MAP]) val ignored: String? = null) : KPojo

/**
 * Capture before mutating the source, then mutate the map separately. The generated
 * exporter must retain declaration order, box primitive fields, keep explicit nulls,
 * and never share a mutable snapshot between calls.
 */
fun box(): String {
    val row = MapUser(1, "Ada", 36, "hidden")
    val first = row.toDataMap()
    row.name = null
    val second = row.toDataMap()

    if (first.keys.toList() != listOf("id", "name", "age", "active")) return "Fail: export order $first"
    if (first["id"] != 1 || first["age"] != 36 || first["active"] != true) return "Fail: field values $first"
    if (first["name"] != "Ada" || "name" !in second || second["name"] != null) return "Fail: snapshots"

    // The caller can patch this map without altering the entity or another query's values.
    first["id"] = 9
    first["extra"] = true
    if (row.id != 1 || second["id"] != 1 || "extra" in second) return "Fail: mutation leaked"
    if ("internalNote" in second) return "Fail: internalNote should be ignored"

    val empty = EmptyExport()
    val patched = empty.toDataMap()
    patched["extra"] = 42
    if (patched.size != 1 || empty.toDataMap().isNotEmpty()) return "Fail: empty export"
    return "OK"
}
