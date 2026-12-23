package light.rift.ui

import android.net.NetworkCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import light.rift.IPv6Mode
import light.rift.Key
import light.rift.R
import light.rift.RiftApp
import light.rift.database.DataStore
import light.rift.database.RiftDatabase
import light.rift.fmt.TAG_BYPASS
import light.rift.fmt.TAG_DIRECT
import light.rift.fmt.TAG_PROXY
import light.rift.ktx.Logs
import light.rift.ktx.app
import light.rift.ktx.readableMessage
import org.json.JSONObject
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/**
 * 泄露检测共用探针（统一泄露页用）：
 * 每项只返回结构化结果（状态 + 详情 + 修复提示），文案由调用方拼——
 * 详情是 verdict 在首行、证据行在下的多行文本（-158 全量移植：网络页
 * DNS/WebRTC/出口自检三张卡的详情行原样搬进来，诊断页完整度优先）。
 * 探针本身不写说明段落。
 *
 * 隧道流量走本地 mixed 入站 SOCKS5（EgressIp / StunProbe 同一条路），
 * VPN 与仅代理模式都能测：App 自身流量不进 TUN，WebView 或裸 Socket
 * 测不到隧道行为，所以一律不走那两条路。
 *
 * Torrent 与浏览器指纹不在本页：前者要另起一套 DHT 探针，后者要 WebView
 * （进不了隧道，测了也是直连结果），都要大块新工作，不硬塞。
 */
object LeakChecks {

    enum class Status { PASS, FAIL, WARN, UNKNOWN }

    /** 一项检测结果：状态 + 详情 + 修复提示；hint 只在未通过/需注意时给，点名要改的设置。
     * detail 首行是 verdict，后面是证据行；ip 只给出口 IP 项（点 IP 测速用）。
     * egress 是出口 IP 项的结构化字段（统一页 hero 行用：国旗 + 大 IP + 地区/
     * 运营商/模式/来源耗时各一行）；其余项为 null。
     * summary 是可折叠项的收起态摘要（288 WebRTC 三行：STUN 拦截/出口 IP/
     * 经由节点，结构化拼好不靠拆 detail 行、抗 i18n）；非 null 时页里默认
     * 只显 summary、点展开显 detail 全文。无摘要可拆的早期返回（未连接/
     * 无响应）summary 为 null，直接显 detail 全文、无展开按钮。 */
    data class Item(
        val status: Status,
        val detail: String,
        val hint: String?,
        val ip: String? = null,
        val egress: EgressInfo? = null,
        val summary: String? = null,
    )

    /** 出口 IP 项的结构化字段。modeLine 在未连时是“直连（VPN 未开启）”
     *（旧出口自检卡同一做法）；sourceLine 无来源/耗时时为 null。 */
    data class EgressInfo(
        val countryCode: String,
        val ipVersion: String,
        val place: String,
        val isp: String,
        val modeLine: String,
        val sourceLine: String?,
    )

    // DnsSelfCheck 报警前要拿同一域名核路由出口，故不 private。
    const val DNS_HOST = "www.google.com"

    // Fake-IP 网段：A 记录 198.18.0.0/15（VpnService 的 FAKEDNS_VLAN4_CLIENT），
    // AAAA 记录 fc00::/18（ConfigBuilder 的 dns-fake inet6_range）。
    private fun isFakeIpv4(ip: String) =
        ip.startsWith("198.18.") || ip.startsWith("198.19.")

    /** fc00::/18：首字节 0xFC，次字节高两位为 0。按原始字节判，不依赖文本形式。 */
    private fun isFakeIpv6(addr: Inet6Address): Boolean {
        val b = addr.address
        return b.size == 16 && b[0] == 0xFC.toByte() && (b[1].toInt() and 0xC0) == 0
    }

