// LANGUAGE: +ExplicitBackingFields

import com.kotlinorm.annotations.Column
import com.kotlinorm.annotations.ColumnType
import com.kotlinorm.annotations.TableIndex
import com.kotlinorm.annotations.Version
import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.enums.KColumnType
import com.kotlinorm.interfaces.KPojo

// This use appears before the class whose inferred field types are needed for the implementation.
private fun snapshot(row: LateRow) = row.toDataMap()

private const val PREFIX = "user_"

@TableIndex(PREFIX + "index", [PREFIX + "age"], concurrently = 2 > 1)
class LateRow : KPojo {
    @Column(PREFIX + "age")
    @ColumnType(KColumnType.INT, 8 + 2)
    val age = 18
    var label = "initial"
        get() = field
    val computed get() = age + 1
}

object SingleRow : KPojo {
    const val CODE = "fixed"
    var id: Int = 0
}

enum class EnumRow(val code: Int) : KPojo {
    FIRST(1)
}

interface Indexed {
    operator fun get(index: Int): String
    operator fun set(index: Int, value: String)
}

class IndexedRow(var label: String = "row") : Indexed, KPojo {
    override fun get(index: Int): String = "$index:$label"
    override fun set(index: Int, value: String) { label = "$index:$value" }
}

/**
 * A singleton and an enum have storage despite not being factory candidates.
 * A source override of another interface's operator must coexist with the
 * KPojo string-keyed operators, and each overload must keep its own behavior.
 */
private fun verifyContractOwners(): String? {
    // Neither the string setter nor hydration may write a static constant.
    SingleRow["CODE"] = "invalid"
    SingleRow.fromMapData<SingleRow>(mapOf("CODE" to "invalid"))
    if (SingleRow["CODE"] != "fixed") return "mutated constant"
    SingleRow["id"] = 9
    if (SingleRow.toDataMap()["id"] != 9) return "missing singleton storage"
    if (EnumRow.FIRST["code"] != 1) return "missing enum storage"
    if (EnumRow.FIRST.__columns.none { it.name == "code" }) return "missing enum column"

    // Exercise both directions so replacing an unrelated source overload also fails.
    val row = IndexedRow()
    row[2] = "indexed"
    if (row["label"] != "2:indexed") return "missing string getter"
    row["label"] = "stored"
    if (row[3] != "3:stored") return "missing string setter"
    return null
}

open class NumberBase<T : Number>(initial: T) {
    val inherited: Number
        field: T = initial
}

class ExplicitRow : NumberBase<Int>(2), KPojo {
    @Version
    val revision: Number
        field: Long = 1L
}

/**
 * Both properties expose Number. The inherited field must use the concrete
 * type bound by the subclass, and the local strategy and storage must use
 * the same Long metadata when reading and writing a revision.
 */
private fun verifyExplicitStorage(): String? {
    val row = ExplicitRow()
    val fields = row.__columns.associateBy { it.name }
    val inherited = fields["inherited"] ?: return "missing inherited number"
    if (inherited.type != KColumnType.INT || inherited.kType != kotlin.reflect.typeOf<Int>()) {
        return "wrong inherited number"
    }
    return verifyVersionStorage(row, fields)
}

/**
 * Check the codec descriptor and optimistic lock against the same stored field.
 * A write through the dynamic setter must then reach both access paths.
 */
private fun verifyVersionStorage(row: ExplicitRow, fields: Map<String, Field>): String? {
    // Metadata and codec selection must agree even though the getter exposes a wider type.
    val revision = fields["revision"] ?: return "missing revision"
    if (revision.type != KColumnType.BIGINT || revision.kType != kotlin.reflect.typeOf<Long>()) {
        return "wrong revision type"
    }
    if (revision.typeInfo?.type?.key != "kotlin.Long") return "wrong stored descriptor"
    if (row.__optimisticLock.field.kType != revision.kType) return "wrong version strategy"
    row["revision"] = 3L
    if (row.revision != 3L || row.toDataMap()["revision"] != 3L) return "wrong explicit storage"
    return null
}

