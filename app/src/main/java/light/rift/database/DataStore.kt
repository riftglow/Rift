package light.rift.database

import android.os.Binder
import androidx.preference.PreferenceDataStore
import light.rift.CONNECTION_TEST_URL
import light.rift.DOWNLOAD_TEST_URL
import light.rift.IPv6Mode
import light.rift.Key
import light.rift.TunImplementation
import light.rift.bg.BaseService
import light.rift.bg.VpnService
import light.rift.database.preference.OnPreferenceDataStoreChangeListener
import light.rift.database.preference.PublicDatabase
import light.rift.database.preference.RoomPreferenceDataStore
import light.rift.ui.AutoBackup
import light.rift.ui.WebDavBackup
import light.rift.ktx.boolean
import light.rift.ktx.int
import light.rift.ktx.long
import light.rift.ktx.parsePort
import light.rift.ktx.string
import light.rift.ktx.stringToInt
import light.rift.ktx.stringToIntIfExists
import light.rift.core.TempDatabase
import org.json.JSONObject
import java.util.UUID

object DataStore : OnPreferenceDataStoreChangeListener {

    // share service state in main & bg process
    @Volatile
    var serviceState = BaseService.State.Idle

    val configurationStore = RoomPreferenceDataStore(PublicDatabase.kvPairDao)
    val profileCacheStore = RoomPreferenceDataStore(TempDatabase.profileCacheDao)

    // 235：最近一次启动/重载失败原因（核心回复，脱敏截断后）。
    // 服务在 :bg 进程、界面可能不在前台，Snackbar 划走就没了；
    // 持久化后首页状态卡常驻显示，下次连接尝试/连上时清掉，
    // 点错误行也可手动清。动态键，无 DB 迁移。
    var lastServiceError: String
        get() = configurationStore.getString("lastServiceError", "") ?: ""
        set(value) {
            if (value.isBlank()) configurationStore.remove("lastServiceError")
            else configurationStore.putString("lastServiceError", value)
        }

    // 236：最近一次真实构建里出口失效被跳过的规则警告（规则名清单）。
    // 与 lastServiceError 分开：失效规则不阻止连接、连接中也要可见，
    // 塞错误行（连上即清、未连接才显示）会误导成连接失败。构建在
    // :bg 进程写、首页状态卡读，持久化跨进程；下次构建成功重写
    // （自定义配置清、构建抛错保留，见 ConfigBuilder M2），
    // 点警告行可手动清。动态键，无 DB 迁移，不进备份。
    var lastRouteWarning: String
        get() = configurationStore.getString("lastRouteWarning", "") ?: ""
        set(value) {
            if (value.isBlank()) configurationStore.remove("lastRouteWarning")
            else configurationStore.putString("lastRouteWarning", value)
        }

    // 中7：最近一次真实构建的 profileTagMap（实体 id -> 出口 tag）。
    // 构建在 :bg 进程、tag 反查在 UI 进程（状态卡 failover 成员、
    // 泄露检测出口、实时连接），selector 命名 tag（显示名/重名
    // -1 后缀）正则解析不出，UI 侧按名字推导又会在重名时串到
    // 别人——只能用构建时那份权威表。照 lastRouteWarning 先例
    // 持久化跨进程：真实构建成功后整表重写（ConfigBuilder），
    // 测速/导出/校验的临时构建不写。运行时记账，不进备份
    // （BackupContent/BackupFragment 两侧过滤）、写它不触发
    // 自动备份（autoBackupExcludedKeys）。存值损坏/无值回空表，
    // 调用方走 g-/c- 正则兜底，不抛错。
    var profileTagMap: Map<Long, String>
        get() {
            val raw = configurationStore.getString("profileTagMapJson", "")
            if (raw.isNullOrBlank()) return emptyMap()
            return try {
                val obj = JSONObject(raw)
                val out = LinkedHashMap<Long, String>()
                for (key in obj.keys()) {
                    val id = key.toLongOrNull() ?: continue
                    val tag = obj.optString(key)
                    if (tag.isNotBlank()) out[id] = tag
                }
                out
            } catch (_: Exception) {
                emptyMap()
            }
        }
        set(value) {
            if (value.isEmpty()) {
                configurationStore.remove("profileTagMapJson")
            } else {
                val obj = JSONObject()
                for ((id, tag) in value) obj.put(id.toString(), tag)
                configurationStore.putString("profileTagMapJson", obj.toString())
            }
        }

    // last used, but may not be running
    var currentProfile by configurationStore.long(Key.PROFILE_CURRENT)

    var selectedProxy by configurationStore.long(Key.PROFILE_ID)
    var selectedGroup by configurationStore.long(Key.PROFILE_GROUP) { currentGroupId() } // "ungrouped" group id = 1

    // only in bg process
    var vpnService: VpnService? = null
    var baseService: BaseService.Interface? = null

    // main

    var runningTest = false

    fun currentGroupId(): Long {
        val currentSelected = configurationStore.getLong(Key.PROFILE_GROUP, -1)
        if (currentSelected > 0L) return currentSelected
        val groups = RiftDatabase.groupDao.allGroups()
        if (groups.isNotEmpty()) {
            val groupId = groups[0].id
            selectedGroup = groupId
            return groupId
        }
        val groupId = GroupManager.ensureUngroupedGroup().id
        selectedGroup = groupId
        return groupId
    }

    fun currentGroup(): ProxyGroup {
        var group: ProxyGroup? = null
        val currentSelected = configurationStore.getLong(Key.PROFILE_GROUP, -1)
        if (currentSelected > 0L) {
            group = RiftDatabase.groupDao.getById(currentSelected)
        }
        if (group != null) return group
        val groups = RiftDatabase.groupDao.allGroups()
        if (groups.isEmpty()) {
            group = GroupManager.ensureUngroupedGroup()
        } else {
            group = groups[0]
        }
        selectedGroup = group.id
        return group
    }

    // Batch 2+3 (2026-11-17, PRE -22): per-group outbound mode + primary profile,
    // stored as dynamic keys in the main kv store — no DB migration, no entity change.
    // Mode: "selector" (manual, default) or "urltest" (core auto-picks fastest member).
    fun groupOutboundMode(groupId: Long): String =
        configurationStore.getString("groupOutboundMode_$groupId", "selector") ?: "selector"

    fun setGroupOutboundMode(groupId: Long, mode: String) {
        configurationStore.putString("groupOutboundMode_$groupId", mode)
        // -139：模式切离 failover 时清掉本组的手动优先节点——
        // 优先只在 failover 下有意义；不清掉的话以后再切回
        // failover 会突然用回一个旧的优先，吓人一跳。
        if (mode != "failover") {
            configurationStore.remove("groupFailoverPreferred_$groupId")
        }
    }

