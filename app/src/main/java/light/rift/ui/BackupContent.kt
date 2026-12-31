package light.rift.ui

import android.os.Parcel
import android.os.Parcelable
import light.rift.GroupType
import light.rift.Key
import light.rift.database.DataStore
import light.rift.database.ParcelizeBridge
import light.rift.database.ProxyEntity
import light.rift.database.ProxyGroup
import light.rift.database.RiftDatabase
import light.rift.database.RuleEntity
import light.rift.database.SubscriptionBean
import light.rift.database.preference.PublicDatabase
import light.rift.fmt.AbstractBean
import light.rift.fmt.http.HttpBean
import light.rift.fmt.hysteria.HysteriaBean
import light.rift.fmt.shadowsocks.ShadowsocksBean
import light.rift.fmt.snell.SnellBean
import light.rift.fmt.masque.MasqueBean
import light.rift.fmt.naive.NaiveBean
import light.rift.fmt.sudoku.SudokuBean
import light.rift.fmt.socks.SOCKSBean
import light.rift.fmt.ssh.SSHBean
import light.rift.fmt.trojan.TrojanBean
import light.rift.fmt.tuic.TuicBean
import light.rift.fmt.v2ray.StandardV2RayBean
import light.rift.fmt.wireguard.WireGuardBean
import light.rift.ktx.toStringPretty
import light.rift.core.proxy.anytls.AnyTLSBean
import light.rift.core.proxy.config.ConfigBean
import light.rift.core.proxy.shadowtls.ShadowTLSBean
import light.rift.core.utils.Util
import org.json.JSONArray
import org.json.JSONObject

/**
 * Builds the backup JSON (version 4, 分段容器见 BackupContainer).
 * Extracted from BackupFragment so the auto-backup worker can build
 * the same content without a UI: manual export/share/upload and
 * auto upload must produce identical files. Sections are
 * all-or-nothing per flag, same as before.
 *
 * Anonymous tier (2026-11-10, plan item 5): export/share only, never
 * auto backup or WebDAV upload. It strips credential values so the
 * file can be shared without leaking access: node passwords/UUIDs/
 * private keys/tokens, subscription links/tokens, and the WebDAV
 * account. Server addresses, ports and protocol options are kept,
 * so the file is still useful for diagnosis. An "anonymous": true
 * marker is written at the top level; import warns on it before
 * restoring (审核 #12: blank credentials would overwrite real
 * ones). 脱敏一律白名单：设置键、订阅字段只放行已知安全的，
 * 规则抹 packages/config，bean 抹凭据类字段（审核 #3）。
 */
object BackupContent {

    /**
     * 备份 JSON 顶层 version：RULE 载荷升 v2（服务分流 family）时顶层一起升
     * （-108 G7），旧版读到高于此值的顶层 version 时在解析前先报错
     * （BackupFragment.startImport / importFromJsonText）。
     * v3（186）：SubscriptionBean 末尾追加 excludeRegex，旧版读新备份
     * 会把该字符串当作分组后续字段错位解析，故顶层升版明确拒绝；
     * 新版读旧备份（v<=2）不受影响，过滤正则补默认空串。
     * v4（201 第 1 批）：容器改 JSON 分段带版本（BackupContainer），
     * 节点/分组/规则/设置二进制内芯冻结不再加字段，新功能数据走
     * subscriptionExtras JSON 旁路。v4 是最后一次不兼容：0.2.35
     * 读到 version=4 明确拒绝；此后只在 v4 内加段/加字段/加旁路
     * 键，语义变化才升顶层 version。读侧保留 v1–v3 迁移路。
     */
    const val BACKUP_VERSION = BackupContainer.VERSION

    /**
     * 手动节点标记段（随节点段走）：items 是节点 id 数组。
     * 标记原先只躺在 settings 段的 manualProfile_<id> 键里，
     * 只恢复配置（不勾设置）或匿名档（白名单不放行该键）时
     * 标记丢失，订阅组里的手动节点下次更新被认领/清理；
     * 只恢复设置时又会按源机 id 误标本机同 id 的订阅节点。
     * 标记属于节点、不属于设置，故随节点段导出，恢复时校验
     * 目标节点存在且在订阅组才打（BackupFragment）。段名
     * 定义在这里而非 BackupContainer：容器对段名无感知，
     * 旧版导入器不索取此段、自然跳过（v4 容忍口径），旧版
     * 靠 settings 段里的标记镜像仍能恢复完整备份的标记。
     * 匿名档也带：只含节点 id，节点段本身已有，不多泄什么。
     */
    const val SECTION_MANUAL_PROFILES = "manualProfiles"

