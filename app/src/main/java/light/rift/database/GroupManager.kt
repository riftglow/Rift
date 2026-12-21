package light.rift.database

import light.rift.GroupType
import light.rift.Key
import light.rift.bg.SubscriptionUpdater
import light.rift.ktx.Logs
import light.rift.ktx.applyDefaultValues
import light.rift.ui.AutoBackup
import kotlinx.coroutines.CancellationException

object GroupManager {

    interface Listener {
        suspend fun groupAdd(group: ProxyGroup)
        suspend fun groupUpdated(group: ProxyGroup)

        suspend fun groupRemoved(groupId: Long)
        suspend fun groupUpdated(groupId: Long)
    }

    interface Interface {
        suspend fun confirm(message: String): Boolean
        suspend fun alert(message: String)
        suspend fun onUpdateSuccess(
            group: ProxyGroup,
            changed: Int,
            added: List<String>,
            updated: Map<String, String>,
            deleted: List<String>,
            duplicate: List<String>,
            byUser: Boolean,
            // Batch 2 item 6: unsupported entries skipped during
            // import; empty for updaters that do not track them.
            skipped: List<String> = emptyList(),
            // B2(b): nodes missing in the last update that came back
            // in this one; empty for updaters that do not track them.
            restored: List<String> = emptyList(),
            // 201 第 2 批：更新过程的明示行（用了镜像、过滤计数），
            // 不静默；非空时即使无节点变化也要弹窗给用户看。
            notices: List<String> = emptyList()
        )

        suspend fun onUpdateFailure(group: ProxyGroup, message: String)
    }

    private val listeners = ArrayList<Listener>()
    var userInterface: Interface? = null