    // -139：failover 组里手动点的节点 = 优先节点（只排第一，
    // 存的列表顺序不动）。死了切备用、活了自动回来；0 = 没指定，
    // 按列表顺序。模式是分组的属性，点节点永远不改模式——
    // 成熟软件（Clash/Surge）也是这样：手动选只是临时指定，
    // 策略本身一直在。
    fun groupFailoverPreferred(groupId: Long): Long =
        configurationStore.getLong("groupFailoverPreferred_$groupId", 0L)

    fun setGroupFailoverPreferred(groupId: Long, profileId: Long) =
        configurationStore.putLong("groupFailoverPreferred_$groupId", profileId)

    // Primary (主) member of a group, 0 = none (fall back to current main / first member).
    fun groupPrimaryProfile(groupId: Long): Long =
        configurationStore.getLong("groupPrimaryProfile_$groupId", 0L)

    fun setGroupPrimaryProfile(groupId: Long, profileId: Long) =
        configurationStore.putLong("groupPrimaryProfile_$groupId", profileId)

    // 列表旗记住出口（2026-11-17，PRE -24）：每台连过的节点记下它测到的出口国家，
    // 断开也显示真实出口；重连/切节点时刷新。null = 这台还没连过、没测到。
    fun nodeEgressCountry(nodeId: Long): String? =
        configurationStore.getString("nodeEgressCountry_$nodeId", "")?.takeIf { it.isNotBlank() }

    // 342 优化：记住出口的版本号。列表快照记下它读表时的版本，
    // 切页回来版本变了才整表重读，没变走轻量刷新——别组记下的
    // 出口不会在本组快照里 stale 到断开后旗丢失。
    @Volatile
    var nodeEgressVersion = 0
        private set

    fun setNodeEgressCountry(nodeId: Long, countryCode: String) {
        configurationStore.putString("nodeEgressCountry_$nodeId", countryCode)
        nodeEgressVersion++
    }

    /** 342 优化：记住出口整表一次批量读，供列表 bind 快照。 */
    fun nodeEgressCountries(): Map<Long, String> {
        val raw = configurationStore.getStringsByPrefix("nodeEgressCountry_")
        val out = HashMap<Long, String>(raw.size)
        for ((key, value) in raw) {
            if (value.isBlank()) continue
            key.removePrefix("nodeEgressCountry_").toLongOrNull()
                ?.let { out[it] = value }
        }
        return out
    }

    // B2(b)：订阅更新后“恢复的节点”检测——上次更新缺失的节点名集合，
    // 按组存；下次更新时新列表里又出现的名字就是“恢复了”。
    fun subLastMissing(groupId: Long): Set<String> =
        configurationStore.getStringSet("subLastMissing_$groupId", mutableSetOf()) ?: setOf()

    fun setSubLastMissing(groupId: Long, names: Set<String>) =
        configurationStore.putStringSet("subLastMissing_$groupId", names.toMutableSet())

    // -100 订阅条件请求：上次响应的校验头，按组存；下次拉取带上，304 时跳过解析。
    fun subEtag(groupId: Long): String? =
        configurationStore.getString("subEtag_$groupId", "")?.takeIf { it.isNotBlank() }

    fun setSubEtag(groupId: Long, etag: String) {
        if (etag.isBlank()) configurationStore.remove("subEtag_$groupId")
        else configurationStore.putString("subEtag_$groupId", etag)
    }

    fun subLastModified(groupId: Long): String? =
        configurationStore.getString("subLastModified_$groupId", "")?.takeIf { it.isNotBlank() }

    fun setSubLastModified(groupId: Long, value: String) {
        if (value.isBlank()) configurationStore.remove("subLastModified_$groupId")
        else configurationStore.putString("subLastModified_$groupId", value)
    }

    // 备份 v4 JSON 旁路（201 第 1 批）：新功能数据按订阅 id（即
    // 分组 id）挂靠，存动态键 subExtras_<groupId>，值是自由
    // JSON 对象字符串。节点/分组二进制内芯已冻结，新字段一律
    // 进这里（第 2 批多镜像/不安全过滤用），不认识的键原样
    // 保留、原样进备份再导出。备份里走 subscriptionExtras 段，
    // 不进 settings 段（导出/导入两侧都过滤此键前缀）；匿名档
    // 整段不带（见 BackupContainer.sanitizeSubscriptionExtras）。
    const val SUB_EXTRAS_PREFIX = "subExtras_"

    // 旁路读-改-写锁：更新线程记 lastGoodSource 与设置页改镜像
    // 可能并发，无锁时后写者拿旧快照整段覆盖，先写者的键静默
    // 丢失。update/set 共用一把（synchronized 可重入，update
    // 锁内调 set 不自死锁）；整段覆盖的 set 也进锁，免得它插进
    // 别人的读-改之间。
    private val subscriptionExtrasLock = Any()

    /** 某订阅的旁路数据；无数据或存值损坏返回 null，不抛错。 */
    fun subscriptionExtras(groupId: Long): JSONObject? {
        val raw = configurationStore.getString("$SUB_EXTRAS_PREFIX$groupId", "")
        if (raw.isNullOrBlank()) return null
        return try {
            JSONObject(raw)
        } catch (e: Exception) {
            null
        }
    }

    /** 写旁路数据；null 或空对象即删除该订阅的旁路。 */
    fun setSubscriptionExtras(groupId: Long, extras: JSONObject?) {
        synchronized(subscriptionExtrasLock) {
            if (extras == null || extras.length() == 0) {
                configurationStore.remove("$SUB_EXTRAS_PREFIX$groupId")
            } else {
                configurationStore.putString(
                    "$SUB_EXTRAS_PREFIX$groupId", extras.toString()
                )
            }
        }
    }

    /**
     * 读-改-写旁路数据：[mutate] 拿到现有对象（无则空对象）
     * 就地改，改完自动存回；改成空对象则删除。只动自己认领
     * 的键，不清别人的键——新旧版本共存时未知键得以保留。
     * 全程持 subscriptionExtrasLock：并发的另一处读-改-写
     * （更新记来源/设置页改镜像）排队，不互相覆盖。
     */
    fun updateSubscriptionExtras(
        groupId: Long, mutate: (JSONObject) -> Unit
    ) {
        synchronized(subscriptionExtrasLock) {
            val extras = subscriptionExtras(groupId) ?: JSONObject()
            mutate(extras)
            setSubscriptionExtras(groupId, extras)
        }
    }

