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
import libcore.Libcore
import org.json.JSONObject
import java.util.Locale
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

class NetworkFragment : NamedFragment(R.layout.layout_network) {

    override fun name0() = app.getString(R.string.tools_network)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val binding = LayoutNetworkBinding.bind(view)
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
            doUrlCheck(binding)
        }
        binding.streamingTest.setOnClickListener {
            doStreamingCheck(binding)
        }
        binding.toolsRunAll.setOnClickListener { doRunAll(binding) }
        // 切页回来时按钮态与在跑任务对齐，不出现看着能点点了没反应。
        setTestsEnabled(binding, !testRunning)
    }

    override fun onPause() {
        // 长任务（最长半分钟起）切页即取消，不在后台空跑占流量。
        testJob?.cancel()
        super.onPause()
    }

    // 一键与单项共用一把锁：并发会互相覆盖结果、重复打流量。
    private var testRunning = false
    private var testJob: Job? = null

    private fun setTestsEnabled(binding: LayoutNetworkBinding, enabled: Boolean) {
        setStartEnabled(binding.urlCheckTest, enabled)
        setStartEnabled(binding.streamingTest, enabled)
        setStartEnabled(binding.toolsRunAll, enabled)
    }

    // 一键全部：依次串联 STUN / 网络质量 / URL / 流媒体四项真实检测，
    // 结果汇总在一处；未连接时网络质量跳过并注明，其余照常（直连口径
    // 各卡已有注明）。任一项失败不中断后面的。
    private fun doRunAll(binding: LayoutNetworkBinding) {
        if (testRunning) return
        testRunning = true
        setTestsEnabled(binding, false)
        binding.toolsRunAllResult.isVisible = true
        val mainActivity = requireActivity() as MainActivity
        val out = StringBuilder()
        val steps: List<Pair<Int, suspend () -> String>> = listOf(
            R.string.stun_test to {
                // STUN 从 UI 进程直连 UDP，不经节点，注明口径（同 Ping/DNS）。
                val probe = Libcore.stunTest("stun.voipgate.com:3478")
                val note = getString(R.string.stun_direct_note)
                if (probe!!.success) note + "\n" + probe.text
                else error(note + "\n" + probe.text)
            },
            R.string.network_quality_diagnosis to {
                if (!DataStore.serviceState.connected) {
                    getString(R.string.tools_run_all_skipped)
                } else {
                    val obj = JSONObject(
                        mainActivity.networkQualityTest("", "", true, 20, false)
                    )
                    getString(R.string.network_quality_ms, obj.optInt("idle_latency_ms")) +
                        " · ↓ " + String.format(
                            Locale.US, "%.2f Mbps",
                            obj.optLong("download_capacity_bps") / 1_000_000.0
                        ) + " · ↑ " + String.format(
                            Locale.US, "%.2f Mbps",
                            obj.optLong("upload_capacity_bps") / 1_000_000.0
                        )
                }
            },
            R.string.url_check_test to { checkUrlCheck() },
            R.string.streaming_test to {
                if (DataStore.serviceState.connected && !StreamingUnlock.probeNodeAlive()) {
                    getString(R.string.streaming_node_down)
                } else {
                    val results = StreamingUnlock.checkAll()
                    val available =
                        results.count { it.state == StreamingUnlock.State.AVAILABLE }
                    val restricted =
                        results.count { it.state == StreamingUnlock.State.RESTRICTED }
                    val mode = getString(
                        if (DataStore.serviceState.connected) R.string.url_check_via_node
                        else R.string.url_check_direct
                    )
                    getString(
                        R.string.streaming_summary, available, restricted,
                        results.size - available - restricted, mode
                    )
                }
            },
        )
        testJob = runOnLifecycleDispatcher {
          try {
            for ((titleRes, block) in steps) {
                coroutineContext[Job]!!.ensureActive()
                onMainDispatcher {
                    if (isAdded) {
                        binding.toolsRunAllResult.text =
                            out.toString() + getString(
                                R.string.tools_run_all_running, getString(titleRes)
                            )
                    }
                }
                val result = try {
                    block()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    getString(R.string.egress_check_error, e.readableMessage)
                }
                out.appendLine("【" + getString(titleRes) + "】")
                out.appendLine(result)
                out.appendLine()
                onMainDispatcher {
                    if (isAdded) binding.toolsRunAllResult.text = out.toString()
                }
            }
            onMainDispatcher {
                if (isAdded) {
                    binding.toolsRunAllResult.text =
                        out.toString() + getString(R.string.tools_run_all_done)
                    scrollCardBottomIntoView(binding.toolsRunAll)
                }
            }
          } finally {
            testRunning = false
            withContext(NonCancellable) {
                onMainDispatcher { if (isAdded) setTestsEnabled(binding, true) }
            }
          }
        }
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
    // 这里手动换色（启用白字、禁用灰；按钮已全色块焦糖橙），不然检测中看着还能点。
    private fun setStartEnabled(button: TextView, enabled: Boolean) {
        button.isEnabled = enabled
        button.setTextColor(
            ContextCompat.getColor(
                requireContext(),
                if (enabled) android.R.color.white else android.R.color.darker_gray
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
    private fun doUrlCheck(binding: LayoutNetworkBinding) {
        if (testRunning) return
        testRunning = true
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
            onMainDispatcher {
                if (!isAdded) return@onMainDispatcher
                binding.urlCheckResult.text = result
                scrollCardBottomIntoView(binding.urlCheckTest)
            }
          } finally {
            testRunning = false
            withContext(NonCancellable) {
                onMainDispatcher { if (isAdded) setTestsEnabled(binding, true) }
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
    private fun doStreamingCheck(binding: LayoutNetworkBinding) {
        if (testRunning) return
        testRunning = true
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
            onMainDispatcher {
                if (!isAdded) return@onMainDispatcher
                val (results, error) = result
                if (results == null) {
                    binding.streamingResult.text = error
                    scrollCardBottomIntoView(binding.streamingTest)
                    return@onMainDispatcher
                }
                val available = results.count { it.state == StreamingUnlock.State.AVAILABLE }
                val restricted = results.count { it.state == StreamingUnlock.State.RESTRICTED }
                val unavailable = results.size - available - restricted
                val mode = getString(
                    if (DataStore.serviceState.connected) R.string.url_check_via_node else R.string.url_check_direct
                )
                binding.streamingResult.text = getString(
                    R.string.streaming_summary, available, restricted, unavailable, mode
                )
                binding.streamingResultList.isVisible = true
                for (r in results) {
                    val row = TextView(requireContext()).apply {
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
                                requireContext(),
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
                scrollCardBottomIntoView(binding.streamingTest)
            }
          } finally {
            testRunning = false
            withContext(NonCancellable) {
                onMainDispatcher { if (isAdded) setTestsEnabled(binding, true) }
            }
          }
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