class EntityContainer {
    class NestedRow(val value: String = "nested") : KPojo
}

/**
 * Verify inherited generic metadata on a local class. The parent is local too,
 * so a package-level lookup cannot resolve it. Only the child's own physical
 * storage can participate in its direct map reads and writes.
 */
private fun verifyScopedRows(): String? {
    class LocalPayload
    open class LocalBase<T, P> {
        @Column("parent_value")
        var inherited: T? = null
        var history: List<P?> = emptyList()
    }
    class LocalRow(val id: Int = 1, val payload: LocalPayload? = null) : LocalBase<Long, LocalPayload>(), KPojo

    verifyNestedStorage()?.let { return it }
    val local = LocalRow()
    val field = local.__columns.singleOrNull { it.name == "inherited" } ?: return "missing local parent"
    if (field.columnName != "parent_value" || field.kType != kotlin.reflect.typeOf<Long?>()) {
        return "wrong local parent type or column"
    }
    verifyPayloadTypes<LocalPayload>(local)?.let { return it }
    if (field.typeInfo?.type?.key != "kotlin.Long") return "lost sibling descriptor"
    local["id"] = 2
    if (local.toDataMap()["id"] != 2) return "missing local storage"
    return null
}

/** The nested declaration has its own storage, independent of the local row. */
private fun verifyNestedStorage(): String? {
    val nested = EntityContainer.NestedRow()
    nested["value"] = "updated"
    if (nested.toDataMap()["value"] != "updated") return "missing nested storage"
    return null
}

/**
 * Verify that a classifier with no stable key retains its exact local type both
 * directly and as a generic argument. Reification keeps the local class at the call site.
 */
private inline fun <reified LocalPayload> verifyPayloadTypes(local: KPojo): String? {
    // The local classifier has no stable descriptor key, including after
    // substitution into the inherited list. Both fields retain exact KTypes.
    val payload = local.__columns.single { it.name == "payload" }
    val history = local.__columns.single { it.name == "history" }
    if (payload.typeInfo != null || payload.kType != kotlin.reflect.typeOf<LocalPayload?>()) {
        return "unstable local payload metadata"
    }
    if (history.typeInfo != null || history.kType != kotlin.reflect.typeOf<List<LocalPayload?>>()) {
        return "unstable inherited element metadata"
    }
    return null
}

/**
 * Confirm that storage access uses resolved types and distinguishes a custom getter
 * with a field from a purely computed property. Preserve the source-level val contract.
 */
fun box(): String {
    verifyContractOwners()?.let { return it }
    verifyScopedRows()?.let { return it }
    verifyExplicitStorage()?.let { return it }
    val row = LateRow()
    verifyLateMetadata(row)?.let { return it }
    if ("computed" in snapshot(row)) return "computed has no storage"

    // Generated accessors write real storage without changing Kotlin's public property contract.
    row["age"] = 21
    row["label"] = "updated"
    if (row.age != 21 || row.computed != 22 || row["label"] != "updated") return "wrong storage"
    return if (snapshot(row)["age"] == 21) "OK" else "wrong snapshot"
}

/** Verify the late-inferred property type, computed index columns and scalar annotation arguments. */
private fun verifyLateMetadata(row: LateRow): String? {
    val age = row.__columns.singleOrNull { it.name == "age" } ?: return "missing age"
    if (age.columnName != "user_age" || age.kType != kotlin.reflect.typeOf<Int>()) return "wrong metadata"
    // Kotlin evaluates scalar arguments and each element of the annotation array.
    val index = row.__tableIndexes.singleOrNull() ?: return "missing index"
    if (age.length != 10 || !index.concurrently || index.columns.singleOrNull() != "user_age") {
        return "incorrect constant expression"
    }
    return null
}
