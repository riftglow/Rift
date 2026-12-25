package light.rift.database

import android.database.sqlite.SQLiteCantOpenDatabaseException
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import light.rift.GroupType
import light.rift.R
import light.rift.aidl.TrafficData
import light.rift.fmt.AbstractBean
import light.rift.fmt.outboundGroupId
import light.rift.fmt.wireguard.WarpMetaIdentity
import light.rift.fmt.wireguard.WireGuardBean
import light.rift.ktx.FrontLink
import light.rift.ktx.FrontTarget
import light.rift.ktx.Logs
import light.rift.ktx.app
import light.rift.ktx.applyDefaultValues
import light.rift.ui.AutoBackup
import java.io.IOException
import java.sql.SQLException
import java.util.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock


/**
 * 前置链接按名解析的候选表（325 同名手动节点）：同名时非
 * 手动（订阅）节点优先，手动节点只在没有同名订阅节点时
 * 兜底——手动节点排在订阅节点之后，旧 associateBy 后写
 * 覆盖会让 dialer-proxy 指到手动同名副本、订阅节点的前置
 * 挂错人。同类内部先到先得，不被后面的同名副本覆盖。
 * 名字读不出的条目跳过，不拖垮整批链接解析。
 */
internal fun <T> preferNonManualByName(
    items: List<T>,
    manualIds: Set<Long>,
    idOf: (T) -> Long,
    nameOf: (T) -> String?,
): Map<String, T> {
    val byName = LinkedHashMap<String, T>()
    // 两趟：先订阅节点占名，再手动节点补空缺。
    for (pass in 0..1) {
        for (item in items) {
            if ((idOf(item) in manualIds) != (pass == 1)) continue
            val name = nameOf(item) ?: continue
            byName.putIfAbsent(name, item)
        }
    }
    return byName
}

object ProfileManager {

    interface Listener {
        suspend fun onAdd(profile: ProxyEntity)
        suspend fun onUpdated(data: TrafficData)
        suspend fun onUpdated(profile: ProxyEntity, noTraffic: Boolean)
        suspend fun onRemoved(groupId: Long, profileId: Long)
    }

    interface RuleListener {
        suspend fun onAdd(rule: RuleEntity)
        suspend fun onUpdated(rule: RuleEntity)
        suspend fun onRemoved(ruleId: Long)
        suspend fun onCleared()
    }

    private val listeners = ArrayList<Listener>()
    private val ruleListeners = ArrayList<RuleListener>()

    // 187：种子规则的检查 + 创建全过程串行化。启动期（RiftApp）与打开
    // 分流页（getRules）可能同时调 ensureSeedRules，没有这把锁两边都会
    // 看到空表、各一种一套。锁内 createRule 会通知 RuleListener，现有
    // 监听器（RouteFragment.RuleAdapter.onAdd）只刷列表 + needReload，
    // 不回调 getRules/ensureSeedRules，AutoBackup.schedule 也不回调，
    // 不会自死锁（Mutex 不可重入，以后加监听器别在 onAdd 里调这两者）。
    private val seedRulesMutex = Mutex()

    suspend fun iterator(what: suspend Listener.() -> Unit) {
        synchronized(listeners) {
            listeners.toList()
        }.forEach { listener ->
            // G34：每条监听器各自隔离，一条抛错不中断后续监听器；
            // 取消异常照常重抛，不吞结构化取消。
            try {
                what(listener)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logs.w(e)
            }
        }
    }

    suspend fun ruleIterator(what: suspend RuleListener.() -> Unit) {
        val ruleListeners = synchronized(ruleListeners) {
            ruleListeners.toList()
        }
        for (listener in ruleListeners) {
            try {
                what(listener)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logs.w(e)
            }
        }
    }

    fun addListener(listener: Listener) {
        synchronized(listeners) {
            listeners.add(listener)
        }
    }

    fun removeListener(listener: Listener) {
        synchronized(listeners) {
            listeners.remove(listener)
        }
    }

    fun addListener(listener: RuleListener) {
        synchronized(ruleListeners) {
            ruleListeners.add(listener)
        }
    }

    fun removeListener(listener: RuleListener) {
        synchronized(ruleListeners) {
            ruleListeners.remove(listener)
        }
    }

