package light.rift.ui

import light.rift.IPv6Mode
import light.rift.Key
import light.rift.R
import light.rift.database.DataStore
import light.rift.ktx.app
import light.rift.ktx.readableMessage
import org.json.JSONObject
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/**
 * 泄露检测共用探针（统一泄露页 + 网络页 DNS 卡共用）：
 * 每项只返回结构化结果（状态 + 一行详情 + 一行修复提示），文案由调用方拼——
 * 网络页沿用旧的多行文本，统一页只取这三样。探针本身不写说明段落。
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

    /** 一项检测结果：状态 + 一行详情；hint 只在未通过/需注意时给，点名要改的设置。 */
    data class Item(val status: Status, val detail: String, val hint: String?)

    private const val DNS_HOST = "www.google.com"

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
    )

    fun checkDns(): DnsOutcome {
        val connected = DataStore.serviceState.connected
        val fakeDnsOn = DataStore.enableFakeDns
        // 优先取 IPv4：Fake-IP 只对 A 记录返回 198.18.x.x，AAAA 会干扰判定。
        var resolvedIp: String? = null
        var resolveError: String? = null
        try {
            val addresses = InetAddress.getAllByName(DNS_HOST)
            resolvedIp = addresses.firstOrNull { it is Inet4Address }?.hostAddress
                ?: addresses.firstOrNull()?.hostAddress
        } catch (e: Exception) {
            resolveError = e.readableMessage
        }
        return DnsOutcome(
            resolvedIp, resolveError,
            resolvedIp?.let(::isFakeIpv4) ?: false,
            fakeDnsOn, connected
        )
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
     * 不含网络页那套 NAT 类型 / 经由节点行。results 与 egressIp 由调用方并行取好再传。 */
    fun webrtcItem(results: List<StunProbe.ServerResult>, egressIp: String?): Item {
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
        val srflx = results.mapNotNull { it.srflxIp }.distinct()
        if (srflx.isEmpty()) {
            // 无公网候选：拦截开着是预期结果；没开则可能是无响应，报注意不断言。
            return if (DataStore.blockStun) {
                Item(Status.PASS, app.getString(R.string.leak_webrtc_blocked), null)
            } else {
                Item(
                    Status.WARN,
                    app.getString(R.string.leak_webrtc_no_srflx),
                    app.getString(R.string.leak_hint_stun)
                )
            }
        }
        if (egressIp == null) {
            return Item(
                Status.UNKNOWN,
                app.getString(R.string.webrtc_leak_conclusion_unknown),
                app.getString(R.string.leak_hint_network)
            )
        }
        val leaking = srflx.firstOrNull { it != egressIp }
        if (leaking != null) {
            // STUN 拦截只在 VPN 模式生效（SettingsPreferenceFragment 的开关
            // 在仅代理模式下直接禁用）：仅代理模式下提示切模式，别让人白开开关。
            val hint = if (DataStore.serviceMode != Key.MODE_VPN) {
                app.getString(R.string.leak_hint_stun_vpn)
            } else {
                app.getString(R.string.leak_hint_stun)
            }
            return Item(
                Status.FAIL,
                app.getString(R.string.leak_webrtc_leak, leaking),
                hint
            )
        }
        return Item(Status.PASS, app.getString(R.string.leak_webrtc_safe), null)
    }

    /** IPv6 泄露检测：AAAA 解析 + 配置门控。
     * ConfigBuilder 的门控（实测依据，不猜）：IPv6 关 → domain_strategy
     * ipv4_only，AAAA 在客户端层回空；FakeDNS 开 + IPv6 开 → AAAA 先走
     * fake-ip（fc00::/18）。Blocking：放后台线程调。 */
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
            // 无 AAAA（IPv6 关时 ipv4_only 回空），或全是 Fake-IP。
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
            // IPv6 关着还返回真实 AAAA：答案绕过了隧道 DNS（典型是仅代理模式
            // 下系统 DNS 直连），ipv4_only 没拦住。
            DataStore.ipv6Mode == IPv6Mode.DISABLE -> Item(
                Status.FAIL, detail, app.getString(R.string.leak_hint_vpn_mode)
            )
            DataStore.serviceMode != Key.MODE_VPN -> Item(
                Status.WARN, detail, app.getString(R.string.leak_hint_vpn_mode)
            )
            // VPN 模式 + IPv6 开：AAAA 没走 Fake-IP，远程 DNS 给了真实地址。
            else -> Item(
                Status.WARN, detail, app.getString(R.string.leak_hint_fakedns)
            )
        }
    }

    /** 出口 IP 项：复用 EgressIp 回退链的同一份查询结果（调用方传），不另发请求。 */
    fun egressItem(json: JSONObject?): Item {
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
        val detail = buildString {
            append(
                if (connected) app.getString(R.string.leak_egress_ip, ip, version)
                else app.getString(R.string.leak_egress_direct, ip, version)
            )
            if (place.isNotBlank()) append(" · $place")
            if (isp.isNotBlank()) append(" · $isp")
        }
        return if (connected) {
            Item(Status.PASS, detail, null)
        } else {
            Item(
                Status.WARN, detail, app.getString(R.string.leak_hint_connect)
            )
        }
    }
}