    /** 全部订阅旁路数据（备份导出用）；单条损坏只跳过该条。 */
    fun allSubscriptionExtras(): Map<Long, JSONObject> {
        val out = LinkedHashMap<Long, JSONObject>()
        for (pair in PublicDatabase.kvPairDao.all()) {
            if (!pair.key.startsWith(SUB_EXTRAS_PREFIX)) continue
            val groupId = pair.key.removePrefix(SUB_EXTRAS_PREFIX)
                .toLongOrNull() ?: continue
            val raw = pair.string ?: continue
            try {
                out[groupId] = JSONObject(raw)
            } catch (e: Exception) {
                // 单条损坏跳过，不拖垮整份备份导出。
            }
        }
        return out
    }

    // 删组/删节点时清掉对应的动态 key，不留孤 key 在 kv 表里。
    // 组 key：出站模式、主节点、订阅提醒的三处去重标记、上次缺失集合。
    fun removeGroupKeys(groupId: Long) {
        configurationStore.remove("groupOutboundMode_$groupId")
        configurationStore.remove("groupFailoverPreferred_$groupId")
        configurationStore.remove("groupPrimaryProfile_$groupId")
        configurationStore.remove("subReminderExpireDay_$groupId")
        configurationStore.remove("subReminderTraffic_$groupId")
        configurationStore.remove("subReminderExpired_$groupId")
        configurationStore.remove("subLastMissing_$groupId")
        configurationStore.remove("subEtag_$groupId")
        configurationStore.remove("subLastModified_$groupId")
        configurationStore.remove("$SUB_EXTRAS_PREFIX$groupId")
    }

    // WARP 批：免费 WARP 节点的注册元数据（device_id/token/
    // license_bound 的 JSON），按节点 id 存动态键
    // warpMeta_<profileId>。bean 二进制已冻结不加字段；token 是
    // 凭据，不进备份（导出/导入两侧都过滤此键前缀，见
    // BackupContent/BackupFragment），写它也不触发自动备份
    // （autoBackupExcludedPrefixes）。license 本身不落盘，只存
    // license_bound 标志。
    const val WARP_META_PREFIX = "warpMeta_"

    fun warpMeta(profileId: Long): String? =
        configurationStore.getString("$WARP_META_PREFIX$profileId", "")
            ?.takeIf { it.isNotBlank() }

    fun setWarpMeta(profileId: Long, json: String?) {
        if (json.isNullOrBlank()) {
            configurationStore.remove("$WARP_META_PREFIX$profileId")
        } else {
            configurationStore.putString("$WARP_META_PREFIX$profileId", json)
        }
    }

    // 节点 key：记住的出口国家、WARP 注册元数据。
    fun removeNodeKeys(nodeId: Long) {
        configurationStore.remove("nodeEgressCountry_$nodeId")
        configurationStore.remove("$WARP_META_PREFIX$nodeId")
        configurationStore.remove("$MANUAL_PROFILE_PREFIX$nodeId")
    }

    // 主节点被删时清掉指向它的主节点 key（缺省即 0 = 无主节点）。
    fun clearGroupPrimaryProfile(groupId: Long) {
        configurationStore.remove("groupPrimaryProfile_$groupId")
    }

    // 325：导入/新建/WARP 一律落当前分组，订阅组也不改道——
    // 此前当前组是订阅组时退到第一个普通组，用户在订阅组里
    // 导入 MASQUE 落到了改名过的种子组，看着像丢了。手动进
    // 订阅组的节点由 manualProfile_ 标记护住，订阅更新不认领、
    // 不覆盖、不清理（见 ProfileManager.createProfile 与
    // RawUpdater 的 exists 分池）。
    fun selectedGroupForImport(): Long = currentGroup().id

    // 手动节点标记：经 ProfileManager.createProfile 入库（导入/
    // 新建/扫码/深链/WARP）且落订阅组的节点打此标记，订阅
    // 更新只管订阅自己拉来的节点。备份里标记随节点段走
    // （BackupContent 的 manualProfiles 段，匿名档也带——只含
    // 节点 id，节点段本身已有）；settings 段里仍留一份镜像
    // 给旧版导入器读，新版恢复不认 settings 里的标记（只恢复
    // 设置时源机 id 会误标本机同 id 的订阅节点），旧备份无
    // manualProfiles 段时才把 settings 标记作旧路回退、且仅
    // 在同时恢复节点段时按恢复后的节点校验应用
    // （见 BackupFragment.finishImport）。
    const val MANUAL_PROFILE_PREFIX = "manualProfile_"

    fun markManualProfile(profileId: Long) {
        configurationStore.putString("$MANUAL_PROFILE_PREFIX$profileId", "1")
    }

    fun unmarkManualProfile(profileId: Long) {
        configurationStore.remove("$MANUAL_PROFILE_PREFIX$profileId")
    }

    fun isManualProfile(profileId: Long): Boolean =
        configurationStore.getString("$MANUAL_PROFILE_PREFIX$profileId", "")
            ?.isNotBlank() == true

    /** 全部手动标记的节点 id（备份导出/恢复校验用）；非数字后缀的孤儿键不算。 */
    fun manualProfileIds(): Set<Long> =
        PublicDatabase.kvPairDao.all()
            .filter { it.key.startsWith(MANUAL_PROFILE_PREFIX) }
            .mapNotNull {
                it.key.removePrefix(MANUAL_PROFILE_PREFIX).toLongOrNull()
            }
            .toSet()

    /**
     * 清掉全部手动标记（含非数字后缀的孤儿键）。覆盖恢复节点
     * 段时先清再按备份标记重打：旧标记指向的节点已被整表
     * 替换，留着会按 id 撞上恢复进来的订阅节点、误护住它。
     */
    fun clearManualProfiles() {
        for (pair in PublicDatabase.kvPairDao.all()) {
            if (pair.key.startsWith(MANUAL_PROFILE_PREFIX)) {
                configurationStore.remove(pair.key)
            }
        }
    }