    suspend fun createProfile(groupId: Long, bean: AbstractBean): ProxyEntity {
        bean.applyDefaultValues()

        val profile = ProxyEntity(groupId = groupId).apply {
            id = 0
            putBean(bean)
            userOrder = RiftDatabase.proxyDao.nextOrder(groupId) ?: 1
        }
        profile.id = RiftDatabase.proxyDao.addProxy(profile)
        // 325：本函数是全部手动入库路（导入/新建/扫码/深链/
        // WARP）的唯一入口，订阅更新走 proxyDao.insert 不经
        // 这里。落订阅组的手动节点打标记，订阅更新分池时排除，
        // 不被认领覆盖、也不被清理删掉。
        if (RiftDatabase.groupDao.getById(groupId)?.type ==
            GroupType.SUBSCRIPTION
        ) {
            DataStore.markManualProfile(profile.id)
        }
        // 187：还没有选中节点时自动选中刚创建的这个（首启导入/新建后
        // 不用再手动点选才能连）。已有选中永不覆盖；批量创建时只有
        // 第一个进来时 selectedProxy 为 0，自然只有它被选中。放在
        // onAdd 通知之前：监听器读 selectedProxy 时看到的已是新值，
        // 与列表里刚出现的节点一致。
        if (DataStore.selectedProxy == 0L) {
            DataStore.selectedProxy = profile.id
        }
        iterator { onAdd(profile) }
        AutoBackup.schedule()
        return profile
    }

    // 263 审核：编辑保存后节点身份（WG privateKey）与 warpMeta
    // 绑定的不一致时清 meta——旧 token 不能挂到换了密钥的节点
    // 头上。旧 meta 无 key_hash 时不在这里清（正常使用路径
    // Warp.hasMeta 回填；恢复路径统一清，见 BackupFragment）。
    private fun clearWarpMetaIfIdentityChanged(profile: ProxyEntity) {
        val meta = DataStore.warpMeta(profile.id) ?: return
        if (WarpMetaIdentity.storedKeyHash(meta) == null) return
        val bean = try {
            profile.requireBean()
        } catch (e: Exception) {
            null
        }
        val matches = bean is WireGuardBean &&
            WarpMetaIdentity.matches(meta, bean.privateKey)
        if (!matches) DataStore.setWarpMeta(profile.id, null)
    }

    suspend fun updateProfile(profile: ProxyEntity) {
        RiftDatabase.proxyDao.updateProxy(profile)
        clearWarpMetaIfIdentityChanged(profile)
        iterator { onUpdated(profile, false) }
        AutoBackup.schedule()
    }

    suspend fun updateProfile(profiles: List<ProxyEntity>) {
        RiftDatabase.proxyDao.updateProxy(profiles)
        profiles.forEach { clearWarpMetaIfIdentityChanged(it) }
        profiles.forEach {
            iterator { onUpdated(it, false) }
        }
        AutoBackup.schedule()
    }

    // 只改分组与组内顺序（审核 C1）：移动分组列级写，不走整实体
    // updateProfile——编辑页实体是打开时加载的旧快照，整实体写回
    // 会盖掉期间库内的测速/流量/DNS/前置等更新。clearWarpMeta/
    // onUpdated 通知/AutoBackup 与 updateProfile 等价保留；内存
    // 实体同步新组与序号，通知监听方读到的是新值。
    suspend fun updateProfileGroup(
        profile: ProxyEntity,
        groupId: Long,
        userOrder: Long,
    ) {
        RiftDatabase.proxyDao.updateGroup(profile.id, groupId, userOrder)
        profile.groupId = groupId
        profile.userOrder = userOrder
        clearWarpMetaIfIdentityChanged(profile)
        iterator { onUpdated(profile, false) }
        AutoBackup.schedule()
    }