    /**
     * 审核 #3：匿名档设置段改白名单（原黑名单漏整段：动态键
     * nodeEgressCountry_/subLastMissing_/subEtag_ 等、流量桶、
     * 节点国旗缓存全外发）。只放行无敏感内容的开关/枚举/数值键；
     * 新键默认不进匿名档，与 sanitizeGroup 同一安全方向。不在表里
     * 的一律丢：WebDAV 账号、Clash secret、本地代理密码、全局
     * 自定义配置、分应用名单（≈已装应用清单）、DNS/测速 URL
     * （可带 token）、备份密码密文、HWID、各类时间戳与 id。
     * 动态键只放行 groupOutboundMode_<组id>（模式字符串，诊断
     * failover 要用），其余动态键全丢。
     */
    private val ANONYMOUS_SETTING_KEYS = setOf(
        Key.PERSIST_ACROSS_REBOOT, Key.APP_EXPERT, Key.APP_THEME,
        Key.NIGHT_THEME, Key.SERVICE_MODE,
        Key.ENABLE_DNS_ROUTING, Key.ENABLE_FAKEDNS, Key.IPV6_MODE,
        Key.BYPASS_MODE, Key.SYSTEM_TRAFFIC_PROTECTION, Key.METERED_NETWORK,
        Key.TRAFFIC_SNIFFING, Key.RESOLVE_DESTINATION,
        Key.BYPASS_LAN, Key.BYPASS_LAN_IN_CORE,
        Key.MIXED_PORT, Key.MIXED_PORT_AUTO, Key.ALLOW_ACCESS,
        Key.LOCAL_PROXY_AUTH, Key.SPEED_INTERVAL, Key.SHOW_DIRECT_SPEED,
        Key.APPEND_HTTP_PROXY,
        Key.AUTO_SPEED_TEST_ENABLED, Key.AUTO_SPEED_TEST_INTERVAL,
        Key.AUTO_SPEED_TEST_WIFI_ONLY, Key.AUTO_SPEED_TEST_MODE,
        Key.NETWORK_CHANGE_RESET_CONNECTIONS, Key.WAKE_RESET_CONNECTIONS,
        Key.AUTO_BACKUP_ENABLED, Key.RULE_AUTO_UPDATE,
        Key.RESTORE_STRATEGY, Key.ROUTE_MODE,
        Key.BLOCK_STUN, Key.FORCE_DOT_PROXY, Key.BLOCK_DOT, Key.DNS_SELF_CHECK,
        Key.EGRESS_AUTO_QUERY,
        Key.RULES_PROVIDER, Key.LOG_LEVEL, Key.LOG_BUF_SIZE, Key.MTU,
        Key.ALWAYS_SHOW_ADDRESS, Key.GLOBAL_ALLOW_INSECURE,
        Key.HY2_BBR_PROFILE, Key.HY2_DISABLE_CHROME_PARROT,
        Key.HY2_HOP_INTERVAL_MAX, Key.HY2_BRUTAL_DEBUG,
        Key.ANYTLS_IDLE_CHECK_INTERVAL, Key.ANYTLS_IDLE_TIMEOUT,
        Key.ANYTLS_MIN_IDLE_SESSION,
        Key.DNS_OPTIMISTIC_ENABLED, Key.DNS_OPTIMISTIC_TIMEOUT,
        Key.ACQUIRE_WAKE_LOCK, Key.GLASS_EFFECT,
        Key.ALLOW_INSECURE_ON_REQUEST, Key.TUN_IMPLEMENTATION,
        Key.PROFILE_TRAFFIC_STATISTICS, Key.APP_TLS_VERSION,
        Key.ENABLE_CLASH_API, Key.SUBSCRIPTION_HWID_ENABLED,
        Key.SUBSCRIPTION_FETCH_MODE,
        Key.SUBSCRIPTION_PIPELINE_AUTO_TEST,
        Key.SUBSCRIPTION_PIPELINE_PRUNE_INVALID,
        Key.SUBSCRIPTION_PIPELINE_SORT_BY_DELAY,
        "showGroupInNotification",
    )