    var appTLSVersion by configurationStore.string(Key.APP_TLS_VERSION) { "1.2" }
    // 2026-11-07：与 settings_misc.xml 默认值 "1.2" 对齐（此前代码默认 ""）。
    // RawUpdater 只对 "1.3" 做 restrictedTLS，"1.2" 与 "" 行为相同，此处只为与 XML 一致。
    var enableClashAPI by configurationStore.boolean(Key.ENABLE_CLASH_API)
    // 安全加固（0.2.29 -26）：值由 SecurityHardening.ensureInitialized() 在配置构建时生成一次并持久化。
    var clashApiSecret by configurationStore.string(Key.CLASH_API_SECRET) { "" }
    var mixedInboundUser by configurationStore.string(Key.MIXED_INBOUND_USER) { "rift" }
    var mixedInboundPass by configurationStore.string(Key.MIXED_INBOUND_PASS) { "" }
    var localProxyAuthEnabled by configurationStore.boolean(Key.LOCAL_PROXY_AUTH) { true }
    // 应用内更新（0.2.29 -26）：待安装的版本名（用于复用已下载的 APK）、上次自动检查时间。
    var pendingUpdateVersion by configurationStore.string(Key.PENDING_UPDATE_VERSION) { "" }
    var lastUpdateCheckTime by configurationStore.long(Key.LAST_UPDATE_CHECK) { 0L }
    // 玻璃效果（抽屉景深/抽屉玻璃/弹窗；原底栏玻璃随底栏去掉）：默认开，仅 Android 12+ 且非低内存设备生效。
    var glassEffect by configurationStore.boolean(Key.GLASS_EFFECT) { true }
    // 243：网速测速点。"" = 自动（Apple Anycast），
    // "cloudflare" / "cloudflare-h3" = Cloudflare 端点。
    var speedEndpoint by configurationStore.string(Key.SPEED_ENDPOINT) { "" }

    var allowInsecureOnRequest by configurationStore.boolean(Key.ALLOW_INSECURE_ON_REQUEST)
    var networkChangeResetConnections by configurationStore.boolean(Key.NETWORK_CHANGE_RESET_CONNECTIONS) { true }
    var wakeResetConnections by configurationStore.boolean(Key.WAKE_RESET_CONNECTIONS) { false }
    // 2026-11-07：唤醒重置默认改关。实测：小米 14 Pro 关后 2h08m 息屏亮屏干净、
    // 小米 15 关后 5h51m 过夜亮屏秒进外网（68 条 VLESS 代理连接在走），
    // 均无需切节点；开着反而会在亮屏时把连接全关掉、服务回得慢。
    // 开关本身保留，已存的设置值不受影响；开着时唤醒仍走 reload（见 BaseService）。

    // WebDAV backup: server / username in plain DataStore, password only as
    // AndroidKeyStore-encrypted ciphertext (see WebDavBackup).
    var webdavServer by configurationStore.string(Key.WEBDAV_SERVER) { WebDavBackup.DEFAULT_SERVER }
    var webdavUsername by configurationStore.string(Key.WEBDAV_USERNAME) { "" }
    var webdavPasswordEncrypted by configurationStore.string(Key.WEBDAV_PASSWORD) { "" }
    // Backup file name (2026-12-09): local export, manual WebDAV
    // upload and auto backup all use this name; default rift_backup.json.
    var backupFileName by configurationStore.string(Key.BACKUP_FILE_NAME) { WebDavBackup.FILE_NAME }
    // Backup passphrase (181): empty = backups stay plain JSON. When
    // set, only the AndroidKeyStore-encrypted ciphertext lives here
    // (see BackupCrypto); the passphrase itself is never stored plain.
    var backupPassphraseEncrypted by configurationStore.string(Key.BACKUP_PASSPHRASE) { "" }

    // Auto backup (2026-11-10): on by default; lastTime 0 = never ran.
    var autoBackupEnabled by configurationStore.boolean(Key.AUTO_BACKUP_ENABLED) { true }
    var autoBackupLastTime by configurationStore.long(Key.AUTO_BACKUP_LAST_TIME) { 0L }
    var autoBackupLastResult by configurationStore.string(Key.AUTO_BACKUP_LAST_RESULT) { "" }
    // 审核 #25：本轮防抖第一次排队时间（0 = 无待跑备份），见 AutoBackup。
    var autoBackupFirstPendingTime by configurationStore.long(
        Key.AUTO_BACKUP_FIRST_PENDING
    ) { 0L }
    // Rule auto-update (2026-12-07): on by default; lastCheck 0 = never checked.
    var ruleAutoUpdate by configurationStore.boolean(Key.RULE_AUTO_UPDATE) { true }
    var ruleAutoUpdateLastCheck by configurationStore.long(Key.RULE_AUTO_UPDATE_LAST_CHECK) { 0L }
    // Last manual WebDAV upload (backup page "Backup now" row).
    var webdavLastUploadTime by configurationStore.long(Key.WEBDAV_LAST_UPLOAD_TIME) { 0L }
    var webdavLastUploadResult by configurationStore.string(Key.WEBDAV_LAST_UPLOAD_RESULT) { "" }
    // Restore strategy (2026-11-10): 0 = overwrite, 1 = merge.
    var restoreStrategy by configurationStore.int(Key.RESTORE_STRATEGY) { 0 }
    // Routing mode (2026-11-10): 0 = rule, 1 = global, 2 = direct.
    var routeMode by configurationStore.int(Key.ROUTE_MODE) { 0 }

    // 用量统计（2026-11-12，0.2.21）：每日流量桶 JSON 与结算日，见 TrafficStatsStore。
    var trafficDailyJson by configurationStore.string("trafficDailyJson") { "" }
    var trafficBillingDay by configurationStore.int("trafficBillingDay") { 1 }
    // 清除时间点（2026-11-12，0.2.21 -3）：首页“清除流量统计”写当前毫秒，
    // 后台服务据此丢掉清之前攒的待刷量、把内存累计清零，别又写回来。
    var trafficClearEpoch by configurationStore.long("trafficClearEpoch") { 0L }
    // 路由查询最近记录（目标/端口/时间 JSON）：本机使用痕迹，
    // 不进备份、不触发自动备份、日志脱敏（见 BackupContent/CrashHandler）。
    var routeQueryHistoryJson by configurationStore.string("routeQueryHistoryJson") { "" }
    // 波形历史（2026-11-12，0.2.21 -5）：service 每 60 秒把最近 60 个
    // 下行速率（bytes/s）写成 JSON 数组，供首页波形图读出来当初始样本。
    var sparklineHistoryJson by configurationStore.string("sparklineHistoryJson") { "" }
    // 节点国旗缓存（2026-11-13，0.2.23 -10）：serverAddress -> 国家码 JSON，见 NodeFlag。
    // 名字里没地名的节点靠它记 ipwho.is 查到的归属，下次直接读缓存，不再联网。
    var nodeFlagJson by configurationStore.string("nodeFlagJson") { "" }

    //

    var isExpert by configurationStore.boolean(Key.APP_EXPERT)
    var appTheme by configurationStore.int(Key.APP_THEME)
    var nightTheme by configurationStore.stringToInt(Key.NIGHT_THEME)
    var serviceMode by configurationStore.string(Key.SERVICE_MODE) { Key.MODE_VPN }

    var trafficSniffing by configurationStore.stringToInt(Key.TRAFFIC_SNIFFING) { 1 }
    var resolveDestination by configurationStore.boolean(Key.RESOLVE_DESTINATION)

    var mtu by configurationStore.stringToInt(Key.MTU) { 1400 }

