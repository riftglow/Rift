package light.rift.ui

import android.os.Bundle
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import light.rift.R
import light.rift.core.utils.Socks5Tunnel
import light.rift.database.DataStore
import light.rift.databinding.LayoutUrlCheckBinding
import light.rift.ktx.onMainDispatcher
import light.rift.ktx.readableMessage
import light.rift.ktx.runOnDefaultDispatcher
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

/**
 * URL Check 页（242）：真实请求全链路追踪（DNS → 连接 → TLS → HTTP），
 * 标出在哪一步失败。与其它工具入口统一独立页面，不再是工具卡下拉。
 * 进页自动测一轮，「重新检测」再测。
 *
 * DNS 用系统解析单独测（与 DNS 泄露检测同一做法，FakeDNS 开时应返回
 * 198.18.x.x）；连接/TLS/HTTP 用 Socks5Tunnel 手动握手分步计时，
 * VPN 开时经 mixed 入站 SOCKS5，关时直连。目标
 * https://www.youtube.com/generate_204（204 空响应，不下载整页）。
 * 注意：App 自身流量默认不进 TUN，所以「连接」这一步不能拿裸 Socket
 * 直连目标 IP 测（那样走直连，还会被 Fake-IP 误导），必须经代理。
 */
class UrlCheckActivity : ThemedActivity() {

    private lateinit var binding: LayoutUrlCheckBinding
    private var testJob: Job? = null
    private var testing = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = LayoutUrlCheckBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.apply {
            setTitle(R.string.url_check_test)
            subtitle = getString(
                if (DataStore.serviceState.connected) R.string.url_check_via_node
                else R.string.url_check_direct
            )
            setDisplayHomeAsUpEnabled(true)
            setHomeAsUpIndicator(R.drawable.baseline_arrow_back_24)
        }
        binding.urlCheckRetest.setOnClickListener { doTest() }
        doTest()
    }

    override fun onStop() {
        // 切后台即取消，不在后台空跑占流量（旧卡片版行为，242 迁移补回）。
        testJob?.cancel()
        super.onStop()
    }

    override fun onDestroy() {
        testJob?.cancel()
        super.onDestroy()
    }

    private fun doTest() {
        if (testing) return
        testing = true
        binding.urlCheckRetest.alpha = 0.5f
        binding.urlCheckResult.text = getString(R.string.egress_check_testing)
        testJob = runOnDefaultDispatcher {
            try {
                val result = try {
                    checkUrlCheck()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    getString(R.string.egress_check_error, e.readableMessage)
                }
                onMainDispatcher { binding.urlCheckResult.text = result }
            } finally {
                // 切后台取消后 onMainDispatcher 抛 CancellationException，
                // testing 不复位就永久卡「检测中」（247 M1）。
                withContext(NonCancellable) {
                    onMainDispatcher {
                        testing = false
                        binding.urlCheckRetest.alpha = 1f
                    }
                }
            }
        }
    }

    private fun checkUrlCheck(): String {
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

        // 2. 连接前先探 mixed 入站（VPN 开时）：入站没起来就直接报
        // 连接失败，不把直连结果误标为节点结果。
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
}