    suspend fun iterator(what: suspend Listener.() -> Unit) {
        synchronized(listeners) {
            listeners.toList()
        }.forEach { listener ->
            // 每条监听器各自隔离：任一抛错不能中断后续监听器，也不能
            // 把异常抛回 create/update/delete 调用方；取消异常照常重抛，
            // 不吞结构化取消（与 ProfileManager.iterator 一致）。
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

    suspend fun clearGroup(groupId: Long) {
        // 263 审核 H-B2：清组前记下节点 id，删完清 node keys
        // （含 warpMeta token），不留孤儿凭据。
        val profileIds = RiftDatabase.proxyDao.getIdsByGroup(groupId)
        DataStore.selectedProxy = 0L
        RiftDatabase.proxyDao.deleteAll(groupId)
        for (pid in profileIds) DataStore.removeNodeKeys(pid)
        iterator { groupUpdated(groupId) }
    }

    fun rearrange(groupId: Long) {
        val entities = RiftDatabase.proxyDao.getByGroup(groupId)
        for (index in entities.indices) {
            entities[index].userOrder = (index + 1).toLong()
        }
        RiftDatabase.proxyDao.updateProxy(entities)
    }

    suspend fun postUpdate(group: ProxyGroup) {
        iterator { groupUpdated(group) }
    }

    suspend fun postUpdate(groupId: Long) {
        postUpdate(RiftDatabase.groupDao.getById(groupId) ?: return)
    }

    suspend fun postReload(groupId: Long) {
        iterator { groupUpdated(groupId) }
    }

    suspend fun createGroup(group: ProxyGroup): ProxyGroup {
        group.userOrder = RiftDatabase.groupDao.nextOrder() ?: 1
        group.id = RiftDatabase.groupDao.createGroup(group.applyDefaultValues())
        iterator { groupAdd(group) }
        if (group.type == GroupType.SUBSCRIPTION) {
            SubscriptionUpdater.reconfigureUpdater()
        }
        AutoBackup.schedule()
        return group
    }

    // 未分组种子组单例锁（2026-12-09，168：两个未分组 bug）。
    // 建种子组是先查后插，DataStore、首页重载、备份恢复三路调用方在空库上
    // 并发时都会看到空表、各插一行。进程内用同一把锁串行化查+插；
    // 跨进程的残留竞态由开库自愈 dedupUngroupedGroups 兜底。
    private val ungroupedLock = Any()

    /** 取已有的未分组种子组，没有就建一个。建之前先按 ungrouped 查库，杜绝重复种子组。 */
    fun ensureUngroupedGroup(): ProxyGroup {
        synchronized(ungroupedLock) {
            RiftDatabase.groupDao.getUngrouped()?.let { return it }
            val group = ProxyGroup(ungrouped = true)
            group.id = RiftDatabase.groupDao.createGroup(group)
            return group
        }
    }

    /**
     * 自愈：库里若有多个未分组种子组，只留 id 最小的一个，多余行的节点并
     * 过去再删行。触发路径有二：①空库上多路并发建组（先查后插的 TOCTOU，
     * 如重装后首次启动）；②合并恢复时 insertIgnore 只按主键去重，备份里
     * 的种子组 id 与现库不同就多插一行。幂等：只有一个种子组时直接返回。
     * 拿 db 当参数，不走 RiftDatabase.instance——开库时 instance 还在
     * 初始化，碰它会死锁（与 cleanupRemovedProtocols 同理）。
     * 内部 try/catch：自愈失败只记日志，不挡开库与恢复。
     */
    fun dedupUngroupedGroups(db: RiftDatabase) {
        try {
            val groupDao = db.groupDao()
            val proxyDao = db.proxyDao()
            val ungrouped = groupDao.allUngrouped()
            if (ungrouped.size <= 1) return
            val keep = ungrouped[0]
            val extras = ungrouped.drop(1)
            // 保留行名字为空、某多余行有名字时，把名字留给保留行
            //（167 起未分组可改名，用户可能改过其中一行的名字）。
            val namedExtra = extras.firstOrNull { !it.name.isNullOrBlank() }
            db.runInTransaction {
                if (keep.name.isNullOrBlank() && namedExtra != null) {
                    keep.name = namedExtra.name
                    groupDao.updateGroup(keep)
                }
                for (extra in extras) {
                    proxyDao.moveGroup(extra.id, keep.id)
                    groupDao.deleteById(extra.id)
                }
            }
            // 动态 key 与当前选中组不在同一库里，事务外处理；读选中组用
            // getLong 裸读，不走 selectedGroup 的委托默认值——默认值会调
            // currentGroupId()，开库时碰 RiftDatabase.instance 会死锁。
            val selected = DataStore.configurationStore.getLong(Key.PROFILE_GROUP, -1)
            for (extra in extras) {
                if (selected == extra.id) DataStore.selectedGroup = keep.id
                DataStore.removeGroupKeys(extra.id)
            }
            Logs.i("Deduped ${extras.size} duplicate ungrouped group(s), kept ${keep.id}")
        } catch (e: Exception) {
            Logs.w("dedupUngroupedGroups failed", e)
        }
    }

    suspend fun updateGroup(group: ProxyGroup) {
        RiftDatabase.groupDao.updateGroup(group)
        iterator { groupUpdated(group) }
        if (group.type == GroupType.SUBSCRIPTION) {
            SubscriptionUpdater.reconfigureUpdater()
        }
        AutoBackup.schedule()
    }

    suspend fun deleteGroup(groupId: Long) {
        // 未分组是种子组，删了无意义（会被重建）且会连带清空组内全部节点。
        // UI 层（设置页、左滑）已有拦截，这里再加一道底线防线，防新增调用方
        // 绕过 UI 直接删掉种子组。
        if (RiftDatabase.groupDao.getById(groupId)?.ungrouped == true) return
        // 先记下组内节点 id，删完后清掉它们的动态 key。
        val profileIds = RiftDatabase.proxyDao.getIdsByGroup(groupId)
        // 2026-11-14，0.2.24 -19，L-28：删组与删组内节点包进同一事务，
        // 进程在两步之间被杀不再留下孤儿节点。
        RiftDatabase.instance.runInTransaction {
            RiftDatabase.groupDao.deleteById(groupId)
            RiftDatabase.proxyDao.deleteByGroup(groupId)
        }
        // 清掉这个组和组内节点的动态 key，不留孤 key 在 kv 表里。
        for (pid in profileIds) DataStore.removeNodeKeys(pid)
        DataStore.removeGroupKeys(groupId)
        if (DataStore.selectedGroup == groupId) {
            DataStore.selectedGroup = 0L
        }
        iterator { groupRemoved(groupId) }
        SubscriptionUpdater.reconfigureUpdater()
        AutoBackup.schedule()
    }

    suspend fun deleteGroup(group: List<ProxyGroup>) {
        // 同上：先滤掉未分组种子组，再删；全是未分组时直接返回。
        // 按 id 查库过滤，不信传入对象的 ungrouped 字段——过期/反序列化
        // 出的副本可能把种子组的 ungrouped 标成 false，绕过这道防线。
        val deletable = group.filter {
            RiftDatabase.groupDao.getById(it.id)?.ungrouped != true
        }
        if (deletable.isEmpty()) return
        // 先记下各组内节点 id，删完后清掉它们的动态 key。
        val profileIds = deletable.flatMap {
            RiftDatabase.proxyDao.getIdsByGroup(it.id)
        }
        // 删组与删组内节点同一事务。
        RiftDatabase.instance.runInTransaction {
            RiftDatabase.groupDao.deleteGroup(deletable)
            RiftDatabase.proxyDao.deleteByGroup(deletable.map { it.id }.toLongArray())
        }
        // 清掉这些组和组内节点的动态 key，不留孤 key 在 kv 表里。
        for (pid in profileIds) DataStore.removeNodeKeys(pid)
        for (proxyGroup in deletable) {
            DataStore.removeGroupKeys(proxyGroup.id)
            if (DataStore.selectedGroup == proxyGroup.id) {
                DataStore.selectedGroup = 0L
            }
        }
        for (proxyGroup in deletable) iterator { groupRemoved(proxyGroup.id) }
        SubscriptionUpdater.reconfigureUpdater()
        AutoBackup.schedule()
    }

}