    private fun isAnonymousSettingKey(key: String): Boolean =
        key in ANONYMOUS_SETTING_KEYS || key.startsWith("groupOutboundMode_")

    fun Parcelable.toBase64Str(): String {
        val parcel = Parcel.obtain()
        writeToParcel(parcel, 0)
        try {
            return Util.b64EncodeUrlSafe(parcel.marshall())
        } finally {
            parcel.recycle()
        }
    }

    /** 规则用带版本头的写：ParcelizeBridge.writeRule 先写 magic + 版本号。 */
    fun RuleEntity.toBase64StrVersioned(): String {
        val parcel = Parcel.obtain()
        ParcelizeBridge.writeRule(parcel, this)
        try {
            return Util.b64EncodeUrlSafe(parcel.marshall())
        } finally {
            parcel.recycle()
        }
    }

    fun build(
        profile: Boolean, rule: Boolean, setting: Boolean,
        anonymous: Boolean = false
    ): String {
        val sections = JSONObject()
        val out = JSONObject().apply {
            put("version", BACKUP_VERSION)
            if (anonymous) put("anonymous", true)
            put("sections", sections)
        }
        if (profile) {
            val profiles = RiftDatabase.proxyDao.getAll()
            val groups = RiftDatabase.groupDao.allGroups()
            sections.put(
                BackupContainer.SECTION_PROFILES,
                BackupContainer.section(JSONArray().apply {
                    profiles.forEach {
                        put((if (anonymous) sanitizeEntity(it) else it).toBase64Str())
                    }
                })
            )
            sections.put(
                BackupContainer.SECTION_GROUPS,
                BackupContainer.section(JSONArray().apply {
                    groups.forEach {
                        put((if (anonymous) sanitizeGroup(it) else it).toBase64Str())
                    }
                })
            )
            // 手动标记随节点段走（见 SECTION_MANUAL_PROFILES）。
            // 导出前先校验：只带目标节点存在且在订阅组的标记，
            // 孤儿/已移出订阅组的残留标记不进备份。即使为空也
            // 写空段——恢复侧以「段在」区分新备份（标记以本段
            // 为准）与旧备份（无此段、回退读 settings 镜像）。
            val subscriptionGroupIds = groups
                .filter { it.type == GroupType.SUBSCRIPTION }
                .map { it.id }
                .toSet()
            val manualIds = DataStore.manualProfileIds().filter { id ->
                profiles.any {
                    it.id == id && it.groupId in subscriptionGroupIds
                }
            }.sorted()
            sections.put(
                SECTION_MANUAL_PROFILES,
                BackupContainer.section(JSONArray().apply {
                    manualIds.forEach { put(it) }
                })
            )
            // JSON 旁路随节点/分组段一起走（挂靠订阅 id）。匿名档
            // 过白名单（当前无安全键，整段省略）；完整档原样带，
            // 未知键也带——旧版导入再导出不丢新功能数据。
            val extras = DataStore.allSubscriptionExtras()
            val exportedExtras = if (anonymous) {
                BackupContainer.sanitizeSubscriptionExtras(extras)
            } else {
                extras
            }
            // 完整档即使为空也写空段：覆盖恢复时以备份为准清掉
            // 本机旁路，不让已删的镜像/过滤在恢复后复活。匿名档
            // 无白名单键时整段省略（它本就不是恢复用的完整档）。
            if (!anonymous || exportedExtras.isNotEmpty()) {
                sections.put(
                    BackupContainer.SECTION_SUBSCRIPTION_EXTRAS,
                    BackupContainer.subscriptionExtrasSection(exportedExtras)
                )
            }
        }
        if (rule) {
            sections.put(
                BackupContainer.SECTION_RULES,
                BackupContainer.section(JSONArray().apply {
                    RiftDatabase.rulesDao.allRules().forEach {
                        put(
                            (if (anonymous) sanitizeRule(it) else it)
                                .toBase64StrVersioned()
                        )
                    }
                })
            )
        }
        if (setting) {
            sections.put(
                BackupContainer.SECTION_SETTINGS,
                BackupContainer.section(JSONArray().apply {
                    PublicDatabase.kvPairDao.all()
                        .filter { !anonymous || isAnonymousSettingKey(it.key) }
                        // -114 A1：HWID UUID 不进备份——每台设备各用各的 UUID，
                        // 恢复别人的 UUID 会占掉对方的设备位、也把两台设备
                        // 算成同一台；开关本身照常备份。
                        .filterNot { it.key == Key.SUBSCRIPTION_HWID_UUID }
                        // 181：备份密码（Keystore 密文）不进任何备份——
                        // 明文备份里带它等于把解密材料和密文放一起，
                        // 加密备份里带它也毫无意义（换设备解不开）。
                        // 恢复时本机密码由 finishImport 单独保留。
                        .filterNot { it.key == Key.BACKUP_PASSPHRASE }
                        // 188：首启预设标记是设备本地状态，不进任何备份
                        // （同 HWID 先例）；导入侧也丢弃并统一盖章。
                        .filterNot {
                            it.key == Key.FIRST_LAUNCH_PRESET_HANDLED ||
                                it.key == Key.FIRST_LAUNCH_PRESET_PENDING ||
                                it.key == Key.FIRST_LAUNCH_PRESET_MANAGED ||
                                it.key == Key.FIRST_LAUNCH_PRESET_PERMISSION_PROMPTED ||
                                // 297：壳应用补齐迁移标记同为设备本地
                                // 状态——带过去会让恢复的旧名单跳过补齐。
                                it.key == Key.PER_APP_SHELL_HEAL_VERSION ||
                                // 318：WARP 解锁标记是设备本地状态，
                                // 带过去等于恢复即解锁、隐藏失效。
                                it.key == Key.WARP_UNLOCKED ||
                                // 审核 #25：防抖首排时间是本机记账，不跨机。
                                it.key == Key.AUTO_BACKUP_FIRST_PENDING
                        }
                        // 路由查询历史是本机使用痕迹（查过哪些域名/IP），
                        // 完整档与匿名档都不带（匿名档白名单本就不放行，
                        // 这里点名拦住完整档）。
                        .filterNot { it.key == "routeQueryHistoryJson" }
                        // 235：失败原因本机记账，不跨机复活旧错误。
                        .filterNot { it.key == "lastServiceError" }
                        // 236：失效规则警告同为本机记账。
                        .filterNot { it.key == "lastRouteWarning" }
                        // 中7：出口 tag 表是上次构建的运行时记账，
                        // id 跨机无意义，不带。
                        .filterNot { it.key == "profileTagMapJson" }
                        // v4 旁路键不进 settings 段：它走
                        // subscriptionExtras 段，两处都带会让恢复
                        // 顺序决定谁赢、匿名档也多一条漏路。
                        .filterNot {
                            it.key.startsWith(DataStore.SUB_EXTRAS_PREFIX)
                        }
                        // WARP 批：warpMeta_ 含注册 token，是凭据，
                        // 不进任何备份（完整档/匿名档都不带）；节点
                        // 本身照常备份，恢复后只是没了 license 绑定
                        // 入口的元数据，连接不受影响。
                        .filterNot {
                            it.key.startsWith(DataStore.WARP_META_PREFIX)
                        }
                        // manualProfile_ 标记完整档不在此过滤：settings
                        // 段留一份镜像给旧版导入器（它不认
                        // manualProfiles 段）；新版恢复一律丢弃
                        // settings 里的标记、只认节点段那份，
                        // 不会因镜像误标（见 BackupFragment）。
                        .forEach {
                            put(it.toBase64Str())
                        }
                })
            )
        }
        return out.toStringPretty()
    }

