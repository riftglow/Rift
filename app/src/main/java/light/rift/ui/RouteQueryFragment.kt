package light.rift.ui

import android.os.Bundle
import android.view.View
import androidx.core.view.isVisible
import light.rift.R
import light.rift.database.DataStore
import light.rift.databinding.LayoutRouteQueryBinding
import light.rift.ktx.app
import light.rift.ktx.onMainDispatcher
import light.rift.ktx.readableMessage
import light.rift.ktx.runOnLifecycleDispatcher
import android.graphics.Typeface
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import light.rift.ktx.snackbar
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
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
                    if (isAdded) binding.routeQueryButton.isEnabled = true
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


    // 设计图端口胶囊：点选填入端口框。
    private fun buildPortChips(binding: LayoutRouteQueryBinding) {
        val ctx = requireContext()
        for (port in listOf(80, 443, 8080, 22, 1080)) {
            val chip = TextView(ctx).apply {
                text = port.toString()
                gravity = Gravity.CENTER
                setPadding(dp(14), dp(6), dp(14), dp(6))
                setBackgroundResource(R.drawable.bg_grey_pill)
                setTextColor(ContextCompat.getColor(ctx, R.color.color_rift_accent_dark))
                isClickable = true; isFocusable = true
                setOnClickListener { binding.routeQueryPort.setText(port.toString()) }
            }
            binding.routeQueryPortChips.addView(chip, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) })
        }
    }

    // 常用工具：Ping/DNS 已是真实功能（目标取上方输入框，空则 example.com）；
    // 路由追踪/端口扫描仍占位，标明后续不做假功能。
    private fun buildUtilities(binding: LayoutRouteQueryBinding) {
        val ctx = requireContext()
        val items = listOf(R.string.ping_test, R.string.traceroute_test,
            R.string.dns_query_test, R.string.port_scan_test)
        for (row in items.chunked(2)) {
            val line = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            for (title in row) {
                val real = title == R.string.ping_test || title == R.string.dns_query_test
                val card = TextView(ctx).apply {
                    text = if (real) getString(title)
                        else getString(title) + "  ·  " + getString(R.string.tools_later_badge)
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(16), dp(18), dp(16), dp(18))
                    setBackgroundResource(R.drawable.bg_grey_pill)
                    isClickable = true; isFocusable = true
                    setOnClickListener {
                        when (title) {
                            R.string.ping_test -> doPing(binding)
                            R.string.dns_query_test -> doDnsQuery(binding)
                            else -> snackbar(R.string.tools_coming_later).show()
                        }
                    }
                }
                line.addView(card, LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    setMargins(dp(4), dp(4), dp(4), dp(4)) })
            }
            binding.routeQueryUtilities.addView(line)
        }
    }

    private fun utilityTarget(binding: LayoutRouteQueryBinding): String {
        val target = normalizeTarget(binding.routeQueryTarget.text.toString())
        return target.ifBlank { "example.com" }
    }

    private fun runUtility(
        binding: LayoutRouteQueryBinding, block: suspend () -> String
    ) {
        if (busy) return
        busy = true
        binding.routeQueryButton.isEnabled = false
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
                    if (isAdded) binding.routeQueryButton.isEnabled = true
                }
            }
          }
        }
    }

    // Ping：系统 ping 直连（App 流量不进 TUN，结果是本地网络到目标，
    // 不经节点，界面注明）；ping 二进制不可用时改 TCP 连接探活并注明。
    private fun doPing(binding: LayoutRouteQueryBinding) {
        val target = utilityTarget(binding)
        if (!target.matches(Regex("[A-Za-z0-9._:\\-]+"))) {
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
        if (!target.matches(Regex("[A-Za-z0-9._:\\-]+"))) {
            showStatus(binding, getString(R.string.ping_invalid_target)); return
        }
        runUtility(binding) {
            if (target.matches(Regex("[0-9.]+")) || target.contains(':')) {
                return@runUtility getString(R.string.dns_no_records, target)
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

    private fun renderHistory(binding: LayoutRouteQueryBinding) {
        val arr = runCatching { JSONArray(DataStore.routeQueryHistoryJson) }.getOrElse { JSONArray() }
        binding.routeQueryRecentTitle.isVisible = arr.length() > 0
        binding.routeQueryRecentList.removeAllViews()
        val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val target = o.optString("t"); val port = o.optInt("p", 443)
            val row = TextView(requireContext()).apply {
                text = "$target : $port    " + fmt.format(Date(o.optLong("at")))
                setPadding(dp(16), dp(12), dp(16), dp(12))
                setTypeface(typeface, Typeface.NORMAL)
                isClickable = true; isFocusable = true
                setOnClickListener {
                    binding.routeQueryTarget.setText(target)
                    binding.routeQueryPort.setText(port.toString())
                }
            }
            binding.routeQueryRecentList.addView(row)
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