    // 审核 #29 一次性迁移标记：默认 false = 还没迁过。
    var mtuMigrated1400 by configurationStore.boolean(Key.MTU_MIGRATED_1400) { false }

    /**
     * 审核 #29：旧默认 1500 已落盘的老用户（含手动选过 1500 的，
     * 用户拍板一并改）一次性改 1400；9000 等其他值不动，新装
     * 默认本就是 1400。标记防重复：迁后手动选回 1500 不再被改。
     * 先写值再盖标记，中途崩溃下次启动重跑仍收敛。启动期
     * （RiftApp）与备份恢复后各调一次，幂等。
     */
    fun migrateMtu1500To1400() {
        if (mtuMigrated1400) return
        if (mtu == 1500) mtu = 1400
        mtuMigrated1400 = true
    }

    var bypassLan by configurationStore.boolean(Key.BYPASS_LAN)
    var bypassLanInCore by configurationStore.boolean(Key.BYPASS_LAN_IN_CORE)

    var allowAccess by configurationStore.boolean(Key.ALLOW_ACCESS)

    // -100 局域网鉴权门禁：mixed 入站监听 0.0.0.0 只当 allowAccess 与本地代理鉴权同时开；
    // 否则只绑回环（“要么鉴权监听、要么回环”）。ConfigBuilder 的 bind 与 SecurityHardening
    // 的试绑地址都以它为准，不得各自重算。
    val mixedListenLan: Boolean
        get() = allowAccess && localProxyAuthEnabled

    var speedInterval by configurationStore.stringToInt(Key.SPEED_INTERVAL) { 1000 }
    // 2026-11-07：与 settings_general.xml 默认值 1000 对齐（此前代码默认 0）。
    // TrafficLooper.loop() 在 delayMs == 0 时直接 return，流量统计永不更新。
    var showGroupInNotification by configurationStore.boolean("showGroupInNotification")

    var globalCustomConfig by configurationStore.string(Key.GLOBAL_CUSTOM_CONFIG) { "" }

    var remoteDns by configurationStore.string(Key.REMOTE_DNS) { "https://dns.google/dns-query" }
    var directDns by configurationStore.string(Key.DIRECT_DNS) { "https://223.5.5.5/dns-query" }
    var enableDnsRouting by configurationStore.boolean(Key.ENABLE_DNS_ROUTING) { true }
    var enableFakeDns by configurationStore.boolean(Key.ENABLE_FAKEDNS) { true }
    // Block WebRTC STUN (2026-11-24, default off per user: turn it on in Route Settings if needed).
    var blockStun by configurationStore.boolean(Key.BLOCK_STUN) { false }
    // DoT 策略（182）：853 默认强制走代理，避免解析器被国内直连等规则带偏；
    // 严格拦截默认关，开启后拒绝 853 并 supersede 强制代理。
    var forceDotProxy by configurationStore.boolean(Key.FORCE_DOT_PROXY) { true }
    var blockDot by configurationStore.boolean(Key.BLOCK_DOT) { false }
    // 连后 DNS 自检（184）：默认开（通过沉默不扰民）。连上时在 :bg
    // 进程现读，不进核心配置，故设置页不接 reloadListener；与
    // settings_route.xml 的 app:defaultValue="true" 一致。
    var dnsSelfCheck by configurationStore.boolean(Key.DNS_SELF_CHECK) { true }
    // 出口 IP 自动查询（364）：默认开，与 settings_general.xml 的
    // app:defaultValue="true" 一致。连上/状态卡现读，关后只挡
    // 自动查询，手动点按与泄露检测照常查。
    var egressAutoQuery by configurationStore.boolean(Key.EGRESS_AUTO_QUERY) { true }
    // 首启地区预设（185）：默认 false = 还没处理过。应用预设/跳过后
    // 置 true 永不再弹；老用户升级由 FirstLaunchPreset 静默盖章。
    var firstLaunchPresetHandled by configurationStore.boolean(Key.FIRST_LAUNCH_PRESET_HANDLED) { false }
    // 首启预设待补全（186）：名单因应用列表权限未授而不完整时为 true，
    // handled 保持 false，授权后补算全名单才完成；用户手动接管名单时清除。
    var firstLaunchPresetPending by configurationStore.boolean(Key.FIRST_LAUNCH_PRESET_PENDING) { false }
    // 首启预设托管中（187）：默认 false。应用预设（完整或待补全）时
    // 置 true，表示预设设置仍由首启预设托管；用户跳过、放弃补全或
    // 手动改名单/模式接管时清 false，之后不再按预设托管处理。
    var firstLaunchPresetManaged by configurationStore.boolean(Key.FIRST_LAUNCH_PRESET_MANAGED) { false }
    // 首启预设权限已提示（187）：默认 false = 还没提示过「获取应用
    // 列表」权限；提示过后置 true，避免重复弹窗打扰。
    var firstLaunchPresetPermissionPrompted by configurationStore.boolean(Key.FIRST_LAUNCH_PRESET_PERMISSION_PROMPTED) { false }
    // 297：存量手动名单入口壳补齐迁移版本，默认 0 = 未补；
    // 补完/全新安装首启处理后置 1，永不重跑。
    var perAppShellHealVersion by configurationStore.int(Key.PER_APP_SHELL_HEAL_VERSION) { 0 }
    // 318：免费 WARP 入口解锁标记，默认 false = 添加菜单不出现；
    // 关于页连点版本号 7 次置 true 并持久化，之后入口常驻。
    var warpUnlocked by configurationStore.boolean(Key.WARP_UNLOCKED) { false }

    var rulesProvider by configurationStore.stringToInt(Key.RULES_PROVIDER) { 4 }
    var logLevel by configurationStore.stringToInt(Key.LOG_LEVEL)
    var logBufSize by configurationStore.int(Key.LOG_BUF_SIZE) { 0 }
    var acquireWakeLock by configurationStore.boolean(Key.ACQUIRE_WAKE_LOCK)

    // hopefully hashCode = mHandle doesn't change, currently this is true from KitKat to Nougat
    private val userIndex by lazy { Binder.getCallingUserHandle().hashCode() }

    /** 本 profile 的默认 mixed 端口（2080 + userIndex）。副 profile 下它不是 2080， */
    val defaultMixedPort: Int get() = 2080 + userIndex

    var mixedPort: Int
        get() = getLocalPort(Key.MIXED_PORT, 2080)
        set(value) = saveLocalPort(Key.MIXED_PORT, value)

