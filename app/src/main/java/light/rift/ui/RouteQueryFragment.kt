package light.rift.ui

import android.os.Bundle
import android.view.View
import androidx.core.view.isVisible
import light.rift.Key
import light.rift.R
import light.rift.bg.BaseService
import light.rift.database.DataStore
import light.rift.database.ProfileManager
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
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.net.UnknownHostException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 284：端口小胶囊的显示值与提醒态。空 = 默认 443（与 parsePort 同口径）；
 * 非 443 或无效输入都带琥珀提醒，免得改过端口忘了、查错还不知道。
 * 返回 (显示文本, 是否提醒)。
 */
internal fun portToggleState(raw: String): Pair<String, Boolean> {
    val text = raw.trim()
    if (text.isEmpty()) return "443" to false
    val port = text.toIntOrNull()
    return if (port != null && port in 1..65535) {
        port.toString() to (port != 443)
    } else {
        // 超长粘贴不撑宽胶囊，截断显示（原值仍在输入框里）。
        (if (text.length > 6) text.take(6) + "…" else text) to true
    }
}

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

    // 当前 view 的 binding：异步完成/取消只写它，不写启动任务时捕获的
    // 旧 binding（切页后 view 可能已重建，旧 binding 是脱离窗口的死 view，
    // 写它用户看不见、结果区还停在「检测中」）。onDestroyView 清空。
    private var currentBinding: LayoutRouteQueryBinding? = null

    // 取消时若当前没有 view（已销毁未重建），记下待新 view 出现时显示
    // 「已取消」，不让结果区空白或停在检测中。
    private var cancelledPending = false

    override fun onPause() {
        // 长任务切页即取消（ping 进程一并杀掉，见 systemPing），结果区
        // 明说已取消，不永远停在「检测中」。
        if (job?.isActive == true) {
            job?.cancel()
            cancelledPending = true
            currentBinding?.let {
                showStatus(it, app.getString(R.string.route_query_cancelled))
            }
        }
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        // 同一 view 回来时「已取消」已经显示在结果区，待显示标记作废；
        // view 重建的情形已在 onViewCreated 消费掉。
        cancelledPending = false
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val binding = LayoutRouteQueryBinding.bind(view)
        currentBinding = binding
        binding.routeQueryButton.setOnClickListener { doQuery(binding) }
        // 250：域名框清除 ×，有字才显示。
        binding.routeQueryTargetClear.setOnClickListener {
            binding.routeQueryTarget.text?.clear()
        }
        binding.routeQueryTarget.addTextChangedListener(
            object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {
                    binding.routeQueryTargetClear.isVisible = !s.isNullOrEmpty()
                }
                override fun afterTextChanged(s: android.text.Editable?) {}
            }
        )
        binding.routeQueryTargetClear.isVisible =
            !binding.routeQueryTarget.text.isNullOrEmpty()
        // 250：最近查询清除。
        binding.routeQueryRecentClear.setOnClickListener {
            DataStore.routeQueryHistoryJson = ""
            renderHistory(binding)
        }
        // 284：端口默认收起，点小胶囊原地展开/收回。
        binding.routeQueryPortToggle.setOnClickListener {
            binding.routeQueryPortSection.isVisible =
                !binding.routeQueryPortSection.isVisible
            refreshPortToggle(binding)
        }
        buildPortChips(binding)
        buildUtilities(binding)
        renderHistory(binding)
        if (cancelledPending) {
            cancelledPending = false
            showStatus(binding, getString(R.string.route_query_cancelled))
        }
        if (busy) {
            binding.routeQueryButton.isEnabled = false
            binding.routeQueryButton.alpha = 0.5f
        }
    }

    override fun onDestroyView() {
        currentBinding = null
        super.onDestroyView()
    }

    /** busy 时再点查询/工具：给状态提示，不静默吞掉点击。 */
    private fun busyPrompt(binding: LayoutRouteQueryBinding): Boolean {
        if (!busy) return false
        showStatus(binding, getString(R.string.route_query_busy))
        return true
    }

    private fun beginBusy(binding: LayoutRouteQueryBinding) {
        busy = true
        cancelledPending = false
        binding.routeQueryButton.isEnabled = false
        binding.routeQueryButton.alpha = 0.5f
        showStatus(binding, getString(R.string.egress_check_testing))
    }

    /**
     * 任务收尾（完成或取消）：只写当前 view 的 binding 并恢复按钮；
     * 取消且当前无 view 时留待新 view 显示。busy 在主线程清，
     * 与点击读 busy 同线程，不留竞态窗口。
     */
    private suspend fun finishBusy(cancelled: Boolean) {
        withContext(NonCancellable) {
            onMainDispatcher {
                val binding = currentBinding
                if (cancelled) {
                    if (binding != null) {
                        showStatus(binding, app.getString(R.string.route_query_cancelled))
                    } else {
                        cancelledPending = true
                    }
                }
                if (binding != null) {
                    binding.routeQueryButton.isEnabled = true
                    binding.routeQueryButton.alpha = 1f
                }
                busy = false
            }
        }
    }

    private fun doQuery(binding: LayoutRouteQueryBinding) {
        // 先验目标/端口，再看 busy 与连接状态，错误不被其它提示盖住。
        val target = normalizeTarget(binding.routeQueryTarget.text.toString())
        if (target.isBlank()) {
            showStatus(binding, getString(R.string.route_query_empty_target))
            return
        }
        val port = parsePort(binding.routeQueryPort.text.toString())
        if (port == null) {
            // 284 审查 L3：端口无效自动展开，改的地方就在眼前。
            binding.routeQueryPortSection.isVisible = true
            refreshPortToggle(binding)
            showStatus(binding, getString(R.string.route_query_invalid_port))
            return
        }
        if (busyPrompt(binding)) return
        if (!DataStore.serviceState.connected) {
            showStatus(binding, getString(R.string.route_query_not_connected))
            return
        }
        val activity = requireActivity() as MainActivity
        beginBusy(binding)
        job = runOnLifecycleDispatcher {
            var cancelled = false
            try {
                val result = runCatching {
                    JSONObject(activity.routeMatch(target, port))
                }
                // runCatching 会吞取消：切页取消后不把结果写进新 view。
                coroutineContext[Job]?.let {
                    if (it.isCancelled) throw CancellationException()
                }
                onMainDispatcher {
                    val current = currentBinding ?: return@onMainDispatcher
                    result.onSuccess {
                        showResult(current, it); recordHistory(current, target, port)
                    }.onFailure {
                        showStatus(
                            current,
                            app.getString(R.string.egress_check_error, it.readableMessage)
                        )
                    }
                }
            } catch (e: CancellationException) {
                cancelled = true
                throw e
            } finally {
                finishBusy(cancelled)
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
        // 236：规则与出口与实时连接同口径——规则只显规则名
        // （去 " => route(...)" 与 rule_set= 前缀），出口 tag
        // （g-<id>/proxy/bypass/block 等）映射成节点名/直连/拦截，
        // 不再把原始 tag 甩给用户。单次查询直接查库取节点名，
        // 不需要实时连接那套缓存。
        binding.routeQueryRuleValue.text =
            connRuleLabel(json.optString("rule")).ifBlank { "-" }
        binding.routeQueryActionValue.text = json.optString("action").ifBlank { "-" }
        binding.routeQueryOutboundValue.text = resolveOutboundName(
            json.optString("outbound"),
            { getString(R.string.connections_direct) },
            { getString(R.string.connections_block) },
            { DataStore.currentProfile },
            DataStore.profileTagMap,
            { id -> ProfileManager.getProfile(id)?.displayName() },
        )
            .ifBlank { "-" }
        binding.routeQueryResolvedIpValue.text =
            json.optString("resolved_ip").ifBlank { "-" }
    }

    // Pasted URLs are common input: keep host only. Strip scheme, path,
    // query and fragment, userinfo (user:pass@ — credentials must never
    // reach the history) and a trailing :port (host:port / [ipv6]:port;
    // the port has its own field). A bare IPv6 has several colons and
    // is kept whole.
    private fun normalizeTarget(raw: String): String {
        var target = raw.trim()
        val scheme = target.indexOf("://")
        if (scheme >= 0) target = target.substring(scheme + 3)
        val cut = target.indexOfFirst { it == '/' || it == '?' || it == '#' }
        if (cut >= 0) target = target.substring(0, cut)
        val at = target.lastIndexOf('@')
        if (at >= 0) target = target.substring(at + 1)
        target = when {
            target.startsWith("[") ->
                target.substringAfter('[').substringBefore(']')
            target.count { it == ':' } == 1 -> target.substringBefore(':')
            else -> target
        }
        return target.trim().trimEnd('.')
    }

    // Blank port means the default 443 (same as the Go side).
    private fun parsePort(raw: String): Int? {
        val text = raw.trim()
        if (text.isEmpty()) return 443
        val port = text.toIntOrNull() ?: return null
        return if (port in 1..65535) port else null
    }


    // 284：小胶囊文案/底色与端口框同步；展开时箭头朝上。
    private fun refreshPortToggle(binding: LayoutRouteQueryBinding) {
        val (label, warn) = portToggleState(binding.routeQueryPort.text.toString())
        val expanded = binding.routeQueryPortSection.isVisible
        binding.routeQueryPortToggle.text = getString(
            R.string.route_query_port_value, label, if (expanded) "▴" else "▾"
        )
        binding.routeQueryPortToggle.setBackgroundResource(
            if (warn) R.drawable.bg_selected_pill else R.drawable.bg_grey_pill
        )
        binding.routeQueryPortToggle.setTextColor(
            ContextCompat.getColor(
                requireContext(),
                if (warn) R.color.color_rift_accent_dark else R.color.color_rift_icon
            )
        )
    }

    // 端口胶囊：等宽一排。250 设计图选中态淡橙底+橙描边+深橙字
    // （bg_selected_pill），未选中灰底；与端口框双向
    // 同步——点 chip 填端口，手改端口匹配对应 chip 或取消选中。
    // 默认 443（布局预填），初始选中 443 chip。
    private fun buildPortChips(binding: LayoutRouteQueryBinding) {
        val ctx = requireContext()
        val ports = listOf(80, 443, 8080, 22, 1080)
        val chips = mutableListOf<Pair<Int, TextView>>()
        fun refresh() {
            val current = binding.routeQueryPort.text.toString().trim().toIntOrNull()
            for ((port, chip) in chips) {
                val selected = port == current
                chip.setBackgroundResource(
                    if (selected) R.drawable.bg_selected_pill
                    else R.drawable.bg_grey_pill
                )
                chip.setTextColor(
                    ContextCompat.getColor(
                        ctx,
                        if (selected) R.color.color_rift_accent_dark
                        else R.color.color_rift_icon
                    )
                )
            }
            refreshPortToggle(binding)
        }
        for ((index, port) in ports.withIndex()) {
            val chip = TextView(ctx).apply {
                text = port.toString()
                gravity = Gravity.CENTER
                setPadding(dp(4), dp(8), dp(4), dp(8))
                isClickable = true; isFocusable = true
                setOnClickListener {
                    binding.routeQueryPort.setText(port.toString())
                    // 284：快捷选完自动收回，胶囊上显示选的值。
                    binding.routeQueryPortSection.isVisible = false
                    refresh()
                }
            }
            chips.add(port to chip)
            binding.routeQueryPortChips.addView(chip, LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            ).apply { if (index < ports.lastIndex) marginEnd = dp(8) })
        }
        binding.routeQueryPort.addTextChangedListener(
            object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {
                    refresh()
                }
                override fun afterTextChanged(s: android.text.Editable?) {}
            }
        )
        refresh()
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

    private fun utilityTarget(binding: LayoutRouteQueryBinding): String =
        // normalizeTarget 已剥 scheme/userinfo/query/fragment 与
        // host:port / [ipv6]:port，这里只剩主机部分。
        normalizeTarget(binding.routeQueryTarget.text.toString())
            .ifBlank { "example.com" }

    // 目标最终进 ping 命令行参数：不许以 - 开头冒充选项。
    private fun validUtilityTarget(target: String) =
        !target.startsWith("-") && target.matches(Regex("[A-Za-z0-9._:\\-]+"))

    // VPN 开着时 TUN 会接管追踪/扫描的探针：追踪只剩一跳、端口全开放，
    // 都是假结果（2026-12-18 真机）。不跑，提示断开 VPN 再测；
    // 仅代理模式没有 TUN，直连结果真实，照常测。连接中（canStop）与
    // 停止中（Stopping，TUN 可能还没拆干净）一并拦。调用方须先验
    // 目标/端口、再查这里，输入错误不被 VPN 提示盖住。
    private fun vpnOn(): Boolean {
        val state = DataStore.serviceState
        return (state.canStop || state == BaseService.State.Stopping) &&
            DataStore.serviceMode == Key.MODE_VPN
    }

    private fun vpnBlocksDirectTest(binding: LayoutRouteQueryBinding, msgRes: Int): Boolean {
        val blocked = vpnOn()
        if (blocked) showStatus(binding, getString(msgRes))
        return blocked
    }

    private fun runUtility(
        binding: LayoutRouteQueryBinding, block: suspend () -> String
    ) {
        if (busyPrompt(binding)) return
        beginBusy(binding)
        job = runOnLifecycleDispatcher {
            var cancelled = false
            try {
                val result = try {
                    block()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    app.getString(R.string.egress_check_error, e.readableMessage)
                }
                onMainDispatcher {
                    currentBinding?.let { showStatus(it, result) }
                }
            } catch (e: CancellationException) {
                cancelled = true
                throw e
            } finally {
                finishBusy(cancelled)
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
        // 非法端口明说，不静默改成 443 换个意思测。
        val port = parsePort(binding.routeQueryPort.text.toString())
        if (port == null) {
            showStatus(binding, getString(R.string.route_query_invalid_port)); return
        }
        if (busyPrompt(binding)) return
        runUtility(binding) {
            val ping = systemPing(target, coroutineContext[Job])
            if (ping != null) {
                when {
                    ping.times.isNotEmpty() -> {
                        val avg = String.format(Locale.US, "%.1f", ping.times.average())
                        app.getString(R.string.ping_direct_note) + "\n" + app.getString(
                            R.string.ping_result, target, ping.times.size, 4,
                            (4 - ping.times.size) * 100 / 4, avg
                        )
                    }
                    // 解析失败/不可达与无回复是三回事，看输出错误行区分，
                    // 不一律报「无回复」误导排查方向。
                    ping.failureRes != null ->
                        app.getString(R.string.ping_direct_note) + "\n" +
                            app.getString(ping.failureRes!!, target)
                    else ->
                        app.getString(R.string.ping_direct_note) + "\n" +
                            app.getString(R.string.ping_no_reply, target)
                }
            } else {
                // TCP 探活兜底：连 3 次取平均，域名在本地解析。
                val samples = mutableListOf<Long>()
                var failureRes: Int? = null
                repeat(3) {
                    // 每轮连接前查取消：切页取消后不再发新连接
                    // （Socket.connect 本身不响应协程取消）。
                    coroutineContext[Job]?.let {
                        if (it.isCancelled) throw CancellationException()
                    }
                    try {
                        val start = System.nanoTime()
                        Socket().use { it.connect(InetSocketAddress(target, port), 3000) }
                        samples += (System.nanoTime() - start) / 1_000_000
                    } catch (_: UnknownHostException) {
                        failureRes = R.string.ping_resolve_failed
                    } catch (_: NoRouteToHostException) {
                        failureRes = R.string.ping_unreachable
                    } catch (_: Exception) {
                        // 拒绝/超时只算无回复，不冒充不可达。
                    }
                }
                when {
                    samples.isNotEmpty() -> {
                        val avg = String.format(Locale.US, "%.1f", samples.average())
                        app.getString(R.string.ping_tcp_fallback, port) + "\n" +
                            app.getString(
                                R.string.ping_result, target, samples.size, 3,
                                (3 - samples.size) * 100 / 3, avg
                            )
                    }
                    failureRes != null ->
                        app.getString(R.string.ping_tcp_fallback, port) + "\n" +
                            app.getString(failureRes!!, target)
                    else ->
                        app.getString(R.string.ping_tcp_fallback, port) + "\n" +
                            app.getString(R.string.ping_no_reply, target)
                }
            }
        }
    }

    /** 系统 ping 结果：往返毫秒 + 失败分类（解析失败/不可达，null=无回复）。 */
    private class SystemPing(val times: List<Double>, val failureRes: Int?)

    /** 4 次系统 ping；二进制起不来返回 null（走 TCP 兜底）。 */
    private fun systemPing(target: String, job: Job? = null): SystemPing? {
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
        var failureRes: Int? = null
        try {
            BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                reader.lineSequence().forEach { line ->
                    Regex("time[=<]([0-9.]+) ?ms").find(line)?.let {
                        it.groupValues[1].toDoubleOrNull()?.let(times::add)
                    }
                    val lower = line.lowercase(Locale.US)
                    when {
                        // ping: unknown host x / cannot resolve x: Unknown host /
                        // Name or service not known
                        "unknown host" in lower || "cannot resolve" in lower ||
                            "name or service not known" in lower ||
                            "temporary failure in name resolution" in lower ->
                            failureRes = R.string.ping_resolve_failed
                        // From x icmp_seq=1 Destination Host Unreachable /
                        // connect: Network is unreachable
                        "unreachable" in lower ->
                            if (failureRes == null) {
                                failureRes = R.string.ping_unreachable
                            }
                    }
                }
            }
            process.waitFor()
        } catch (_: Exception) {
            process.destroy()
            return if (times.isEmpty() && failureRes == null) null
            else SystemPing(times, failureRes)
        }
        return SystemPing(times, failureRes)
    }

    // DNS 查询：DoH（阿里公共 DNS）直连查 A/AAAA 并注明不经节点；
    // DoH 失败改系统解析并注明。IP 输入直接说明无需解析。
    private fun doDnsQuery(binding: LayoutRouteQueryBinding) {
        val target = utilityTarget(binding)
        if (!validUtilityTarget(target)) {
            showStatus(binding, getString(R.string.ping_invalid_target)); return
        }
        if (busyPrompt(binding)) return
        runUtility(binding) {
            if (isIpLiteral(target)) {
                return@runUtility app.getString(R.string.dns_direct_note) + "\n" +
                    app.getString(R.string.dns_ip_no_resolve, target)
            }
            val doh = dohQuery(target)
            if (doh != null) {
                if (doh.isEmpty()) {
                    app.getString(R.string.dns_doh_note) + "\n" +
                        app.getString(R.string.dns_no_records, target)
                } else {
                    app.getString(R.string.dns_doh_note) + "\n" + target + "\n" +
                        doh.distinct().joinToString("\n")
                }
            } else {
                val addrs = InetAddress.getAllByName(target)
                    .mapNotNull { it.hostAddress }.distinct()
                app.getString(R.string.dns_system_note) + "\n" + target + "\n" +
                    if (addrs.isEmpty()) app.getString(R.string.dns_no_records, target)
                    else addrs.joinToString("\n")
            }
        }
    }

    // IP 字面量判断：IPv4 逐段验 0–255（999.999 不是 IP，不能说无需解析），
    // IPv6 含冒号且能按字面量解析。
    private fun isIpLiteral(target: String): Boolean {
        if (target.contains(':')) {
            return runCatching { InetAddress.getByName(target) }.isSuccess
        }
        val parts = target.split('.')
        return parts.size == 4 && parts.all {
            it.isNotEmpty() && it.all(Char::isDigit) &&
                (it.toIntOrNull() ?: -1) in 0..255
        }
    }

    /**
     * DoH 查 A/AAAA，按类型独立成败：一个类型失败只记一行失败，
     * 保留另一个类型的结果；两个都抛异常才返回 null（改系统解析）。
     */
    private suspend fun dohQuery(target: String): List<String>? {
        val out = mutableListOf<String>()
        var anyResponse = false
        for (type in listOf("A", "AAAA")) {
            // 每类请求前查取消：A 查完被取消就不再发 AAAA
            // （HttpURLConnection 不响应协程取消）。
            coroutineContext[Job]?.let {
                if (it.isCancelled) throw CancellationException()
            }
            try {
                out += dohQueryType(target, type)
                anyResponse = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                out += app.getString(
                    R.string.dns_query_failed, type, e.readableMessage
                )
            }
        }
        return if (anyResponse) out else null
    }

    private fun dohQueryType(target: String, type: String): List<String> {
        val out = mutableListOf<String>()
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
            val json = JSONObject(readLimited(conn.inputStream, 64 * 1024))
            // Status 非 0（SERVFAIL/NXDOMAIN 等）不是「无记录」，要明说，
            // 不然查失败看着像域名没解析。
            val status = json.optInt("Status", 0)
            if (status != 0) {
                val name = when (status) {
                    1 -> "FORMERR"; 2 -> "SERVFAIL"; 3 -> "NXDOMAIN"
                    4 -> "NOTIMP"; 5 -> "REFUSED"; else -> "Status $status"
                }
                out += app.getString(R.string.dns_query_failed, type, name)
                return out
            }
            val answers = json.optJSONArray("Answer") ?: return out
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
                // TTL 缺失不编造 TTL 0（0 是真实值，意为不缓存）。
                val ttl = a.optInt("TTL", -1)
                out += label + "  " + data + if (ttl >= 0) "  TTL $ttl" else ""
            }
        } finally {
            conn.disconnect()
        }
        return out
    }

    /** 限读响应体：DoH 应答正常远小于上限，超限按该类型失败处理。 */
    private fun readLimited(input: InputStream, maxBytes: Int): String {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        input.use {
            while (true) {
                val n = it.read(buffer)
                if (n < 0) break
                if (out.size() + n > maxBytes) error("response too large")
                out.write(buffer, 0, n)
            }
        }
        return out.toString("UTF-8")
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
        // 先验目标，再查 busy 与 VPN。
        val target = utilityTarget(binding)
        if (!validUtilityTarget(target)) {
            showStatus(binding, getString(R.string.ping_invalid_target)); return
        }
        if (busyPrompt(binding)) return
        if (vpnBlocksDirectTest(binding, R.string.traceroute_vpn_on)) return
        runUtility(binding) {
            val addr = resolveUtility(target)
            val ip = addr.hostAddress ?: target
            val header = app.getString(R.string.traceroute_direct_note) + "\n" +
                if (ip == target) target else "$target ($ip)"
            val lines = mutableListOf(header)
            var reached = false
            var stopped = false
            var silent = 0
            for (ttl in 1..30) {
                coroutineContext[Job]?.let { if (it.isCancelled) throw CancellationException() }
                // 逐跳复检 VPN：追踪途中 VPN 开起来，后面的跳全是 TUN
                // 假象，整份结果作废明说，不把假路径当真路径交出去。
                if (vpnOn()) {
                    lines += app.getString(R.string.traceroute_vpn_changed)
                    stopped = true
                    break
                }
                val hop = pingHop(ip, ttl, coroutineContext[Job])
                    ?: return@runUtility app.getString(R.string.traceroute_unavailable)
                if (vpnOn()) {
                    lines += app.getString(R.string.traceroute_vpn_changed)
                    stopped = true
                    break
                }
                when {
                    hop.unreachable -> {
                        // ICMP 不可达：再往后探没有意义，停并标注。
                        lines += "$ttl  ${hop.from ?: "*"}  " +
                            app.getString(R.string.traceroute_destination_unreachable)
                        stopped = true
                    }
                    hop.from == null -> {
                        lines += "$ttl  *"
                        // 连续 6 跳无响应多半是中间网关不回 ICMP，再等下去
                        // 只是把用户晾着；停下并明说未到达。
                        if (++silent >= 6) stopped = true
                    }
                    else -> {
                        silent = 0
                        // 没有真实 RTT（中间跳 ICMP 不带 time=）就不显 ms，
                        // 不拿进程墙钟时间编造延时。
                        lines += if (hop.ms != null) {
                            val ms = String.format(Locale.US, "%.1f", hop.ms)
                            "$ttl  ${hop.from}  $ms ms"
                        } else {
                            "$ttl  ${hop.from}"
                        }
                        if (hop.reached) { reached = true; stopped = true }
                    }
                }
                val snapshot = lines.joinToString("\n")
                onMainDispatcher { currentBinding?.let { showStatus(it, snapshot) } }
                if (stopped) break
            }
            // 未到达且不是被不可达/VPN 变化截停（那两种已标注）才补未到达行：
            // 30 跳走完或连续 6 跳无响应。
            if (!reached && (!stopped || silent >= 6)) {
                lines += app.getString(R.string.traceroute_not_reached, lines.size - 1)
            }
            lines.joinToString("\n")
        }
    }

    /** 一跳结果：回复地址、真实 RTT（无则 null）、是否到达目标、是否不可达。 */
    private class Hop(
        val from: String?, val ms: Double?,
        val reached: Boolean, val unreachable: Boolean
    )

    /**
     * 一跳：ping -c 1 -t ttl。超时无回复 from 为 null；
     * ping 二进制起不来返回 null（外层明说）。
     * 到达须校验回复地址就是目标 IP：echo reply 来自别的地址
     * （NAT/任播改写等）不当到达，继续往后探。
     */
    private fun pingHop(ip: String, ttl: Int, job: Job?): Hop? {
        val binary = if (ip.contains(':')) "/system/bin/ping6" else "/system/bin/ping"
        val process = runCatching {
            ProcessBuilder(binary, "-c", "1", "-W", "1", "-t", ttl.toString(), ip)
                .redirectErrorStream(true).start()
        }.getOrNull() ?: return null
        job?.invokeOnCompletion { cause -> if (cause != null) process.destroy() }
        var from: String? = null
        var echoFrom: String? = null
        var unreachable = false
        var replyMs: Double? = null
        try {
            BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                reader.lineSequence().forEach { line ->
                    // 目标回复：64 bytes from 1.2.3.4: icmp_seq=1 ttl=.. time=.. ms
                    Regex("""bytes from (?:[^ (]+ \()?([0-9a-fA-F.:]+)\)?:""")
                        .find(line)?.let {
                            echoFrom = it.groupValues[1]
                            if (from == null) from = echoFrom
                            Regex("""time[=<]([0-9.]+) ?ms""").find(line)
                                ?.groupValues?.get(1)?.toDoubleOrNull()?.let { t -> replyMs = t }
                        }
                    // 中间跳：From 1.2.3.4 icmp_seq=1 Time to live exceeded
                    // （也可能带主机名：From host (1.2.3.4) ...）
                    // 不可达同形：From 1.2.3.4 icmp_seq=1 Destination Host Unreachable
                    if (from == null) {
                        Regex("""^[Ff]rom (?:[^ (]+ \()?([0-9a-fA-F.:]+)\)? """)
                            .find(line)?.let { from = it.groupValues[1] }
                    }
                    if ("unreachable" in line.lowercase(Locale.US)) {
                        unreachable = true
                    }
                }
            }
            process.waitFor()
        } catch (_: Exception) {
            process.destroy()
        }
        val reached = echoFrom != null && sameIp(echoFrom!!, ip)
        return Hop(from, replyMs, reached, unreachable && !reached)
    }

    // IP 字面量等值比较（IPv6 写法不一，先规范化再比）。
    private fun sameIp(a: String, b: String): Boolean {
        if (a.equals(b, ignoreCase = true)) return true
        val na = runCatching { InetAddress.getByName(a).hostAddress }.getOrNull()
        val nb = runCatching { InetAddress.getByName(b).hostAddress }.getOrNull()
        return na != null && na.equals(nb, ignoreCase = true)
    }

    // 端口扫描：常用端口 TCP 连接探活，直连不经节点（界面注明；VPN 开着
    // 时 TUN 全接、端口全开放是假的，先提示断开，见 vpnBlocksDirectTest）。
    // 并行扫、单端口 1.5 秒超时；开放列出，关闭/无响应只计数不刷屏。
    // 上方输入的端口不在常用表里时一并扫，排在最前。
    private fun doPortScan(binding: LayoutRouteQueryBinding) {
        // 先验目标/端口，再查 busy 与 VPN；非法端口明说，不静默丢掉
        // 用户填的端口只扫常用表（那是换个意思测）。
        val target = utilityTarget(binding)
        if (!validUtilityTarget(target)) {
            showStatus(binding, getString(R.string.ping_invalid_target)); return
        }
        val portText = binding.routeQueryPort.text.toString()
        val extra = if (portText.isBlank()) null else parsePort(portText)
        if (portText.isNotBlank() && extra == null) {
            showStatus(binding, getString(R.string.route_query_invalid_port)); return
        }
        if (busyPrompt(binding)) return
        if (vpnBlocksDirectTest(binding, R.string.port_scan_vpn_on)) return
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
                app.getString(R.string.port_scan_direct_note),
                if (ip == target) target else "$target ($ip)"
            )
            if (open.isEmpty()) {
                lines += app.getString(R.string.port_scan_none, ports.size)
            } else {
                for ((port, _, ms) in open) {
                    val service = portService(port)
                    lines += if (service != null) "$port  $service  ·  $ms ms"
                        else "$port  ·  $ms ms"
                }
            }
            lines += app.getString(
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
    // 目标进来前已 normalize（无凭据）；旧存量也重新 normalize 并按
    // 大小写不敏感去重，空目标丢弃，最多留 5 条。
    private fun recordHistory(binding: LayoutRouteQueryBinding, target: String, port: Int) {
        val arr = runCatching { JSONArray(DataStore.routeQueryHistoryJson) }.getOrElse { JSONArray() }
        val out = JSONArray()
        val seen = mutableSetOf<String>()
        out.put(JSONObject().put("t", target).put("p", port).put("at", System.currentTimeMillis()))
        seen += target.lowercase(Locale.US) + ":" + port
        for (i in 0 until arr.length()) {
            if (out.length() >= 5) break
            val o = arr.optJSONObject(i) ?: continue
            val oldTarget = normalizeTarget(o.optString("t"))
            if (oldTarget.isBlank()) continue
            val oldPort = o.optInt("p", 443).takeIf { it in 1..65535 } ?: 443
            if (!seen.add(oldTarget.lowercase(Locale.US) + ":" + oldPort)) continue
            out.put(
                JSONObject().put("t", oldTarget).put("p", oldPort)
                    .put("at", o.optLong("at"))
            )
        }
        DataStore.routeQueryHistoryJson = out.toString()
        renderHistory(binding)
    }

    // 最近查询紧凑卡片行：域名:端口左、时间右，行间分割线，点行回填。
    // 渲染同样过滤空目标、大小写不敏感去重、截断 5 条；无效时间
    // （缺失/为 0/远未来）不显 1970，留空。
    private fun renderHistory(binding: LayoutRouteQueryBinding) {
        val stored = DataStore.routeQueryHistoryJson
        val arr = runCatching { JSONArray(stored) }.getOrElse { JSONArray() }
        val entries = mutableListOf<Triple<String, Int, Long>>()
        val seen = mutableSetOf<String>()
        for (i in 0 until arr.length()) {
            if (entries.size >= 5) break
            val o = arr.optJSONObject(i) ?: continue
            val target = normalizeTarget(o.optString("t"))
            if (target.isBlank()) continue
            val port = o.optInt("p", 443).takeIf { it in 1..65535 } ?: 443
            if (!seen.add(target.lowercase(Locale.US) + ":" + port)) continue
            entries += Triple(target, port, o.optLong("at"))
        }
        // 清洗结果与存量不同就回写：旧版本存下的带凭据目标
        // （user:pass@）不能只在渲染时剥掉、原样长期躺在 kv 里。
        val cleaned = JSONArray().apply {
            for ((target, port, at) in entries) {
                put(JSONObject().put("t", target).put("p", port).put("at", at))
            }
        }.toString()
        if (cleaned != stored && !(stored.isBlank() && entries.isEmpty())) {
            DataStore.routeQueryHistoryJson = cleaned
        }
        binding.routeQueryRecentHeader.isVisible = entries.isNotEmpty()
        binding.routeQueryRecentCard.isVisible = entries.isNotEmpty()
        binding.routeQueryRecentList.removeAllViews()
        val ctx = requireContext()
        val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
        val now = System.currentTimeMillis()
        var first = true
        for ((target, port, at) in entries) {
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
                text = if (at in 1..now + 60_000) fmt.format(Date(at)) else ""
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