    /** DNS 泄露检测的探针部分（原 NetworkFragment.checkDnsLeak 的计算逻辑，
     * 不含文案）：系统解析 + Fake-IP 判定。Blocking：放后台线程调。 */
    data class DnsOutcome(
        val resolvedIp: String?,
        val resolveError: String?,
        val isFakeIp: Boolean,
        val fakeDnsOn: Boolean,
        val connected: Boolean,
        // IPv6 ONLY 模式下解析没拿到任何 IPv6 地址：判不了，UNKNOWN，
        // 不能拿 IPv4 真实地址硬判 FAIL（191 审计 A⑤ 顺带项）。
        val noIpv6Result: Boolean = false,
    )

    fun checkDns(): DnsOutcome {
        val connected = DataStore.serviceState.connected
        val fakeDnsOn = DataStore.enableFakeDns
        // 按 IPv6 模式取探针地址：ONLY 时 FakeDNS 只对 AAAA 发 fc00::/18、
        // A 走真实解析，优先取 IPv4 必误报（188 修）；其余模式 A 有
        // 198.18.x.x fake-ip，优先 IPv4。判定同理按模式认对应 fake 段。
        val ipv6Only = DataStore.ipv6Mode == IPv6Mode.ONLY
        var resolvedIp: String? = null
        var isFakeIp = false
        var resolveError: String? = null
        var noIpv6Result = false
        try {
            val addresses = InetAddress.getAllByName(DNS_HOST)
            val picked = if (ipv6Only) {
                // ONLY 时 A 记录本就走真实解析，拿 IPv4 判 FAIL 是误报；
                // 无 IPv6 结果就如实记下，dnsItem 判 UNKNOWN。
                addresses.firstOrNull { it is Inet6Address }
                    .also { if (it == null) noIpv6Result = true }
            } else {
                addresses.firstOrNull { it is Inet4Address }
                    ?: addresses.firstOrNull()
            }
            resolvedIp = picked?.hostAddress
            isFakeIp = when (picked) {
                is Inet6Address -> isFakeIpv6(picked)
                is Inet4Address -> isFakeIpv4(picked.hostAddress ?: "")
                else -> false
            }
        } catch (e: Exception) {
            resolveError = e.readableMessage
        }
        return DnsOutcome(
            resolvedIp, resolveError, isFakeIp, fakeDnsOn, connected, noIpv6Result
        )
    }

    /**
     * 统一页 DNS 项（带路由核查）：探针判 FAIL 时先 routeMatch 核
     * 探针域名出口——服务分流/用户规则把 Google 判直连是合法配置，
     * 直连规则的 DNS 镜像走 dns-direct，探针拿真实 IP 是预期结果，
     * 不报 FAIL（与 DnsSelfCheck 报警前核查同一判定，审核 #14）。
     * 核不出来按原 FAIL 显示，不因核查失败吞掉真异常。
     */
    suspend fun dnsItemChecked(activity: MainActivity): Item {
        val outcome = withContext(Dispatchers.IO) { checkDns() }
        val item = dnsItem(outcome)
        if (item.status != Status.FAIL) return item
        return if (fetchDnsHostRoutedDirect(activity)) {
            Item(
                Status.WARN,
                app.getString(R.string.dns_leak_routed_direct, DNS_HOST, outcome.resolvedIp),
                null
            )
        } else {
            item
        }
    }

    /** routeMatch 核探针域名是否判直连（fetchStunOutbound 同一条路）。 */
    private suspend fun fetchDnsHostRoutedDirect(activity: MainActivity): Boolean {
        if (!DataStore.serviceState.connected) return false
        val jsonStr = withTimeoutOrNull(STUN_ROUTE_TIMEOUT_MS) {
            withContext(Dispatchers.IO) {
                runCatching { activity.routeMatch(DNS_HOST, 443) }.getOrNull()
            }
        } ?: return false
        val tag = runCatching {
            JSONObject(jsonStr).optString("outbound")
        }.getOrNull()
        return tag == TAG_DIRECT || tag == TAG_BYPASS
    }