    /**
     * Resolve front-proxy links recorded during an import (share links,
     * Clash subscriptions, sing-box JSON) after the beans have been
     * inserted: each link's bean must already be in [beanToId] (identity
     * map — beans implement value equality, so a plain HashMap would
     * collide on two equal beans). Sibling targets resolve via the batch
     * first, then by name among the group's existing nodes (covers a
     * sibling dropped as a duplicate on clipboard import); ByName targets
     * resolve against the batch first, then the group's existing nodes.
     * Unresolvable targets get a skipped line — never a silent drop.
     * The first link per bean wins; a link whose bean was not imported
     * in this batch (dedup-dropped, or stale from an earlier parse) is
     * also recorded in skipped — the node already exists, its front is
     * untouched, but the lost link is no longer silent (G11). Links
     * that would close a cycle (existing edges plus this batch's
     * pending edges) go to skipped and are never written (I7).
     * Applies via the column-level DAO update, never a whole-entity write.
     *
     * [manualIds]（订阅更新专用）：组内手动节点 id。订阅前置
     * 只写订阅节点——源 id 落在手动节点上（同名覆盖等）记
     * skipped 不写；目标按名解析时同名订阅节点优先于手动
     * 节点（preferNonManualByName），手动节点只兜底。手动
     * 导入路径不传此参，行为不变。
     */
    fun applyFrontLinks(
        groupId: Long,
        links: List<FrontLink>,
        beanToId: Map<AbstractBean, Long>,
        manualIds: Set<Long> = emptySet()
    ): List<String> {
        if (links.isEmpty()) return emptyList()
        val skipped = ArrayList<String>()
        val existing = RiftDatabase.proxyDao.getByGroup(groupId)
        val byName = preferNonManualByName(
            existing, manualIds, { it.id },
            { runCatching { it.displayName() }.getOrNull() }
        )
        val batchByName = HashMap<String, Long>()
        for ((bean, id) in beanToId) {
            if (id in manualIds) continue
            val name = runCatching { bean.displayName() }
                .getOrNull() ?: continue
            batchByName.putIfAbsent(name, id)
        }
        // I7：已入库的前置边 + 本批待写边一起判环。目标的链上走回本节点
        // 即成环（跨组前置不在本组表里，链走到组外即止）。
        val frontMap = existing.associate { it.id to it.frontProxyId }
            .filterValues { it != 0L }.toMutableMap()
        fun formsCycle(fromId: Long, toId: Long): Boolean {
            val visited = HashSet<Long>()
            var cur = toId
            while (cur != 0L) {
                if (cur == fromId) return true
                if (!visited.add(cur)) return false
                cur = frontMap[cur] ?: 0L
            }
            return false
        }
        val applied = HashSet<Long>()
        for (link in links) {
            val linkName = runCatching { link.bean.displayName() }
                .getOrDefault("?")
            val beanId = beanToId[link.bean]
            if (beanId == null) {
                skipped.add("$linkName (front proxy: node not imported)")
                continue
            }
            if (beanId in manualIds) {
                // 订阅前置只写订阅节点，手动同名副本不被写。
                skipped.add(
                    "$linkName (front proxy: manual profile not " +
                        "written by subscription)"
                )
                continue
            }
            if (!applied.add(beanId)) {
                skipped.add("$linkName (front proxy: only one front proxy is kept)")
                continue
            }
            val targetId = when (val target = link.target) {
                is FrontTarget.Sibling -> beanToId[target.bean]
                    ?.takeIf { it !in manualIds }
                    ?: runCatching { target.bean.displayName() }
                        .getOrNull()?.let { byName[it]?.id }

                is FrontTarget.ByName -> batchByName[target.name]
                    ?: byName[target.name]?.id
            }
            if (targetId == null) {
                val targetName = when (val target = link.target) {
                    is FrontTarget.Sibling ->
                        runCatching { target.bean.displayName() }
                            .getOrDefault("?")
                    is FrontTarget.ByName -> target.name
                }
                skipped.add("$linkName (front proxy $targetName not found)")
                continue
            }
            if (targetId == beanId) {
                skipped.add("$linkName (front proxy points to itself)")
                continue
            }
            if (formsCycle(beanId, targetId)) {
                skipped.add("$linkName (front proxy cycle)")
                continue
            }
            RiftDatabase.proxyDao.updateFrontProxy(beanId, targetId)
            frontMap[beanId] = targetId
        }
        return skipped
    }

    // 只写流量（2026-11-23 -66）：TrafficLooper 回写 rx/tx 时用这个，
    // 不走 updateProfile——整实体 @Update 会把配置里的旧 ping 也写回去。
    // 不通知 onUpdated（流量显示走 TrafficData 广播），也不排自动备份
    //（流量 60 秒一刷，排备份是浪费）。
    suspend fun updateTraffic(profile: ProxyEntity) {
        RiftDatabase.proxyDao.updateTraffic(profile.id, profile.rx, profile.tx)
    }

    suspend fun updateTraffic(profiles: List<ProxyEntity>) {
        profiles.forEach {
            RiftDatabase.proxyDao.updateTraffic(it.id, it.rx, it.tx)
        }
    }

