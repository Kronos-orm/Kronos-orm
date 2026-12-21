import com.kotlinorm.annotations.Ignore
import com.kotlinorm.enums.IgnoreAction
import com.kotlinorm.interfaces.KPojo

data class IgnoredUser(
    var id: Int? = null,
    @Ignore([IgnoreAction.ALL])
    var secret: String? = null,
    @Ignore(arrayOf(IgnoreAction.TO_MAP))
    var writeOnly: String? = null,
    @Ignore([IgnoreAction.FROM_MAP])
    var readOnly: String? = "kept",
    @Ignore([IgnoreAction.SELECT])
    var selectAnnotated: String? = null,
    var normal: String? = null,
) : KPojo

/**
 * Verify that annotation array syntax and arrayOf preserve the same ignore policies.
 * The mapped column remains available to SQL even if one map direction is disabled.
 */
fun box(): String {
    val user = IgnoredUser(id = 1, secret = "secret", writeOnly = "write", readOnly = "read", selectAnnotated = "selected", normal = "normal")
    val map = user.toDataMap()
    val fieldColumns = user.__columns.associate { it.name to it.isColumn }
    val patched = IgnoredUser().fromMapData<IgnoredUser>(
        mapOf(
            "id" to 2,
            "secret" to "changed",
            "writeOnly" to "changed",
            "readOnly" to "changed",
            "normal" to "changed",
        )
    )

    return when {
        "secret" in fieldColumns -> "Fail: secret should not be a column"
        fieldColumns["writeOnly"] != true -> "Fail: TO_MAP ignored field must remain a column"
        fieldColumns["readOnly"] != true -> "Fail: FROM_MAP ignored field must remain a column"
        fieldColumns["selectAnnotated"] != true -> "Fail: SELECT ignored field must remain a column"
        map["selectAnnotated"] != "selected" -> "Fail: SELECT ignored field must remain in map conversion"
        "secret" in map -> "Fail: secret should not be in map"
        "writeOnly" in map -> "Fail: writeOnly should not be in map"
        map["readOnly"] != "read" -> "Fail: readOnly map value was ${map["readOnly"]}"
        patched.secret != null -> "Fail: secret was ${patched.secret}"
        patched.readOnly != "kept" -> "Fail: readOnly was ${patched.readOnly}"
        patched.normal != "changed" -> "Fail: normal was ${patched.normal}"
        else -> "OK"
    }
}
