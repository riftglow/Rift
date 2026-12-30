package light.rift

const val CONNECTION_TEST_URL = "http://cp.cloudflare.com/"
const val DOWNLOAD_TEST_URL = "https://speed.cloudflare.com/__down?bytes=5000000"

// Per-app preset master list, downloaded from rift-rules (srs branch) and
// shared by the Assets screen (download) and the per-app page (auto-select).
// The APK-bundled proxy-apps.txt stays the fallback.
const val PROXY_APPS_FILE = "proxy-apps.txt"

// Android package names: dot-separated segments; the platform package
// itself is the single segment "android", so one segment is allowed.
val PROXY_APP_PACKAGE_REGEX = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)*$")

/** Parsed proxy-apps.txt: categories in file order (display name -> packages) and the master set (union of every section plus uncategorised lines). */
data class ProxyAppPresets(
    val categories: List<Pair<String, List<String>>>,
    val master: Set<String>,
)

/**
 * Parses a proxy-apps preset file (downloaded or bundled asset).
 * Format: '#' comment lines; '[category]' section headers (the header
 * text is the display name shown in auto-select); bare package lines
 * before the first header are uncategorised (master list only).
 * A file with no headers (old plain format) parses as all-uncategorised.
 * Returns null when invalid: bad package line, duplicate package,
 * empty/duplicate header, or package count outside 100..2000.
 */
fun parseProxyAppsFile(text: String): ProxyAppPresets? {
    val categories = mutableListOf<Pair<String, MutableList<String>>>()
    val uncategorised = mutableListOf<String>()
    val seen = mutableSetOf<String>()
    var current: MutableList<String>? = null
    for (raw in text.lineSequence()) {
        val line = raw.trim()
        if (line.isEmpty() || line.startsWith("#")) continue
        if (line.startsWith("[") && line.endsWith("]")) {
            val name = line.substring(1, line.length - 1).trim()
            if (name.isEmpty() || categories.any { it.first == name }) return null
            current = mutableListOf()
            categories.add(name to current)
            continue
        }
        if (!PROXY_APP_PACKAGE_REGEX.matches(line)) return null
        if (!seen.add(line)) return null
        (current ?: uncategorised).add(line)
    }
    if (seen.size !in 100..2000) return null
    return ProxyAppPresets(
        categories,
        (uncategorised + categories.flatMap { it.second }).toSet(),
    )
}

object Key {

    const val DB_PUBLIC = "configuration.db"
    const val DB_PROFILE = "sager_net.db"

    const val PERSIST_ACROSS_REBOOT = "isAutoConnect"

    const val APP_EXPERT = "isExpert"
    const val APP_THEME = "appTheme"
    const val NIGHT_THEME = "nightTheme"
    const val SERVICE_MODE = "serviceMode"
    const val MODE_VPN = "vpn"
    const val MODE_PROXY = "proxy"

    // Kill Switch（仅链接，不存值）：只用来找设置行，点开系统 VPN 设置。
    const val KILL_SWITCH = "killSwitch"

    const val GLOBAL_CUSTOM_CONFIG = "globalCustomConfig"

    const val REMOTE_DNS = "remoteDns"
    const val DIRECT_DNS = "directDns"
    const val ENABLE_DNS_ROUTING = "enableDnsRouting"
    const val ENABLE_FAKEDNS = "enableFakeDns"

    const val IPV6_MODE = "ipv6Mode"

    const val PROXY_APPS = "proxyApps"
    const val BYPASS_MODE = "bypassMode"
    const val INDIVIDUAL = "individual"
    // 系统流量保护（180）：绕过模式下不让 android 系统包被预设补集或存量名单划直连。
    const val SYSTEM_TRAFFIC_PROTECTION = "systemTrafficProtection"
    const val METERED_NETWORK = "meteredNetwork"

    const val TRAFFIC_SNIFFING = "trafficSniffing"
    const val RESOLVE_DESTINATION = "resolveDestination"

    const val BYPASS_LAN = "bypassLan"
    const val BYPASS_LAN_IN_CORE = "bypassLanInCore"

    const val MIXED_PORT = "mixedPort"
    const val MIXED_PORT_AUTO = "mixedPortAuto"
    const val ALLOW_ACCESS = "allowAccess"

    // 安全加固（0.2.29 -26）
    const val CLASH_API_SECRET = "clashApiSecret"
    const val MIXED_INBOUND_USER = "mixedInboundUser"
    const val MIXED_INBOUND_PASS = "mixedInboundPass"
    const val LOCAL_PROXY_AUTH = "localProxyAuth"