    suspend fun deleteProfile2(groupId: Long, profileId: Long): Int {
        if (RiftDatabase.proxyDao.deleteById(profileId) == 0) return 0
        // -100：返回引用该节点的规则数（规则本身不动），供批量删除的调用方汇总后一次明示。
        val orphanedRules = RiftDatabase.rulesDao.countByOutbound(profileId)
        if (DataStore.selectedProxy == profileId) {
            DataStore.selectedProxy = 0L
        }
        // 清掉这个节点的动态 key；它是本组主节点时，主节点 key 也清掉。
        DataStore.removeNodeKeys(profileId)
        if (DataStore.groupPrimaryProfile(groupId) == profileId) {
            DataStore.clearGroupPrimaryProfile(groupId)
        }
        AutoBackup.schedule()
        return orphanedRules
    }

    // -115 A9：删节点转移规则：查引用这些节点的全部规则（outbound = 节点 id）。
    // 一条规则只指一个出口，不同节点的规则集不重叠。须在后台线程调用。
    fun rulesReferencingProfiles(profileIds: Collection<Long>): List<RuleEntity> =
        profileIds.flatMap { RiftDatabase.rulesDao.getByOutbound(it) }

    // -115 A9：把仍引用已删节点的规则改到目标出口。调用方先改规则、再删节点，
    // deleteProfile2 的悬空计数就不含已转移的规则，也就不再弹悬空 Toast。
    // 目标是同批被删的节点、或库里已没有的节点/分组时，回落到代理(0)，
    // 不让规则指到刚删掉的出口。须在后台线程调用。
    suspend fun retargetRules(
        profileId: Long,
        target: Long,
        deletingIds: Set<Long> = emptySet(),
    ): Int {
        val rules = RiftDatabase.rulesDao.getByOutbound(profileId)
        if (rules.isEmpty()) return 0
        val resolved = when {
            target == 0L || target == -1L || target == -2L -> target
            target in deletingIds -> 0L
            outboundGroupId(target) != null ->
                if (RiftDatabase.groupDao.getById(outboundGroupId(target)!!) != null) target else 0L
            else -> if (getProfile(target) != null) target else 0L
        }
        for (rule in rules) rule.outbound = resolved
        RiftDatabase.rulesDao.updateRules(rules)
        ruleIterator { rules.forEach { onUpdated(it) } }
        AutoBackup.schedule()
        return rules.size
    }