    /** mixedPort 是不是随机分配的。true = ensureInitialized 随机出的（可自动重置）；
     * false = 用户在设置里手动改的（端口冲突时绝不静默改掉）。默认 true：老用户
     * 的随机端口本来就是自动分配的；手动改过端口的用户下次再改时会置 false。 */
    var mixedPortAuto by configurationStore.boolean(Key.MIXED_PORT_AUTO) { true }

    /** 端口被别的进程抢占致服务起不来时，把 mixedPort 打回默认，下次启动重新随机。 */
    fun resetMixedPort() {
        mixedPort = defaultMixedPort
    }

    fun initGlobal() {
        if (configurationStore.getString(Key.MIXED_PORT) == null) {
            mixedPort = mixedPort
        }
    }


    private fun getLocalPort(key: String, default: Int): Int {
        return parsePort(configurationStore.getString(key), default + userIndex)
    }

    private fun saveLocalPort(key: String, value: Int) {
        configurationStore.putString(key, "$value")
    }

    var ipv6Mode by configurationStore.stringToInt(Key.IPV6_MODE) { IPv6Mode.DISABLE }

    var meteredNetwork by configurationStore.boolean(Key.METERED_NETWORK)
    var proxyApps by configurationStore.boolean(Key.PROXY_APPS)
    var bypass by configurationStore.boolean(Key.BYPASS_MODE) { true }
    var individual by configurationStore.string(Key.INDIVIDUAL)
    // 180：默认保护 android 系统包；关闭后才允许手动把它勾进绕过直连名单。
    var systemTrafficProtection by configurationStore.boolean(Key.SYSTEM_TRAFFIC_PROTECTION) { true }
    var showDirectSpeed by configurationStore.boolean(Key.SHOW_DIRECT_SPEED) { true }

    val persistAcrossReboot by configurationStore.boolean(Key.PERSIST_ACROSS_REBOOT) { false }

    var appendHttpProxy by configurationStore.boolean(Key.APPEND_HTTP_PROXY)
    var connectionTestURL by configurationStore.string(Key.CONNECTION_TEST_URL) { CONNECTION_TEST_URL }
    var connectionTestConcurrent by configurationStore.int("connectionTestConcurrent") { 5 }
    // Download test (peer batch item 4, 2026-12-02): read at test time, no reload.
    var downloadTestURL by configurationStore.string(Key.DOWNLOAD_TEST_URL) { DOWNLOAD_TEST_URL }
    var downloadTestMaxSeconds by configurationStore.stringToInt(Key.DOWNLOAD_TEST_MAX_SECONDS) { 30 }
    var downloadTestMaxMB by configurationStore.stringToInt(Key.DOWNLOAD_TEST_MAX_MB) { 5 }
    // Auto speed test (step ②, 2026-11-25): periodic test of the current group, :bg worker.
    var autoSpeedTestEnabled by configurationStore.boolean(Key.AUTO_SPEED_TEST_ENABLED) { false }
    var autoSpeedTestInterval by configurationStore.stringToInt(Key.AUTO_SPEED_TEST_INTERVAL) { 60 }
    var autoSpeedTestWifiOnly by configurationStore.boolean(Key.AUTO_SPEED_TEST_WIFI_ONLY) { true }
    var autoSpeedTestMode by configurationStore.string(Key.AUTO_SPEED_TEST_MODE) { "url" }
    var autoSpeedTestLastTime by configurationStore.long(Key.AUTO_SPEED_TEST_LAST_TIME) { 0L }
    var alwaysShowAddress by configurationStore.boolean(Key.ALWAYS_SHOW_ADDRESS)

    var tunImplementation by configurationStore.stringToInt(Key.TUN_IMPLEMENTATION) { TunImplementation.GVISOR }
    var profileTrafficStatistics by configurationStore.boolean(Key.PROFILE_TRAFFIC_STATISTICS) { true }

    var yacdURL by configurationStore.string("yacdURL") { "http://127.0.0.1:9090/ui" }

    // protocol

    var globalAllowInsecure by configurationStore.boolean(Key.GLOBAL_ALLOW_INSECURE) { false }

    // Hysteria2 增强（2026-11-10，规划第 13 项）：全局默认值，全部默认未设。
    var hy2BbrProfile by configurationStore.string(Key.HY2_BBR_PROFILE) { "" }
    var hy2DisableChromeParrot by configurationStore.boolean(Key.HY2_DISABLE_CHROME_PARROT) { false }
    var hy2HopIntervalMax by configurationStore.string(Key.HY2_HOP_INTERVAL_MAX) { "" }
    var hy2BrutalDebug by configurationStore.boolean(Key.HY2_BRUTAL_DEBUG) { false }

    // AnyTLS 会话复用（2026-11-10，规划第 14 项）：空 = 未设，走核心默认。
    var anytlsIdleCheckInterval by configurationStore.string(Key.ANYTLS_IDLE_CHECK_INTERVAL) { "" }
    var anytlsIdleTimeout by configurationStore.string(Key.ANYTLS_IDLE_TIMEOUT) { "" }
    var anytlsMinIdleSession by configurationStore.string(Key.ANYTLS_MIN_IDLE_SESSION) { "" }

    // Optimistic DNS（2026-11-10，规划第 14 项）：默认关；超时空 = 核心默认 72 小时。
    var dnsOptimisticEnabled by configurationStore.boolean(Key.DNS_OPTIMISTIC_ENABLED) { false }
    var dnsOptimisticTimeout by configurationStore.string(Key.DNS_OPTIMISTIC_TIMEOUT) { "" }

    // old cache, DO NOT ADD

    var dirty by profileCacheStore.boolean(Key.PROFILE_DIRTY)
    var editingId by profileCacheStore.long(Key.PROFILE_ID)
    var editingGroup by profileCacheStore.long(Key.PROFILE_GROUP)
    var profileName by profileCacheStore.string(Key.PROFILE_NAME)
    var serverAddress by profileCacheStore.string(Key.SERVER_ADDRESS)
    var serverPort by profileCacheStore.stringToInt(Key.SERVER_PORT)
    var serverPorts by profileCacheStore.string("serverPorts")
    // 端口跳跃范围（2026-11-23 -67）：编辑页“端口跳跃”栏，存 mport。
    var serverHopPorts by profileCacheStore.string("serverHopPorts")
    var serverUsername by profileCacheStore.string(Key.SERVER_USERNAME)
    var serverPassword by profileCacheStore.string(Key.SERVER_PASSWORD)
    var serverPassword1 by profileCacheStore.string(Key.SERVER_PASSWORD1)
    var serverMethod by profileCacheStore.string(Key.SERVER_METHOD)

    var sharedStorage by profileCacheStore.string("sharedStorage")

    var serverProtocol by profileCacheStore.string(Key.SERVER_PROTOCOL)
    var serverObfs by profileCacheStore.string(Key.SERVER_OBFS)