    // 应用内更新（0.2.29 -26）
    const val PENDING_UPDATE_VERSION = "pendingUpdateVersion"
    const val LAST_UPDATE_CHECK = "lastUpdateCheckTime"
    const val SPEED_INTERVAL = "speedInterval"
    const val SHOW_DIRECT_SPEED = "showDirectSpeed"

    const val APPEND_HTTP_PROXY = "appendHttpProxy"

    const val CONNECTION_TEST_URL = "connectionTestURL"

    // Download test (peer batch item 4, 2026-12-02).
    const val DOWNLOAD_TEST_URL = "downloadTestURL"
    const val DOWNLOAD_TEST_MAX_SECONDS = "downloadTestMaxSeconds"
    const val DOWNLOAD_TEST_MAX_MB = "downloadTestMaxMB"

    // Auto speed test (step ②, 2026-11-25): periodic URL/TCP test of the current group.
    const val AUTO_SPEED_TEST_ENABLED = "autoSpeedTestEnabled"
    const val AUTO_SPEED_TEST_INTERVAL = "autoSpeedTestInterval"
    const val AUTO_SPEED_TEST_WIFI_ONLY = "autoSpeedTestWifiOnly"
    const val AUTO_SPEED_TEST_MODE = "autoSpeedTestMode"
    const val AUTO_SPEED_TEST_LAST_TIME = "autoSpeedTestLastTime"

    const val NETWORK_CHANGE_RESET_CONNECTIONS = "networkChangeResetConnections"
    const val WAKE_RESET_CONNECTIONS = "wakeResetConnections"

    // WebDAV backup (manual + auto, one file; name configurable,
    // default rift_backup.json)
    const val WEBDAV_SERVER = "webdavServer"
    const val WEBDAV_USERNAME = "webdavUsername"
    const val WEBDAV_PASSWORD = "webdavPasswordEncrypted"
    // Backup file name: local export, manual WebDAV upload and auto
    // backup all use this name.
    const val BACKUP_FILE_NAME = "backupFileName"
    // Backup passphrase (181): only ever stored as AndroidKeyStore-
    // encrypted ciphertext, never in plain text, and never inside a
    // backup itself (filtered on export, dropped on import).
    const val BACKUP_PASSPHRASE = "backupPassphraseEncrypted"
    // Last manual WebDAV upload (for the backup page "Backup now" row:
    // shows the most recent of this and the auto-backup time).
    const val WEBDAV_LAST_UPLOAD_TIME = "webdavLastUploadTime"
    const val WEBDAV_LAST_UPLOAD_RESULT = "webdavLastUploadResult"