    /** 统一页的 DNS 项：按 DnsOutcome 判状态。 */
    fun dnsItem(outcome: DnsOutcome): Item {
        val hintFakeDns = app.getString(R.string.leak_hint_fakedns)
        return when {
            !outcome.connected -> Item(
                Status.WARN,
                app.getString(R.string.dns_leak_conclusion_direct),
                app.getString(R.string.leak_hint_connect)
            )
            !outcome.fakeDnsOn -> Item(
                Status.WARN,
                app.getString(R.string.dns_leak_conclusion_no_fakedns),
                hintFakeDns
            )
            outcome.noIpv6Result -> Item(
                Status.UNKNOWN,
                app.getString(R.string.dns_leak_no_ipv6_result, DNS_HOST),
                app.getString(R.string.leak_hint_network)
            )
            outcome.resolvedIp == null -> Item(
                Status.UNKNOWN,
                app.getString(
                    R.string.dns_leak_resolve_failed,
                    DNS_HOST,
                    outcome.resolveError ?: app.getString(R.string.egress_check_unknown)
                ),
                app.getString(R.string.leak_hint_network)
            )
            outcome.isFakeIp -> Item(
                Status.PASS,
                app.getString(
                    R.string.dns_leak_resolved,
                    DNS_HOST, outcome.resolvedIp,
                    app.getString(R.string.dns_leak_fake_ip_on)
                ),
                null
            )
            else -> Item(
                Status.FAIL,
                app.getString(
                    R.string.dns_leak_resolved,
                    DNS_HOST, outcome.resolvedIp,
                    app.getString(R.string.dns_leak_fake_ip_off)
                ),
                hintFakeDns
            )
        }
    }

    /** WebRTC 探针（-84 的 StunProbe.probeAll）：未连接时不发探针，无隧道可对照。 */
    suspend fun probeWebrtc(): List<StunProbe.ServerResult> =
        if (DataStore.serviceState.connected) StunProbe.probeAll() else emptyList()

