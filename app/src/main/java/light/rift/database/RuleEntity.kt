package light.rift.database

import android.os.Parcelable
import androidx.room.*
import light.rift.R
import light.rift.ktx.app
import kotlinx.parcelize.Parcelize

@Entity(tableName = "rules")
@Parcelize
@TypeConverters(StringCollectionConverter::class)
data class RuleEntity(
    @PrimaryKey(autoGenerate = true) var id: Long = 0L,
    var name: String = "",
    @ColumnInfo(defaultValue = "")
    var config: String = "",
    var userOrder: Long = 0L,
    var enabled: Boolean = false,
    var domains: String = "",
    var ip: String = "",
    var port: String = "",
    var sourcePort: String = "",
    var network: String = "",
    var source: String = "",
    var protocol: String = "",
    var outbound: Long = 0,
    var packages: Set<String> = emptySet(),
    // 服务地图（2026-12-02）：全家桶分类 id，空 = 普通自定义规则。
    // 非空的规则只在服务地图里改，不进自定义规则列表。
    @ColumnInfo(defaultValue = "")
    var family: String = "",
) : Parcelable {

    fun displayName(): String {
        return name.takeIf { it.isNotBlank() } ?: "Rule $id"
    }

    fun mkSummary(): String {
        var summary = ""
        if (config.isNotBlank()) summary += "[config]\n"
        if (domains.isNotBlank()) summary += "$domains\n"
        if (ip.isNotBlank()) summary += "$ip\n"
        if (source.isNotBlank()) summary += "src ip: $source\n"
        if (sourcePort.isNotBlank()) summary += "src port: $sourcePort\n"
        if (port.isNotBlank()) summary += "dst port: $port\n"
        if (network.isNotBlank()) summary += "network: $network\n"
        if (protocol.isNotBlank()) summary += "protocol: $protocol\n"
        if (packages.isNotEmpty()) summary += app.getString(
            R.string.apps_message, packages.size
        ) + "\n"
        val lines = summary.trim().split("\n")
        return if (lines.size > 3) {
            lines.subList(0, 3).joinToString("\n", postfix = "\n...")
        } else {
            summary.trim()
        }
    }

    /**
     * 236：出口目标是否已删（节点/分组不存在）。与 displayOutbound
     * 同一查法，供规则列表给失效行加警告标记——光显「节点已删除」
     * 与正常行同色同形，扫列表时容易漏看。
     */
    fun isOutboundStale(): Boolean = when (outbound) {
        0L, -1L, -2L -> false
        else -> {
            val groupId = light.rift.fmt.outboundGroupId(outbound)
            if (groupId != null) {
                RiftDatabase.groupDao.getById(groupId) == null
            } else {
                ProfileManager.getProfile(outbound) == null
            }
        }
    }

    fun displayOutbound(): String {
        return when (outbound) {
            0L -> app.getString(R.string.route_proxy)
            -1L -> app.getString(R.string.route_bypass)
            -2L -> app.getString(R.string.route_block)
            else -> {
                // Batch 2 item 5: group rules show the group name.
                val groupId = light.rift.fmt.outboundGroupId(outbound)
                if (groupId != null) {
                    RiftDatabase.groupDao.getById(groupId)?.displayName()
                        ?.let { app.getString(R.string.route_group_name, it) }
                        ?: app.getString(R.string.route_group_deleted)
                } else {
                    ProfileManager.getProfile(outbound)?.displayName()
                        ?: app.getString(R.string.route_profile_deleted)
                }
            }
        }
    }

    @androidx.room.Dao
    interface Dao {

        @Query("SELECT * FROM rules ORDER BY userOrder")
        fun allRules(): List<RuleEntity>

        // 服务地图：自定义规则列表只显示 family 为空的规则，全家桶规则
        // 不在这里出现（只在服务地图里改，避免两边打架）。
        @Query("SELECT * FROM rules WHERE family = '' ORDER BY userOrder")
        fun customRules(): List<RuleEntity>

        // 服务地图：某分类的全部规则（域名规则 + telegram 的 IP 伴生规则）。
        @Query("SELECT * FROM rules WHERE family = :family ORDER BY userOrder")
        fun familyRules(family: String): List<RuleEntity>

        @Query("SELECT * FROM rules WHERE enabled = :enabled ORDER BY userOrder")
        fun enabledRules(enabled: Boolean = true): List<RuleEntity>

        @Query("SELECT MAX(userOrder) + 1 FROM rules")
        fun nextOrder(): Long?

        @Query("SELECT * FROM rules WHERE id = :ruleId")
        fun getById(ruleId: Long): RuleEntity?

        @Query("DELETE FROM rules WHERE id = :ruleId")
        fun deleteById(ruleId: Long): Int

        // -100：删节点时统计引用该节点的规则（outbound = 节点 id；分组编码
        // <= -10000，不会与节点 id 撞车）。规则本身不动，只用于事后明示。
        @Query("SELECT COUNT(*) FROM rules WHERE outbound = :outbound")
        fun countByOutbound(outbound: Long): Int

        // -115 A9：删节点转移规则：查引用该节点（outbound = 节点 id）的全部规则。
        @Query("SELECT * FROM rules WHERE outbound = :outbound ORDER BY userOrder")
        fun getByOutbound(outbound: Long): List<RuleEntity>

        @Delete
        fun deleteRule(rule: RuleEntity)

        @Delete
        fun deleteRules(rules: List<RuleEntity>)

        @Insert
        fun createRule(rule: RuleEntity): Long

        @Update
        fun updateRule(rule: RuleEntity)

        @Update
        fun updateRules(rules: List<RuleEntity>)

        @Query("DELETE FROM rules")
        fun reset()

        @Insert
        fun insert(rules: List<RuleEntity>)

        // Merge restore (2026-11-10): see ProxyDao.insertIgnore.
        @Insert(onConflict = OnConflictStrategy.IGNORE)
        fun insertIgnore(rules: List<RuleEntity>)

    }


}