    // Auto backup (2026-11-10): config change -> 5 min debounce -> upload
    // to Nutstore; timestamped history copies kept (latest 5).
    const val AUTO_BACKUP_ENABLED = "autoBackupEnabled"
    const val AUTO_BACKUP_LAST_TIME = "autoBackupLastTime"
    const val AUTO_BACKUP_LAST_RESULT = "autoBackupLastResult"
    // 审核 #25：防抖饿死防护——本轮自动备份第一次排队的时间，
    // 持续改动只重置 5 分钟防抖、总等待封顶 30 分钟。纯本地
    // 记账，不进备份（BackupContent 过滤）、不触发设置备份监听。
    const val AUTO_BACKUP_FIRST_PENDING = "autoBackupFirstPendingTime"
    // Rule auto-update (2026-12-07): daily check, download only when the
    // branch SHA changed; lastCheck 0 = never checked.
    const val RULE_AUTO_UPDATE = "ruleAutoUpdate"
    const val RULE_AUTO_UPDATE_LAST_CHECK = "ruleAutoUpdateLastCheck"
    // Restore strategy: 0 = overwrite (clear first), 1 = merge (keep existing).
    const val RESTORE_STRATEGY = "restoreStrategy"
    // Routing mode: 0 = rule (default), 1 = global (all via proxy), 2 = direct.
    const val ROUTE_MODE = "routeMode"
    // Block WebRTC STUN (UDP 3478/19302) so the real IP can't leak via STUN (2026-11-24).
    const val BLOCK_STUN = "blockStun"
    // DoT policy (182): force port 853 through the proxy by default;
    // optional strict blocking supersedes the forced-proxy rule.
    const val FORCE_DOT_PROXY = "forceDotProxy"
    const val BLOCK_DOT = "blockDot"
    // 连后 DNS 自检（184）：默认开，通过沉默、明确异常才通知；
    // 只在连上时现读，不影响核心配置，改了下次连接生效。
    const val DNS_SELF_CHECK = "dnsSelfCheck"
    // 出口 IP 自动查询（364）：默认开，连上自动查状态卡出口行；
    // 关后不自动查，状态卡点按手动查、泄露检测手动查不受影响。
    // 不进核心配置，拨动即时生效，不接 reloadListener。
    const val EGRESS_AUTO_QUERY = "egressAutoQuery"
    // 首启地区预设（185）：用户应用预设或跳过后落盘，之后永不再弹；
    // 老用户升级时静默盖章。只在全新安装首启出现一次。
    const val FIRST_LAUNCH_PRESET_HANDLED = "firstLaunchPresetHandled"
    // 首启预设待补全（186）：已应用五开关+可见名单，但应用列表权限未授、
    // 名单可能不完整；授权后补算全名单才盖 handled 章。
    const val FIRST_LAUNCH_PRESET_PENDING = "firstLaunchPresetPending"
    // 首启预设托管中（187）：当前预设设置仍是首启预设所写、未经用户
    // 手动接管；应用预设时置 true，跳过/放弃补全/手动改名单时清 false。
    const val FIRST_LAUNCH_PRESET_MANAGED = "firstLaunchPresetManaged"
    // 首启预设权限已提示（187）：已向用户提示过「获取应用列表」权限，
    // 避免重复弹窗；默认 false，提示过后置 true。
    const val FIRST_LAUNCH_PRESET_PERMISSION_PROMPTED = "firstLaunchPresetPermissionPrompted"
    // 297：存量手动名单入口壳应用直连补齐的一次性迁移版本标记
    // （设备本地状态，不进备份）。补过置 1 永不重跑，之后用户
    // 手动取消壳应用直连不受影响；全新安装首启处理时直接置 1
    // （名单生来就是 296 列表口径，无需补）。
    const val PER_APP_SHELL_HEAL_VERSION = "perAppShellHealVersion"
    // 318：免费 WARP 入口默认隐藏，关于页连点版本号 7 次解锁
    // 后才在添加菜单出现。设备本地状态，不进备份（同预设标记
    // 先例），恢复备份不解锁、也不清掉本机已解锁状态。
    const val WARP_UNLOCKED = "warpUnlocked"
    const val RULES_PROVIDER = "rulesProvider"
    const val LOG_LEVEL = "logLevel"
    const val LOG_BUF_SIZE = "logBufSize"
    const val MTU = "mtu"
    // 审核 #29：MTU 存值 1500→1400 一次性迁移标记，迁过置 true
    // 永不重跑（之后用户手动选回 1500 不受影响）。
    const val MTU_MIGRATED_1400 = "mtuMigrated1400"
    const val ALWAYS_SHOW_ADDRESS = "alwaysShowAddress"

    // Protocol Settings
    const val GLOBAL_ALLOW_INSECURE = "globalAllowInsecure"

    // Hysteria2 增强（2026-11-10，规划第 13 项）：全局默认值，节点字段优先。
    const val HY2_BBR_PROFILE = "hy2BbrProfile"
    const val HY2_DISABLE_CHROME_PARROT = "hy2DisableChromeParrot"
    const val HY2_HOP_INTERVAL_MAX = "hy2HopIntervalMax"
    const val HY2_BRUTAL_DEBUG = "hy2BrutalDebug"

    // AnyTLS 会话复用（2026-11-10，规划第 14 项）：秒 / 个，空 = 未设。
    const val ANYTLS_IDLE_CHECK_INTERVAL = "anytlsIdleCheckInterval"
    const val ANYTLS_IDLE_TIMEOUT = "anytlsIdleTimeout"
    const val ANYTLS_MIN_IDLE_SESSION = "anytlsMinIdleSession"

    // Optimistic DNS（2026-11-10，规划第 14 项）：超时秒数，空 = 核心默认 72 小时。
    const val DNS_OPTIMISTIC_ENABLED = "dnsOptimisticEnabled"
    const val DNS_OPTIMISTIC_TIMEOUT = "dnsOptimisticTimeout"

    const val ACQUIRE_WAKE_LOCK = "acquireWakeLock"
    const val GLASS_EFFECT = "glassEffect"
    const val SPEED_ENDPOINT = "speedEndpoint"

    const val ALLOW_INSECURE_ON_REQUEST = "allowInsecureOnRequest"