    /** 统一页的 WebRTC 项：STUN 公网候选对照出口 IP。
     * detail 首行是 verdict，后面是证据行——照网络页旧卡原样搬（-158 全量移植）：
     * STUN 拦截状态、出口 IP、NAT 类型/映射/过滤（+ 那行“出口节点侧 NAT”说明）、
     * 经由节点、Google/小米 STUN 各自的结果行；两路都没回候选时再加“区分不了这两者”那句。
     * NAT 与经由节点由调用方并行取好再传（outboundName 是显示名，nat 是 StunNATTest 结果）。
     * 仅代理模式那句“拦截只在 VPN 生效”不搬——hint 里已有（泄漏时提示切 VPN 模式）。 */
    fun webrtcItem(
        results: List<StunProbe.ServerResult>,
        egressIp: String?,
        outboundName: String?,
        nat: NatTestResult?,
    ): Item {
        if (!DataStore.serviceState.connected) {
            return Item(
                Status.WARN,
                app.getString(R.string.webrtc_leak_conclusion_direct),
                app.getString(R.string.leak_hint_connect)
            )
        }
        // 两路都没拿到 relay（mixed 入站没起来）= 探针本身没跑通，判无响应，
        // 不拿空结果硬编结论。
        if (results.none { it.relayOk }) {
            return Item(
                Status.UNKNOWN,
                app.getString(R.string.webrtc_leak_no_response),
                app.getString(R.string.leak_hint_network)
            )
        }
        // 两个 STUN 服务器各一组：Google（国外 IP，走节点）与小米（国内 IP，走直连），
        // 显示顺序固定，不依赖回传顺序。
        val srflxByServer = results.filter { it.srflxIp != null }
            .groupBy({ it.server }, { it.srflxIp!! })
        val srflx = srflxByServer.values.flatten().distinct()
        val (status, verdict, hint) = when {
            srflx.isEmpty() -> if (DataStore.blockStun) {
                // 无公网候选：拦截开着是预期结果。
                Triple(Status.PASS, app.getString(R.string.leak_webrtc_blocked), null)
            } else {
                // 没开拦截也可能是无响应，报注意不断言。
                Triple(
                    Status.WARN,
                    app.getString(R.string.leak_webrtc_no_srflx),
                    app.getString(R.string.leak_hint_stun)
                )
            }
            egressIp == null -> Triple(
                Status.UNKNOWN,
                app.getString(R.string.webrtc_leak_conclusion_unknown),
                app.getString(R.string.leak_hint_network)
            )
            srflx.firstOrNull { it != egressIp } != null -> {
                val leaking = srflx.first { it != egressIp }
                // STUN 拦截只在 VPN 模式生效（SettingsPreferenceFragment 的开关
                // 在仅代理模式下直接禁用）：仅代理模式下提示切模式，别让人白开开关。
                val h = if (DataStore.serviceMode != Key.MODE_VPN) {
                    app.getString(R.string.leak_hint_stun_vpn)
                } else {
                    app.getString(R.string.leak_hint_stun)
                }
                Triple(Status.FAIL, app.getString(R.string.leak_webrtc_leak, leaking), h)
            }
            else -> Triple(Status.PASS, app.getString(R.string.leak_webrtc_safe), null)
        }
        // 摘要三行先结构化拼好（288 默认收起只显这三行）：与 detail 里
        // 同名行共用同一份值，两边文案不可能对不上。出口 IP 没取到时
        // 摘要仍占一行明示未提供（detail 照旧省略该行，verdict 已说明）。
        val blockLine = app.getString(
            if (DataStore.blockStun) R.string.webrtc_leak_block_on
            else R.string.webrtc_leak_block_off
        )
        val egressLine = app.getString(
            R.string.dns_leak_egress,
            egressIp ?: app.getString(R.string.egress_check_unknown)
        )
        val viaLine = if (outboundName != null) {
            app.getString(R.string.webrtc_leak_via_node, outboundName)
        } else {
            app.getString(R.string.webrtc_leak_via_unknown)
        }
        val lines = mutableListOf(verdict)
        lines += blockLine
        if (egressIp != null) {
            lines += egressLine
        }
        lines += natTypeLine(nat)
        lines += app.getString(R.string.webrtc_leak_nat_note)
        lines += viaLine
        for (server in listOf("google", "miwifi")) {
            val ips = srflxByServer[server].orEmpty()
            if (ips.isEmpty()) {
                lines += app.getString(R.string.webrtc_leak_server_none, serverName(server))
            } else {
                ips.forEach {
                    lines += app.getString(
                        R.string.webrtc_leak_server_srflx, serverName(server), it
                    )
                }
            }
        }
        if (srflx.isEmpty()) {
            // 两路都没回候选：拦截生效还是网络不通，这里区分不了——原话照搬。
            lines += app.getString(R.string.webrtc_leak_conclusion_safe_no_srflx)
        }
        return Item(
            status, lines.joinToString("\n"), hint,
            summary = listOf(blockLine, egressLine, viaLine).joinToString("\n")
        )
    }

    // A12：NAT 检测服务器与 StunActivity 默认值、sing-box 默认一致。
    private const val STUN_NAT_SERVER = "stun.voipgate.com:3478"
    private const val STUN_NAT_HOST = "stun.voipgate.com"
    private const val STUN_NAT_PORT = 3478
    // 每路超时：NAT 检测要跑多次 STUN 交换（RFC 5780），比 probeAll
    // 单路 4 秒宽松；routeMatch 内部解析最多 8 秒，12 秒兜底。
    private const val STUN_NAT_TIMEOUT_MS = 15_000L
    private const val STUN_ROUTE_TIMEOUT_MS = 12_000L