    // -100：删节点后引用它的规则失去出口（规则本身不动，只做可见性）；
    // >0 条时明示数量。调用方都在后台线程，Toast 必须发到主线程。
    fun toastOrphanedRules(count: Int) {
        if (count <= 0) return
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(
                app,
                app.getString(R.string.profile_deleted_rules_orphaned, count),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    // I6：数引用该节点作前置的节点（-100 规则悬空计数的同路子；前置可
    // 跨组指，全表数）。批量删除的调用方用它汇总后一次 Toast（见
    // deleteProfile2 的调用方）；单删路径见 deleteProfile。
    fun countFrontReferrers(profileId: Long): Int =
        RiftDatabase.proxyDao.getAll().count { it.frontProxyId == profileId }

    // -116 A4：订阅更新后流水线静默删无效的前置检查。返回候选 id ->
    // 不能删的原因；调用方只删剩下的、记日志，不弹任何 UI（:bg 进程
    // 无界面，RuleTransferDialog 不能弹）。四种都跳过不删：当前选中、
    // 有规则引用（A9 同款查询）、被别的节点当作前置、本组链式前后置
    // （ConfigBuilder 读到空 id 只会静默丢链，不报错——删了会悄悄拆掉
    // 用户配好的链，所以也排除）。
    // 须在后台线程调用（countFrontReferrers 全表数，候选多时逐条查
    // 是 O(候选 × 全表)，大订阅一次死很多节点时会慢）。
    fun pruneBlockers(group: ProxyGroup, candidateIds: Collection<Long>): Map<Long, String> {
        if (candidateIds.isEmpty()) return emptyMap()
        val candidates = candidateIds.toSet()
        val blockers = mutableMapOf<Long, String>()
        val selected = DataStore.selectedProxy
        if (selected in candidates) blockers[selected] = "selected proxy"
        rulesReferencingProfiles(candidates).map { it.outbound }.toSet()
            .intersect(candidates)
            .forEach { blockers[it] = "referenced by rules" }
        for (id in candidates) {
            if (id in blockers) continue
            if (countFrontReferrers(id) > 0) blockers[id] = "referenced as front proxy"
        }
        if (group.frontProxy in candidates) blockers[group.frontProxy] = "group front proxy"
        if (group.landingProxy in candidates) blockers[group.landingProxy] = "group landing proxy"
        return blockers
    }

    // I6：删节点后引用它的前置指针悬空（构建期直接起不来），>0 个时
    // 明示数量。
    fun toastOrphanedFronts(count: Int) {
        if (count <= 0) return
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(
                app,
                app.getString(R.string.profile_deleted_front_orphaned, count),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    // 审核 #2：删节点后悬空的引用不止前置——链式成员被删会静默缩链、
    // 分组前后置被删会静默丢链。删前统一计数（被删节点之间互指不算，
    // 指它的本身也被删了），删后逐类 Toast 明示，不静默。指针本身
    // 不改，用户手设的配置不动。须在后台线程调用（全表数）。
    class OrphanedRefs(val fronts: Int, val chains: Int, val groups: Int)

    fun countOrphanedRefs(deletingIds: Set<Long>): OrphanedRefs {
        if (deletingIds.isEmpty()) return OrphanedRefs(0, 0, 0)
        val survivors = RiftDatabase.proxyDao.getAll().filter { it.id !in deletingIds }
        val fronts = survivors.count { it.frontProxyId in deletingIds }
        val chains = survivors.count { entity ->
            entity.chainBean?.proxies?.any { it in deletingIds } == true
        }
        val groups = RiftDatabase.groupDao.allGroups().count {
            it.frontProxy in deletingIds || it.landingProxy in deletingIds
        }
        return OrphanedRefs(fronts, chains, groups)
    }

    fun toastOrphanedRefs(refs: OrphanedRefs) {
        toastOrphanedFronts(refs.fronts)
        if (refs.chains <= 0 && refs.groups <= 0) return
        Handler(Looper.getMainLooper()).post {
            if (refs.chains > 0) {
                Toast.makeText(
                    app,
                    app.getString(R.string.profile_deleted_chain_orphaned, refs.chains),
                    Toast.LENGTH_LONG
                ).show()
            }
            if (refs.groups > 0) {
                Toast.makeText(
                    app,
                    app.getString(R.string.profile_deleted_group_orphaned, refs.groups),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    suspend fun deleteProfile(groupId: Long, profileId: Long) {
        // 2026-11-14，0.2.24 -19，L-28：删节点与随后的 count/rearrange
        // 包进同一事务，进程在两步之间被杀不再留下半重排的 userOrder。
        // （重排移到监听通知之前，监听方读到的是最终顺序；其余顺序不变。）
        // -100：同事务里数引用该节点的规则——规则本身不改（用户手设的配置不动，
        // 构建期已有跳过 + Toast），只在删完后明示有多少条规则失去了出口。
        var deleted = false
        var orphanedRules = 0
        var orphanedRefs = OrphanedRefs(0, 0, 0)
        RiftDatabase.instance.runInTransaction {
            orphanedRules = RiftDatabase.rulesDao.countByOutbound(profileId)
            // I6 + 审核 #2：同事务里数引用该节点的前置/链式/分组前后置
            // ——指针本身不改（用户手设的配置不动），只在删完后明示。
            orphanedRefs = countOrphanedRefs(setOf(profileId))
            if (RiftDatabase.proxyDao.deleteById(profileId) != 0) {
                deleted = true
                if (RiftDatabase.proxyDao.countByGroup(groupId) > 1) {
                    GroupManager.rearrange(groupId)
                }
            }
        }
        if (!deleted) return
        toastOrphanedRules(orphanedRules)
        toastOrphanedRefs(orphanedRefs)
        if (DataStore.selectedProxy == profileId) {
            DataStore.selectedProxy = 0L
        }
        // 清掉这个节点的动态 key；它是本组主节点时，主节点 key 也清掉。
        DataStore.removeNodeKeys(profileId)
        if (DataStore.groupPrimaryProfile(groupId) == profileId) {
            DataStore.clearGroupPrimaryProfile(groupId)
        }
        iterator { onRemoved(groupId, profileId) }
        AutoBackup.schedule()
    }

    fun getProfile(profileId: Long): ProxyEntity? {
        if (profileId == 0L) return null
        return try {
            RiftDatabase.proxyDao.getById(profileId)
        } catch (ex: SQLiteCantOpenDatabaseException) {
            throw IOException(ex)
        } catch (ex: SQLException) {
            Logs.w(ex)
            null
        }
    }

    fun getProfiles(profileIds: List<Long>): List<ProxyEntity> {
        if (profileIds.isEmpty()) return listOf()
        return try {
            RiftDatabase.proxyDao.getEntities(profileIds)
        } catch (ex: SQLiteCantOpenDatabaseException) {
            throw IOException(ex)
        } catch (ex: SQLException) {
            Logs.w(ex)
            listOf()
        }
    }

    // postUpdate: post to listeners, don't change the DB

    suspend fun postUpdate(profileId: Long, noTraffic: Boolean = false) {
        postUpdate(getProfile(profileId) ?: return, noTraffic)
    }

    suspend fun postUpdate(profile: ProxyEntity, noTraffic: Boolean = false) {
        iterator { onUpdated(profile, noTraffic) }
    }

    suspend fun postUpdate(data: TrafficData) {
        iterator { onUpdated(data) }
    }

    suspend fun createRule(rule: RuleEntity, post: Boolean = true): RuleEntity {
        rule.userOrder = RiftDatabase.rulesDao.nextOrder() ?: 1
        rule.id = RiftDatabase.rulesDao.createRule(rule)
        if (post) {
            ruleIterator { onAdd(rule) }
        }
        AutoBackup.schedule()
        return rule
    }

    suspend fun updateRule(rule: RuleEntity) {
        RiftDatabase.rulesDao.updateRule(rule)
        ruleIterator { onUpdated(rule) }
        AutoBackup.schedule()
    }

    suspend fun deleteRule(ruleId: Long) {
        RiftDatabase.rulesDao.deleteById(ruleId)
        ruleIterator { onRemoved(ruleId) }
        AutoBackup.schedule()
    }

    suspend fun deleteRules(rules: List<RuleEntity>) {
        RiftDatabase.rulesDao.deleteRules(rules)
        ruleIterator {
            rules.forEach {
                onRemoved(it.id)
            }
        }
        AutoBackup.schedule()
    }

    // 187：种子规则从 getRules 抽出，启动期（RiftApp 主进程）先种，
    // 不等用户打开分流页才有默认规则；getRules 仍先调它兜底。语义
    // 不变：规则表空且 !rulesFirstCreate 才种并置 true，用户删光后
    // flag 仍为 true，不复活（路由页“重置”显式置 false 才重种）。
    // 检查 + 创建全过程持 seedRulesMutex：并发调用后到者等锁，进锁
    // 后重查（表已非空 / flag 已置 true）直接跳过，不重复种两套。
    suspend fun ensureSeedRules() {
        seedRulesMutex.withLock {
            if (RiftDatabase.rulesDao.allRules().isEmpty() && !DataStore.rulesFirstCreate) {
                DataStore.rulesFirstCreate = true
                createRule(
                    RuleEntity(
                        name = app.getString(R.string.route_opt_block_quic),
                        port = "443",
                        network = "udp",
                        outbound = -2
                    )
                )
                createRule(
                    RuleEntity(
                        name = app.getString(R.string.route_opt_block_ads),
                        domains = "geosite:category-ads-all",
                        outbound = -2
                    )
                )
                val fuckedCountry = mutableListOf("cn:中国")
                if (Locale.getDefault().country != Locale.CHINA.country) {
                    // 非中文用户
                    fuckedCountry += "ir:Iran"
                    fuckedCountry += "ru:Russia"
                }
                for (c in fuckedCountry) {
                    val country = c.substringBefore(":")
                    val displayCountry = c.substringAfter(":")
                    //
                    if (country == "cn") createRule(
                        RuleEntity(
                            name = app.getString(R.string.route_play_store, displayCountry),
                            domains = "googleapis.cn",
                        ), false
                    )
                    createRule(
                        RuleEntity(
                            name = app.getString(R.string.route_bypass_domain, displayCountry),
                            domains = "geosite:$country",
                            outbound = -1
                        ), false
                    )
                    createRule(
                        RuleEntity(
                            name = app.getString(R.string.route_bypass_ip, displayCountry),
                            ip = "geoip:$country",
                            outbound = -1
                        ), false
                    )
                }
            }
        }
    }

    suspend fun getRules(): List<RuleEntity> {
        ensureSeedRules()
        // 服务分流：列表只显示自定义规则，全家桶规则（family 非空）不
        // 在这里出现；种子检查上面仍看全表，用户只剩全家桶规则时不重建默认规则。
        return RiftDatabase.rulesDao.customRules()
    }

}
