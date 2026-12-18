package light.rift.ui

import android.os.Bundle
import android.view.View
import androidx.core.view.isVisible
import light.rift.Key
import light.rift.R
import light.rift.database.DataStore
import light.rift.databinding.LayoutRouteQueryBinding
import light.rift.ktx.app
import light.rift.ktx.onMainDispatcher
import light.rift.ktx.readableMessage
import light.rift.ktx.runOnLifecycleDispatcher
import android.view.Gravity
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.google.android.material.card.MaterialCardView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.NonCancellable
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Route path query: ask the running core which rule a domain/IP + port
 * would hit, and show the matched rule, action, outbound and resolved IP.
 *
 * The match runs in the service process through AIDL, mirroring urlTest:
 * the service lives in the :bg process and the UI process holds no box
 * instance, so Libcore.routeMatch cannot be called from here directly —
 * MainActivity.routeMatch forwards to BaseService.Binder.routeMatch,
 * which passes the running box (data.proxy.box). Service not connected
 * shows "please connect first" instead of starting a throwaway core.
 *
 * First version is domain/IP only: sing-box rules match on domain/IP,
 * while per-app routing is a VPN-layer uid mechanism, not rule matching.
 */
class RouteQueryFragment : NamedFragment(R.layout.layout_route_query) {

    override fun name0() = app.getString(R.string.route_query)

    // 路由查询与 Ping/DNS 共用一把锁：都写同一结果卡，并发会互相覆盖。
    private var busy = false
    private var job: Job? = null

    override fun onPause() {
        // 长任务切页即取消（ping 进程一并杀掉，见 systemPing）。
        job?.cancel()
        super.onPause()
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val binding = LayoutRouteQueryBinding.bind(view)
        binding.routeQueryButton.setOnClickListener { doQuery(binding) }
        buildPortChips(binding)
        buildUtilities(binding)
        renderHistory(binding)
    }

    private fun doQuery(binding: LayoutRouteQueryBinding) {
        if (busy) return
        val target = normalizeTarget(binding.routeQueryTarget.text.toString())
        if (target.isBlank()) {
            showStatus(binding, getString(R.string.route_query_empty_target))
            return
        }
        val port = parsePort(binding.routeQueryPort.text.toString())
        if (port == null) {
            showStatus(binding, getString(R.string.route_query_invalid_port))
            return
        }
        if (!DataStore.serviceState.connected) {
            showStatus(binding, getString(R.string.route_query_not_connected))
            return
        }
        val activity = requireActivity() as MainActivity
        busy = true
        binding.routeQueryButton.isEnabled = false
        binding.routeQueryButton.alpha = 0.5f
        showStatus(binding, getString(R.string.egress_check_testing))
        job = runOnLifecycleDispatcher {
          try {
            val result = runCatching {
                JSONObject(activity.routeMatch(target, port))
            }
            onMainDispatcher {
                if (!isAdded) return@onMainDispatcher
                result.onSuccess { showResult(binding, it); recordHistory(binding, target, port) }
                    .onFailure {
                        showStatus(
                            binding,
                            getString(R.string.egress_check_error, it.readableMessage)
                        )
                    }
            }
          } finally {
            busy = false
            withContext(NonCancellable) {
                onMainDispatcher {
                    if (isAdded) { binding.routeQueryButton.isEnabled = true; binding.routeQueryButton.alpha = 1f }
                }
            }
          }
        }
    }

    /** Show [text] in the result card and hide the result rows. */
    private fun showStatus(binding: LayoutRouteQueryBinding, text: String) {
        binding.routeQueryResult.isVisible = true
        binding.routeQueryStatus.isVisible = true
        binding.routeQueryStatus.text = text
        binding.routeQueryRows.isVisible = false
    }

    /** Fill the result rows from the RouteMatch JSON. */
    private fun showResult(binding: LayoutRouteQueryBinding, json: JSONObject) {
        binding.routeQueryResult.isVisible = true
        binding.routeQueryStatus.isVisible = false
        binding.routeQueryRows.isVisible = true
        binding.routeQueryRuleValue.text = json.optString("rule").ifBlank { "-" }
        binding.routeQueryActionValue.text = json.optString("action").ifBlank { "-" }
        binding.routeQueryOutboundValue.text = json.optString("outbound").ifBlank { "-" }
        binding.routeQueryResolvedIpValue.text =
            json.optString("resolved_ip").ifBlank { "-" }
    }