    /** Go StunNATTest 的 JSON 解析结果；null = 无响应/超时/解析失败。
     * 字段名按 libcore/network_quality.go 的 stunNATResult struct tag
     * （snake_case）；nat_mapping/nat_filtering 是紧凑 token
     * （EndpointIndependent / AddressDependent /
     * AddressAndPortDependent / Unknown），展示时再翻成带空格的词。 */
    data class NatTestResult(
        val natType: String,
        val natMapping: String,
        val natFiltering: String,
        val natTypeSupported: Boolean,
    )

    // A12：调 MainActivity.stunNATTest（A7 加 Binder 转发 + MainActivity
    // 转发，Go 侧 StunNATTest 已在 libcore/network_quality.go）。
    // 同步 Binder 调用放 Dispatchers.IO；Go 侧 Context 没设总超时，
    // 这里 withTimeoutOrNull 兜底 15 秒，不让检测无限等。
    // 注意超时只取消等待，不中断已发出的 Binder 调用（线程会等调用返回），
    // 界面侧不再等它。失败只返回 null，由调用方按“未测出”显示。
    suspend fun fetchNatType(activity: MainActivity): NatTestResult? {
        val jsonStr = withTimeoutOrNull(STUN_NAT_TIMEOUT_MS) {
            withContext(Dispatchers.IO) {
                runCatching { activity.stunNATTest(STUN_NAT_SERVER) }.getOrNull()
            }
        } ?: return null
        return runCatching {
            val json = JSONObject(jsonStr)
            NatTestResult(
                natType = json.optString("nat_type"),
                natMapping = json.optString("nat_mapping"),
                natFiltering = json.optString("nat_filtering"),
                natTypeSupported = json.optBoolean("nat_type_supported"),
            )
        }.getOrNull()
    }

    // A12：routeMatch 问 stun.voipgate.com:3478 实际走哪个出口。
    // 注意两点局限（文案不夸大）：① routeMatch 是离线规则复算，不是抓包
    // 实证；② 它目前写死 TCP（libcore/box.go 的 RouteMatch 里
    // Network: N.NetworkTCP），而 STUN 是 UDP——带 network 条件
    // （如仅 UDP 走某出口）的规则下，结论可能与真实 UDP 流量不一致。
    // 未连接时不取（没有隧道可对照），返回 null。
    suspend fun fetchStunOutbound(activity: MainActivity): String? {
        if (!DataStore.serviceState.connected) return null
        val jsonStr = withTimeoutOrNull(STUN_ROUTE_TIMEOUT_MS) {
            withContext(Dispatchers.IO) {
                runCatching { activity.routeMatch(STUN_NAT_HOST, STUN_NAT_PORT) }.getOrNull()
            }
        } ?: return null
        val tag = runCatching {
            JSONObject(jsonStr).optString("outbound").ifBlank { null }
        }.getOrNull() ?: return null
        return outboundTagDisplayName(tag)
    }

    /** NAT 类型行。Go 的 nat_type 是经典名（Full Cone NAT 等），表外组合
     * 为空；nat_mapping/nat_filtering 是紧凑 token。 */
    private fun natTypeLine(nat: NatTestResult?): String {
        if (nat == null) return app.getString(R.string.webrtc_leak_nat_none)
        if (!nat.natTypeSupported) return app.getString(R.string.webrtc_leak_nat_unsupported)
        val mapping = natTokenText(nat.natMapping)
        val filtering = natTokenText(nat.natFiltering)
        return if (nat.natType.isNotBlank()) {
            app.getString(R.string.webrtc_leak_nat_type, nat.natType, mapping, filtering)
        } else {
            app.getString(R.string.webrtc_leak_nat_undefined, mapping, filtering)
        }
    }

    /** Go 的紧凑 token 翻成展示词；未知 token 一律按未知显示，不硬编。 */
    private fun natTokenText(token: String): String = app.getString(
        when (token) {
            "EndpointIndependent" -> R.string.nat_token_endpoint_independent
            "AddressDependent" -> R.string.nat_token_address_dependent
            "AddressAndPortDependent" -> R.string.nat_token_address_port_dependent
            else -> R.string.nat_token_unknown
        }
    )

