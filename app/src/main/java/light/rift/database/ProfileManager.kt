package light.rift.database

import android.database.sqlite.SQLiteCantOpenDatabaseException
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import light.rift.R
import light.rift.aidl.TrafficData
import light.rift.fmt.AbstractBean
import light.rift.ktx.FrontLink
import light.rift.ktx.FrontTarget
import light.rift.ktx.Logs
import light.rift.ktx.app
import light.rift.ktx.applyDefaultValues
import light.rift.ui.AutoBackup
import java.io.IOException
import java.sql.SQLException
import java.util.*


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

    suspend fun iterator(what: suspend Listener.() -> Unit) {
        synchronized(listeners) {
            listeners.toList()
        }.forEach { listener ->
            what(listener)
        }
    }

    suspend fun ruleIterator(what: suspend RuleListener.() -> Unit) {
        val ruleListeners = synchronized(ruleListeners) {
            ruleListeners.toList()
        }
        for (listener in ruleListeners) {
            what(listener)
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
        iterator { onAdd(profile) }
        AutoBackup.schedule()
        return profile
    }

    suspend fun updateProfile(profile: ProxyEntity) {
        RiftDatabase.proxyDao.updateProxy(profile)
        iterator { onUpdated(profile, false) }
        AutoBackup.schedule()
    }

    suspend fun updateProfile(profiles: List<ProxyEntity>) {
        RiftDatabase.proxyDao.updateProxy(profiles)
        profiles.forEach {
            iterator { onUpdated(it, false) }
        }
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
     * skipped silently — the node already exists, its front is untouched.
     * Applies via the column-level DAO update, never a whole-entity write.
     */
    fun applyFrontLinks(
        groupId: Long,
        links: List<FrontLink>,
        beanToId: Map<AbstractBean, Long>
    ): List<String> {
        if (links.isEmpty()) return emptyList()
        val skipped = ArrayList<String>()
        val existing = RiftDatabase.proxyDao.getByGroup(groupId)
        val byName = existing.associateBy { it.displayName() }
        val batchByName = HashMap<String, Long>()
        for ((bean, id) in beanToId) batchByName.putIfAbsent(bean.displayName(), id)
        val applied = HashSet<Long>()
        for (link in links) {
            val beanId = beanToId[link.bean] ?: continue
            if (!applied.add(beanId)) {
                skipped.add("${link.bean.displayName()} (front proxy: only one front proxy is kept)")
                continue
            }
            val targetId = when (val target = link.target) {
                is FrontTarget.Sibling -> beanToId[target.bean]
                    ?: byName[target.bean.displayName()]?.id

                is FrontTarget.ByName -> batchByName[target.name]
                    ?: byName[target.name]?.id
            }
            if (targetId == null) {
                val targetName = when (val target = link.target) {
                    is FrontTarget.Sibling -> target.bean.displayName()
                    is FrontTarget.ByName -> target.name
                }
                skipped.add("${link.bean.displayName()} (front proxy $targetName not found)")
                continue
            }
            if (targetId == beanId) {
                skipped.add("${link.bean.displayName()} (front proxy points to itself)")
                continue
            }
            RiftDatabase.proxyDao.updateFrontProxy(beanId, targetId)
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

    suspend fun deleteProfile(groupId: Long, profileId: Long) {
        // 2026-11-14，0.2.24 -19，L-28：删节点与随后的 count/rearrange
        // 包进同一事务，进程在两步之间被杀不再留下半重排的 userOrder。
        // （重排移到监听通知之前，监听方读到的是最终顺序；其余顺序不变。）
        // -100：同事务里数引用该节点的规则——规则本身不改（用户手设的配置不动，
        // 构建期已有跳过 + Toast），只在删完后明示有多少条规则失去了出口。
        var deleted = false
        var orphanedRules = 0
        RiftDatabase.instance.runInTransaction {
            orphanedRules = RiftDatabase.rulesDao.countByOutbound(profileId)
            if (RiftDatabase.proxyDao.deleteById(profileId) != 0) {
                deleted = true
                if (RiftDatabase.proxyDao.countByGroup(groupId) > 1) {
                    GroupManager.rearrange(groupId)
                }
            }
        }
        if (!deleted) return
        toastOrphanedRules(orphanedRules)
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

    suspend fun getRules(): List<RuleEntity> {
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
        // 服务地图：列表只显示自定义规则，全家桶规则（family 非空）不
        // 在这里出现；种子检查上面仍看全表，用户只剩全家桶规则时不重建默认规则。
        return RiftDatabase.rulesDao.customRules()
    }

}
