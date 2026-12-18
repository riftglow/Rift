package light.rift.ui

import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import light.rift.R
import light.rift.core.utils.Socks5Tunnel
import light.rift.database.DataStore
import light.rift.databinding.LayoutNetworkBinding
import light.rift.ktx.app
import light.rift.ktx.onMainDispatcher
import light.rift.ktx.readableMessage
import light.rift.ktx.runOnLifecycleDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

class NetworkFragment : NamedFragment(R.layout.layout_network) {

    override fun name0() = app.getString(R.string.tools_network)

    // 当前 view 的 binding：检测跑在 fragment 生命周期里，view 可先销毁重建，
    // 完成/取消只渲染当前 view。写旧 binding 看不见，还会让新页按钮永久禁用。
    private var currentBinding: LayoutNetworkBinding? = null

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val binding = LayoutNetworkBinding.bind(view)
        currentBinding = binding
        binding.stunTest.setOnClickListener {
            startActivity(Intent(requireContext(), StunActivity::class.java))
        }
        // -123：网络质量诊断入口改到独立卡片（layout_network.xml 的 networkQualityStart
        // 按钮）。之前是 NAT 卡按钮行里的小 pill，用户在 WebRTC 卡没看到入口；
        // 独立成卡后一眼可见。启动的仍是 A7 的 NetworkQualityActivity。
        binding.networkQualityStart.setOnClickListener {
            startActivity(Intent(requireContext(), NetworkQualityActivity::class.java))
        }
        binding.urlCheckTest.setOnClickListener {
            doUrlCheck()
        }
        binding.streamingTest.setOnClickListener {
            doStreamingCheck()
        }
        // 切页回来/view 重建时按钮与结果区跟在跑任务对齐：
        // 在跑就禁用 + 结果区“检测中”，已出结果（完成/已取消）就把结果摆回来，
        // 不出现看着能点点了没反应、或结果停在“检测中”。
        setTestsEnabled(binding, !testRunning)
        syncResults(binding)
    }

    override fun onDestroyView() {
        currentBinding = null
        super.onDestroyView()
    }

    override fun onPause() {
        // 长任务切页即取消，不在后台空跑占流量。
        testJob?.cancel()
        super.onPause()
    }

    // 单项检测共用一把锁：并发会互相覆盖结果、重复打流量。
    private var testRunning = false
    private var testJob: Job? = null

    // 轮次号：旧一轮 finally 清 testRunning 后、排队的主线程启用
    // 按钮块执行前，用户可能已点开新一轮——启用前核对轮次，
    // 不把新一轮刚禁用的按钮又启用。
    private var testGeneration = 0

    // 在跑的是哪一项 + 两项已出的结果：view 重建时 syncResults 按此同步，
    // 完成/取消落在无 view 的间隙里也不丢。
    private enum class RunningTest { URL, STREAMING }
    private var runningTest: RunningTest? = null
    private var urlResultText: String? = null
    private var streamingResults: List<StreamingUnlock.Result>? = null
    private var streamingErrorText: String? = null
    // 流媒体结果是在哪种模式下测的，随结果一起存：重渲染时
    // VPN 可能已开关，按当前状态现算会把旧结果标错模式。
    private var streamingModeText: String? = null

    /** 把在跑/已出的结果同步到（重建后的）当前 view，不滚动。 */
    private fun syncResults(binding: LayoutNetworkBinding) {
        when {
            runningTest == RunningTest.URL -> {
                binding.urlCheckResult.isVisible = true
                binding.urlCheckResult.text = getString(R.string.egress_check_testing)
            }
            urlResultText != null -> {
                binding.urlCheckResult.isVisible = true
                binding.urlCheckResult.text = urlResultText
            }
        }
        when {
            runningTest == RunningTest.STREAMING -> {
                binding.streamingResult.isVisible = true
                binding.streamingResult.text = getString(R.string.egress_check_testing)
                binding.streamingResultList.isVisible = false
            }
            streamingResults != null || streamingErrorText != null ->
                renderStreaming(
                    binding, streamingResults, streamingErrorText, streamingModeText
                )
        }
    }

    private fun setTestsEnabled(binding: LayoutNetworkBinding, enabled: Boolean) {
        setStartEnabled(binding.urlCheckTest, enabled)
        setStartEnabled(binding.streamingTest, enabled)
    }

    // 诊断结果填进去、卡片变高后，把卡片底部滚到可见区（2026-11-21 -44，2026-11-22 -49/-50）：
    // 测试跑完文字变长，卡片底部会滑出屏幕，之前得用户手动追着滑。
    // -49 改动：只滚结果文字不够，卡片最底下的"开始"按钮还在屏外，
    // 所以滚的目标改成卡片底部的"开始"按钮（卡片里最低的元素），
    // 滚它进来，整张卡片（结果＋按钮）就都可见了。
    // -50 教训：-49 用 doOnLayout 滚按钮是错的——按钮本身没变高，
    // doOnLayout 在它已布局好时立刻执行，拿的是结果还没长出来之前
    // 的旧位置，滚得不够，反而比 -44 露得更少。改成 post，等这一帧
    // 布局量完（按钮落到最终位置）再滚。
    // requestRectangleOnScreen 只在目标被挡住时才滚，已经在屏里的不动，不会乱跳。
    private fun scrollCardBottomIntoView(buttonView: View) {
        buttonView.post {
            // 按钮下方再多留 24dp，让按钮不贴着屏幕底边（2026-11-22 -51）：
            // -50 只把按钮滚到刚好可见，按钮底边贴着屏边，看着还差一点点。
            val extra = (24 * buttonView.resources.displayMetrics.density).toInt()
            buttonView.requestRectangleOnScreen(
                Rect(0, 0, buttonView.width, buttonView.height + extra), false
            )
        }
    }

    // “开始”已改成 TextView 药丸（2026-11-15，0.2.29）：TextView 禁用时字色不会自动变灰，
    // 这里手动换色（启用深焦糖字、禁用灰；淡焦糖小药丸），不然检测中看着还能点。
    private fun setStartEnabled(button: TextView, enabled: Boolean) {
        button.isEnabled = enabled
        button.setTextColor(
            ContextCompat.getColor(
                button.context,
                if (enabled) R.color.color_rift_button_light_text else android.R.color.darker_gray
            )
        )
    }

    // URL Check 诊断：真实请求全链路追踪（DNS → 连接 → TLS → HTTP），
    // 标出在哪一步失败。DNS 用系统解析单独测（与 DNS 泄露检测同一做法，
    // FakeDNS 开时应返回 198.18.x.x）；连接/TLS/HTTP 用 Socks5Tunnel 手动握手
    // 分步计时，VPN 开时经 mixed 入站 SOCKS5，关时直连。
    // 目标是 https://www.youtube.com/generate_204（Android 探活端点，
    // 204 空响应，不下载整页），与首页同属一个 CDN。
    // 注意：App 自身流量默认不进 TUN，所以“连接”这一步不能拿裸 Socket
    // 直连目标 IP 测（那样走直连，还会被 Fake-IP 误导），必须经代理。
    private fun doUrlCheck() {
        if (testRunning) return
        val binding = currentBinding ?: return
        testRunning = true
        val generation = ++testGeneration
        runningTest = RunningTest.URL
        urlResultText = null
        setTestsEnabled(binding, false)
        binding.urlCheckResult.isVisible = true
        binding.urlCheckResult.text = getString(R.string.egress_check_testing)
        testJob = runOnLifecycleDispatcher {
          try {
            val result = try {
                checkUrlCheck()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                getString(R.string.egress_check_error, e.readableMessage)
            }
            urlResultText = result
            onMainDispatcher {
                val current = currentBinding ?: return@onMainDispatcher
                if (!isAdded) return@onMainDispatcher
                current.urlCheckResult.isVisible = true
                current.urlCheckResult.text = result
                scrollCardBottomIntoView(current.urlCheckTest)
            }
          } catch (e: CancellationException) {
            // onPause 取消：结果区写已取消，不停在“检测中”。
            // 后台取文案走 app.getString：fragment 可能已 detach，
            // getString 会抛错把取消文案吞掉。
            urlResultText = app.getString(R.string.route_query_cancelled)
            withContext(NonCancellable) {
                onMainDispatcher {
                    val current = currentBinding ?: return@onMainDispatcher
                    if (!isAdded) return@onMainDispatcher
                    current.urlCheckResult.isVisible = true
                    current.urlCheckResult.text = urlResultText
                }
            }
            throw e
          } finally {
            // 只收自己这一轮：新一轮已开跑时不清除它的在跑标记、
            // 不启用它刚禁用的按钮。
            if (generation == testGeneration) {
                testRunning = false
                runningTest = null
            }
            withContext(NonCancellable) {
                onMainDispatcher {
                    if (generation != testGeneration || testRunning) {
                        return@onMainDispatcher
                    }
                    val current = currentBinding ?: return@onMainDispatcher
                    if (isAdded) setTestsEnabled(current, true)
                }
            }
          }
        }
    }

    private suspend fun checkUrlCheck(): String {
        coroutineContext[Job]!!.ensureActive()
        val host = "www.youtube.com"
        val url = "https://$host/generate_204"
        val connected = DataStore.serviceState.connected
        val mode = getString(if (connected) R.string.url_check_via_node else R.string.url_check_direct)
        val out = StringBuilder()
        out.appendLine(getString(R.string.url_check_target, url))
        val totalStart = SystemClock.elapsedRealtime()

        // 1. DNS 解析（系统解析，优先 IPv4；与 DNS 泄露检测同一做法）。
        val dnsStart = SystemClock.elapsedRealtime()
        var resolvedIp: String? = null
        var dnsError: String? = null
        try {
            val addresses = InetAddress.getAllByName(host)
            resolvedIp = addresses.firstOrNull { it is Inet4Address }?.hostAddress
                ?: addresses.firstOrNull()?.hostAddress
        } catch (e: Exception) {
            dnsError = e.readableMessage
        }
        val dnsMs = SystemClock.elapsedRealtime() - dnsStart
        if (resolvedIp == null) {
            out.appendLine(getString(R.string.url_check_step_dns_failed, dnsError ?: getString(R.string.egress_check_unknown)))
            out.append(getString(R.string.url_check_conclusion_dns))
            return out.toString()
        }
        val isFakeIp = resolvedIp.startsWith("198.18.") || resolvedIp.startsWith("198.19.")
        val dnsShown = if (isFakeIp) {
            "$resolvedIp（${getString(R.string.dns_leak_fake_ip_on)}）"
        } else {
            resolvedIp
        }
        out.appendLine(getString(R.string.url_check_step_dns_ok, dnsShown, dnsMs))

        // 2. 连接前先探 mixed 入站（VPN 开时），沿用 EgressIp 的做法：
        // 入站没起来就直接报连接失败，不把直连结果误标为节点结果。
        if (connected) {
            try {
                Socket().use {
                    it.connect(InetSocketAddress("127.0.0.1", DataStore.mixedPort), 2000)
                }
            } catch (_: Exception) {
                out.appendLine(
                    getString(
                        R.string.url_check_step_connect_failed,
                        mode,
                        getString(R.string.egress_check_mixed_unready)
                    )
                )
                out.append(getString(R.string.url_check_conclusion_connect))
                return out.toString()
            }
        }

        // 3. 连接 / TLS / HTTP：Socks5Tunnel 手动握手，分步计时。
        // -26 的 OkHttp + java.net.socks.* 系统属性在安卓上不工作
        // （SocksSocketImpl 不读这俩属性，拿 user.name 加空密码去认证，
        // 连着 VPN 时连接步直接报 "SOCKS : authentication failed"），改手动握手。
        val connectStart = SystemClock.elapsedRealtime()
        val socket = try {
            Socks5Tunnel.connect(host, 443, 10000)
        } catch (e: Exception) {
            out.appendLine(getString(R.string.url_check_step_connect_failed, mode, e.readableMessage))
            out.append(getString(R.string.url_check_conclusion_connect))
            return out.toString()
        }
        val connectMs = SystemClock.elapsedRealtime() - connectStart
        out.appendLine(getString(R.string.url_check_step_connect_ok, mode, connectMs))
        var tlsDone = false
        try {
            socket.use {
                val tlsStart = SystemClock.elapsedRealtime()
                val ssl = Socks5Tunnel.startTls(it, host, 443, 10000)
                val tlsMs = SystemClock.elapsedRealtime() - tlsStart
                tlsDone = true
                out.appendLine(getString(R.string.url_check_step_tls_ok, tlsMs))
                ssl.use {
                    val httpStart = SystemClock.elapsedRealtime()
                    val code = Socks5Tunnel.getStatus(it, host, "/generate_204")
                    val httpMs = SystemClock.elapsedRealtime() - httpStart
                    if (code in 200..399) {
                        out.appendLine(getString(R.string.url_check_step_http_ok, code, httpMs))
                        out.append(
                            getString(
                                R.string.url_check_conclusion_ok,
                                SystemClock.elapsedRealtime() - totalStart
                            )
                        )
                    } else {
                        out.appendLine(getString(R.string.url_check_step_http_failed, "HTTP $code"))
                        out.append(getString(R.string.url_check_conclusion_http))
                    }
                }
            }
        } catch (e: Exception) {
            // 按走到哪一步来定失败步骤。
            if (!tlsDone) {
                out.appendLine(getString(R.string.url_check_step_tls_failed, e.readableMessage))
                out.append(getString(R.string.url_check_conclusion_tls))
            } else {
                out.appendLine(getString(R.string.url_check_step_http_failed, e.readableMessage))
                out.append(getString(R.string.url_check_conclusion_http))
            }
        }
        return out.toString()
    }

    // 流媒体解锁（0.2.29 -26）：11 个服务并行探，结果按表顺序排。
    private fun doStreamingCheck() {
        if (testRunning) return
        val binding = currentBinding ?: return
        testRunning = true
        val generation = ++testGeneration
        runningTest = RunningTest.STREAMING
        streamingResults = null
        streamingErrorText = null
        streamingModeText = null
        // 本轮实际走的模式先记下，结果出来时随结果一起存。
        val modeText = app.getString(
            if (DataStore.serviceState.connected) R.string.url_check_via_node
            else R.string.url_check_direct
        )
        setTestsEnabled(binding, false)
        binding.streamingResult.isVisible = true
        binding.streamingResult.text = getString(R.string.egress_check_testing)
        binding.streamingResultList.isVisible = false
        binding.streamingResultList.removeAllViews()
        testJob = runOnLifecycleDispatcher {
          try {
            val result: Pair<List<StreamingUnlock.Result>?, String?> = try {
                // VPN 连着时先探节点活否：不通则整卡判节点连不上，不再逐个探服务。
                // 直连模式无节点可判，跳过这一步（cp.cloudflare.com 不通即无网，
                // 各服务自会报不可用，不误标为节点问题）。
                if (DataStore.serviceState.connected && !StreamingUnlock.probeNodeAlive()) {
                    null to getString(R.string.streaming_node_down)
                } else {
                    StreamingUnlock.checkAll() to null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null to getString(R.string.egress_check_error, e.readableMessage)
            }
            streamingResults = result.first
            streamingErrorText = result.second
            streamingModeText = if (result.first != null) modeText else null
            onMainDispatcher {
                val current = currentBinding ?: return@onMainDispatcher
                if (!isAdded) return@onMainDispatcher
                renderStreaming(
                    current, result.first, result.second, streamingModeText
                )
                scrollCardBottomIntoView(current.streamingTest)
            }
          } catch (e: CancellationException) {
            // onPause 取消：结果区写已取消，不停在“检测中”（同 doUrlCheck）。
            // 后台取文案走 app.getString，防 detach 竞态吞掉取消文案。
            streamingResults = null
            streamingModeText = null
            streamingErrorText = app.getString(R.string.route_query_cancelled)
            withContext(NonCancellable) {
                onMainDispatcher {
                    val current = currentBinding ?: return@onMainDispatcher
                    if (!isAdded) return@onMainDispatcher
                    renderStreaming(current, null, streamingErrorText, null)
                }
            }
            throw e
          } finally {
            // 只收自己这一轮（同 doUrlCheck）：新一轮已开跑时
            // 不清除它的在跑标记、不启用它刚禁用的按钮。
            if (generation == testGeneration) {
                testRunning = false
                runningTest = null
            }
            withContext(NonCancellable) {
                onMainDispatcher {
                    if (generation != testGeneration || testRunning) {
                        return@onMainDispatcher
                    }
                    val current = currentBinding ?: return@onMainDispatcher
                    if (isAdded) setTestsEnabled(current, true)
                }
            }
          }
        }
    }

    /** 流媒体结果渲染到给定 view（完成时是当前 view，重建同步时是新 view）。 */
    private fun renderStreaming(
        binding: LayoutNetworkBinding,
        results: List<StreamingUnlock.Result>?,
        error: String?,
        modeText: String?,
    ) {
        binding.streamingResult.isVisible = true
        binding.streamingResultList.removeAllViews()
        if (results == null) {
            binding.streamingResult.text = error
            binding.streamingResultList.isVisible = false
            return
        }
        val available = results.count { it.state == StreamingUnlock.State.AVAILABLE }
        val restricted = results.count { it.state == StreamingUnlock.State.RESTRICTED }
        val unavailable = results.size - available - restricted
        // 用随结果存下的 mode，不按当前连接状态现算。
        val mode = modeText ?: app.getString(
            if (DataStore.serviceState.connected) R.string.url_check_via_node
            else R.string.url_check_direct
        )
        binding.streamingResult.text = getString(
            R.string.streaming_summary, available, restricted, unavailable, mode
        )
        binding.streamingResultList.isVisible = true
        for (r in results) {
            val row = TextView(binding.root.context).apply {
                text = getString(
                    R.string.streaming_row,
                    r.service.name,
                    stateText(r.state),
                    r.latencyMs,
                    when (r.verdict) {
                        StreamingUnlock.Verdict.PRIMARY_ISSUE ->
                            getString(R.string.streaming_primary_issue, r.fallbackCode)
                        StreamingUnlock.Verdict.ADDRESS_UNREACHABLE ->
                            getString(R.string.streaming_node_ok_address_down)
                        StreamingUnlock.Verdict.NONE -> r.detail
                    },
                )
                textSize = 13f
                setTextColor(
                    ContextCompat.getColor(
                        binding.root.context,
                        when (r.state) {
                            StreamingUnlock.State.AVAILABLE -> R.color.color_rift_success
                            StreamingUnlock.State.RESTRICTED -> R.color.color_rift_accent
                            StreamingUnlock.State.UNAVAILABLE -> R.color.color_rift_danger
                        }
                    )
                )
            }
            binding.streamingResultList.addView(row)
        }
    }

    private fun stateText(state: StreamingUnlock.State): String {
        return getString(
            when (state) {
                StreamingUnlock.State.AVAILABLE -> R.string.streaming_available
                StreamingUnlock.State.RESTRICTED -> R.string.streaming_restricted
                StreamingUnlock.State.UNAVAILABLE -> R.string.streaming_unavailable
            }
        )
    }
}
