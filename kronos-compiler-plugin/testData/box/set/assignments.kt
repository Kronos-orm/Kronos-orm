import com.kotlinorm.Kronos
import com.kotlinorm.annotations.Table
import com.kotlinorm.beans.config.Naming
import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.KTableForSet.Companion.afterSet
import com.kotlinorm.beans.parser.NoneDataSourceWrapper
import com.kotlinorm.database.SqlManager
import com.kotlinorm.enums.DBType
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.orm.select.where
import com.kotlinorm.orm.update.update
import com.kotlinorm.orm.upsert.upsert
import com.kotlinorm.types.ToSet

@Table(name = "tb_set_user")
data class SetUser(
    var id: Int? = null,
    var name: String? = null,
    var age: Int? = null,
    var version: Int? = null,
) : KPojo {
    fun column(name: String): Field {
        return __columns.single { it.name == name }
    }
}

data class SetSnapshot(
    val fields: List<Field>,
    val fieldParamMap: Map<Field, Any?>,
    val plusAssignFields: List<Pair<Field, Number>>,
    val minusAssignFields: List<Pair<Field, Number>>,
)

fun SetUser.collectSet(block: ToSet<SetUser, Unit>): SetSnapshot {
    var result: SetSnapshot? = null
    afterSet {
        block!!(it)
        result = SetSnapshot(fields.toList(), fieldParamMap.toMap(), plusAssignFields.toList(), minusAssignFields.toList())
    }
    return result ?: error("set block did not run")
}

fun box(): String {
    with(Kronos) {
        naming.column = Naming.LINE_HUMP
        naming.table = Naming.LINE_HUMP
    }

    checkAssignmentModes()
    val user = SetUser()
    val result = user.collectSet {
        it.id = 1
        it.name = "Ada"
        it.age -= 2
        it.version += 1
    }

    return when {
        result.fields.map { it.name } != listOf("id", "name", "age", "version") -> "Fail: fields were ${result.fields.map { it.name }}"
        result.fieldParamMap[user.column("id")] != 1 -> "Fail: id value was ${result.fieldParamMap[user.column("id")]}"
        result.fieldParamMap[user.column("name")] != "Ada" -> "Fail: name value was ${result.fieldParamMap[user.column("name")]}"
        result.minusAssignFields != listOf(user.column("age") to 2) -> "Fail: minus was ${result.minusAssignFields}"
        result.plusAssignFields != listOf(user.column("version") to 1) -> "Fail: plus was ${result.plusAssignFields}"
        else -> "OK"
    }
}

private object AssignmentDialect : KronosDataSourceWrapper by NoneDataSourceWrapper {
    override val dbType = DBType.Postgres
    override val sqlDialect get() = SqlManager.dialectOf(dbType)
}

@Table(name = "tb_account")
data class Account(val id: Int = 7, val name: String = "Ada", val balance: Int = 8, val revision: Int = 1) : KPojo

private fun checkAssignmentModes() {
    val row = Account()
    val (update, params) = row.where { it.id == 7 }.update {
        it.name = if (it.balance >= 10) "paid" else "pending"
        it.balance -= 3
        it.revision += 1
    }.build(AssignmentDialect)
    check("CASE WHEN" in update && " - 3" in update && " + 1" in update) { update }
    check("WHERE" in update && 7 in params.values) { "$update $params" }

    val (upsert, inserted) = row.upsert().onConflict { it.id }.update { current, incoming ->
        current.name = incoming.name
        current.balance = current.balance + incoming.balance
        current.revision += 1
    }.build(AssignmentDialect)
    val conflict = upsert.substringAfter("DO UPDATE SET", "")
    check("EXCLUDED." in conflict && " + " in conflict && " + 1" in conflict) { upsert }
    check("Ada" in inserted.values && 8 in inserted.values) { inserted }
    check(row == Account())

    // The legacy set callback records Kotlin values, unlike SQL-only assignments above.
    val (plain, bindings) = SetUser(id = 3).update().set {
        it.name = "new"
        it.age = 12
    }.by { it.id }.build(AssignmentDialect)
    check("new" in bindings.values && 12 in bindings.values && 3 in bindings.values) { "$plain $bindings" }
}
