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

class ManualExport(val id: Int) : KPojo {
    var calls = 0
    override fun toDataMap(): MutableMap<String, Any?> {
        calls++
        return mutableMapOf("id" to id + 10)
    }
}

class CustomReader(val id: Int) : KPojo {
    override fun get(name: String): Any? = -1
}

/** The first packed size includes an array, a custom getter, a null, and ignored storage. */
class MixedExport(val bytes: ByteArray, val id: Int = 1) : KPojo {
    @Ignore([IgnoreAction.TO_MAP])
    val hidden = "internal"
    var stored: String = "original"
        get() = field.uppercase()
    val active = true
    var note: String? = null
}

/** Thirteen exports cross the default JVM table's first resize threshold. */
class WideExport : KPojo {
    val a = 1
    val b = 2
    val c = 3
    val d = 4
    val e = 5
    val f = 6
    @Ignore([IgnoreAction.TO_MAP])
    val hidden = -1
    val g = 7
    val h = 8
    val i = 9
    val j = 10
    val k = 11
    val l = 12
    var m: Int? = null
}

/**
 * Capture before mutating the source, then mutate the map separately. The generated
 * exporter must retain declaration order, box primitive fields, keep explicit nulls,
 * and never share a mutable snapshot between calls.
 */
fun box(): String {
    val row = MapUser(1, "Ada", 36, "hidden")
    val first = row.toDataMap()
    // Cascade lookups follow map export policy even if get(name) has different semantics.
    val manual = ManualExport(3)
    if (manual.__kExportValue("id") != 13 || manual.calls != 1) return "Fail: exporter bypassed"
    if (CustomReader(4).__kExportValue("id") != 4) return "Fail: used dynamic reader"
    for (key in listOf("id", "internalNote", "name", "active", "absent")) {
        if (row.__kExportValue(key) != first[key]) return "Fail: single export $key"
    }
    row.name = null
    if (row.__kExportValue("name") != null) return "Fail: stale name"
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
    return verifyMixedExport() ?: verifyWideExport()
}

/**
 * A packed row owns its container but retains the source object references. A
 * patch can change types and a live view can outlast later exports of the entity.
 */
private fun verifyMixedExport(): String? {
    val bytes = byteArrayOf(1, 2)
    val row = MixedExport(bytes)
    val first = row.toDataMap()
    row.stored = "changed"
    row.note = "visible"
    val next = row.toDataMap()
    if (first["bytes"] !== bytes || next["bytes"] !== bytes) return "Fail: array was copied or spread"
    if (first["stored"] != "original" || next["stored"] != "changed") return "Fail: storage or order"
    if ("note" !in first || first["note"] != null || next["note"] != "visible") return "Fail: null snapshot"
    first["stored"] = 17
    val live = first.keys
    first["extra"] = 20
    if (live.toList() != listOf("bytes", "id", "stored", "active", "note", "extra")) return "Fail: live keys"
    if (first["stored"] != 17 || next["stored"] != "changed" || "extra" in next) return "Fail: shared array"
    return null
}

/**
 * The initial capacity is only a hint. After adding enough entries to grow the
 * map, the original prefix must retain its order and a new export must still
 * reflect exactly the entity's current values, including previously null ones.
 */
private fun verifyWideExport(): String {
    val row = WideExport()
    val first = row.toDataMap()
    val names = ('a'..'m').map { it.toString() }
    if (first.keys.toList() != names || first["m"] != null) return "Fail: wide export $first"

    // Replacing an existing key must not move it behind appended keys.
    repeat(32) { first["extra$it"] = it }
    first["a"] = 99
    row.m = 13
    if (first.keys.take(names.size) != names) return "Fail: order changed after growth"
    val next = row.toDataMap()
    if (next.keys.toList() != names || next.values.toList() != (1..13).toList()) return "Fail: snapshot $next"
    return "OK"
}