    /** routeMatch 给的出口 tag 反查节点名。tag 是运行时状态（selector 已按
     * 当前选中解过一层），绝不能拿 DataStore.selectedProxy 直接当答案——
     * Clash API 切节点、链式节点、分流规则都会让配置值与实测不一致。
     * 反查走构建时落盘的 profileTagMap（中7：:bg 构建成功后整表
     * 写 DataStore，UI 进程读同一份；tag 的生成规则见 ConfigBuilder
     * .buildChain）：selector 命名 tag（显示名/重名 -1 后缀）先反查
     * 实体 id、显示干净的节点/链名，反查不到再走 g-/c- 正则兜底；
     * "proxy" 是主出站（buildConfig 时登记的就是当前主节点）；
     * 查不到时直接显示 tag 本身；"direct"/"bypass" 都是直连出站。 */
    private fun outboundTagDisplayName(tag: String): String {
        if (tag == TAG_DIRECT || tag == TAG_BYPASS) {
            return app.getString(R.string.webrtc_leak_via_direct)
        }
        // c-/g- 解析与 failover 成员判定共用 groupMemberTagProfileId
        // （取实体 id，不取链的落地成员 id），防两处口径漂移；
        // selector 命名 tag 靠 profileTagMap 反查（中7）。
        val id: Long? = if (tag == TAG_PROXY) {
            DataStore.selectedProxy
        } else {
            groupMemberTagProfileId(tag, DataStore.profileTagMap)
        }
        val name = id?.let {
            runCatching { RiftDatabase.proxyDao.getById(it)?.displayName() }.getOrNull()
        }
        return name?.ifBlank { null } ?: tag
    }

    private fun serverName(key: String): String = app.getString(
        when (key) {
            "miwifi" -> R.string.webrtc_leak_server_miwifi
            else -> R.string.webrtc_leak_server_google
        }
    )