    var serverNetwork by profileCacheStore.string(Key.SERVER_NETWORK)
    var serverHost by profileCacheStore.string(Key.SERVER_HOST)
    var serverPath by profileCacheStore.string(Key.SERVER_PATH)
    var serverSNI by profileCacheStore.string(Key.SERVER_SNI)
    var serverEncryption by profileCacheStore.string(Key.SERVER_ENCRYPTION)
    var serverALPN by profileCacheStore.string(Key.SERVER_ALPN)
    var serverCertificates by profileCacheStore.string(Key.SERVER_CERTIFICATES)
    // -114 A2：HY2 证书 SHA-256 指纹（64 位小写 hex，编辑页临时键）。
    var serverCertificateSha256 by profileCacheStore.string(Key.SERVER_CERTIFICATE_SHA256)
    var serverMTU by profileCacheStore.stringToInt(Key.SERVER_MTU)
    var serverHeaders by profileCacheStore.string(Key.SERVER_HEADERS)
    var serverAllowInsecure by profileCacheStore.boolean(Key.SERVER_ALLOW_INSECURE)

    var serverAuthType by profileCacheStore.stringToInt(Key.SERVER_AUTH_TYPE)
    var serverUploadSpeed by profileCacheStore.stringToInt(Key.SERVER_UPLOAD_SPEED)
    var serverDownloadSpeed by profileCacheStore.stringToInt(Key.SERVER_DOWNLOAD_SPEED)
    var serverStreamReceiveWindow by profileCacheStore.stringToIntIfExists(Key.SERVER_STREAM_RECEIVE_WINDOW)
    var serverConnectionReceiveWindow by profileCacheStore.stringToIntIfExists(Key.SERVER_CONNECTION_RECEIVE_WINDOW)
    var serverDisableMtuDiscovery by profileCacheStore.boolean(Key.SERVER_DISABLE_MTU_DISCOVERY)
    var serverHopInterval by profileCacheStore.stringToInt(Key.SERVER_HOP_INTERVAL) { 30 }

    var protocolVersion by profileCacheStore.stringToInt(Key.PROTOCOL_VERSION) { 2 } // default is SOCKS5

    var serverProtocolInt by profileCacheStore.stringToInt(Key.SERVER_PROTOCOL)
    var serverPrivateKey by profileCacheStore.string(Key.SERVER_PRIVATE_KEY)
    var serverInsecureConcurrency by profileCacheStore.stringToInt(Key.SERVER_INSECURE_CONCURRENCY)

    var serverUDPRelayMode by profileCacheStore.string(Key.SERVER_UDP_RELAY_MODE)
    var serverCongestionController by profileCacheStore.string(Key.SERVER_CONGESTION_CONTROLLER)
    var serverDisableSNI by profileCacheStore.boolean(Key.SERVER_DISABLE_SNI)
    var serverReduceRTT by profileCacheStore.boolean(Key.SERVER_REDUCE_RTT)

    var routeName by profileCacheStore.string(Key.ROUTE_NAME)
    var routeDomain by profileCacheStore.string(Key.ROUTE_DOMAIN)
    var routeIP by profileCacheStore.string(Key.ROUTE_IP)
    var routePort by profileCacheStore.string(Key.ROUTE_PORT)
    var routeSourcePort by profileCacheStore.string(Key.ROUTE_SOURCE_PORT)
    var routeNetwork by profileCacheStore.string(Key.ROUTE_NETWORK)
    var routeSource by profileCacheStore.string(Key.ROUTE_SOURCE)
    var routeProtocol by profileCacheStore.string(Key.ROUTE_PROTOCOL)
    var routeOutbound by profileCacheStore.stringToInt(Key.ROUTE_OUTBOUND)
    var routeOutboundRule by profileCacheStore.long(Key.ROUTE_OUTBOUND + "Long")
    var routePackages by profileCacheStore.string(Key.ROUTE_PACKAGES)

    var frontProxy by profileCacheStore.long(Key.GROUP_FRONT_PROXY + "Long")
    var landingProxy by profileCacheStore.long(Key.GROUP_LANDING_PROXY + "Long")
    var frontProxyTmp by profileCacheStore.stringToInt(Key.GROUP_FRONT_PROXY)
    var landingProxyTmp by profileCacheStore.stringToInt(Key.GROUP_LANDING_PROXY)

    var serverConfig by profileCacheStore.string(Key.SERVER_CONFIG)
    var serverCustom by profileCacheStore.string(Key.SERVER_CUSTOM)
    var serverCustomOutbound by profileCacheStore.string(Key.SERVER_CUSTOM_OUTBOUND)

    var groupName by profileCacheStore.string(Key.GROUP_NAME)
    var groupType by profileCacheStore.stringToInt(Key.GROUP_TYPE)
    var groupOrder by profileCacheStore.stringToInt(Key.GROUP_ORDER)
    var groupIsSelector by profileCacheStore.boolean(Key.GROUP_IS_SELECTOR)

    var subscriptionLink by profileCacheStore.string(Key.SUBSCRIPTION_LINK)
    var subscriptionForceResolve by profileCacheStore.boolean(Key.SUBSCRIPTION_FORCE_RESOLVE)
    var subscriptionDeduplication by profileCacheStore.boolean(Key.SUBSCRIPTION_DEDUPLICATION)
    var subscriptionExcludeRegex by profileCacheStore.string(Key.SUBSCRIPTION_EXCLUDE_REGEX)
    // 201 第 2 批编辑缓存：镜像链接（一行一个）与不安全过滤开关；
    // 真值存 JSON 旁路（SubscriptionExtras），这里只是编辑页缓存，
    // 默认空/关与 group_preferences.xml 的 defaultValue 一致。
    // 两者只在订阅更新时现读，不改核心配置，不接 reloadListener。
    var subscriptionMirrorLinks by profileCacheStore.string(Key.SUBSCRIPTION_MIRROR_LINKS)
    var subscriptionFilterUnsafe by profileCacheStore.boolean(Key.SUBSCRIPTION_FILTER_UNSAFE)
    var subscriptionUpdateWhenConnectedOnly by profileCacheStore.boolean(Key.SUBSCRIPTION_UPDATE_WHEN_CONNECTED_ONLY)
    var subscriptionUserAgent by profileCacheStore.string(Key.SUBSCRIPTION_USER_AGENT)
    var subscriptionAutoUpdate by profileCacheStore.boolean(Key.SUBSCRIPTION_AUTO_UPDATE)
    var subscriptionAutoUpdateDelay by profileCacheStore.stringToInt(Key.SUBSCRIPTION_AUTO_UPDATE_DELAY) { 1440 }
    // 2026-11-07：与 group_preferences.xml 默认值 1440 及 SubscriptionBean
    // （autoUpdateDelay == null 时补 1440）对齐，此前代码默认 360 是错的。

