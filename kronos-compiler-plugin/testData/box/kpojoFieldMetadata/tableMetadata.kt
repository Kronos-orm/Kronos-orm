import com.kotlinorm.annotations.Table
import com.kotlinorm.annotations.TableIndex
import com.kotlinorm.interfaces.KPojo

@Table("tb_indexed_user")
@TableIndex("idx_name", ["name"], "UNIQUE")
@TableIndex(name = "idx_age_name", columns = ["age", "name"], method = "BTREE")
data class IndexedUser(
    var id: Int? = null,
    var name: String? = null,
    var age: Int? = null,
) : KPojo

private const val TABLE = "events"
private const val EVENT_TABLE = TABLE
private const val TENANT = "tenant"
private const val ONLINE = true

@Table(EVENT_TABLE)
@TableIndex("idx_event", arrayOf(TENANT, "id"), concurrently = ONLINE)
class IndexedEvent(val id: Long = 0, val tenant: String = "") : KPojo

/**
 * Verify independent table and index generation for literals and references.
 * Both the column list and every field must use the same resolved table name.
 * Array syntax must preserve the original order of compound index columns.
 */
fun box(): String {
    val event = IndexedEvent(1L, "primary")
    if (event.__tableName != "events" || event.__columns.map { it.tableName } != listOf("events", "events")) {
        return "Fail: const table name"
    }
    val index = event.__tableIndexes.singleOrNull() ?: return "Fail: missing event index"
    if (!index.concurrently || !index.columns.contentEquals(arrayOf("tenant", "id"))) {
        return "Fail: arrayOf index or const flag"
    }

    // Keep the original literal and named-argument cases as independent checks.
    val user = IndexedUser()
    val indexes = user.__tableIndexes
    val unique = indexes.singleOrNull { it.name == "idx_name" }
    val compound = indexes.singleOrNull { it.name == "idx_age_name" }

    return when {
        user.__tableName != "tb_indexed_user" -> "Fail: table name was ${user.__tableName}"
        indexes.size != 2 -> "Fail: index count was ${indexes.size}"
        unique == null -> "Fail: missing idx_name"
        !unique.columns.contentEquals(arrayOf("name")) -> "Fail: idx_name columns were ${unique.columns.joinToString()}"
        unique.type != "UNIQUE" -> "Fail: idx_name type was ${unique.type}"
        compound == null -> "Fail: missing idx_age_name"
        !compound.columns.contentEquals(arrayOf("age", "name")) -> "Fail: compound columns were ${compound.columns.joinToString()}"
        compound.method != "BTREE" -> "Fail: compound method was ${compound.method}"
        else -> "OK"
    }
}
