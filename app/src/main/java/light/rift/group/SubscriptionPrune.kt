package light.rift.group

/**
 * 订阅更新清理没对上旧节点的纯判定（同行逻辑，2026-12-19 改）：
 * NekoBox 原版更新时直接删没对上的旧节点，OwnBox 默认删、另加
 * 「新列表比旧的少 30% 以上不删」的熔断。Rift 此前全保留，机场
 * 改名又改参数时认领不到，旧节点越积越多（实测 80 vs 全新 53）
 * 且「删除重复」按参数全等才删、清不掉。现改同行骨架：默认删，
 * 熔断防机场临时抽风，引用保护防拆链。
 *
 * 纯函数不碰 Room/DataStore，可在 JVM 单测里覆盖。
 */
object SubscriptionPrune {

    /**
     * 325：订阅组内手动导入/新建的节点不归订阅管。更新前先
     * 分池——手动节点不进认领/覆盖/清理池（同名也不被订阅
     * 节点顶掉），熔断分母只算订阅自己的节点。返回
     * （手动， 订阅管理）两池，各保持原顺序。
     */
    fun <T> partitionManual(
        items: List<T>,
        isManual: (T) -> Boolean,
    ): Pair<List<T>, List<T>> = items.partition(isManual)

    /** 一个已入库节点的出边引用：前置 + 链式成员。 */
    data class Ref(val id: Long, val frontId: Long, val chainIds: List<Long>)

    /**
     * 熔断：旧列表够大（>=10）且新列表不足旧的 70% 时疑似机场
     * 临时少给/解析残缺，先不删。过滤（正则/不安全/去重）实际
     * 砍掉过节点时不熔断——那是用户主动要的收缩。
     */
    fun shrunkTooMuch(
        oldSize: Int,
        newSize: Int,
        filterActive: Boolean,
        preFilterSize: Int = newSize,
    ): Boolean {
        if (oldSize < 10 || newSize * 10 >= oldSize * 7) return false
        // 过滤放行只限「过滤前不骤减、过滤后才骤减」的用户主动
        // 收缩；过滤前已骤减是机场抽风，砍掉 1 个也不能免熔断。
        if (filterActive && preFilterSize * 10 >= oldSize * 7) return false
        return true
    }

    /**
     * 熔断确认（逐节点）：熔断保留的缺失节点若下一次更新仍缺失，
     * 说明不是临时抽风（或正是要清的存量积压），确认删除。
     * 没有这条，存量积压（如 80→53）每次更新都撞熔断、永远
     * 删不掉。逐节点判而非整集：名单 churn 时新缺失的留一轮、
     * 已缺满两轮的照删，不被一个新名字一票否决。
     */
    fun confirmedMissing(
        missingNames: Set<String>,
        lastMissing: Set<String>,
    ): Set<String> = missingNames.intersect(lastMissing)

    /**
     * 节点带用户手设（前置/按节点 DNS/自定义覆写）时，没对上
     * 也不能删——删了手设跟着丢，机场下次把节点加回来也找不回。
     * 这类节点作直接保护种子保留并明示计数。
     */
    fun hasUserSettings(
        frontProxyId: Long,
        dnsServer: String,
        customOutboundJson: String,
        customConfigJson: String,
    ): Boolean =
        frontProxyId != 0L ||
            dnsServer.isNotBlank() ||
            customOutboundJson.isNotBlank() ||
            customConfigJson.isNotBlank()

    /**
     * 298 自动接续判定：正在用/选中的旧节点没对上新列表时，
     * 新列表里同名+同类型的候选恰好唯一才接续（返回其下标）；
     * 无候选或多候选返回 -1，宁可保留旧节点明示，绝不连错
     * 出口。名字须精确相等（不做后缀/模糊匹配），类型须一致
     * （同名换协议是另一台机器，不接）。
     */
    fun successorIndex(
        oldName: String,
        oldType: String,
        newNames: List<String>,
        newTypes: List<String>,
    ): Int {
        var found = -1
        for (i in newNames.indices) {
            if (newNames[i] == oldName && newTypes.getOrNull(i) == oldType) {
                if (found != -1) return -1
                found = i
            }
        }
        return found
    }

    /** 一个节点的手设四项（前置/按节点 DNS/两种自定义覆写）。 */
    data class UserSettings(
        val frontProxyId: Long,
        val dnsServer: String,
        val customOutboundJson: String,
        val customConfigJson: String,
    ) {
        val isEmpty: Boolean
            get() = !hasUserSettings(
                frontProxyId, dnsServer, customOutboundJson, customConfigJson
            )
    }

    enum class SuccessorSettingsPlan {
        /** 旧节点无手设，无需迁移。 */
        NONE,

