import com.kotlinorm.annotations.Column
import com.kotlinorm.annotations.Table
import com.kotlinorm.annotations.CreateTime
import com.kotlinorm.annotations.LogicDelete
import com.kotlinorm.annotations.UpdateTime
import com.kotlinorm.annotations.Version
import com.kotlinorm.interfaces.KPojo

@Table("strategy_users")
data class StrategyUser(
    var id: Int? = null,
    @CreateTime
    @Column("created_at")
    var createdAt: String? = null,
    @UpdateTime
    var updatedAt: String? = null,
    @LogicDelete
    var deleted: Boolean? = null,
    @Version
    var version: Int? = null,
) : KPojo

/**
 * Resolve the four strategies with their annotation defaults and check that
 * strategy fields use the same storage mapping as the declared columns.
 */
fun box(): String {
    val user = StrategyUser()
    val createTime = user.__createTime
    val updateTime = user.__updateTime
    val logicDelete = user.__logicDelete
    val optimisticLock = user.__optimisticLock

    // Generated strategies must carry table, column and type information.
    val created = user.__columns.single { it.name == "createdAt" }
    if (createTime.field.columnName != "created_at" || createTime.field.tableName != "strategy_users") {
        return "Fail: create time used a different mapping"
    }
    if (createTime.field.kType == null || createTime.field.kType != created.kType) return "Fail: missing field type"
    return when {
        !createTime.enabled -> "Fail: createTime disabled"
        createTime.field.name != "createdAt" -> "Fail: createTime field was ${createTime.field.name}"
        !updateTime.enabled -> "Fail: updateTime disabled"
        updateTime.field.name != "updatedAt" -> "Fail: updateTime field was ${updateTime.field.name}"
        !logicDelete.enabled -> "Fail: logicDelete disabled"
        logicDelete.field.name != "deleted" -> "Fail: logicDelete field was ${logicDelete.field.name}"
        !optimisticLock.enabled -> "Fail: optimisticLock disabled"
        optimisticLock.field.name != "version" -> "Fail: optimisticLock field was ${optimisticLock.field.name}"
        else -> "OK"
    }
}