    /**
     * 底层网络（非 VPN 网络）有没有本地 IPv6 出口：任一带 INTERNET
     * 能力的非 VPN 网络挂着全球单播 IPv6 地址（排除链路本地
     * fe80::/10、ULA fc00::/7——含 Fake-IP 的 fc00::/18——与回环）。
     * 返回 null = 核不出来（读不到网络列表/LinkProperties，或根本
     * 没有底层网络在册）。只读系统状态，不发任何探针流量。
     * 用途：AAAA 拿到真实地址只证明解析没被回空/fake，不证明
     * IPv6 流量真能绕过隧道直连——底层网络没有 IPv6 地址时，
     * 应用就算拿到真实 AAAA 也无路可走，判 FAIL 是误报（201）。
     */
    private fun hasLocalIpv6Egress(): Boolean? {
        return try {
            val connectivity = RiftApp.connectivity
            var sawUnderlying = false
            for (network in connectivity.allNetworks) {
                val caps = connectivity.getNetworkCapabilities(network) ?: continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                    continue
                }
                val linkProperties =
                    connectivity.getLinkProperties(network) ?: continue
                sawUnderlying = true
                val hasGlobalIpv6 = linkProperties.linkAddresses.any { linkAddress ->
                    val addr = linkAddress.address
                    addr is Inet6Address &&
                        !addr.isLinkLocalAddress &&
                        !addr.isLoopbackAddress &&
                        // ULA fc00::/7 不是公网出口（Fake-IP 段也在里面）。
                        (addr.address[0].toInt() and 0xFE) != 0xFC
                }
                if (hasGlobalIpv6) return true
            }
            if (sawUnderlying) false else null
        } catch (e: Exception) {
            Logs.w(e)
            null
        }
    }

    /** IPv6 泄露检测：AAAA 解析 + 配置门控。
     * ConfigBuilder 的门控：IPv6 关 → dns.rules 首条 predefined 规则
     * 把 AAAA 本地回空（184；此前误以为 domain_strategy ipv4_only 会
     * 回空，实际那只是拨号解析，AAAA 一直拿真实地址）；FakeDNS 开 +
     * IPv6 开 → AAAA 先走 fake-ip（fc00::/18）。Blocking：放后台线程调。
     *
     * 真实 AAAA 的判定依据（201 误报修正，与已修 DNS 卡同一口径：
     * 合法直连/判不了不硬判 FAIL）：
     * - 仅代理模式：没有 TUN 接管系统流量，系统 DNS 本来就直连，
     *   真实 AAAA 是设计结果（DnsSelfCheck 同理跳过）→ WARN。
     *   此前 IPv6 禁用分支排在模式判断之前，仅代理 + 禁用必 FAIL。
     * - VPN + IPv6 禁用 + 底层网络无本地 IPv6 出口：回空规则虽被
     *   绕过（或缓存残留），IPv6 流量在此网络无路直连 → WARN，
     *   详情里写明无本地 IPv6。
     * - VPN + IPv6 禁用 + 有本地 IPv6 出口（或核不出来）：查询没进
     *   隧道 DNS 且真能直连（典型 Private DNS 绕过）→ FAIL。
     *   核不出来按原 FAIL 显示，不因核查失败吞掉真异常（与
     *   dnsItemChecked 的 routeMatch 核查同一口径）。
     * - VPN + IPv6 开：真实 AAAA 本身不证明泄露（远程 DNS 经节点
     *   解析也会给真实地址）→ WARN；FakeDNS 已开还拿真实地址，
     *   提示查 Private DNS 而不是让人去开已开的开关。 */
    fun ipv6Item(): Item {
        if (!DataStore.serviceState.connected) {
            return Item(
                Status.WARN,
                app.getString(R.string.webrtc_leak_conclusion_direct),
                app.getString(R.string.leak_hint_connect)
            )
        }
        val v6addrs: List<Inet6Address> = try {
            InetAddress.getAllByName(DNS_HOST).filterIsInstance<Inet6Address>()
        } catch (e: Exception) {
            return Item(
                Status.UNKNOWN,
                app.getString(R.string.leak_ipv6_failed, e.readableMessage),
                app.getString(R.string.leak_hint_network)
            )
        }
        val real = v6addrs.filterNot(::isFakeIpv6)
        if (real.isEmpty()) {
            // 无 AAAA（IPv6 关时 predefined 规则回空），或全是 Fake-IP。
            val fake = v6addrs.filter(::isFakeIpv6)
            return if (fake.isEmpty()) {
                Item(Status.PASS, app.getString(R.string.leak_ipv6_no_aaaa), null)
            } else {
                Item(
                    Status.PASS,
                    app.getString(
                        R.string.leak_ipv6_fake,
                        fake.joinToString(", ") { it.hostAddress }
                    ),
                    null
                )
            }
        }
        val detail = app.getString(
            R.string.leak_ipv6_real,
            real.joinToString(", ") { it.hostAddress })
        return when {
            // 仅代理模式排最前：系统 DNS 直连是设计结果，真实 AAAA
            // 不证明泄露（201；此前禁用分支在前，仅代理 + IPv6 禁用
            // 必判 FAIL，是误报）。
            DataStore.serviceMode != Key.MODE_VPN -> Item(
                Status.WARN, detail, app.getString(R.string.leak_hint_vpn_mode)
            )
            // VPN + IPv6 关着还返回真实 AAAA：predefined 回空规则没
            // 生效，查询没进隧道 DNS。底层网络确无本地 IPv6 出口时
            // 流量无路直连，降 WARN 并在详情写明依据；有出口（或
            // 核不出来）才 FAIL——188 起已在 VPN 模式提示查 Private
            // DNS，不再指「切 VPN 模式」这个错方向。
            DataStore.ipv6Mode == IPv6Mode.DISABLE ->
                if (hasLocalIpv6Egress() == false) {
                    Item(
                        Status.WARN,
                        detail + "\n" +
                            app.getString(R.string.leak_ipv6_no_local_egress),
                        null
                    )
                } else {
                    Item(
                        Status.FAIL, detail,
                        app.getString(R.string.leak_hint_private_dns)
                    )
                }
            // VPN 模式 + IPv6 开：AAAA 没走 Fake-IP，远程 DNS 给了
            // 真实地址，不证明泄露。FakeDNS 已开还这样，说明解析
            // 绕过了隧道，提示查 Private DNS，别让人开已开的开关。
            else -> Item(
                Status.WARN, detail,
                app.getString(
                    if (DataStore.enableFakeDns) {
                        R.string.leak_hint_private_dns
                    } else {
                        R.string.leak_hint_fakedns
                    }
                )
            )
        }
    }

    /** 出口 IP 项：复用 EgressIp 回退链的同一份查询结果（调用方传），不另发请求。
     * detail 首行是出口 IP（+ 地区/ISP），后面是证据行——照网络页出口自检卡原样搬
     * （-158 全量移植）：模式（经当前节点名）、数据来源 + 请求耗时。
     * elapsedMs 是调用方那次查询实测的耗时；点 IP 测速那行不在这里，由页里另接
     * （Item.ip 给页里做点按定位用）。 */
    fun egressItem(json: JSONObject?, elapsedMs: Long? = null): Item {
        val connected = DataStore.serviceState.connected
        val j = json ?: return Item(
            Status.UNKNOWN,
            app.getString(R.string.leak_egress_failed),
            app.getString(R.string.leak_hint_network)
        )
        val ip = j.optString("query").ifBlank { null } ?: return Item(
            Status.UNKNOWN,
            app.getString(R.string.leak_egress_failed),
            app.getString(R.string.leak_hint_network)
        )
        val version = if (ip.contains(':')) "IPv6" else "IPv4"
        val place = listOf(
            j.optString("country"),
            j.optString("regionName"),
            j.optString("city")
        ).filter { it.isNotBlank() }.joinToString(" · ")
        val isp = j.optString("isp")
        // 模式行与来源行先算出来：detail 照旧拼，卡里各行也用同一份值，
        // 两边文案不可能对不上。模式行未连时是“直连（VPN 未开启）”
        // ——旧出口自检卡同一做法；连着时经当前节点名。
        val name = if (connected) {
            try {
                RiftDatabase.proxyDao.getById(DataStore.currentProfile)?.displayName()
            } catch (_: Exception) {
                null
            }
        } else null
        val modeLine = when {
            !connected -> app.getString(R.string.egress_check_direct)
            !name.isNullOrBlank() -> app.getString(R.string.egress_check_via_node, name)
            else -> app.getString(R.string.egress_check_via_node_plain)
        }
        val source = j.optString("source")
        val sourceLine = if (source.isNotBlank() && elapsedMs != null) {
            app.getString(R.string.egress_check_source_elapsed, source, elapsedMs)
        } else null
        val detail = buildString {
            append(
                if (connected) app.getString(R.string.leak_egress_ip, ip, version)
                else app.getString(R.string.leak_egress_direct, ip, version)
            )
            if (place.isNotBlank()) append(" · $place")
            if (isp.isNotBlank()) append(" · $isp")
            if (connected) {
                append("\n")
                append(modeLine)
            }
            if (sourceLine != null) {
                append("\n")
                append(sourceLine)
            }
        }
        val egress = EgressInfo(
            countryCode = j.optString("countryCode"),
            ipVersion = version,
            place = place,
            isp = isp,
            modeLine = modeLine,
            sourceLine = sourceLine,
        )
        return if (connected) {
            Item(Status.PASS, detail, null, ip, egress)
        } else {
            Item(
                Status.WARN, detail, app.getString(R.string.leak_hint_connect), ip, egress
            )
        }
    }
}