        /** 继任者对应项为空或与旧值相同，可整套迁移。 */
        MIGRATE,

        /** 继任者已有不同手设（或订阅给继任者指定了前置），
         * 不覆盖、不迁移，保留旧节点并明示。 */
        CONFLICT,
    }

    /**
     * 接续手设迁移判定：旧节点手设逐项与继任者比——继任者
     * 对应项为空（或与旧值相同）才迁移；任一项已有不同值即
     * 冲突整套放弃（不做半套迁移，免得前置迁了、覆写没迁的
     * 混合态）。前置另有两条冲突：旧前置指向旧节点自己或
     * 继任者（迁过去成自指），以及订阅本次给继任者指定了
     * 前置链接（入库后 applyFrontLinks 会覆盖迁移值，迁了
     * 也留不住，宁可明示放弃）。
     */
    fun successorSettingsPlan(
        oldId: Long,
        successorId: Long,
        old: UserSettings,
        successor: UserSettings,
        subscriptionFrontForSuccessor: Boolean,
    ): SuccessorSettingsPlan {
        if (old.isEmpty) return SuccessorSettingsPlan.NONE
        fun conflicts(oldValue: String, successorValue: String): Boolean =
            oldValue.isNotBlank() && successorValue.isNotBlank() &&
                oldValue.trim() != successorValue.trim()
        if (old.frontProxyId != 0L) {
            if (old.frontProxyId == oldId ||
                old.frontProxyId == successorId ||
                subscriptionFrontForSuccessor ||
                (successor.frontProxyId != 0L &&
                    successor.frontProxyId != old.frontProxyId)
            ) {
                return SuccessorSettingsPlan.CONFLICT
            }
        }
        if (conflicts(old.dnsServer, successor.dnsServer) ||
            conflicts(old.customOutboundJson, successor.customOutboundJson) ||
            conflicts(old.customConfigJson, successor.customConfigJson)
        ) {
            return SuccessorSettingsPlan.CONFLICT
        }
        return SuccessorSettingsPlan.MIGRATE
    }

    /** 接续通知情形：正在运行优先，其次仅选中。 */
    enum class SuccessorNoticeKind { RUNNING, SELECTED_ONLY }

    fun successorNoticeKind(
        wasSelected: Boolean,
        wasRunning: Boolean,
    ): SuccessorNoticeKind =
        if (wasRunning) SuccessorNoticeKind.RUNNING
        else SuccessorNoticeKind.SELECTED_ONLY

    /**
     * 本次保留节点里真正记入「缺失名单」的名字：接续成功的
     * 旧节点不记（名字经继任者仍在新列表，记了下次会误报
     * 「恢复」、熔断确认也拿它当缺失证据）；名字仍在新列表
     * 的保留副本（同名重复/同名换协议）同样不记——缺失的
     * 是那份副本，不是这个名字。
     */
    fun recordedMissingNames(
        retained: List<Pair<Long, String>>,
        successorOldIds: Set<Long>,
        liveNames: Set<String>,
    ): Set<String> = retained
        .filter { (id, name) -> id !in successorOldIds && name !in liveNames }
        .map { it.second }
        .toSet()

    /**
     * 候选（没对上的旧节点）里受保护、不能删的 id 集合：
     * - [directProtected] 直接种子：选中/正在连接/主节点/规则
     *   outbound/分组前后置/新前置链接按名指向的候选，以及带
     *   用户手设（hasUserSettings）的候选；
     * - 非候选节点（存活节点）的前置/链式引用指向的候选；
     * - 传递引用迭代到不动点：已被保护候选引用的候选一并保护
     *   （存活→A→B 链上删 B 会让 A 前置悬空）。
     * 无外部引用的候选环不保护，整环可删。
     */
    fun protectedIds(
        candidateIds: Set<Long>,
        refs: List<Ref>,
        directProtected: Set<Long>,
    ): Set<Long> {
        if (candidateIds.isEmpty()) return emptySet()
        val kept = HashSet<Long>()
        kept.addAll(directProtected.intersect(candidateIds))
        fun collect(ref: Ref) {
            if (ref.frontId in candidateIds) kept.add(ref.frontId)
            ref.chainIds.forEach { if (it in candidateIds) kept.add(it) }
        }
        // 存活（非候选）节点的引用直接保护。
        refs.filter { it.id !in candidateIds }.forEach { collect(it) }
        // 已保护候选的引用传递保护，迭代到不动点。
        val refById = refs.associateBy { it.id }
        var expanded = true
        while (expanded) {
            expanded = false
            for (id in kept.toList()) {
                val before = kept.size
                refById[id]?.let { collect(it) }
                if (kept.size > before) expanded = true
            }
        }
        return kept
    }
}