    const val TUN_IMPLEMENTATION = "tunImplementation"
    const val PROFILE_TRAFFIC_STATISTICS = "profileTrafficStatistics"

    const val PROFILE_DIRTY = "profileDirty"
    const val PROFILE_ID = "profileId"
    const val PROFILE_NAME = "profileName"
    const val PROFILE_GROUP = "profileGroup"
    const val PROFILE_CURRENT = "profileCurrent"

    const val SERVER_ADDRESS = "serverAddress"
    const val SERVER_PORT = "serverPort"
    const val SERVER_USERNAME = "serverUsername"
    const val SERVER_PASSWORD = "serverPassword"
    const val SERVER_METHOD = "serverMethod"
    const val SERVER_PASSWORD1 = "serverPassword1"

    const val PROTOCOL_VERSION = "protocolVersion"

    const val SERVER_PROTOCOL = "serverProtocol"
    const val SERVER_OBFS = "serverObfs"

    const val SERVER_NETWORK = "serverNetwork"
    const val SERVER_HOST = "serverHost"
    const val SERVER_PATH = "serverPath"
    const val SERVER_SNI = "serverSNI"
    const val SERVER_ENCRYPTION = "serverEncryption"
    const val SERVER_ALPN = "serverALPN"
    const val SERVER_CERTIFICATES = "serverCertificates"
    const val SERVER_CERTIFICATE_SHA256 = "serverCertificateSha256"
    const val SERVER_MTU = "serverMTU"

    const val SERVER_CONFIG = "serverConfig"
    const val SERVER_CUSTOM = "serverCustom"
    const val SERVER_CUSTOM_OUTBOUND = "serverCustomOutbound"

    const val SERVER_SECURITY_CATEGORY = "serverSecurityCategory"
    const val SERVER_TLS_CAMOUFLAGE_CATEGORY = "serverTlsCamouflageCategory"
    const val SERVER_ECH_CATEORY = "serverECHCategory"
    const val SERVER_WS_CATEGORY = "serverWsCategory"
    const val SERVER_SS_CATEGORY = "serverSsCategory"
    const val SERVER_HEADERS = "serverHeaders"
    const val SERVER_ALLOW_INSECURE = "serverAllowInsecure"

    const val SERVER_AUTH_TYPE = "serverAuthType"
    const val SERVER_UPLOAD_SPEED = "serverUploadSpeed"
    const val SERVER_DOWNLOAD_SPEED = "serverDownloadSpeed"
    const val SERVER_STREAM_RECEIVE_WINDOW = "serverStreamReceiveWindow"
    const val SERVER_CONNECTION_RECEIVE_WINDOW = "serverConnectionReceiveWindow"
    const val SERVER_DISABLE_MTU_DISCOVERY = "serverDisableMtuDiscovery"
    const val SERVER_HOP_INTERVAL = "hopInterval"

    const val SERVER_PRIVATE_KEY = "serverPrivateKey"
    const val SERVER_INSECURE_CONCURRENCY = "serverInsecureConcurrency"

    const val SERVER_UDP_RELAY_MODE = "serverUDPRelayMode"
    const val SERVER_CONGESTION_CONTROLLER = "serverCongestionController"
    const val SERVER_DISABLE_SNI = "serverDisableSNI"
    const val SERVER_REDUCE_RTT = "serverReduceRTT"

    const val ROUTE_NAME = "routeName"
    const val ROUTE_DOMAIN = "routeDomain"
    const val ROUTE_IP = "routeIP"
    const val ROUTE_PORT = "routePort"
    const val ROUTE_SOURCE_PORT = "routeSourcePort"
    const val ROUTE_NETWORK = "routeNetwork"
    const val ROUTE_SOURCE = "routeSource"
    const val ROUTE_PROTOCOL = "routeProtocol"
    const val ROUTE_OUTBOUND = "routeOutbound"
    const val ROUTE_PACKAGES = "routePackages"

    const val GROUP_NAME = "groupName"
    const val GROUP_TYPE = "groupType"
    const val GROUP_ORDER = "groupOrder"
    const val GROUP_IS_SELECTOR = "groupIsSelector"
    const val GROUP_OUTBOUND_MODE = "groupOutboundMode"
    const val GROUP_FRONT_PROXY = "groupFrontProxy"
    const val GROUP_LANDING_PROXY = "groupLandingProxy"