    // Pasted URLs are common input: strip scheme and path, keep host only.
    private fun normalizeTarget(raw: String): String {
        var target = raw.trim()
        val scheme = target.indexOf("://")
        if (scheme >= 0) target = target.substring(scheme + 3)
        val slash = target.indexOf('/')
        if (slash >= 0) target = target.substring(0, slash)
        return target.trim().trimEnd('.')
    }

    // Blank port means the default 443 (same as the Go side).
    private fun parsePort(raw: String): Int? {
        val text = raw.trim()
        if (text.isEmpty()) return 443
        val port = text.toIntOrNull() ?: return null
        return if (port in 1..65535) port else null
    }


    // 端口胶囊：等宽一排、灰底（次操作），与下方淡焦糖开始按钮区分
    // 主次（2026-12-18 真机：同色分不清、宽度不齐）。点选填入端口框。
    private fun buildPortChips(binding: LayoutRouteQueryBinding) {
        val ctx = requireContext()
        val ports = listOf(80, 443, 8080, 22, 1080)
        for ((index, port) in ports.withIndex()) {
            val chip = TextView(ctx).apply {
                text = port.toString()
                gravity = Gravity.CENTER
                setPadding(dp(4), dp(8), dp(4), dp(8))
                setBackgroundResource(R.drawable.bg_grey_pill)
                setTextColor(ContextCompat.getColor(ctx, R.color.color_rift_icon))
                isClickable = true; isFocusable = true
                setOnClickListener { binding.routeQueryPort.setText(port.toString()) }
            }
            binding.routeQueryPortChips.addView(chip, LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            ).apply { if (index < ports.lastIndex) marginEnd = dp(8) })
        }
    }

    // 常用工具：四项都是真实功能（目标取上方输入框，空则 example.com）。
    // 卡片与工具页一套语言：MaterialCardView + 黑细线图标 + 名称，紧凑两列。
    private fun buildUtilities(binding: LayoutRouteQueryBinding) {
        val ctx = requireContext()
        val items = listOf(
            R.string.ping_test to R.drawable.ic_baseline_network_check_24,
            R.string.traceroute_test to R.drawable.ic_baseline_route_24,
            R.string.dns_query_test to R.drawable.ic_baseline_domain_24,
            R.string.port_scan_test to R.drawable.ic_baseline_settings_ethernet_24,
        )
        for (row in items.chunked(2)) {
            val line = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            for ((title, icon) in row) {
                val card = MaterialCardView(ctx).apply {
                    isClickable = true; isFocusable = true
                    setOnClickListener {
                        when (title) {
                            R.string.ping_test -> doPing(binding)
                            R.string.traceroute_test -> doTraceroute(binding)
                            R.string.dns_query_test -> doDnsQuery(binding)
                            R.string.port_scan_test -> doPortScan(binding)
                        }
                    }
                }
                val content = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(12), dp(12), dp(12))
                }
                content.addView(ImageView(ctx).apply {
                    setImageResource(icon)
                    imageTintList = ContextCompat.getColorStateList(ctx, R.color.color_rift_icon)
                    setBackgroundResource(R.drawable.bg_icon_tile)
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                    contentDescription = null
                }, LinearLayout.LayoutParams(dp(36), dp(36)))
                content.addView(TextView(ctx).apply {
                    text = getString(title)
                    textSize = 15f
                }, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(10) })
                card.addView(content)
                line.addView(card, LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    setMargins(dp(4), dp(4), dp(4), dp(4)) })
            }
            binding.routeQueryUtilities.addView(line)
        }
    }

    private fun utilityTarget(binding: LayoutRouteQueryBinding): String {
        var target = normalizeTarget(binding.routeQueryTarget.text.toString())
        // 粘贴的 host:port / [ipv6]:port 只取主机部分；裸 IPv6 多个冒号不动。
        if (target.startsWith("[")) {
            target = target.substringAfter('[').substringBefore(']')
        } else if (target.count { it == ':' } == 1) {
            target = target.substringBefore(':')
        }
        return target.ifBlank { "example.com" }
    }

    // 目标最终进 ping 命令行参数：不许以 - 开头冒充选项。
    private fun validUtilityTarget(target: String) =
        !target.startsWith("-") && target.matches(Regex("[A-Za-z0-9._:\\-]+"))

    // VPN 开着时 TUN 会接管追踪/扫描的探针：追踪只剩一跳、端口全开放，
    // 都是假结果（2026-12-18 真机）。不跑，提示断开 VPN 再测；
    // 仅代理模式没有 TUN，直连结果真实，照常测。连接中（canStop）TUN
    // 可能已起，一并拦。
    private fun vpnBlocksDirectTest(binding: LayoutRouteQueryBinding, msgRes: Int): Boolean {
        if (busy) return true
        val vpnOn = DataStore.serviceState.canStop &&
            DataStore.serviceMode == Key.MODE_VPN
        if (vpnOn) showStatus(binding, getString(msgRes))
        return vpnOn
    }

    private fun runUtility(
        binding: LayoutRouteQueryBinding, block: suspend () -> String
    ) {
        if (busy) return
        busy = true
        binding.routeQueryButton.isEnabled = false
        binding.routeQueryButton.alpha = 0.5f
        showStatus(binding, getString(R.string.egress_check_testing))
        job = runOnLifecycleDispatcher {
          try {
            val result = try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                getString(R.string.egress_check_error, e.readableMessage)
            }
            onMainDispatcher {
                if (isAdded) showStatus(binding, result)
            }
          } finally {
            busy = false
            withContext(NonCancellable) {
                onMainDispatcher {
                    if (isAdded) { binding.routeQueryButton.isEnabled = true; binding.routeQueryButton.alpha = 1f }
                }
            }
          }
        }
    }

    // Ping：系统 ping 直连（App 流量不进 TUN，结果是本地网络到目标，
    // 不经节点，界面注明）；ping 二进制不可用时改 TCP 连接探活并注明。
    private fun doPing(binding: LayoutRouteQueryBinding) {
        val target = utilityTarget(binding)
        if (!validUtilityTarget(target)) {
            showStatus(binding, getString(R.string.ping_invalid_target)); return
        }
        val port = parsePort(binding.routeQueryPort.text.toString()) ?: 443
        runUtility(binding) {
            val times = systemPing(target, coroutineContext[Job])
            if (times != null) {
                if (times.isEmpty()) {
                    getString(R.string.ping_direct_note) + "\n" +
                        getString(R.string.ping_no_reply, target)
                } else {
                    val avg = String.format(Locale.US, "%.1f", times.average())
                    getString(R.string.ping_direct_note) + "\n" + getString(
                        R.string.ping_result, target, times.size, 4,
                        (4 - times.size) * 100 / 4, avg
                    )
                }
            } else {
                // TCP 探活兜底：连 3 次取平均，域名在本地解析。
                val samples = mutableListOf<Long>()
                repeat(3) {
                    runCatching {
                        val start = System.nanoTime()
                        Socket().use { it.connect(InetSocketAddress(target, port), 3000) }
                        samples += (System.nanoTime() - start) / 1_000_000
                    }
                }
                if (samples.isEmpty()) {
                    getString(R.string.ping_tcp_fallback, port) + "\n" +
                        getString(R.string.ping_no_reply, target)
                } else {
                    val avg = String.format(Locale.US, "%.1f", samples.average())
                    getString(R.string.ping_tcp_fallback, port) + "\n" + getString(
                        R.string.ping_result, target, samples.size, 3,
                        (3 - samples.size) * 100 / 3, avg
                    )
                }
            }
        }
    }

    /** 4 次系统 ping 的往返毫秒；二进制起不来返回 null（走 TCP 兜底）。 */
    private fun systemPing(target: String, job: Job? = null): List<Double>? {
        val binary = if (target.contains(':')) "/system/bin/ping6" else "/system/bin/ping"
        val process = runCatching {
            ProcessBuilder(binary, "-c", "4", "-W", "2", target)
                .redirectErrorStream(true).start()
        }.getOrNull() ?: return null
        // 切页取消时杀掉 ping，不让它在后台跑满 4 次。
        // Job 无 invokeOnCancellation（那是 CancellableContinuation 的），
        // 用 invokeOnCompletion 带 cause 判断取消。
        job?.invokeOnCompletion { cause -> if (cause != null) process.destroy() }
        val times = mutableListOf<Double>()
        try {
            BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                reader.lineSequence().forEach { line ->
                    Regex("time[=<]([0-9.]+) ?ms").find(line)?.let {
                        it.groupValues[1].toDoubleOrNull()?.let(times::add)
                    }
                }
            }
            process.waitFor()
        } catch (_: Exception) {
            process.destroy()
            return if (times.isEmpty()) null else times
        }
        return times
    }

    // DNS 查询：DoH（阿里公共 DNS）直连查 A/AAAA 并注明不经节点；
    // DoH 失败改系统解析并注明。IP 输入直接说明无需解析。
    private fun doDnsQuery(binding: LayoutRouteQueryBinding) {
        val target = utilityTarget(binding)
        if (!validUtilityTarget(target)) {
            showStatus(binding, getString(R.string.ping_invalid_target)); return
        }
        runUtility(binding) {
            if (target.matches(Regex("[0-9.]+")) || target.contains(':')) {
                return@runUtility getString(R.string.dns_direct_note) + "\n" +
                    getString(R.string.dns_no_records, target)
            }
            val doh = runCatching { dohQuery(target) }.getOrNull()
            if (doh != null) {
                if (doh.isEmpty()) {
                    getString(R.string.dns_doh_note) + "\n" +
                        getString(R.string.dns_no_records, target)
                } else {
                    getString(R.string.dns_doh_note) + "\n" + target + "\n" +
                        doh.distinct().joinToString("\n")
                }
            } else {
                val addrs = InetAddress.getAllByName(target)
                    .mapNotNull { it.hostAddress }.distinct()
                getString(R.string.dns_system_note) + "\n" + target + "\n" +
                    if (addrs.isEmpty()) getString(R.string.dns_no_records, target)
                    else addrs.joinToString("\n")
            }
        }
    }

    private fun dohQuery(target: String): List<String> {
        val out = mutableListOf<String>()
        for (type in listOf("A", "AAAA")) {
            val url = URL(
                "https://dns.alidns.com/resolve?name=" +
                    URLEncoder.encode(target, "UTF-8") + "&type=" + type
            )
            val conn = url.openConnection() as HttpURLConnection
            conn.connectTimeout = 5000
            conn.readTimeout = 5000
            conn.setRequestProperty("Accept", "application/dns-json")
            try {
                if (conn.responseCode != 200) error("HTTP " + conn.responseCode)
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val json = JSONObject(body)
                // Status 非 0（SERVFAIL/NXDOMAIN 等）不是「无记录」，要明说，
                // 不然查失败看着像域名没解析。
                val status = json.optInt("Status", 0)
                if (status != 0) {
                    val name = when (status) {
                        1 -> "FORMERR"; 2 -> "SERVFAIL"; 3 -> "NXDOMAIN"
                        4 -> "NOTIMP"; 5 -> "REFUSED"; else -> "Status $status"
                    }
                    out += getString(R.string.dns_query_failed, type, name)
                    continue
                }
                val answers = json.optJSONArray("Answer") ?: continue
                for (i in 0 until answers.length()) {
                    val a = answers.optJSONObject(i) ?: continue
                    val data = a.optString("data")
                    if (data.isBlank()) continue
                    // Answer 里混 CNAME（type 5），按实际类型标注，
                    // 不能把别名目标标成 A/AAAA 地址。
                    val label = when (a.optInt("type")) {
                        1 -> "A"; 5 -> "CNAME"; 28 -> "AAAA"
                        else -> "TYPE" + a.optInt("type")
                    }
                    out += label + "  " + data + "  TTL " + a.optInt("TTL")
                }
            } finally {
                conn.disconnect()
            }
        }
        return out
    }

    // 解析目标，优先 IPv4（追踪/扫描一跳一个地址，不混 v4/v6）。
    private fun resolveUtility(target: String): InetAddress {
        val all = InetAddress.getAllByName(target)
        return all.firstOrNull { it is Inet4Address } ?: all.firstOrNull() ?: error(target)
    }

    // 路由追踪：系统 ping 逐跳加 TTL（直连不经节点，界面注明；VPN 开着
    // 时探针被 TUN 接管只剩假一跳，先提示断开，见 vpnBlocksDirectTest）。
    // 中间跳回 ICMP 超时、目标回 echo reply 即到达；逐跳刷新结果区，
    // 不等 30 跳跑完才显示。ping 二进制起不来明说，不做假路径。
    private fun doTraceroute(binding: LayoutRouteQueryBinding) {
        if (vpnBlocksDirectTest(binding, R.string.traceroute_vpn_on)) return
        val target = utilityTarget(binding)
        if (!validUtilityTarget(target)) {
            showStatus(binding, getString(R.string.ping_invalid_target)); return
        }
        runUtility(binding) {
            val addr = resolveUtility(target)
            val ip = addr.hostAddress ?: target
            val header = getString(R.string.traceroute_direct_note) + "\n" +
                if (ip == target) target else "$target ($ip)"
            val lines = mutableListOf(header)
            var reached = false
            var silent = 0
            for (ttl in 1..30) {
                coroutineContext[Job]?.let { if (it.isCancelled) throw CancellationException() }
                val hop = pingHop(ip, ttl, coroutineContext[Job])
                    ?: return@runUtility getString(R.string.traceroute_unavailable)
                if (hop.first == null) {
                    lines += "$ttl  *"
                    // 连续 6 跳无响应多半是中间网关不回 ICMP，再等下去
                    // 只是把用户晾着；停下并明说未到达。
                    if (++silent >= 6) break
                } else {
                    silent = 0
                    val ms = String.format(Locale.US, "%.1f", hop.second)
                    lines += "$ttl  ${hop.first}  $ms ms"
                    if (hop.third) { reached = true; break }
                }
                val snapshot = lines.joinToString("\n")
                onMainDispatcher { if (isAdded) showStatus(binding, snapshot) }
            }
            if (!reached) lines += getString(R.string.traceroute_not_reached, lines.size - 1)
            lines.joinToString("\n")
        }
    }

    /**
     * 一跳：ping -c 1 -t ttl。返回 (回复地址, 毫秒, 是否目标)；
     * 超时无回复地址为 null；ping 二进制起不来返回 null（外层明说）。
     */
    private fun pingHop(ip: String, ttl: Int, job: Job?): Triple<String?, Double, Boolean>? {
        val binary = if (ip.contains(':')) "/system/bin/ping6" else "/system/bin/ping"
        val start = System.nanoTime()
        val process = runCatching {
            ProcessBuilder(binary, "-c", "1", "-W", "1", "-t", ttl.toString(), ip)
                .redirectErrorStream(true).start()
        }.getOrNull() ?: return null
        job?.invokeOnCompletion { cause -> if (cause != null) process.destroy() }
        var from: String? = null
        var reached = false
        var replyMs: Double? = null
        try {
            BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                reader.lineSequence().forEach { line ->
                    // 目标回复：64 bytes from 1.2.3.4: icmp_seq=1 ttl=.. time=.. ms
                    Regex("""bytes from (?:[^ (]+ \()?([0-9a-fA-F.:]+)\)?:""")
                        .find(line)?.let {
                            from = it.groupValues[1]; reached = true
                            Regex("""time[=<]([0-9.]+) ?ms""").find(line)
                                ?.groupValues?.get(1)?.toDoubleOrNull()?.let { t -> replyMs = t }
                        }
                    // 中间跳：From 1.2.3.4 icmp_seq=1 Time to live exceeded
                    // （也可能带主机名：From host (1.2.3.4) ...）
                    if (from == null) {
                        Regex("""^[Ff]rom (?:[^ (]+ \()?([0-9a-fA-F.:]+)\)? """)
                            .find(line)?.let { from = it.groupValues[1] }
                    }
                }
            }
            process.waitFor()
        } catch (_: Exception) {
            process.destroy()
        }
        val elapsed = (System.nanoTime() - start) / 1_000_000.0
        return Triple(from, replyMs ?: elapsed, reached)
    }

    // 端口扫描：常用端口 TCP 连接探活，直连不经节点（界面注明；VPN 开着
    // 时 TUN 全接、端口全开放是假的，先提示断开，见 vpnBlocksDirectTest）。
    // 并行扫、单端口 1.5 秒超时；开放列出，关闭/无响应只计数不刷屏。
    // 上方输入的端口不在常用表里时一并扫，排在最前。
    private fun doPortScan(binding: LayoutRouteQueryBinding) {
        if (vpnBlocksDirectTest(binding, R.string.port_scan_vpn_on)) return
        val target = utilityTarget(binding)
        if (!validUtilityTarget(target)) {
            showStatus(binding, getString(R.string.ping_invalid_target)); return
        }
        val extra = parsePort(binding.routeQueryPort.text.toString())
        runUtility(binding) {
            val addr = resolveUtility(target)
            val ip = addr.hostAddress ?: target
            val common = listOf(
                21, 22, 23, 25, 53, 80, 110, 143, 443, 465, 587, 993, 995,
                1080, 1194, 1723, 3306, 3389, 5060, 5222, 5432, 5900,
                6379, 8080, 8443, 8888, 10000, 27017
            )
            val ports = if (extra != null && extra !in common)
                listOf(extra) + common else common
            // 0=开放 1=关闭(拒绝) 2=无响应(超时/其它)
            val results = coroutineScope {
                ports.map { port ->
                    async(Dispatchers.IO) {
                        val start = System.nanoTime()
                        val state = try {
                            Socket().use {
                                it.connect(InetSocketAddress(addr, port), 1500)
                            }
                            0
                        } catch (_: ConnectException) {
                            1
                        } catch (_: SocketTimeoutException) {
                            2
                        } catch (_: Exception) {
                            2
                        }
                        Triple(port, state, (System.nanoTime() - start) / 1_000_000)
                    }
                }.map { it.await() }
            }
            val open = results.filter { it.second == 0 }
            val lines = mutableListOf(
                getString(R.string.port_scan_direct_note),
                if (ip == target) target else "$target ($ip)"
            )
            if (open.isEmpty()) {
                lines += getString(R.string.port_scan_none, ports.size)
            } else {
                for ((port, _, ms) in open) {
                    val service = portService(port)
                    lines += if (service != null) "$port  $service  ·  $ms ms"
                        else "$port  ·  $ms ms"
                }
            }
            lines += getString(
                R.string.port_scan_summary, ports.size, open.size,
                results.count { it.second == 1 }, results.count { it.second == 2 }
            )
            lines.joinToString("\n")
        }
    }

    private fun portService(port: Int): String? = when (port) {
        21 -> "FTP"; 22 -> "SSH"; 23 -> "Telnet"; 25 -> "SMTP"
        53 -> "DNS"; 80 -> "HTTP"; 110 -> "POP3"; 143 -> "IMAP"
        443 -> "HTTPS"; 465 -> "SMTPS"; 587 -> "SMTP"; 993 -> "IMAPS"
        995 -> "POP3S"; 1080 -> "SOCKS"; 1194 -> "OpenVPN"; 1723 -> "PPTP"
        3306 -> "MySQL"; 3389 -> "RDP"; 5060 -> "SIP"; 5222 -> "XMPP"
        5432 -> "PostgreSQL"; 5900 -> "VNC"; 6379 -> "Redis"
        8080 -> "HTTP-alt"; 8443 -> "HTTPS-alt"; 8888 -> "HTTP-alt"
        10000 -> "Webmin"; 27017 -> "MongoDB"
        else -> null
    }

    // 最近查询：只记真实查过的目标/端口/时间，不显示延时（设计图假延时已去掉）。
    private fun recordHistory(binding: LayoutRouteQueryBinding, target: String, port: Int) {
        val arr = runCatching { JSONArray(DataStore.routeQueryHistoryJson) }.getOrElse { JSONArray() }
        val out = JSONArray()
        out.put(JSONObject().put("t", target).put("p", port).put("at", System.currentTimeMillis()))
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("t") == target && o.optInt("p") == port) continue
            if (out.length() >= 5) break
            out.put(o)
        }
        DataStore.routeQueryHistoryJson = out.toString()
        renderHistory(binding)
    }

    // 最近查询紧凑卡片行：域名:端口左、时间右，行间分割线，点行回填。
    private fun renderHistory(binding: LayoutRouteQueryBinding) {
        val arr = runCatching { JSONArray(DataStore.routeQueryHistoryJson) }.getOrElse { JSONArray() }
        binding.routeQueryRecentTitle.isVisible = arr.length() > 0
        binding.routeQueryRecentCard.isVisible = arr.length() > 0
        binding.routeQueryRecentList.removeAllViews()
        val ctx = requireContext()
        val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
        var first = true
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val target = o.optString("t"); val port = o.optInt("p", 443)
            if (!first) {
                binding.routeQueryRecentList.addView(View(ctx).apply {
                    setBackgroundColor(ContextCompat.getColor(ctx, R.color.color_rift_card_stroke))
                }, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(1)
                ).apply { marginStart = dp(14); marginEnd = dp(14) })
            }
            first = false
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(11), dp(14), dp(11))
                isClickable = true; isFocusable = true
                setOnClickListener {
                    binding.routeQueryTarget.setText(target)
                    binding.routeQueryPort.setText(port.toString())
                }
            }
            row.addView(TextView(ctx).apply {
                text = "$target : $port"
                textSize = 14f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(TextView(ctx).apply {
                text = fmt.format(Date(o.optLong("at")))
                textSize = 12f
                setTextColor(ContextCompat.getColor(ctx, R.color.color_rift_secondary_text))
            }, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(12) })
            binding.routeQueryRecentList.addView(row)
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
