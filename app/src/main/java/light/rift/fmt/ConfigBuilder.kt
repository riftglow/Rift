package light.rift.fmt

import android.widget.Toast
import java.io.File
import light.rift.*
import light.rift.bg.VpnService
import light.rift.database.DataStore
import light.rift.database.ProxyEntity
import light.rift.database.ProxyEntity.Companion.TYPE_CONFIG
import light.rift.database.RiftDatabase
import light.rift.database.RuleEntity
import light.rift.fmt.ConfigBuildResult.IndexEntity
import light.rift.fmt.hysteria.HysteriaBean
import light.rift.fmt.hysteria.buildSingBoxOutboundHysteriaBean
import light.rift.fmt.internal.ChainBean
import light.rift.fmt.shadowsocks.ShadowsocksBean
import light.rift.fmt.shadowsocks.buildSingBoxOutboundShadowsocksBean
import light.rift.fmt.socks.SOCKSBean
import light.rift.fmt.socks.buildSingBoxOutboundSocksBean
import light.rift.fmt.ssh.SSHBean
import light.rift.fmt.ssh.buildSingBoxOutboundSSHBean
import light.rift.fmt.snell.SnellBean
import light.rift.fmt.snell.buildSingBoxOutboundSnellBean
import light.rift.fmt.masque.MasqueBean
import light.rift.fmt.masque.buildMasqueEndpoint
import light.rift.fmt.tuic.TuicBean
import light.rift.fmt.tuic.buildSingBoxOutboundTuicBean
import light.rift.fmt.v2ray.StandardV2RayBean
import light.rift.fmt.v2ray.buildSingBoxOutboundStandardV2RayBean
import light.rift.fmt.wireguard.WireGuardBean
import light.rift.fmt.wireguard.buildWireGuardEndpoint
import light.rift.ktx.Logs
import light.rift.ktx.isIpAddress
import light.rift.ktx.mkPort
import light.rift.utils.PackageCache
import light.rift.core.*
import light.rift.core.SingBoxOptions.*
import light.rift.core.proxy.anytls.AnyTLSBean
import light.rift.core.proxy.findField
import light.rift.core.proxy.anytls.buildSingBoxOutboundAnyTLSBean
import light.rift.core.proxy.config.ConfigBean
import light.rift.core.proxy.shadowtls.ShadowTLSBean
import light.rift.core.proxy.shadowtls.buildSingBoxOutboundShadowTLSBean
import light.rift.core.utils.JavaUtil.gson
import light.rift.core.utils.SecurityHardening
import light.rift.core.utils.Util
import light.rift.core.utils.listByLineOrComma
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

const val TAG_MIXED = "mixed-in"

const val TAG_PROXY = "proxy"
const val TAG_DIRECT = "direct"
const val TAG_BYPASS = "bypass"
const val TAG_BLOCK = "block"

const val LOCALHOST = "127.0.0.1"

// Batch 2 item 5: a rule may point at a whole proxy group instead of one
// profile. Encoding: outbound = GROUP_OUTBOUND_BASE - groupId (always
// <= -10000, so it never collides with 0/-1/-2 or a profile id). No Room
// schema change is needed: the column is just a Long.
const val GROUP_OUTBOUND_BASE = -10000L

fun groupOutboundId(groupId: Long): Long = GROUP_OUTBOUND_BASE - groupId

fun outboundGroupId(outbound: Long): Long? =
    if (outbound <= GROUP_OUTBOUND_BASE) GROUP_OUTBOUND_BASE - outbound else null

/**
 * 236 失效目标判定（纯函数）：规则出口是否已失效（节点/分组被删、
 * 或分组已空到建不出出站）。0/-1/-2（主代理/直连/拦截）永不失效；
 * 指向当前主节点走 TAG_PROXY 不失效；其余看这次构建实际建成的
 * 节点/分组出站集合里有没有它。失效规则在构建时被跳过（不阻止
 * 连接），但必须收集起来明示，不能只留一行日志静默降级——
 * 流量会落到 final，用户以为规则还在生效。
 */
internal fun ruleOutboundStale(
    outbound: Long,
    mainProfileId: Long,
    builtProfileIds: Set<Long>,
    builtGroupIds: Set<Long>,
): Boolean = when (outbound) {
    0L, -1L, -2L -> false
    else -> outboundGroupId(outbound)?.let { it !in builtGroupIds }
        ?: (outbound != mainProfileId && outbound !in builtProfileIds)
}

/** 失效规则名清单的显示形：最多列 5 条，其余以省略号带过（总数另报）。 */
internal fun staleRuleNamesLabel(names: List<String>): String =
    names.take(5).joinToString("、") + if (names.size > 5) "…" else ""

/**
 * route.final 判定（263 审核 H-B1，纯函数）：规则/全局模式恒
 * TAG_PROXY，直连模式 TAG_DIRECT，测速实例恒 TAG_PROXY。
 * 不能靠核心「第一个出站」默认——主链落地（index0）或分组
 * 成员是 WireGuard/MASQUE endpoint 时它不在 outbounds 里，
 * 第一个出站会错指 direct，流量不走代理；显式 final=proxy
 * 时核心经 EndpointManager 解析 endpoint tag，链/分组/单
 * 节点三种形态都对。
 */
internal fun routeFinalTag(routeMode: Int, forTest: Boolean): String =
    if (forTest || routeMode != 2) TAG_PROXY else TAG_DIRECT

// ShadowTLS Tier 2：sing-box 1.15 里带 DialerOptions（即可接受顶层 detour）
// 的出站类型，逐个对过 option/*.go（shadowsocks/vless/vmess/trojan/
// hysteria2/tuic/anytls/snell/http/ssh/shadowtls 各嵌一个 DialerOptions，
// socks 的 SOCKSOutboundOptions 在 option/simple.go）。wireguard 不在列：
// WireGuard 的 outbound 侧仍是报错 stub（WARP 批复活的是 endpoint
// 形态，不走此表；endpoint 的 detour 靠字段探查注入）。ConfigBean 的
// JSON type 在此表里时，detour
// 注入才是安全的；其它类型（selector/urltest/block/dns/任意未知 type）
// 仍按 S-C3 跳过。
private val DIALER_OUTBOUND_TYPES = setOf(
    "shadowsocks", "vless", "vmess", "trojan", "hysteria2", "tuic",
    "anytls", "snell", "socks", "http", "ssh", "shadowtls"
)

class ConfigBuildResult(
    var config: String,
    var externalIndex: List<IndexEntity>,
    var mainEntId: Long,
    var trafficMap: Map<String, List<ProxyEntity>>,
    var profileTagMap: Map<Long, String>,
    val selectorGroupId: Long,
    // 分组出站（主代理 failover/urltest/balancer 组、规则引用分组）的 tag。
    // 核心 tracker 按路由选中的出站 tag 记账：走组时记在组 tag 上，
    // 不记到成员 g-<id> 上。TrafficLooper 必须单独查这些 tag 并计入
    // 主流量，否则组模式下状态卡只剩直达成员的零星流量（2026-12-17
    // 实测：看视频上传>下载、速率 0，就是主流量漏了组 tag）。
    val groupTrafficTags: List<String> = emptyList(),
) {
    data class IndexEntity(var chain: LinkedHashMap<Int, ProxyEntity>)
}