    const val GROUP_SUBSCRIPTION = "groupSubscription"
    const val SUBSCRIPTION_LINK = "subscriptionLink"
    const val SUBSCRIPTION_FORCE_RESOLVE = "subscriptionForceResolve"
    const val SUBSCRIPTION_DEDUPLICATION = "subscriptionDeduplication"
    const val SUBSCRIPTION_EXCLUDE_REGEX = "subscriptionExcludeRegex"
    // 201 第 2 批：多镜像/不安全过滤的编辑缓存键（profileCache，
    // 落盘走 JSON 旁路 SubscriptionExtras，不进 SubscriptionBean）。
    const val SUBSCRIPTION_MIRROR_LINKS = "subscriptionMirrorLinks"
    const val SUBSCRIPTION_FILTER_UNSAFE = "subscriptionFilterUnsafe"
    const val SUBSCRIPTION_UPDATE = "subscriptionUpdate"
    const val SUBSCRIPTION_UPDATE_WHEN_CONNECTED_ONLY = "subscriptionUpdateWhenConnectedOnly"
    const val SUBSCRIPTION_USER_AGENT = "subscriptionUserAgent"
    const val SUBSCRIPTION_AUTO_UPDATE = "subscriptionAutoUpdate"
    const val SUBSCRIPTION_AUTO_UPDATE_DELAY = "subscriptionAutoUpdateDelay"
    const val SUBSCRIPTION_FETCH_MODE = "subscriptionFetchMode"
    // -114 A1：HWID 订阅设备绑定（Remna.st 规范，x-hwid 头）。开关默认关；
    // UUID 随安装生成、备份不带（见 BackupContent / BackupFragment）。
    const val SUBSCRIPTION_HWID_ENABLED = "subscriptionHwidEnabled"
    const val SUBSCRIPTION_HWID_UUID = "subscriptionHwidUuid"

    // -116 A4：订阅更新后流水线三开关（默认全关，逐项 opt-in）。
    // 只在更新成功后读一次即用，改了不用重载，故不接 reloadListener
    // （与 HWID / 订阅三档同款）。
    const val SUBSCRIPTION_PIPELINE_AUTO_TEST = "subscriptionPipelineAutoTest"
    const val SUBSCRIPTION_PIPELINE_PRUNE_INVALID = "subscriptionPipelinePruneInvalid"
    const val SUBSCRIPTION_PIPELINE_SORT_BY_DELAY = "subscriptionPipelineSortByDelay"

    //

    const val APP_TLS_VERSION = "appTLSVersion"
    const val ENABLE_CLASH_API = "enableClashAPI"
}

object TunImplementation {
    const val GVISOR = 0
    const val SYSTEM = 1
    const val MIXED = 2
}

// 订阅更新连接方式（2026-12-02）：0 优先代理（默认，现状语义）、
// 1 仅代理（VPN 没连时更新直接失败）、2 仅直连。
object SubscriptionFetchMode {
    const val PROXY_FIRST = 0
    const val PROXY_ONLY = 1
    const val DIRECT_ONLY = 2
}

object IPv6Mode {
    const val DISABLE = 0
    const val ENABLE = 1
    const val PREFER = 2
    const val ONLY = 3
}

object GroupType {
    const val BASIC = 0
    const val SUBSCRIPTION = 1
}

object GroupOrder {
    const val ORIGIN = 0
    const val BY_NAME = 1
    const val BY_DELAY = 2

    /** 251：按下载测速速度降序，未测速度的沉底。 */
    const val BY_SPEED = 3
}

object Action {
    const val SERVICE = "light.rift.SERVICE"
    const val CLOSE = "light.rift.CLOSE"
    const val RELOAD = "light.rift.RELOAD"
    // RELOAD 广播的强制全量重建标记（跳过 selector 快捷路径）：
    // 唤醒重建与订阅接续重载用——运行中配置里的出站参数已
    // 过期，只重选不出站重建等于没换。
    const val EXTRA_FORCE_RELOAD = "light.rift.extra.FORCE_RELOAD"

    // const val SWITCH_WAKE_LOCK = "light.rift.SWITCH_WAKELOCK"
    const val RESET_UPSTREAM_CONNECTIONS = "light.rift.RESET_UPSTREAM_CONNECTIONS"
    // 通知栏切分流（2026-11-12，0.2.21）：规则 → 全局 → 直连 → 规则。
    const val CYCLE_ROUTE_MODE = "light.rift.CYCLE_ROUTE_MODE"
    // 连后 DNS 自检异常通知的跳转标记（184）：MainActivity 收到后
    // 直达工具页的泄露检测标签。
    const val OPEN_LEAK_CHECK = "light.rift.OPEN_LEAK_CHECK"
}