    // 订阅更新连接方式三档（2026-12-02）：0 优先代理（默认）、1 仅代理、2 仅直连。
    // 更新时现读，改了不用重载，故不接 reloadListener；默认值须与
    // settings_general.xml 的 app:defaultValue="0" 一致。
    var subscriptionFetchMode by configurationStore.stringToInt(Key.SUBSCRIPTION_FETCH_MODE) { 0 }

    // -114 A1：HWID 订阅设备绑定（Remna.st 规范）。开关默认关——用户是
    // 自建 3x-ui 面板唯一用户，面板不用 HWID；持久设备 ID 默认不要往外发。
    // 读订阅时现读，改了不用重载，故不接 reloadListener。
    var subscriptionHwidEnabled by configurationStore.boolean(Key.SUBSCRIPTION_HWID_ENABLED)

    // -116 A4：订阅更新后流水线三开关，默认全关（逐项 opt-in）。
    // 更新成功后读一次即用，改了不用重载，故不接 reloadListener。
    var subscriptionPipelineAutoTest by configurationStore.boolean(Key.SUBSCRIPTION_PIPELINE_AUTO_TEST) { false }
    var subscriptionPipelinePruneInvalid by configurationStore.boolean(Key.SUBSCRIPTION_PIPELINE_PRUNE_INVALID) { false }
    var subscriptionPipelineSortByDelay by configurationStore.boolean(Key.SUBSCRIPTION_PIPELINE_SORT_BY_DELAY) { false }

    // 随安装生成的 UUID（标准 UUID 形，36 字符，符合 Remnawave v3.0.0 的
    // /^[a-zA-Z0-9=-]{10,64}$/ 校验）。第一次开开关拉订阅时才生成并落盘；
    // 备份不带此 ID（见 BackupContent），每台设备各用各的 UUID。
    private var subscriptionHwidUuidStored by configurationStore.string(Key.SUBSCRIPTION_HWID_UUID)
    // -115 小修1：惰性生成须同步——两个分组同时更新会各生成一个、后写胜出。
    private val hwidUuidLock = Any()
    val subscriptionHwidUuid: String
        get() = synchronized(hwidUuidLock) {
            val existing = subscriptionHwidUuidStored
            if (existing.isNotBlank()) return@synchronized existing
            val generated = UUID.randomUUID().toString()
            subscriptionHwidUuidStored = generated
            generated
        }

    // 2026-11-14，0.2.24 -19，M-12：从 profileCacheStore（TempDatabase，
    // 内存库，进程重启即清零）移到 configurationStore（PublicDatabase，
    // 落盘）。之前用户手动删光规则后，下次进程启动 getRules() 见 flag
    // 已清零，又把 5 条默认规则悄悄种回来，无法长期保持“零规则”。
    // 注意：升级后首次若规则表为空，会按旧逻辑补种一次并持久置 true，
    // 此后删光不再重种；路由页“重置”仍显式置 false 触发补种。
    var rulesFirstCreate by configurationStore.boolean("rulesFirstCreate")

    // 服务分流（2026-12-02）：分流页服务分流段是否展开，默认收起。
    var serviceMapExpanded by configurationStore.boolean("serviceMapExpanded")

    // 审核 #21：设置变更触发自动备份。以前 AutoBackup.schedule
    // 只挂在节点/分组/规则变更上，改设置（DNS、分应用、路由模式
    // 等）云端 settings 无限期过期。configurationStore 是全部
    // 设置的唯一写入面（设置页 Preference、DataStore 委托、动态
    // 键都走它），在此注册监听一处覆盖；防抖复用
    // AutoBackup.schedule 的 5 分钟 REPLACE，连续改只传一次。
    // 排除运行时记账键：它们要么不进备份（HWID/预设标记/备份
    // 密码），要么是备份自身的结果记录（触发会自激循环：上传
    // 成功写 lastTime → 再排一轮 → 再上传……），要么高频变化
    // 且只是缓存（出口国家、订阅校验头、流量桶、测速互斥）。
    // profileCacheStore（编辑页临时键）不注册，不在此列。
    private val autoBackupExcludedKeys = setOf(
        Key.AUTO_BACKUP_LAST_TIME, Key.AUTO_BACKUP_LAST_RESULT,
        Key.AUTO_BACKUP_FIRST_PENDING,
        Key.WEBDAV_LAST_UPLOAD_TIME, Key.WEBDAV_LAST_UPLOAD_RESULT,
        Key.BACKUP_PASSPHRASE, Key.SUBSCRIPTION_HWID_UUID,
        Key.FIRST_LAUNCH_PRESET_HANDLED, Key.FIRST_LAUNCH_PRESET_PENDING,
        Key.FIRST_LAUNCH_PRESET_MANAGED,
        Key.FIRST_LAUNCH_PRESET_PERMISSION_PROMPTED,
        Key.PER_APP_SHELL_HEAL_VERSION,
        // 318：解锁标记不进备份，写它不触发自动备份。
        Key.WARP_UNLOCKED,
        Key.PROFILE_CURRENT, Key.PROFILE_ID, Key.PROFILE_GROUP,
        Key.MTU_MIGRATED_1400, Key.LAST_UPDATE_CHECK,
        Key.PENDING_UPDATE_VERSION, Key.RULE_AUTO_UPDATE_LAST_CHECK,
        "trafficDailyJson", "trafficClearEpoch", "sparklineHistoryJson",
        "nodeFlagJson", "serviceMapExpanded", "autoSpeedTestRun",
        // 路由查询历史不进备份，写它也不该触发自动备份。
        "routeQueryHistoryJson",
        // 235：失败原因运行时记账，不进备份、不触发自动备份。
        "lastServiceError",
        // 236：失效规则警告同为运行时记账。
        "lastRouteWarning",
        // 中7：出口 tag 表同为运行时记账，每次连接重写。
        "profileTagMapJson",
    )

    private val autoBackupExcludedPrefixes = listOf(
        "nodeEgressCountry_", "subEtag_", "subLastModified_",
        "subLastMissing_", "subReminder",
        // WARP 元数据含 token、不进备份，写它不触发自动备份。
        WARP_META_PREFIX,
    )

    init {
        configurationStore.registerChangeListener(this)
    }

    override fun onPreferenceDataStoreChanged(store: PreferenceDataStore, key: String) {
        if (store !== configurationStore) return
        if (key in autoBackupExcludedKeys) return
        if (autoBackupExcludedPrefixes.any { key.startsWith(it) }) return
        AutoBackup.schedule()
    }
}