fun buildConfig(
    proxy: ProxyEntity, forTest: Boolean = false, forExport: Boolean = false,
    testCachePath: String? = null,
    // 235：订阅更新后核心校验专用——forTest 本来只建选中节点一条
    // 链，组里非选中的坏节点检不出来；validateGroup 时整组成员
    // 都建成出站（仍无入站/cache/用户规则），一次 box.New 全检。
    validateGroup: Boolean = false,
    // 自定义配置保存前核心校验专用（2026-12-21 夜批①）：用候选
    // 文本代替已存的 globalCustomConfig 合并，且 forTest 也合并
    // （平时 forTest 不带全局自定义，免得测速实例被它影响）。
    // null = 照旧。校验构建无入站，TUN 补丁段会被合并层丢弃，
    // 由 CoreConfigValidator 把补丁嫁接回假 tun-in 再交核心验。
    globalCustomConfigOverride: String? = null
): ConfigBuildResult {

    if (proxy.type == TYPE_CONFIG) {
        val bean = proxy.requireBean() as ConfigBean
        if (bean.type == 0) {
            // 236 复核 M2：自定义配置原样下发、用户规则根本不参与，
            // 上次连接留下的失效规则警告必须清——不清会永久残留，
            // 状态卡一直喊一条与当前连接无关的警告。测速/导出等
            // 临时构建不碰真实连接的警告状态（与下方重写同口径）。
            if (!forTest && !forExport) {
                DataStore.lastRouteWarning = ""
                // 中7：tag 表同口径整表重写，只剩主节点 proxy
                // 一条，不留上次连接的 selector 名残表误认。
                DataStore.profileTagMap = mapOf(proxy.id to TAG_PROXY)
            }
            return ConfigBuildResult(
                bean.config,
                listOf(),
                proxy.id, //
                mapOf(TAG_PROXY to listOf(proxy)), //
                mapOf(proxy.id to TAG_PROXY), //
                -1L
            )
        }
    }

    // 安全加固（0.2.29 -26）：生成 Clash secret、本地代理账号、随机端口（只一次）。
    // 测速临时核心也走这里，幂等，不会重复生成。
    SecurityHardening.ensureInitialized()

    val trafficMap = HashMap<String, List<ProxyEntity>>()
    val groupTrafficTags = ArrayList<String>()
    val tagMap = HashMap<Long, String>()
    val globalOutbounds = HashMap<Long, String>()
    val selectorNames = ArrayList<String>()
    val group = RiftDatabase.groupDao.getById(proxy.groupId)

    // 链式引用环检测：visited 只记当前递归路径上的链（菱形共用成员仍可展开两次），
    // 深度上限防无环但极深的嵌套同样栈溢出。成环/超深的成员直接跳过并记日志，
    // 不让一次手误把整个 VPN 启动拖垮。
    // 注意：这里是 buildConfig 内的局部函数，不能加 private 修饰符；
    // 局部函数只能调用之前已声明的同名函数，所以带参的 worker 必须写在前面。
    fun ProxyEntity.resolveChainInternal(
        visited: MutableSet<Long>,
        depth: Int
    ): MutableList<ProxyEntity> {
        val bean = requireBean()
        if (bean is ChainBean) {
            if (depth > 64 || !visited.add(id)) {
                Logs.w("Chain loop or too deep at profile $id, skipped")
                return mutableListOf()
            }
            try {
                val beans = RiftDatabase.proxyDao.getEntities(bean.proxies)
                val beansMap = beans.associateBy { it.id }
                val beanList = ArrayList<ProxyEntity>()
                for (proxyId in bean.proxies) {
                    val item = beansMap[proxyId] ?: continue
                    beanList.addAll(item.resolveChainInternal(visited, depth + 1))
                }
                return beanList.asReversed()
            } finally {
                visited.remove(id)
            }
        }
        return mutableListOf(this)
    }

    fun ProxyEntity.resolveChainInternal(): MutableList<ProxyEntity> {
        return resolveChainInternal(HashSet<Long>(), 0)
    }

    // 节点级前置代理（ShadowTLS Tier 2）：把本节点的前置（及其链成员与更前
    // 一跳）展开到链尾。最终 hop 顺序 [分组落地, 链出口 … 链入口, 节点前置…,
    // 分组前置]（exit→entry；反过来读就是 [分组前置, 节点前置…, 链入口 …
    // 链出口, 分组落地]，与鸿蒙 buildProfileGraph 一致）。前置不存在 /
    // 自指 / 互指时直接抛错，不下发缺了前置的坏配置；前置自身是链式时，
    // 链内成环仍按 resolveChainInternal 的老规矩跳过记日志。
    fun ProxyEntity.expandNodeFront(
        list: MutableList<ProxyEntity>,
        visited: MutableSet<Long>,
        insertAt: Int = list.size,
        expanded: MutableSet<Long>? = null
    ) {
        // 环检测只看当前前置链（路径栈，与 resolveChainInternal 同语义）：
        // 菱形复用合法——两名链成员共用同一前置、前置与分组 landing/front
        // 重叠、前置链成员与本链成员重叠时，重复节点照常再插一份。位置
        // 不同 tag 必须不同（审核 #23：buildChain 对同链重复 tag 加位置
        // 后缀；旧代码两份同 tag，核心按 tag 索引会丢一跳或报重复），
        // 链尾由 globalOutbounds 去重；只有在当前
        // 前置链内走回已在路径上的节点才是真环。visited 只记已放置的 id，
        // 不再用于判环/判重（-108 初版用全局 visited 判环，合法复用也会抛
        // 错、整服务起不来）。insertAt 指明前置成员插到哪里（默认链尾，
        // 链成员调用时传“该成员之后”，detour 链上该成员的下一跳正是其前置）。
        val path = HashSet<Long>()
        path.add(id)
        var current = this
        var at = insertAt
        while (true) {
            expanded?.add(current.id)
            val frontId = current.frontProxyId
            if (frontId == 0L) return
            if (frontId == current.id) {
                throw IllegalStateException("节点 ${current.displayName()} 的前置代理指向自身")
            }
            if (frontId in path) {
                throw IllegalStateException("节点 ${displayName()} 的前置代理形成环路")
            }
            val front = RiftDatabase.proxyDao.getById(frontId)
                ?: throw IllegalStateException("节点 ${current.displayName()} 的前置代理不存在")
            val members = front.resolveChainInternal()
            if (members.isEmpty()) {
                // 前置是空链（成员全删/成环被跳过）：静默当没前置
                // 会让流量直拨、绕过本该走的前置，明示抛错。
                throw IllegalStateException(
                    "节点 ${current.displayName()} 的前置代理 ${front.displayName()} 没有可用成员"
                )
            }
            list.addAll(at, members)
            at += members.size
            visited.add(frontId)
            visited.addAll(members.map { it.id })
            path.add(frontId)
            current = front
        }
    }

    fun selectorName(name_: String): String {
        var name = name_
        var count = 0
        while (selectorNames.contains(name)) {
            count++
            name = "$name_-$count"
        }
        selectorNames.add(name)
        return name
    }

    fun ProxyEntity.resolveChain(): MutableList<ProxyEntity> {
        val thisGroup = RiftDatabase.groupDao.getById(groupId)
        // 分组前置/落地存量指向已删节点：明示抛错（同节点前置
        // 缺失口径），不静默当没设过、流量走错路还不知道。
        // -1/0 = 未设；其余 id 查不到就是悬空指针。
        fun groupProxy(proxyId: Long?, label: String): ProxyEntity? {
            if (proxyId == null || proxyId <= 0L) return null
            return RiftDatabase.proxyDao.getById(proxyId)
                ?: throw IllegalStateException(
                    "分组 ${thisGroup?.displayName()} 的${label}不存在（节点已删除）"
                )
        }
        val frontProxy = groupProxy(thisGroup?.frontProxy, "前置代理")
        val landingProxy = groupProxy(thisGroup?.landingProxy, "落地代理")
        val list = resolveChainInternal()
        // G16：visited 初始即含头节点、本链全部成员与分组 landing/front
        // 的 id，只作已放置记录；前置链与其中任一 id 重叠是合法的菱形
        // 复用（再插一份，见 expandNodeFront），不再判环/判重。
        val visited = HashSet<Long>().apply {
            add(id)
            addAll(list.map { it.id })
            frontProxy?.let { add(it.id) }
            landingProxy?.let { add(it.id) }
        }
        val expanded = HashSet<Long>()
        // 头节点本身是链式时它不在 list 里，它的前置追加到链尾
        // （分组前置之前）；单节点时头节点在成员循环里展开。
        if (list.none { it.id == id }) {
            expandNodeFront(list, visited, expanded = expanded)
        }
        // 分组前置/落地存量选的是链节点时展开整条链（选择器
        // 已过滤链、不再新选，存量不因升级直接起不来）：落地
        // 链成员（exit→entry）整段排最前，前置链成员整段排
        // 最后。此前原样把 ChainBean 塞进 list，buildChain
        // 撞 else 直接抛「can't reach」，整服务起不来。
        val landingMembers = landingProxy?.resolveChainInternal().orEmpty()
        val frontMembers = frontProxy?.resolveChainInternal().orEmpty()
        if (landingProxy != null && landingMembers.isEmpty()) {
            throw IllegalStateException(
                "分组 ${thisGroup?.displayName()} 的落地代理 ${landingProxy.displayName()} 没有可用成员"
            )
        }
        if (frontProxy != null && frontMembers.isEmpty()) {
            throw IllegalStateException(
                "分组 ${thisGroup?.displayName()} 的前置代理 ${frontProxy.displayName()} 没有可用成员"
            )
        }
        visited.addAll(landingMembers.map { it.id })
        visited.addAll(frontMembers.map { it.id })
        list.addAll(0, landingMembers)
        list.addAll(frontMembers)
        // 分组落地/前置实体自身的前置也要展开：落地实体的前置
        // 插在落地段之后，前置实体的前置追加到最尾。实体是
        // 普通节点时它本身就是段内成员，这一步即展开它自己的
        // 前置并记 expanded，成员循环不再重复展开。
        landingProxy?.let {
            if (it.id !in expanded) {
                it.expandNodeFront(
                    list, visited, insertAt = landingMembers.size,
                    expanded = expanded,
                )
            }
        }
        frontProxy?.let {
            if (it.id !in expanded) {
                it.expandNodeFront(list, visited, expanded = expanded)
            }
        }
        // I5：链式成员各自的前置也要展开，不再静默忽略。逐个成员在其
        // 后面紧接着插入前置成员，与头节点共用同一套 visited 环/重复
        // 检测；新插入的前置成员随后也会被轮到，展开它们自己的前置。
        var index = 0
        while (index < list.size) {
            val member = list[index]
            if (member.id !in expanded) {
                member.expandNodeFront(list, visited, insertAt = index + 1, expanded = expanded)
            }
            index++
        }
        return list
    }

    val extraRules = if (forTest) listOf() else RiftDatabase.rulesDao.enabledRules()
    // 分流模式（2026-11-10）：全局/直连模式下用户规则不参与生成，
    // 流量直接落到 route.final_；规则模式下与原来完全一致。
    val rulesToApply = if (DataStore.routeMode == 0) extraRules else emptyList()
    // 服务分流（2026-12-02）：全家桶规则（family 非空）一律排在用户自定
    // 义规则之后、final 之前下发。自定义规则更具体，冲突时它先匹配赢。
    // 不用 userOrder 排：用户后建的自定义规则 order 更大，全家桶会
    // 被顶到自定义规则后面去，所以这里按 family 分区定序。DNS 规则
    // 在同一循环里镜像生成，顺序跟着一起走。
    val orderedRules =
        rulesToApply.filter { it.family.isBlank() } + rulesToApply.filter { it.family.isNotBlank() }
    val extraProxies =
        if (forTest) mapOf() else RiftDatabase.proxyDao.getEntities(extraRules.mapNotNull { rule ->
            rule.outbound.takeIf { it > 0 && it != proxy.id }
        }.toHashSet().toList()).associateBy { it.id }
    val buildSelector = !forTest && group?.isSelector == true && !forExport
    // 主分组出站模式（apply 块外算，结尾 ConfigBuildResult 的
    // selectorGroupId 也要用：M6 见下方）。
    val mainGroupMode =
        if (group != null) DataStore.groupOutboundMode(group.id) else "selector"
    val userDNSRuleList = mutableListOf<DNSRule_DefaultOptions>()
    val domainListDNSDirectForce = mutableListOf<String>()
    val bypassDNSBeans = hashSetOf<AbstractBean>()
    val isVPN = DataStore.serviceMode == Key.MODE_VPN
    val bind = if (!forTest && DataStore.mixedListenLan) "0.0.0.0" else LOCALHOST
    val remoteDns = DataStore.remoteDns.split("\n")
        .mapNotNull { dns -> dns.trim().takeIf { it.isNotBlank() && !it.startsWith("#") } }
    val directDNS = DataStore.directDns.split("\n")
        .mapNotNull { dns -> dns.trim().takeIf { it.isNotBlank() && !it.startsWith("#") } }
    val enableDnsRouting = DataStore.enableDnsRouting
    val useFakeDns = DataStore.enableFakeDns && !forTest
    val needSniff = DataStore.trafficSniffing > 0
    val externalIndexMap = ArrayList<IndexEntity>()
    val ipv6Mode = if (forTest) IPv6Mode.ENABLE else DataStore.ipv6Mode
    // 236：出口失效（节点/分组已删/已空）而跳过的规则名。声明在
    // apply 块外：警告要等整份配置构建成功后才写（见函数尾 M2），
    // 构建中途抛错时不重写、保留旧警告。
    val staleRuleNames = mutableListOf<String>()

    fun genDomainStrategy(noAsIs: Boolean): String {
        return when {
            !noAsIs -> ""
            ipv6Mode == IPv6Mode.DISABLE -> "ipv4_only"
            ipv6Mode == IPv6Mode.PREFER -> "prefer_ipv6"
            ipv6Mode == IPv6Mode.ONLY -> "ipv6_only"
            else -> "prefer_ipv4"
        }
    }

    val result = MyOptions().apply {
        // O4: persist FakeIP + DNS cache for the main instance only.
        // forTest instances must never get cache_file: they used to share the
        // default cache.db (bbolt) with the main instance and crashed it.
        // Path omitted on purpose: core defaults to cache.db under the
        // process working dir (no_backup), private to the app.
        if (!forTest) experimental = ExperimentalOptions().apply {
            cache_file = CacheFile().apply {
                enabled = true
                store_fakeip = true
                store_dns = true
            }
            if (DataStore.enableClashAPI) clash_api = ClashAPIOptions().apply {
                external_controller = "127.0.0.1:9090"
                external_ui = "../files/yacd"
                // Clash API secret（0.2.29 -26）：9090 本来无认证，本机任何应用都能读完整配置；
                // 随机 secret 由应用内自己带上（连接页 Bearer 头、仪表盘 ?secret=），对用户透明。
                secret = DataStore.clashApiSecret
            }
        } else {
            // 测速临时核心（0.2.29 -14）：单独的缓存文件。
            // sing-box 只要传了 PlatformLogWriter 就强制建 cache-file 服务，
            // 不给路径就默认 cache.db；主实例连着 VPN 时占着它的 bbolt 锁，
            // 临时核心 10 次重试都拿不到就报 initialize cache-file: timeout。
            // 各用各的文件就不再抢；文件由 TestInstance.close() 删除。
            experimental = ExperimentalOptions().apply {
                cache_file = CacheFile().apply {
                    path = testCachePath
                }
            }
        }

        log = LogOptions().apply {
            level = when (DataStore.logLevel) {
                0 -> "panic"
                1 -> "warn"
                2 -> "info"
                3 -> "debug"
                4 -> "trace"
                else -> "info"
            }
        }

        dns = DNSOptions().apply {
            servers = mutableListOf()
            rules = mutableListOf()
            independent_cache = true
            // Optimistic DNS（2026-11-10，规划第 14 项）：默认关；开后返回过期
            // 缓存并后台刷新。超时未填则走核心默认 72 小时。
            if (DataStore.dnsOptimisticEnabled) {
                optimistic = OptimisticDNSOptions().apply {
                    enabled = true
                    DataStore.dnsOptimisticTimeout.toIntOrNull()?.takeIf { it > 0 }?.let {
                        timeout = "${it}s"
                    }
                }
            }
        }

        fun autoDnsDomainStrategy(s: String, isProxied: Boolean = false): String? {
            if (ipv6Mode == IPv6Mode.DISABLE) {
                return "ipv4_only"
            }
            if (ipv6Mode == IPv6Mode.ONLY) {
                return "ipv6_only"
            }
            if (s.isNotEmpty()) {
                return s
            }
            return when (ipv6Mode) {
                IPv6Mode.DISABLE -> "ipv4_only"
                IPv6Mode.ENABLE -> "prefer_ipv4"
                IPv6Mode.PREFER -> if (isProxied) "prefer_ipv4" else "prefer_ipv6"
                IPv6Mode.ONLY -> "ipv6_only"
                else -> null
            }
        }

        // sing-box 1.14+ DNS server format: type + server + server_port (+ path),
        // the old address string form ("https://...", "local", "rcode://...") is removed.
        // 1.14+ 新 DNS 服务器格式：type + server + server_port（+ path），
        // 旧的 address 字符串形式在 1.14 已移除。
        fun buildDnsServer(
            address: String,
            tag: String,
            detour: String? = null,
            domainResolver: String? = null,
            domainStrategy: String? = null
        ): DNSServerOptions {
            val trimmed = address.trim()
            if (trimmed.isEmpty()) {
                throw Exception("Invalid DNS server address: empty (tag=$tag)")
            }
            // 非法地址/端口不再静默猜测：以前 URI 解析失败就靠字符串
            // 截取补 host、端口写错就默认 53/443/853，用户只会看到
            // 后面 DNS 不通，却不知道是地址本身写错了。
            fun requireHost(uri: java.net.URI?, fallback: String): String {
                val host = uri?.host ?: fallback
                if (host.isBlank()) {
                    throw Exception("Invalid DNS server address: $address (tag=$tag)")
                }
                return host
            }
            fun requirePort(uri: java.net.URI?, defaultPort: Int): Int {
                if (uri == null || uri.port == -1) return defaultPort
                if (uri.port !in 1..65535) {
                    throw Exception("Invalid DNS server port in address: $address (tag=$tag)")
                }
                return uri.port
            }
            if (trimmed == "local" || trimmed == "hosts") {
                return DNSServerOptions().apply {
                    this.type = "local"
                    this.tag = tag
                    this.detour = detour
                }
            }
            if (trimmed.startsWith("https://", ignoreCase = true) || trimmed.startsWith("http://", ignoreCase = true)) {
                val uri = runCatching { java.net.URI(trimmed) }.getOrNull()
                val host = requireHost(uri, trimmed.removePrefix("https://").removePrefix("http://").substringBefore("/").substringBefore(":"))
                val port = requirePort(uri, 443)
                val path = if (uri != null && !uri.rawPath.isNullOrEmpty()) uri.rawPath else "/dns-query"
                return DNSServerOptions().apply {
                    this.type = "https"
                    this.tag = tag
                    this.server = host
                    this.server_port = port
                    this.path = path
                    this.detour = detour
                    if (!host.isIpAddress()) {
                        this.domain_resolver = domainResolver
                        this.domain_strategy = domainStrategy
                    }
                }
            }
            if (trimmed.startsWith("h3://", ignoreCase = true)) {
                val uri = runCatching { java.net.URI(trimmed) }.getOrNull()
                val host = requireHost(uri, trimmed.removePrefix("h3://").substringBefore("/").substringBefore(":"))
                val port = requirePort(uri, 443)
                val path = if (uri != null && !uri.rawPath.isNullOrEmpty()) uri.rawPath else "/dns-query"
                return DNSServerOptions().apply {
                    this.type = "h3"
                    this.tag = tag
                    this.server = host
                    this.server_port = port
                    this.path = path
                    this.detour = detour
                    if (!host.isIpAddress()) {
                        this.domain_resolver = domainResolver
                        this.domain_strategy = domainStrategy
                    }
                }
            }
            if (trimmed.startsWith("tls://", ignoreCase = true)) {
                val uri = runCatching { java.net.URI(trimmed) }.getOrNull()
                val host = requireHost(uri, trimmed.removePrefix("tls://").substringBefore("/").substringBefore(":"))
                val port = requirePort(uri, 853)
                return DNSServerOptions().apply {
                    this.type = "tls"
                    this.tag = tag
                    this.server = host
                    this.server_port = port
                    this.detour = detour
                    if (!host.isIpAddress()) {
                        this.domain_resolver = domainResolver
                        this.domain_strategy = domainStrategy
                    }
                }
            }
            if (trimmed.startsWith("quic://", ignoreCase = true)) {
                val uri = runCatching { java.net.URI(trimmed) }.getOrNull()
                val host = requireHost(uri, trimmed.removePrefix("quic://").substringBefore("/").substringBefore(":"))
                val port = requirePort(uri, 853)
                return DNSServerOptions().apply {
                    this.type = "quic"
                    this.tag = tag
                    this.server = host
                    this.server_port = port
                    this.detour = detour
                    if (!host.isIpAddress()) {
                        this.domain_resolver = domainResolver
                        this.domain_strategy = domainStrategy
                    }
                }
            }
            if (trimmed.startsWith("tcp://", ignoreCase = true)) {
                val uri = runCatching { java.net.URI(trimmed) }.getOrNull()
                val host = requireHost(uri, trimmed.removePrefix("tcp://").substringBefore("/").substringBefore(":"))
                val port = requirePort(uri, 53)
                return DNSServerOptions().apply {
                    this.type = "tcp"
                    this.tag = tag
                    this.server = host
                    this.server_port = port
                    this.detour = detour
                    if (!host.isIpAddress()) {
                        this.domain_resolver = domainResolver
                        this.domain_strategy = domainStrategy
                    }
                }
            }
            // I10：后端容忍 udp/tcp scheme 上的 path（取 path 前部分）。
            // 对话框的校验器已拒 path，但旧存值与无校验的全局 DNS 字段仍
            // 可能带 path 进来（如 udp://8.8.8.8:53/x，端口段 "53/x"
            // 原先解析失败即抛错），这里先把 path 截掉再解析 host/port。
            val raw = (if (trimmed.startsWith("udp://", ignoreCase = true)) trimmed.removePrefix("udp://") else trimmed)
                .substringBefore("/")
            val host: String
            val port: Int
            if (raw.startsWith("[") && raw.contains("]")) {
                host = raw.substringAfter("[").substringBefore("]")
                val after = raw.substringAfter("]")
                port = if (after.startsWith(":") && after.length > 1) {
                    after.substring(1).toIntOrNull()?.takeIf { it in 1..65535 }
                        ?: throw Exception("Invalid DNS server port in address: $address (tag=$tag)")
                } else 53
            } else if (raw.contains(":") && raw.indexOf(":") == raw.lastIndexOf(":")) {
                host = raw.substringBefore(":")
                port = raw.substringAfter(":").toIntOrNull()?.takeIf { it in 1..65535 }
                    ?: throw Exception("Invalid DNS server port in address: $address (tag=$tag)")
            } else if (raw.isIpAddress()) {
                // C5：裸 IPv6（如 2606:4700:4700::1111）含多个冒号，
                // host 即全串、端口默认 53。
                host = raw
                port = 53
            } else if (raw.contains(":")) {
                throw Exception("Invalid DNS server address: $address (tag=$tag)")
            } else {
                host = raw
                port = 53
            }
            if (host.isBlank()) {
                throw Exception("Invalid DNS server address: $address (tag=$tag)")
            }
            return DNSServerOptions().apply {
                this.type = "udp"
                this.tag = tag
                this.server = host
                this.server_port = port
                this.detour = detour
                if (!host.isIpAddress()) {
                    this.domain_resolver = domainResolver
                    this.domain_strategy = domainStrategy
                }
            }
        }

        inbounds = mutableListOf()

        if (!forTest) {
            if (isVPN) inbounds?.add(Inbound_TunOptions().apply {
                type = "tun"
                tag = "tun-in"
                // 1.15 废弃 stack 字段，底层统一用 sing-tun，不再指定 gvisor/system/mixed。
                // 1.13 起入站的 sniff/domain_strategy 属于 legacy 字段，非空即报错，
                // 改由下面的路由规则动作 sniff/resolve 实现；故这里不再设置。
                // 注意：Android 走 VpnService 传 fd，不照搬 OwnBox 的 auto_route=true。
                mtu = DataStore.mtu
                // 1.12 起 inet4_address/inet6_address 合并为 address。
                address = when (ipv6Mode) {
                    IPv6Mode.DISABLE -> mutableListOf(VpnService.PRIVATE_VLAN4_CLIENT + "/28")
                    IPv6Mode.ONLY -> mutableListOf(VpnService.PRIVATE_VLAN6_CLIENT + "/126")
                    else -> mutableListOf(
                        VpnService.PRIVATE_VLAN4_CLIENT + "/28",
                        VpnService.PRIVATE_VLAN6_CLIENT + "/126"
                    )
                }
            })
            inbounds?.add(Inbound_MixedOptions().apply {
                type = "mixed"
                tag = TAG_MIXED
                listen = bind
                listen_port = DataStore.mixedPort
                // 本地代理强制认证（0.2.29 -26）：默认开；本机其他应用照设置里显示的账号密码填。
                if (DataStore.localProxyAuthEnabled) {
                    users = mutableListOf(User().apply {
                        username = DataStore.mixedInboundUser
                        password = DataStore.mixedInboundPass
                    })
                }
            })
        }

        outbounds = mutableListOf()

        // 第 6 批 MASQUE：MASQUE 节点不进 outbounds，进顶层 endpoints
        // 数组（buildChain 里按 bean 类型分流）。核心要求出站与端点
        // tag 全局唯一（-152 同类问题），tag 仍走同一套 tagOut 规则。
        endpoints = mutableListOf()

        // init routing object
        route = RouteOptions().apply {
            auto_detect_interface = true
            rules = mutableListOf()
            rule_set = mutableListOf()
            // route.final_ 恒显式赋值（263 审核 H-B1，推翻 S-C2
            // 的不赋值）：sing-box 未设 final 时默认用第一个出站
            // （manager.go:185），但主链落地/分组主节点是
            // WireGuard/MASQUE endpoint 时不在 outbounds 里，
            // 第一个出站错指 direct。规则（0）/全局（1）恒
            // proxy，直连（2）恒 direct；测速实例恒 proxy
            // （191 审计 C⑫：routeMode=2 时测速存直连延迟）。
            final_ = routeFinalTag(DataStore.routeMode, forTest)
            // 内核配置三件套（2026-11-06），两个路由级选项走 _hack_config_map，
            // 因为生成的 RouteOptions.java 里没有这两个 1.15 字段：
            // 1. 并行拨号回退延迟 300ms（核心默认）→ 100ms：双网并行拨号时
            //    备用网卡更早接手；只影响双网并行拨号，单网无感。
            _hack_config_map["default_fallback_delay"] = "100ms"
            // 3. 节点域名解析改走直连 DNS：出站拨号解析节点域名时直接用
            //    dns-direct 解析，不再只靠 DNS 规则匹配兜底；dns-direct 本身
            //    走直连、其解析器是 dns-local，不成环；冷启动不用先等代理通。
            _hack_config_map["default_domain_resolver"] = mapOf("server" to "dns-direct")
        }

        // 按节点设 DNS：先给配了 dnsServer 的节点各建一条专用 DNS 服务器
        // （tag dns-node-<id>，直连解析、hostname 型地址用 dns-local 解，
        // 与 dns-direct 同路子）。domain_resolver.server 在核心里是 DNS
        // 服务器 tag 引用（common/dialer/dialer.go NewDNSQueryOptions
        // 按 tag 查表），裸 IP 直写会在启动时报 domain resolver not
        // found，所以出站只写 tag，服务器条目在下面 dns.servers 里加。
        // 非法值在这里滤掉（对话框已拦过，这是第二道关）：条目没建出来
        // 的节点，出站也不注 resolver，不会留悬空引用把服务起挂。
        // 测速实例 forTest 同样走这里——需要专属 DNS 才能解析的节点，
        // 测速时也得用它，否则生产能连、测速却永远失败。
        val nodeDnsServers = LinkedHashMap<Long, DNSServerOptions>()
        RiftDatabase.proxyDao.getAll().forEach { entity ->
            val address = entity.dnsServer.trim()
            if (address.isEmpty()) return@forEach
            try {
                nodeDnsServers[entity.id] = buildDnsServer(
                    address = address,
                    tag = "dns-node-${entity.id}",
                    detour = TAG_DIRECT,
                    domainResolver = "dns-local",
                    domainStrategy = autoDnsDomainStrategy(SingBoxOptionsUtil.domainStrategy("dns-direct"))
                )
            } catch (e: Exception) {
                Logs.w("Node ${entity.displayName()} has invalid dnsServer '$address', ignoring: ${e.message}")
            }
        }

        // returns outbound tag
        fun buildChain(
            chainId: Long, entity: ProxyEntity
        ): String {
            val profileList = entity.resolveChain()
            // 链式流量只记在链本身（entity）名下，不记到各成员名下。
            // 之前把 profileList 全放进 trafficMap，TrafficLooper 会把
            // 同一份 proxy 出站流量加到链 + 每个成员头上（N 个成员就
            // 算 N+1 遍，节点列表里三节点下行同为 322MB 就是这么来的）。
            // 成员只在被单独选中直连时才由自己的 buildChain 记流量。
            val chainTrafficSet = HashSet<ProxyEntity>().apply {
                add(entity)
            }

            var currentOutbound: SingBoxOption
            lateinit var pastOutbound: SingBoxOption
            // S-C4：不能用 lateinit——只有 canMapping() 为真的外部成员才会
            // 建 dokodemo-door 映射入站并赋值；Internal Bean 与
            // Hysteria FAKE-TCP（canMapping()==false）不建入站，未初始化
            // 就读会抛 UninitializedPropertyAccessException，旧值残留则会
            // 把流量错指到上一个成员的入站。改可空，配合每轮先置 null。
            var pastInboundTag: String? = null
            var pastEntity: ProxyEntity? = null
            val externalChainMap = LinkedHashMap<Int, ProxyEntity>()
            externalIndexMap.add(IndexEntity(externalChainMap))
            val chainOutbounds = ArrayList<SingBoxOption>()

            // chainTagOut: v2ray outbound tag for this chain
            var chainTagOut = ""
            val chainTag = "c-$chainId"
            var muxApplied = false
            // 审核 #23：本链已用 tag 集合。菱形复用时同一节点在链里
            // 出现两次、位置不同，旧 tag "$chainTag-<id>" 两份撞名，
            // detour 指向同名 tag 分不清是哪一跳，核心丢一跳或报
            // 重复 tag。撞名时加位置后缀，每份各有自己的 detour 链。
            val usedTags = HashSet<String>()

            val defaultServerDomainStrategy = SingBoxOptionsUtil.domainStrategy("server")

            // 链实体身份：单跳链（展开后只剩一名成员）此前 index0
            // 同时是链尾、tag 被改成 g-<成员id>，组员 tag 解析
            // 把链误认成成员节点（高亮/状态卡跟到成员行、链卡
            // 没身份）。链实体且非主代理（chainId=0 走 proxy）
            // 时单跳也保留 c-<链id>-<成员id>，且不走 global
            // 去重——成员已建成全局出站时也要给链单独建一份，
            // 否则 chainTagOut 指回成员 tag、身份照样丢。
            val isChainEntity = entity.requireBean() is ChainBean
            profileList.forEachIndexed { index, proxyEntity ->
                val bean = proxyEntity.requireBean()

                // tagOut: v2ray outbound tag for a profile
                // profile2 (in) (global)   tag g-(id)
                // profile1                 tag (chainTag)-(id)
                // profile0 (out)           tag (chainTag)-(id) / single: "proxy"
                var tagOut = "$chainTag-${proxyEntity.id}"

                // needGlobal: can only contain one?
                var needGlobal = false

                // first profile set as global（单跳链除外，见上）
                if (index == profileList.lastIndex) {
                    bypassDNSBeans += proxyEntity.requireBean()
                    if (!(index == 0 && isChainEntity && chainId != 0L)) {
                        needGlobal = true
                        tagOut = "g-" + proxyEntity.id
                    }
                }

                // last profile set as "proxy"
                if (chainId == 0L && index == 0) {
                    tagOut = TAG_PROXY
                }

                // selector human readable name：用实体名不是出口
                // 成员名——链成员在 selector 里显示成落地节点名，
                // 用户分不清选的是链还是节点，tag 解析也对不上链。
                if (buildSelector && index == 0) {
                    tagOut = selectorName(entity.requireBean().displayName())
                }

                // 审核 #23：同链 tag 撞名（菱形复用）加位置后缀。
                // needGlobal 的链尾若已在 globalOutbounds 里，下面会
                // 跳过建站、detour 指已有 tag，不受此后缀影响；后缀
                // 只保证本链内每份出站 tag 唯一。
                if (tagOut in usedTags) {
                    tagOut = "$tagOut-$index"
                }
                usedTags.add(tagOut)

                // chain rules
                if (index > 0) {
                    // S-142：detour/路由指向的必须是本跳的实际 tag。
                    // 前置（needGlobal）若已建成全局出站（globalOutbounds
                    // 已有记录，例如它同时是主节点、tag 是 "proxy"），就
                    // 必须指那个已有的 tag，不能硬指 "g-<id>"——否则链指
                    // 着一个不存在的出站，核心以 dependency[g-<id>]
                    // not found 拒掉整个配置、服务起不来。
                    val detourTarget = if (needGlobal) {
                        globalOutbounds[proxyEntity.id] ?: tagOut
                    } else {
                        tagOut
                    }
                    // chain route/proxy rules
                    if (pastEntity!!.needExternal()) {
                        // S-C4：pastInboundTag 只在上一成员建了 dokodemo-door
                        // 映射入站时才有值（见下文映射块）。Internal Bean 与
                        // Hysteria FAKE-TCP 的 canMapping() 为 false，不建映射入站，
                        // 此时不得引用旧值：该外部进程直接拨真实服务器地址
                        // （finalAddress 未改写），链上它之后的跳段不被经过。
                        // 无映射时不加这条规则，只记日志——加一条指向不存在
                        // 入站的规则同样是错的。
                        pastInboundTag?.let { tag ->
                            route?.rules?.add(Rule_DefaultOptions().apply {
                                inbound = mutableListOf(tag)
                                outbound = detourTarget
                            })
                        } ?: Logs.w(
                            "Chain member '${pastEntity!!.requireBean().displayName()}' " +
                                "is external without a mapping inbound; " +
                                "its traffic dials the real server directly, " +
                                "later chain hops are skipped"
                        )
                    } else {
                        // N1：detour 是 DialerOptions 的字段——selector /
                        // urltest / block 与 CustomSingBoxOption（用户任意
                        // JSON）都没有它。往它们顶层注入 detour，核心会以
                        // DisallowUnknownFields 拒掉整个配置、无法启动，
                        // 与 S-C3 同类问题。按 S-C3 的办法探查生成类是否
                        // 真有 detour 字段再注入；不接受时跳过并记日志警告。
                        // 注意不能静默跳过：跳过意味着上一跳改直拨、链路
                        // 走错路，警告必须留下。
                        // ShadowTLS Tier 2：CustomSingBoxOption 例外——它的
                        // JSON type 若在 DIALER_OUTBOUND_TYPES 里，顶层
                        // detour 就是该出站的合法字段（对过 sing-box 1.15
                        // option 结构），经 _hack_config_map 注入，序列化
                        // 时 mergeMap 盖掉 JSON 里原有的 detour；其它 type
                        // 仍跳过。
                        val rawType = (pastOutbound as? CustomSingBoxOption)
                            ?.getBasicMap()?.get("type") as? String
                        val acceptsDetour = findField(pastOutbound.javaClass, "detour") != null ||
                            (rawType != null && rawType in DIALER_OUTBOUND_TYPES)
                        if (acceptsDetour) {
                            pastOutbound._hack_config_map["detour"] = detourTarget
                        } else {
                            Logs.w(
                                "Chain member '${pastEntity!!.requireBean().displayName()}' " +
                                    "does not accept a detour; skipping detour to '$detourTarget', " +
                                    "the previous hop will dial directly and the rest of " +
                                    "the chain is bypassed"
                            )
                        }
                    }
                } else {
                    // index == 0 means last profile in chain / not chain
                    chainTagOut = tagOut
                }

                // now tagOut is determined
                if (needGlobal) {
                    globalOutbounds[proxyEntity.id]?.let {
                        if (index == 0) chainTagOut = it // single, duplicate chain
                        return@forEachIndexed
                    }
                    globalOutbounds[proxyEntity.id] = tagOut
                }

                if (proxyEntity.needExternal()) { // externel outbound
                    val localPort = mkPort()
                    externalChainMap[localPort] = proxyEntity
                    currentOutbound = Outbound_SocksOptions().apply {
                        type = "socks"
                        server = LOCALHOST
                        server_port = localPort
                    }
                } else {
                    // internal outbound

                    currentOutbound = when (bean) {
                        is ConfigBean -> CustomSingBoxOption(bean.config)

                        is ShadowTLSBean -> // before StandardV2RayBean
                            buildSingBoxOutboundShadowTLSBean(bean)

                        is StandardV2RayBean -> // http/trojan/vmess/vless
                            buildSingBoxOutboundStandardV2RayBean(bean)

                        is HysteriaBean ->
                            buildSingBoxOutboundHysteriaBean(bean)

                        is TuicBean ->
                            buildSingBoxOutboundTuicBean(bean)

                        is SOCKSBean ->
                            buildSingBoxOutboundSocksBean(bean)

                        is ShadowsocksBean ->
                            buildSingBoxOutboundShadowsocksBean(bean)

                        // WARP 批：WireGuard 是 endpoint 不是
                        // outbound（outbound 侧仍是 stub），生成
                        // Endpoint_WireGuardOptions，下面按 bean
                        // 类型进 endpoints 列表（同 MASQUE）。
                        is WireGuardBean ->
                            buildWireGuardEndpoint(bean)

                        is SSHBean ->
                            buildSingBoxOutboundSSHBean(bean)

                        is AnyTLSBean ->
                            buildSingBoxOutboundAnyTLSBean(bean)

                        is SnellBean ->
                            buildSingBoxOutboundSnellBean(bean)

                        // 第 6 批 MASQUE：MASQUE 是 endpoint 不是
                        // outbound，生成 Endpoint_MASQUEClientOptions，
                        // 下面按 bean 类型进 endpoints 列表。
                        is MasqueBean ->
                            buildMasqueEndpoint(bean)

                        else -> throw IllegalStateException("can't reach")
                    }

                    // internal mux
                    if (!muxApplied) {
                        val muxObj = proxyEntity.singMux()
                        if (muxObj != null && muxObj.enabled == true) {
                            muxApplied = true
                            currentOutbound._hack_config_map["multiplex"] = muxObj.asMap()
                        }
                    }
                }

                // internal & external
                currentOutbound.apply {
                    // udp over tcp
                    try {
                        val sUoT = findField(bean.javaClass, "sUoT")?.get(bean)
                        if (sUoT is Boolean && sUoT) {
                            _hack_config_map["udp_over_tcp"] = true
                        }
                    } catch (_: Exception) {
                    }

                    // domain_strategy
                    pastEntity?.requireBean()?.apply {
                        // don't loopback
                        if (defaultServerDomainStrategy != "" && !serverAddress.isIpAddress()) {
                            domainListDNSDirectForce.add("full:$serverAddress")
                        }
                    }
                    // S-C3：domain_strategy / tcp_keep_alive 只有带内嵌
                    // DialerOptions 的出站才接受。CustomSingBoxOption 包的是
                    // 用户任意 JSON（可能是 selector / urltest / direct……），
                    // 而 selector / urltest 没有 DialerOptions；往它们顶层
                    // 注入这两个键，核心会以 DisallowUnknownFields 拒掉整个
                    // 配置、无法启动（option/outbound.go 经 badjson 以
                    // UnmarshalContextDisallowUnknownFields 解析各类型出站）。
                    // 改为探查生成类是否真有 domain_strategy 字段再注入，
                    // 不再按类型白名单写死；tag 注入不受影响（所有出站都有）。
                    // 注意：外部 Socks 出站有 DialerOptions，仍正常注入。
                    val hasDialerOptions = findField(javaClass, "domain_strategy") != null
                    if (hasDialerOptions) {
                        _hack_config_map["domain_strategy"] =
                            if (forTest) "" else defaultServerDomainStrategy

                        // 内核配置三件套（2026-11-06）：2. 出站 TCP 空闲 45 秒发一次
                        // KeepAlive 探测（核心默认 5 分钟），移动网 NAT 超时短，
                        // 切网/亮屏后节点长连接不易被误断；只对节点出站生效，
                        // 直连/绕过出站不动。探测间隔沿用核心默认 75 秒。
                        _hack_config_map["tcp_keep_alive"] = "45s"
                    }

                    // 按节点设 DNS：该节点配了 dnsServer 时，出站经
                    // domain_resolver 走专用的 dns-node-<id> 服务器解析
                    // 自己的服务器域名。只写 tag（见上面 nodeDnsServers
                    // 的注释）；服务器条目没建出来的节点不注，不留悬空引用。
                    // CustomSingBoxOption 同 Tier 2 的 detour 例外：JSON
                    // type 在 DIALER_OUTBOUND_TYPES 里才注（该出站确有
                    // DialerOptions）；其它 type 不注，自定义 JSON 里用户
                    // 自己写 domain_resolver。
                    if (nodeDnsServers.containsKey(proxyEntity.id)) {
                        val nodeDnsType = (currentOutbound as? CustomSingBoxOption)
                            ?.getBasicMap()?.get("type") as? String
                        if (hasDialerOptions ||
                            (nodeDnsType != null && nodeDnsType in DIALER_OUTBOUND_TYPES)
                        ) {
                            _hack_config_map["domain_resolver"] = "dns-node-${proxyEntity.id}"
                        }
                    }

                    _hack_config_map["tag"] = tagOut

                    _hack_custom_config = bean.customOutboundJson
                }

                // External proxy need a dokodemo-door inbound to forward the traffic
                // For external proxy software, their traffic must goes to v2ray-core to use protected fd.
                bean.finalAddress = bean.serverAddress
                bean.finalPort = bean.serverPort
                // 映射入站已随外挂删除（2026-11-16），不再新建；
                // pastInboundTag 恒为 null，下一跳不会拿到旧值。
                pastInboundTag = null

                // 第 6 批 MASQUE / WARP 批 WireGuard：两者都是
                // endpoint 不是 outbound，进 endpoints 列表；其它
                // 出站进 outbounds。tag 已在上面经 _hack_config_map
                // 注入；domain_strategy / tcp_keep_alive /
                // domain_resolver 的注入也已在上面按 DialerOptions
                // 字段探查完成（Endpoint_MASQUEClientOptions 与
                // Endpoint_WireGuardOptions 含 detour 与
                // domain_strategy，探查通过）。
                if (bean is MasqueBean || bean is WireGuardBean) {
                    endpoints?.add(currentOutbound)
                } else {
                    outbounds?.add(currentOutbound)
                }
                chainOutbounds.add(currentOutbound)
                pastOutbound = currentOutbound
                pastEntity = proxyEntity
            }

            trafficMap[chainTagOut] = chainTrafficSet.toList()
            return chainTagOut
        }

        // build outbounds
        // -144：主代理的 failover/urltest 组不能绑在 buildSelector（group.isSelector）上。
        // isSelector 是分组实体字段（默认 false，订阅分组一般不开），而分组出站模式
        // （groupOutboundMode）是独立的 DataStore 设置。用户在分组设置里选了“自动故障
        // 切换”，groupOutboundMode 就是 failover，但 isSelector 仍是 false，于是
        // buildSelector 为 false，整支 failover 分支走不到，主代理直接建成单节点 SS，
        // 流量根本不进 urltest 组，-141/-143 修的都是 urltest 内部，自然全不生效。
        // 修法：只要模式是 failover 或 urltest，就按分组建出站（与 isSelector 无关）；
        // 只有纯 selector 模式才继续要求 isSelector。
        val mainMode = mainGroupMode
        if (group != null && (buildSelector || validateGroup || mainMode == "failover" || mainMode == "urltest" || mainMode == "balancer")) {
            val list = group.id.let { RiftDatabase.proxyDao.getByGroup(it) }
            list.forEach {
                tagMap[it.id] = buildChain(it.id, it)
            }
            // 组模式（failover/urltest/balancer）：登记 "proxy" 组
            // tag 给 TrafficLooper 单独查、计入主流量、不归属单个
            // 节点。M6：此前 buildSelector（分组开了 selector 开
            // 关）时不登记，靠 selectMain 把选中成员的查询 tag 改
            // 成 "proxy"——组流量全记到选中节点头上，实际出口是
            // 核心挑的成员，用量全失真。纯 selector 模式流量确实
            // 只走选中成员，仍走 selectMain 那条路、不登记。
            if (mainMode != "selector") {
                groupTrafficTags.add(TAG_PROXY)
            }
            // -131 D2：当前分组是 failover 模式时，主代理（tag "proxy"）
            // 也是 failover 组（列表顺序即优先级），不是手动 selector。
            // 成员顺序必须用 userOrder（getByGroup 已按 userOrder 排），
            // 不能用 tagMap.values（HashMap，顺序不定）。-139：手动优先
            // 节点排第一（存的列表顺序不动），死了切备用、活了自动回来。
            // interval 3m 与 idle_timeout 30m 是核心默认值，不发；
            // tolerance 与 balancer 在 failover 下不发（发了是启动错误/告警）。
            if (mainMode == "failover") {
                val memberTags = list.mapNotNull { tagMap[it.id] }.toMutableList()
                DataStore.groupFailoverPreferred(group.id).let { preferredId ->
                    tagMap[preferredId]?.takeIf { memberTags.contains(it) }?.let { preferredTag ->
                        memberTags.remove(preferredTag)
                        memberTags.add(0, preferredTag)
                    }
                }
                outbounds?.add(0, Outbound_URLTestOptions().apply {
                    type = "urltest"
                    tag = TAG_PROXY
                    outbounds = memberTags
                    url = DataStore.connectionTestURL
                    mode = "failover"
                    interrupt_exist_connections = false
                })
            } else if (mainMode == "balancer") {
                // 第 6 批 D1：负载均衡模式，主代理也是 urltest 组，mode
                // balancer——连接在存活节点池里轮转（核心默认 pool 3，
                // 不发 balancer 块；tolerance 不发）。与 failover 不同：
                // 没有“优先节点”概念，不排首位、不追踪单个活节点。
                val memberTags = list.mapNotNull { tagMap[it.id] }.toMutableList()
                outbounds?.add(0, Outbound_URLTestOptions().apply {
                    type = "urltest"
                    tag = TAG_PROXY
                    outbounds = memberTags
                    url = DataStore.connectionTestURL
                    mode = "balancer"
                })
            } else if (mainMode == "urltest") {
                // -144：主代理 urltest（最快）模式与规则引用分组一致，发 urltest 组
                // （无 mode 即 fastest），不是 selector。之前这里落到 else 发
                // selector 是错的；isSelector 为 false 时更是直接走单节点直连。
                val memberTags = list.mapNotNull { tagMap[it.id] }.toMutableList()
                outbounds?.add(0, Outbound_URLTestOptions().apply {
                    type = "urltest"
                    tag = TAG_PROXY
                    outbounds = memberTags
                    url = DataStore.connectionTestURL
                })
            } else {
                outbounds?.add(0, Outbound_SelectorOptions().apply {
                    type = "selector"
                    tag = TAG_PROXY
                    default_ = tagMap[proxy.id]
                    outbounds = tagMap.values.toMutableList()
                })
            }
        } else {
            // S-C6：非 selector 模式也要把主链 tag 登记进 tagMap。
            // 否则下面组选择器的 default_ 回落（tagMap[proxy.id] 为空 →
            // memberTags[0]），且主节点作为组成员时会被重复 build 一次。
            tagMap[proxy.id] = buildChain(0, proxy)
            // final 已在 route 初始化时恒显式赋值（routeFinalTag，
            // 263 审核 H-B1）：单节点/链落地/分组落地是 WG/MASQUE
            // endpoint 都落到 TAG_PROXY，不靠第一个出站默认。
        }
        // build outbounds from route item
        extraProxies.forEach { (key, p) ->
            // -151：规则单独指的节点若已在主分组里建成（tagMap 已有），
            // 不能再 buildChain 一次——buildChain 会往共享 outbounds
            // 里再加一份，链式节点就会出现两个同 tag 的出站
            // （decode config: duplicate outbound/endpoint tag:
            // c-<id>-<id>），整个配置被拒、服务起不来。14 Pro 上复现，
            // 小米 15 因配置不同没触发。复用已建好的 tag 即可。
            tagMap[key] ?: buildChain(key, p).also { tagMap[key] = it }
        }
        // Batch 2 item 5: build one outbound per group referenced by a rule.
        // Members are built exactly like route-item profiles (guarded by tagMap
        // so a profile is never built twice). Batch 3 (2026-11-17): the outbound
        // type follows the group's outbound mode — "selector" (manual, default)
        // or "urltest" (core auto-picks the lowest-latency member). Manual mode
        // defaults to the group's designated primary when it is a member, else
        // the current main profile when it is a member, else the first member.
        // No per-group switch UI at runtime yet: switching a group selector at
        // runtime is a follow-up, the rule itself already tracks group membership.
        val groupSelectorTags = HashMap<Long, String>()
        rulesToApply.mapNotNull { outboundGroupId(it.outbound) }.toSet().forEach { groupId ->
            val ruleGroup = RiftDatabase.groupDao.getById(groupId) ?: return@forEach
            val memberTags = ArrayList<String>()
            RiftDatabase.proxyDao.getByGroup(groupId).forEach { member ->
                val tag = tagMap[member.id] ?: buildChain(member.id, member).also {
                    tagMap[member.id] = it
                }
                memberTags.add(tag)
            }
            if (memberTags.isEmpty()) return@forEach
            val selectorTag = selectorName("group-" + ruleGroup.displayName())
            groupSelectorTags[groupId] = selectorTag
            // 规则走分组时流量记在组 tag 上，同样要单独查（见
            // groupTrafficTags 注释）；直达成员的流量记成员 tag，不重叠。
            groupTrafficTags.add(selectorTag)
            if (DataStore.groupOutboundMode(groupId) == "urltest") {
                outbounds?.add(Outbound_URLTestOptions().apply {
                    type = "urltest"
                    tag = selectorTag
                    outbounds = memberTags
                    url = DataStore.connectionTestURL
                })
            } else if (DataStore.groupOutboundMode(groupId) == "failover") {
                // -131 D2：规则引用的分组是 failover 模式时，该组出站是
                // urltest failover 组（列表顺序即优先级，主活着用主、主死
                // 切备用、主恢复自动回切）。-139：手动优先节点排第一
                // （存的列表顺序不动）。interval 3m 与 idle_timeout
                // 30m 是核心默认值，不发；tolerance 与 balancer 不发。
                DataStore.groupFailoverPreferred(groupId).let { preferredId ->
                    tagMap[preferredId]?.takeIf { memberTags.contains(it) }?.let { preferredTag ->
                        memberTags.remove(preferredTag)
                        memberTags.add(0, preferredTag)
                    }
                }
                outbounds?.add(Outbound_URLTestOptions().apply {
                    type = "urltest"
                    tag = selectorTag
                    outbounds = memberTags
                    url = DataStore.connectionTestURL
                    mode = "failover"
                    interrupt_exist_connections = false
                })
            } else if (DataStore.groupOutboundMode(groupId) == "balancer") {
                // 第 6 批 D1：规则引用的分组是负载均衡模式时，该组出站是
                // urltest balancer 组（连接在存活节点池里轮转，核心默认
                // pool 3，不发 balancer 块；无优先节点概念）。
                outbounds?.add(Outbound_URLTestOptions().apply {
                    type = "urltest"
                    tag = selectorTag
                    outbounds = memberTags
                    url = DataStore.connectionTestURL
                    mode = "balancer"
                })
            } else {
                outbounds?.add(Outbound_SelectorOptions().apply {
                    type = "selector"
                    tag = selectorTag
                    default_ = tagMap[DataStore.groupPrimaryProfile(groupId)]
                        ?.takeIf { memberTags.contains(it) }
                        ?: tagMap[proxy.id]?.takeIf { memberTags.contains(it) }
                        ?: memberTags[0]
                    outbounds = memberTags
                })
            }
        }

        // C1（-113）：缺 .srs 而跳过的规则计数，循环结束汇总提示一次。
        var skippedRuleCount = 0
        // 236：失效规则名收集进函数作用域的 staleRuleNames（声明
        // 见 apply 块外），自定义规则与服务分流 family 规则同走
        // 这个循环，一并覆盖；警告在构建成功后统一写（函数尾）。
        // 分流容错（-140）：规则按是否需要解析分流。域名规则（geosite/域名）
        // 不需要 resolve，排在 resolve 之前，匹配到直接走，轮不到 resolve；
        // IP 规则（geoip/ip_cidr）需要解析出的 IP 才能判，排在 resolve 之后。
        // 这样主节点死时，分流域名规则不受 resolve（走主代理的 dns-remote）牵连。
        // 分类：rule.ip 非空，或 domains 里有 geoip: 条目，即为 IP 规则；
        // 其余（纯域名/geosite/端口/协议/应用）为域名规则。
        fun ruleNeedsResolve(rule: RuleEntity): Boolean {
            if (rule.ip.isNotBlank()) return true
            if (rule.domains.isNotBlank()) {
                return rule.domains.listByLineOrComma().any { it.startsWith("geoip:") }
            }
            return false
        }
        val domainRuleObjs = mutableListOf<Rule_DefaultOptions>()
        val ipRuleObjs = mutableListOf<Rule_DefaultOptions>()
        // apply user rules (service-map family rules last, see orderedRules)
        for (rule in orderedRules) {
            // C1：规则引用的 rule_set 对应 .srs 文件不存在时，整条规则跳过
            // 并记日志，DNS 镜像规则随之不建；否则核心启动即报
            // rule-set not found、整服务起不来。引用不存在 tag 的规则
            // 响亮失败这一刻意设计本身不动。
            // 审核 #13：存在但损坏的 .srs 同样按缺失降级——旧逻辑只查
            // isFile，坏文件照常进配置、核心启动砖且无从自愈；现在
            // 校验不过就跳过引用它的规则（其余规则与连接照常），
            // 去资源页手动更新即可重下修复（更新不再被版本早退挡）。
            val missingRuleSets = buildList {
                if (rule.domains.isNotBlank()) addAll(rule.domains.listByLineOrComma())
                if (rule.ip.isNotBlank()) addAll(rule.ip.listByLineOrComma())
            }.filter {
                it.startsWith("geosite:") ||
                    (it.startsWith("geoip:") && it != "geoip:private")
            }.map { ruleSetTag(it) }.distinct()
                .filter {
                    it.substringAfter("-", "").isBlank() ||
                        !RuleSetAssets.isValidSrsFile(File(ruleSetPath(it)))
                }
            if (missingRuleSets.isNotEmpty()) {
                Logs.w(
                    "Skipping rule '${rule.displayName()}': missing/damaged rule-set(s) " +
                        missingRuleSets.joinToString() +
                        "; update them from the routing-assets page"
                )
                skippedRuleCount++
                continue
            }
            if (rule.packages.isNotEmpty()) {
                PackageCache.awaitLoadSync()
            }
            val uidList = rule.packages.map {
                if (!isVPN) {
                    Logs.w(
                        RiftApp.application.getString(
                            R.string.route_need_vpn, rule.displayName()
                        )
                    )
                }
                PackageCache[it]?.takeIf { uid -> uid >= 1000 }
            }.toHashSet().filterNotNull()
            val ruleSets = mutableListOf<RuleSet>()

            val ruleObj = Rule_DefaultOptions().apply {
                // App rules: emit package_name, not just user_id. The
                // user_id (UID) path alone did not match LINE traffic on
                // device (app-only rule fell through to final, while the
                // same rule with a domain matched), so the Android-native
                // package_name item is the one that must carry the match.
                // Keep user_id too: when the core does resolve a process,
                // both items agree; when it does not, neither matches, so
                // keeping it costs nothing and preserves old behaviour.
                if (rule.packages.isNotEmpty()) {
                    PackageCache.awaitLoadSync()
                    package_name = rule.packages.toMutableList()
                    if (uidList.isNotEmpty()) {
                        user_id = uidList.toMutableList()
                    }
                }
                var domainList: List<String>? = null
                if (rule.domains.isNotBlank()) {
                    domainList = rule.domains.listByLineOrComma()
                    makeSingBoxRule(domainList, false)
                }
                if (rule.ip.isNotBlank()) {
                    makeSingBoxRule(rule.ip.listByLineOrComma(), true)
                }

                val rs = rule_set
                if (rs != null) generateRuleSet(rs, ruleSets)

                if (rule.port.isNotBlank()) {
                    port = mutableListOf<Int>()
                    port_range = mutableListOf<String>()
                    rule.port.listByLineOrComma().map {
                        if (it.contains(":")) {
                            port_range?.add(it)
                        } else {
                            it.toIntOrNull()?.apply { port?.add(this) }
                        }
                    }
                }
                if (rule.sourcePort.isNotBlank()) {
                    source_port = mutableListOf<Int>()
                    source_port_range = mutableListOf<String>()
                    rule.sourcePort.listByLineOrComma().map {
                        if (it.contains(":")) {
                            source_port_range?.add(it)
                        } else {
                            it.toIntOrNull()?.apply { source_port?.add(this) }
                        }
                    }
                }
                if (rule.network.isNotBlank()) {
                    network = mutableListOf(rule.network)
                }
                if (rule.source.isNotBlank()) {
                    source_ip_cidr = rule.source.listByLineOrComma().toMutableList()
                }
                if (rule.protocol.isNotBlank()) {
                    protocol = rule.protocol.listByLineOrComma().toMutableList()
                }

                fun makeDnsRuleObj(): DNSRule_DefaultOptions {
                    return DNSRule_DefaultOptions().apply {
                        if (rule.packages.isNotEmpty()) {
                            package_name = rule.packages.toMutableList()
                        }
                        if (uidList.isNotEmpty()) user_id = uidList.toMutableList()
                        domainList?.let { makeSingBoxRule(it) }
                    }
                }

                // Batch 2 item 5: a group rule resolves DNS like a proxy
                // rule (remote), it is not a bypass/block rule.
                val ruleGroupId = outboundGroupId(rule.outbound)
                when (rule.outbound) {
                    -1L -> {
                        userDNSRuleList += makeDnsRuleObj().apply { server = "dns-direct" }
                    }

                    0L -> {
                        if (useFakeDns) userDNSRuleList += makeDnsRuleObj().apply {
                            server = "dns-fake"
                            inbound = mutableListOf("tun-in")
                        }
                        userDNSRuleList += makeDnsRuleObj().apply {
                            server = "dns-remote"
                        }
                    }

                    -2L -> {
                        // 屏蔽规则不带 disable_cache：它在下面会被改写成
                        // action=reject，而 sing-box 1.15.0-alpha.17 起
                        // RejectActionOptions 用 DisallowUnknownFields 解码，
                        // reject 动作没有 disable_cache 字段，带了整份配置
                        // 解码失败（165 回归，dns.rules[N].disable_cache）。
                        // reject 本来也不查上游 DNS，无响应可缓存，去了无影响。
                        userDNSRuleList += makeDnsRuleObj().apply {
                            server = "dns-block"
                        }
                    }

                    else -> {
                        if (ruleGroupId != null) {
                            if (useFakeDns) userDNSRuleList += makeDnsRuleObj().apply {
                                server = "dns-fake"
                                inbound = mutableListOf("tun-in")
                            }
                            userDNSRuleList += makeDnsRuleObj().apply {
                                server = "dns-remote"
                            }
                        }
                    }
                }

                outbound = when (val outId = rule.outbound) {
                    0L -> TAG_PROXY
                    -1L -> TAG_BYPASS
                    -2L -> TAG_BLOCK
                    else -> if (outId == proxy.id) TAG_PROXY
                    else tagMap[outId]
                        ?: ruleGroupId?.let { groupSelectorTags[it] } ?: ""
                }

                _hack_custom_config = rule.config
            }

            if (!ruleObj.checkEmpty()) {
                // 236：出口失效判定与上面 outbound 的生成同源
                // （tagMap/groupSelectorTags 即本次实际建成的出站
                // 集合，失效 <=> outbound 生成为空）。以前只记日志
                // 静默跳过，流量落 final 用户无从知晓；现在收集
                // 规则名，循环后写状态卡警告行明示。失效只警告、
                // 不阻止连接，其余规则照常。
                if (ruleOutboundStale(
                        rule.outbound, proxy.id,
                        tagMap.keys, groupSelectorTags.keys,
                    ) || ruleObj.outbound.isNullOrBlank()
                ) {
                    Logs.w(
                        "Warning: " + rule.displayName() +
                            ": A non-existent outbound was specified."
                    )
                    staleRuleNames.add(rule.displayName())
                } else {
                    // block 改用新的写法
                    if (ruleObj.outbound == TAG_BLOCK) {
                        ruleObj.outbound = null
                        ruleObj.action = "reject"
                    }
                    if (ruleNeedsResolve(rule)) ipRuleObjs.add(ruleObj) else domainRuleObjs.add(ruleObj)
                    route?.rule_set?.addAll(ruleSets)
                }
            }
        }

        // DoT 策略（182）：853 在域名用户规则/服务分流之前处理，避免解析器
        // 域名或 IP 被国内直连等规则判直连、绕过 Rift 的 DNS 策略。默认强制
        // 走主节点代理；严格拦截开启时改 reject，并 supersede 强制代理。
        // 这里先于 domainRuleObjs 加入，后文再用 add(0) 把 53 劫持、sniff、
        // STUN 与 Clash Global/Direct 依次插到它前面，最终顺序为 Clash 模式
        // 在前、853 在后：Global 本就全代理，Direct 尊重用户全直连选择；
        // Rule 模式下才由本规则决定。链式映射入站规则已先加入，也在本规则
        // 之前，外部链成员的拨号仍走自己的 detour，不被 853 策略截走。
        // routeMode==2（应用直连模式）不生成，与 STUN 拦截一致；仅代理模式
        // 不排除——经 mixed 入站进核心的 853 同样适用。测速临时配置不加。
        // 只管进核心的 853；系统 Private DNS（uid 1051）路径未实测、可能
        // 不进 TUN，本规则不宣称能管住它（180 只有检测提示）。
        if (!forTest && DataStore.routeMode != 2 &&
            (DataStore.blockDot || DataStore.forceDotProxy)
        ) {
            // 188：局域网 DoT（路由器/本地解析器 :853）在核心绕过 LAN
            // 开启时先放行直连——私网地址经主节点代理拨号必失败、还把
            // 内网拓扑露给节点，规则尾部的 bypassLanInCore 排在 853
            // 之后救不回来。LAN 绕过关时不放行，尊重用户选择。
            if (DataStore.bypassLanInCore) {
                route?.rules?.add(Rule_DefaultOptions().apply {
                    port = mutableListOf(853)
                    ip_is_private = true
                    outbound = TAG_BYPASS
                })
            }
            route?.rules?.add(Rule_DefaultOptions().apply {
                port = mutableListOf(853)
                if (DataStore.blockDot) {
                    action = "reject"
                } else {
                    outbound = TAG_PROXY
                }
            })
        }

        // 分流容错（-140）：域名规则在前、resolve 在中、IP 规则在后。
        // resolve 只对没匹配到域名规则的连接做解析；分流域名规则先匹配走人，
        // 主节点死也不受牵连。geoip-cn 等 IP 规则仍靠 resolve 后的 IP 匹配。
        route?.rules?.addAll(domainRuleObjs)
        route?.rules?.add(Rule_DefaultOptions().apply {
            action = "resolve"
            strategy = genDomainStrategy(true)
        })
        route?.rules?.addAll(ipRuleObjs)

        // C1（-113）：缺 .srs 而跳过的规则只记日志，用户在界面上看不到，
        // 备份恢复后某分类会静默不生效。连接时汇总提示一次（测速/导出用
        // 的临时配置不提示）。buildConfig 跑在主线程协程里（BaseService
        // runOnMainDispatcher → proxy.init()），Toast 可直接发，与
        // generateRuleSet 里既有的缺文件 Toast 同一条路。
        if (skippedRuleCount > 0 && !forTest && !forExport) {
            try {
                Toast.makeText(
                    RiftApp.application,
                    RiftApp.application.getString(
                        R.string.route_skipped_rules_missing_srs, skippedRuleCount
                    ),
                    Toast.LENGTH_LONG
                ).show()
            } catch (_: Throwable) {
                // Toast 是尽力而为；上面的日志是记录。
            }
        }

        // 236 失效目标警告不在这里写：构建后半段仍可能抛错，写早了
        // 会把「这次没生效的构建」的清单当成真实连接状态。统一在
        // 函数尾、整份配置构建成功后重写（见 M2 注释）。

        // 对 rule_set tag 去重
        val routeObj = route
        if (routeObj?.rule_set != null) {
            routeObj.rule_set = routeObj.rule_set?.distinctBy { it.tag }?.toMutableList()
        }

        for (freedom in arrayOf(TAG_DIRECT, TAG_BYPASS)) outbounds?.add(Outbound().apply {
            tag = freedom
            type = "direct"
            // 1.15 的 detour 校验：detour 到一个“空”的 direct 出站会直接报错
            // （dns-direct 的 detour=direct 正撞上这一点）。给 direct/bypass 出站
            // 显式指定 network_strategy（绑定安卓默认物理网卡），使其不再是空出站，
            // detour 校验才能通过；domain_strategy 同理按 IPv6 模式设置。
            _hack_config_map["network_strategy"] = "default"
            if (ipv6Mode == IPv6Mode.DISABLE) {
                _hack_config_map["domain_strategy"] = "ipv4_only"
            } else if (ipv6Mode == IPv6Mode.ONLY) {
                _hack_config_map["domain_strategy"] = "ipv6_only"
            } else if (ipv6Mode == IPv6Mode.PREFER) {
                _hack_config_map["domain_strategy"] = "prefer_ipv6"
            }
        })

        // Bypass Lookup for the first profile
        bypassDNSBeans.forEach {
            var serverAddr = it.serverAddress

            if (it is ConfigBean) {
                var config = mutableMapOf<String, Any>()
                config = gson.fromJson(it.config, config.javaClass)
                config["server"]?.apply {
                    serverAddr = toString()
                }
            }

            if (!serverAddr.isIpAddress()) {
                domainListDNSDirectForce.add("full:${serverAddr}")
            }
        }

        remoteDns.forEach {
            var address = it
            if (address.contains("://")) {
                address = address.substringAfter("://")
            }
            "https://$address".toHttpUrlOrNull()?.apply {
                if (!host.isIpAddress()) {
                    domainListDNSDirectForce.add("full:$host")
                }
            }
        }

        // 1.14+ 没有 rcode 服务器了：原来 dns-block 服务器已删，屏蔽规则在下面转成 action=reject。
        dns?.servers?.add(DNSServerOptions().apply {
            type = "local"
            tag = "dns-local"
            detour = TAG_DIRECT
        })

        // C5：直连 DNS 被清空时不再抛错起挂服务，落回内置默认
        // （与 DataStore.directDns 默认值一致），并记日志。
        val directAddress = directDNS.firstOrNull() ?: run {
            Logs.w("No direct DNS configured, falling back to default")
            "https://223.5.5.5/dns-query"
        }
        dns?.servers?.add(
            buildDnsServer(
                address = directAddress,
                tag = "dns-direct",
                detour = TAG_DIRECT,
                domainResolver = "dns-local",
                domainStrategy = autoDnsDomainStrategy(SingBoxOptionsUtil.domainStrategy("dns-direct"))
            )
        )

        // C5：远程 DNS 被清空时同直连 DNS，落回内置默认（与
        // DataStore.remoteDns 默认值一致），不抛错起挂服务。
        val remoteAddress = remoteDns.firstOrNull() ?: run {
            Logs.w("No remote DNS configured, falling back to default")
            "https://dns.google/dns-query"
        }
        // Always use direct DNS for urlTest
        if (!forTest) dns?.servers?.add(
            buildDnsServer(
                address = remoteAddress,
                tag = "dns-remote",
                detour = TAG_PROXY,
                domainResolver = "dns-direct",
                domainStrategy = autoDnsDomainStrategy(SingBoxOptionsUtil.domainStrategy("dns-remote"), isProxied = true)
            )
        )

        // 按节点设 DNS 的服务器条目（见上面 nodeDnsServers）：未被任何
        // 出站引用的条目是惰性的，只占一个 tag，不影响 DNS 规则与 final。
        nodeDnsServers.values.forEach { dns?.servers?.add(it) }

        // 直连模式下 DNS 也走直连（dns-direct），否则 DNS 仍经代理
        // 解析，与“全部直连”不一致。
        dns!!.final_ = if (forTest || DataStore.routeMode == 2) "dns-direct" else "dns-remote"

        // WebRTC IPv6 泄漏兜底（2026-11-24）：AAAA 一律先走 fake-ip，再进用户 DNS 规则。
        // 否则国内域名 AAAA 先命中用户规则走 dns-direct 拿真 IPv6，直连出去就漏了。
        // 只在 FakeDNS 开 + IPv6 开时生成；IPv6 关时 AAAA 由文末 predefined 规则
        // 本地回空（184，见 force-bypass 后的插入处）。
        if (useFakeDns && ipv6Mode != IPv6Mode.DISABLE) {
            dns?.rules?.add(DNSRule_DefaultOptions().apply {
                inbound = mutableListOf("tun-in")
                server = "dns-fake"
                disable_cache = true
                query_type = mutableListOf("AAAA")
            })
        }

        // A4（2026-11-30）：HTTPS(65)/SVCB(64) 查询本地空响应。
        // Chrome 等浏览器每次打开网页都会对子域名发 HTTPS 查询，穿透远程 DoH
        // 才拿到空应答，白白多一次建连阻塞。sing-box 1.15 的 DNS 规则 predefined
        // 动作（option/rule_action.go 的 DNSRouteActionPredefined，dns/router.go
        // 的 RuleActionPredefined.Response）不配 answer 时直接回 NOERROR 空应答，
        // 不查上游，0ms。HTTPS 记录只是连接参数提示，空应答时浏览器回落到 A/AAAA，
        // 与 OwnBox 同款做法。不依赖 FakeDNS，不限 inbound；插在用户 DNS 规则之前，
        // 用户规则配了 HTTPS 也不再穿透。
        // 注意：predefined 动作没有 disable_cache 字段（只在 route 动作里），
        // 加了整份配置解码失败、服务起不来（-85 教训，2026-11-30）。
        dns?.rules?.add(DNSRule_DefaultOptions().apply {
            action = "predefined"
            query_type = mutableListOf("HTTPS", "SVCB")
        })

        // dns object user rules
        if (enableDnsRouting) {
            userDNSRuleList.forEach {
                if (it.server == "dns-block") {
                    // 1.14+ 无 dns-block 服务器，屏蔽改走 reject 动作。
                    it.server = null
                    it.action = "reject"
                }
                if (!it.checkEmpty()) dns?.rules?.add(it)
            }
        }

        if (forTest) {
            dns!!.rules = mutableListOf()
        } else {
            // 1.13 起嗅探改由路由规则动作实现（入站 sniff 字段已是 legacy，非空即报错）。
            // sniff 用 add(0) 插到最前：先嗅探出域名，后面的域名分流规则才能匹配。
            // resolve 默认生成（0.2.29 -26，分流修法第一步）：sing-box 的 geoip 规则是纯 IP
            // 匹配，域名必须先由 resolve 动作解析成 IP 才能判；以前只在 resolveDestination
            // 开关打开时才生成（默认关），geoip-cn 兜底是死代码，国内站漏到 final 走代理。
            // 现在无条件生成，开关删了。代价：每连接多一次 DNS 解析，解析失败时连接直接
            // 失败（不走 final）——显性失败比隐性漏网好。
            // -140：resolve 不再插最前，改在域名规则与 IP 规则之间生成（见上文组装处）；
            // 域名规则先匹配走人，轮不到 resolve，只有没匹配到域名规则的连接才解析。
            // 仪表板 Mode（175）：sing-box 的 SetMode 只接受模式列表里的值，
            // 模式列表由规则的 clash_mode 算出；Rift 的规则原来一条 clash_mode
            // 都不写，列表里只有默认 Rule，仪表板点 Global/Direct 都被静默拒绝。
            // 这里在用户规则之前加两条按模式分的规则（Direct 全走直连、Global
            // 全走代理），列表里就有了 Direct/Global/Rule。Script 是 Clash
            // 高级版才有的，sing-box 没有，不用管它。
            // 只有 outbound + clash_mode 的规则合法：DefaultRule.IsValid 用
            // DeepEqual 判任一字段非空即合法；单条 ClashModeItem 全量匹配对应
            // 模式（route/rule/rule_default.go、rule_item_clash_mode.go）。
            // 位置：用 add(0) 插在 STUN/sniff/DNS 劫持之前（代码顺序），最终
            // 落在它们之后、用户规则之前——DNS 劫持与 STUN 拦截不受模式影响；
            // Rule 模式下这两条因 clash_mode 不匹配而跳过，现有分流一点不变。
            route?.rules?.add(0, Rule_DefaultOptions().apply {
                outbound = TAG_DIRECT
                clash_mode = "Direct"
            })
            route?.rules?.add(0, Rule_DefaultOptions().apply {
                outbound = TAG_PROXY
                clash_mode = "Global"
            })
            // WebRTC STUN 拦截（2026-11-24）：UDP 3478/19302 一律 reject（drop，静默丢弃），
            // 防止浏览器/应用经 STUN 探测泄露真实 IP。插在用户规则之前：
            // 国内 STUN 服务器会命中 geoip-cn 直连规则，放用户规则之后就拦不住。
            // 只在代理模式下生成（直连模式 routeMode==2 不加，拦了也没意义）。
            // 注意：Rule_DefaultOptions 没有 method 字段（代码生成缺口），走 _hack_config_map 注入。
            if (DataStore.blockStun && DataStore.routeMode != 2) {
                route?.rules?.add(0, Rule_DefaultOptions().apply {
                    network = mutableListOf("udp")
                    port = mutableListOf(3478, 19302)
                    action = "reject"
                    _hack_config_map["method"] = "drop"
                })
            }
            if (needSniff) {
                route?.rules?.add(0, Rule_DefaultOptions().apply {
                    action = "sniff"
                    timeout = "100ms"
                    sniffer = mutableListOf("tls", "http", "quic")
                })
            }
            // built-in DNS rules
            route?.rules?.add(0, Rule_DefaultOptions().apply {
                protocol = mutableListOf("dns")
                action = "hijack-dns"
            })
            route?.rules?.add(0, Rule_DefaultOptions().apply {
                port = mutableListOf(53)
                action = "hijack-dns"
            })
            if (DataStore.bypassLanInCore) {
                route?.rules?.add(Rule_DefaultOptions().apply {
                    outbound = TAG_BYPASS
                    ip_is_private = true
                })
            }
            // block mcast（-100）：目的与来源组播段必须 logical/or——
            // 同一条 default 规则内多条件是 AND，源或目的单边命中组播段会漏过。
            route?.rules?.add(Rule_LogicalOptions().apply {
                mode = "or"
                rules = mutableListOf(
                    Rule_DefaultOptions().apply {
                        ip_cidr = mutableListOf("224.0.0.0/3", "ff00::/8")
                    },
                    Rule_DefaultOptions().apply {
                        source_ip_cidr = mutableListOf("224.0.0.0/3", "ff00::/8")
                    }
                )
                action = "reject"
            })
            // FakeDNS obj (sing-box 1.14: fakeip configured as a server in dns.servers)
            if (useFakeDns) {
                dns?.servers?.add(DNSServerOptions().apply {
                    type = "fakeip"
                    tag = "dns-fake"
                    inet4_range = "198.18.0.0/15"
                    if (ipv6Mode != IPv6Mode.DISABLE) {
                        inet6_range = "fc00::/18"
                    }
                })
                dns?.rules?.add(DNSRule_DefaultOptions().apply {
                    inbound = mutableListOf("tun-in")
                    server = "dns-fake"
                    disable_cache = true
                    query_type = when (ipv6Mode) {
                        IPv6Mode.DISABLE -> mutableListOf("A")
                        IPv6Mode.ONLY -> mutableListOf("AAAA")
                        else -> mutableListOf("A", "AAAA")
                    }
                })
            }
            // S-C5（2026-11-07 已按 sing-box 1.15.0-alpha.13 源码核实，保留）：
            // "outbound": ["any"] 只匹配 metadata.Outbound 非空的查询
            // （route/rule/rule_item_outbound.go：matchAny ⟺ Outbound != ""）。
            // 客户端经入站劫持的 DNS 查询（dns/router.go prepareExchange）
            // 从不设 Outbound，故这条规则不会盖掉下面的用户 DNS 规则；
            // 只有出站拨号解析自身域名时（各出站 DialContext 前置
            // metadata.Outbound = 本出站 tag，如 protocol/direct 与
            // protocol/shadowsocks 的 outbound.go），查询才命中本规则、
            // 强制走 dns-direct，避免经 dns-remote→proxy 绕回自身成环。
            // 该字段在 1.12 已废弃（仅记一条 deprecation 日志，不报错；
            // option/rule_dns.go 仍保留本字段），迁移指南建议的新做法
            // domain_resolver 本配置也已设置（route.default_domain_resolver
            // = dns-direct，三件套第 3 项）；本规则是其兜底，不得删。
            // 注意顺序：它插在 index 0，但随后 force-bypass 规则又插到它
            // 前面，两条都指向 dns-direct，顺序互不影响。
            dns?.rules?.add(0, DNSRule_DefaultOptions().apply {
                outbound = mutableListOf("any")
                server = "dns-direct"
            })
            // force bypass (always top DNS rule)
            if (domainListDNSDirectForce.isNotEmpty()) {
                dns?.rules?.add(0, DNSRule_DefaultOptions().apply {
                    makeSingBoxRule(domainListDNSDirectForce.toHashSet().toList())
                    server = "dns-direct"
                })
            }
            // AAAA 空应答（184，系统流量审计第 5 项闭环）：IPv6 关时 AAAA
            // 一律本地回空，不进任何上游。此前注释称 ipv4_only 已在客户端层
            // 回空——不成立：核心的策略拦截（dns/client.go beginExchange）
            // 只认顶层 dns.strategy / DNS 规则动作 strategy，Rift 两处都
            // 没写；各处 domain_strategy 只是拨号解析（解析服务器自己的
            // 域名），不拦截客户端查询。结果直连域名、未命中域名、
            // FakeDNS 关、非 tun-in 入站的 AAAA 一直拿真实 IPv6，而 TUN
            // 无 v6 地址与路由，底层网络有 v6 就绕过隧道直连。
            // predefined 字段集同上方 HTTPS/SVCB 规则：只有 action +
            // query_type，带 disable_cache/server 会被 alpha.17 严格解码
            // 拒掉（-85/165 教训）。不写 inbound，tun-in 与 mixed 都覆盖；
            // FakeDNS 开/关共用一条；ENABLE/PREFER/ONLY 不生成，现有
            // AAAA fake-ip 路径原样不动。插在 force-bypass 之后再 add(0)，
            // 保证最终排 dns.rules 第一，压过 force-bypass 与用户直连规则。
            if (ipv6Mode == IPv6Mode.DISABLE) {
                dns?.rules?.add(0, DNSRule_DefaultOptions().apply {
                    action = "predefined"
                    query_type = mutableListOf("AAAA")
                })
            }
        }

        _hack_custom_config = globalCustomConfigOverride
            ?: if (!forTest) DataStore.globalCustomConfig else null
    }.let {
        val configMap = it.asMap().toMutableMap()
        Util.mergeJSON(configMap, proxy.requireBean().customConfigJson)
        ConfigBuildResult(
            gson.toJson(configMap),
            externalIndexMap,
            proxy.id,
            trafficMap,
            tagMap,
            // M6：只有纯 selector 模式才让 TrafficLooper 走
            // selectMain（组 tag 流量记选中成员）；组模式下
            // selectorGroupId 给 -1，成员项不 ignore、组 tag 走
            // groupTrafficTags 单独记组，不全记选中节点。
            if (buildSelector && mainGroupMode == "selector") group.id else -1L,
            groupTrafficTags
        )
    }

    // 236 失效目标警告：不复用 lastServiceError——那条连上即清、
    // 只在未连接时显示，失效规则是「已连接但部分规则没生效」，
    // 塞进错误行会误导成连接失败。另走 lastRouteWarning 持久化，
    // 首页状态卡警告行常驻（连接中也显示），点按可清；每次真实
    // 构建成功后按实际失效清单重写（修好后重连自动消失）。
    // 测速/导出/订阅校验的临时配置不写，免得覆盖真实连接的
    // 警告状态。routeMode 非规则模式时 rulesToApply 为空、清单
    // 为空，警告随之清掉——规则本就不参与，不该继续喊。
    // M2 构建抛错路径：写在整份配置构建成功之后，构建中途抛错
    // （前置不存在/成环等）根本走不到这里，旧警告原样保留——
    // 失败时这批规则没有生效、失效与否没被重新验证，旧警告
    // 可能仍然为真，清掉等于静默藏起已知问题；失败本身另有
    // lastServiceError 明示，下次构建成功再按新清单重写。
    // 自定义配置（TYPE_CONFIG）是例外：规则确定不参与，早退
    // 处必清（见函数头）。
    if (!forTest && !forExport) {
        // 中7：本次构建的 profileTagMap 落盘给 UI 进程反查
        // selector 命名 tag（见 DataStore.profileTagMap）。
        // 与警告同口径：构建成功才写、临时构建不写；构建抛错
        // 走不到这里，旧表保留——旧核心若还在跑，旧表正是
        // 它那份。
        DataStore.profileTagMap = result.profileTagMap
        DataStore.lastRouteWarning = if (staleRuleNames.isEmpty()) "" else
            light.rift.bg.ServiceErrorText.forDisplay(
                RiftApp.application.getString(
                    R.string.route_stale_rules_warning,
                    staleRuleNames.size,
                    staleRuleNamesLabel(staleRuleNames),
                )
            )
    }
    return result
}