    /**
     * Deep-copy the entity, then blank its credential fields. The
     * copy is made with data-class copy() + bean clone(), so the
     * rows in the database are never touched.
     */
    private fun sanitizeEntity(entity: ProxyEntity): ProxyEntity {
        val copy = entity.copy()
        copy.uuid = ""
        copy.error = null
        // 审核 #3：按节点 DNS 与用量/测速统计不外发。
        copy.dnsServer = ""
        copy.tx = 0
        copy.rx = 0
        copy.status = 0
        copy.ping = 0
        copy.downloadSpeed = 0
        val bean = copy.requireBean().clone()
        sanitizeBean(bean)
        copy.putBean(bean)
        return copy
    }

    /**
     * 审核 #3：规则段脱敏。packages 是分应用名单（≈已装应用清单，
     * 与 INDIVIDUAL 同理），config 是手写 JSON（可含任何内容），
     * 两者整段抹掉；域名/IP/端口等匹配条件保留供诊断。
     */
    private fun sanitizeRule(rule: RuleEntity): RuleEntity =
        rule.copy(packages = emptySet(), config = "")

    /**
     * Blank credential fields on a bean clone. Non-credential fields
     * (server address, port, protocol options, public keys/certs)
     * are kept for diagnosis. Custom JSON overrides are blanked
     * wholesale: they can carry anything, including credentials.
     * ChainBean holds profile ids only and carries no credentials,
     * so it is kept as-is.
     */
    private fun sanitizeBean(bean: AbstractBean) {
        bean.customOutboundJson = ""
        bean.customConfigJson = ""
        if (bean is StandardV2RayBean) {
            bean.uuid = ""
            // 审核 #3：REALITY shortId 是握手凭据的一部分；
            // xhttpExtra 是手写 JSON，headers 里可带 Authorization，
            // 整段抹掉（与 custom JSON 同理）。
            bean.realityShortId = ""
            bean.xhttpExtra = ""
        }
        when (bean) {
            is TrojanBean -> bean.password = ""
            is ShadowsocksBean -> {
                bean.password = ""
                // 插件串「名;参数」，参数可带密码，只留插件名。
                bean.plugin = bean.plugin.substringBefore(";")
                // ShadowTLS 合成层密码同抹（327），host/version
                // 是伪装参数非凭据，保留结构。
                bean.shadowTlsPassword = ""
            }
            is SOCKSBean -> {
                bean.username = ""
                bean.password = ""
            }
            is HttpBean -> {
                bean.username = ""
                bean.password = ""
            }
            is HysteriaBean -> {
                bean.authPayload = ""
                bean.obfuscation = ""
            }
            is SSHBean -> {
                bean.username = ""
                bean.password = ""
                bean.privateKey = ""
                bean.privateKeyPassphrase = ""
                bean.publicKey = ""
            }
            is WireGuardBean -> {
                bean.privateKey = ""
                bean.peerPreSharedKey = ""
                // 隧道内地址与 reserved 客户端标识不外发。
                bean.localAddress = ""
                bean.reserved = ""
            }
            is TuicBean -> {
                bean.token = ""
                bean.uuid = ""
                bean.customJSON = ""
            }
            is ShadowTLSBean -> bean.password = ""
            is AnyTLSBean -> {
                bean.password = ""
                bean.clientCertificate = ""
                bean.clientKey = ""
            }
            is SnellBean -> {
                bean.psk = ""
                bean.userKey = ""
            }
            is MasqueBean -> {
                bean.username = ""
                bean.password = ""
                // 368：证书/私钥/headers（可能含认证头）/
                // 隧道地址不外发；protocol/mtu/pin 非凭据保留。
                bean.headers = ""
                bean.address = ""
                bean.clientCertificate = ""
                bean.clientKey = ""
            }
            is NaiveBean -> {
                bean.username = ""
                bean.password = ""
                bean.extraHeaders = ""
            }
            is SudokuBean -> {
                bean.key = ""
                // serverKey 是服务端公钥（339 v2），非凭据，
                // 匿名备份保留（同 WireGuard peerPublicKey）。
            }
            is ConfigBean -> bean.config = ""
        }
    }

    /**
     * Copy the group, keeping only the non-sensitive subscription
     * fields. The subscription link/token, username, usage info and
     * traffic counters are dropped; the group name, type, order and
     * the subscription's behaviour flags are kept. A new field added
     * to SubscriptionBean later is dropped by default, which is the
     * safe direction for an anonymous export.
     */
    private fun sanitizeGroup(group: ProxyGroup): ProxyGroup {
        val sub = group.subscription ?: return group
        val clean = SubscriptionBean().apply {
            type = sub.type
            forceResolve = sub.forceResolve
            deduplication = sub.deduplication
            excludeRegex = sub.excludeRegex
            updateWhenConnectedOnly = sub.updateWhenConnectedOnly
            customUserAgent = sub.customUserAgent
            autoUpdate = sub.autoUpdate
            autoUpdateDelay = sub.autoUpdateDelay
            lastUpdated = sub.lastUpdated
            expiryDate = sub.expiryDate
            protocols = sub.protocols
            // Dropped: link, token, username, subscriptionUserinfo,
            // bytesUsed, bytesRemaining.
        }
        return group.copy(subscription = clean)
    }
}
