package light.rift.ui

import android.os.Bundle
import android.os.SystemClock
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.view.View
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import light.rift.R
import light.rift.core.utils.Socks5Tunnel
import light.rift.database.DataStore
import light.rift.databinding.LayoutLeakCheckBinding
import light.rift.ktx.app
import light.rift.ktx.onMainDispatcher
import light.rift.ktx.readableMessage
import light.rift.ktx.runOnLifecycleDispatcher

/**
 * 统一泄露检测页（工具页新标签，网络标签之后）：
 * DNS / WebRTC / IPv6 / 出口 IP 四项并行跑，每项给状态 + 详情 +
 * 一行修复提示（点名要改的设置），不写说明段落。详情首行是 verdict，
 * 下面是证据行（-158 全量移植：网络页三张卡的详情行原样搬进来）。探针见 LeakChecks。
 * 检测中禁用开始按钮（NetworkFragment.setStartEnabled 同一做法：
 * TextView 禁用时字色不会自动变灰，手动换色）。
 */
class LeakCheckFragment : NamedFragment(R.layout.layout_leak_check) {

    override fun name0() = app.getString(R.string.leak_check_title)

    private var checking = false

    // 出口 IP 行的点按测速状态（网络页出口自检卡原样搬过来，-158）：
    // egressRow 是那行的三个控件；egressDetailBase 是不含测速行的详情原文，
    // egressSpeedLine 是测速行当前内容（初始“点 IP 测速”，点后变“测速中…”再变结果）。
    private var egressRow: Row? = null
    private var egressDetailBase: String? = null
    private var egressIp: String? = null
    private var egressSpeedLine: String? = null
    private var speedTesting = false

    /** 一行检测项的三个控件。 */
    private data class Row(val status: TextView, val detail: TextView, val hint: TextView)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val binding = LayoutLeakCheckBinding.bind(view)
        egressRow = rows(binding)[3]
        binding.leakCheckStart.setOnClickListener { runChecks(binding) }
    }

    private fun rows(binding: LayoutLeakCheckBinding) = listOf(
        Row(binding.leakDnsStatus, binding.leakDnsDetail, binding.leakDnsHint),
        Row(binding.leakWebrtcStatus, binding.leakWebrtcDetail, binding.leakWebrtcHint),
        Row(binding.leakIpv6Status, binding.leakIpv6Detail, binding.leakIpv6Hint),
        Row(binding.leakEgressStatus, binding.leakEgressDetail, binding.leakEgressHint),
    )

    private fun runChecks(binding: LayoutLeakCheckBinding) {
        if (checking) return
        checking = true
        setStartEnabled(binding, false)
        binding.leakSummary.isVisible = false
        // 四项先置“检测中…”。
        for (row in rows(binding)) {
            row.status.text = getString(R.string.egress_check_testing)
            row.status.setTextColor(
                ContextCompat.getColor(requireContext(), android.R.color.darker_gray)
            )
            row.detail.isVisible = false
            row.hint.isVisible = false
        }
        // A12：MainActivity 引用在主线程取好再进后台协程，
        // 后台里调 requireActivity 可能在 detach 时抛错。
        val activity = requireActivity() as MainActivity
        runOnLifecycleDispatcher {
            val items: List<LeakChecks.Item>? = try {
                coroutineScope {
                    // 出口查询四项里三项共用（DNS 对照、WebRTC 对照、出口项本身），
                    // 只发一次；STUN 探针与它并行跑，不串行等。耗时随查询一起记，
                    // 出口项详情里显示“数据来源 + 请求耗时”。
                    val egressDeferred = async(Dispatchers.IO) {
                        val start = SystemClock.elapsedRealtime()
                        val json = runCatching { EgressIp.queryJson() }.getOrNull()
                        json to (SystemClock.elapsedRealtime() - start)
                    }
                    val dnsDeferred = async(Dispatchers.IO) {
                        LeakChecks.dnsItem(LeakChecks.checkDns())
                    }
                    val ipv6Deferred = async(Dispatchers.IO) { LeakChecks.ipv6Item() }
                    val probeDeferred = async(Dispatchers.IO) { LeakChecks.probeWebrtc() }
                    // WebRTC 的两路附加取数与探针并行跑（网络页旧卡同一做法）：
                    // NAT 类型走核心 Go StunNATTest，经由节点是 routeMatch 离线复算，
                    // 各有自己的超时，总耗时有界；取不到时对应行显示“未测出/未知”，不阻塞 verdict。
                    val outboundDeferred = async(Dispatchers.IO) {
                        LeakChecks.fetchStunOutbound(activity)
                    }
                    val natDeferred = async(Dispatchers.IO) {
                        LeakChecks.fetchNatType(activity)
                    }
                    val webrtcDeferred = async(Dispatchers.IO) {
                        LeakChecks.webrtcItem(
                            probeDeferred.await(),
                            egressDeferred.await().first?.optString("query")?.ifBlank { null },
                            outboundDeferred.await(),
                            natDeferred.await()
                        )
                    }
                    val egressItemDeferred = async(Dispatchers.IO) {
                        val (json, elapsed) = egressDeferred.await()
                        LeakChecks.egressItem(json, elapsed)
                    }
                    listOf(
                        dnsDeferred.await(),
                        webrtcDeferred.await(),
                        ipv6Deferred.await(),
                        egressItemDeferred.await()
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            onMainDispatcher {
                if (!isAdded) return@onMainDispatcher
                checking = false
                setStartEnabled(binding, true)
                if (items == null) {
                    binding.leakSummary.isVisible = true
                    binding.leakSummary.text = getString(R.string.leak_check_failed)
                    return@onMainDispatcher
                }
                for ((row, item) in rows(binding).zip(items)) {
                    renderRow(row, item)
                }
                val pass = items.count { it.status == LeakChecks.Status.PASS }
                val fail = items.count { it.status == LeakChecks.Status.FAIL }
                binding.leakSummary.isVisible = true
                binding.leakSummary.text = if (fail == 0 && pass == items.size) {
                    getString(R.string.leak_summary_all_pass)
                } else {
                    getString(R.string.leak_summary, pass, items.size, fail)
                }
                binding.leakSummary.setTextColor(
                    ContextCompat.getColor(
                        requireContext(),
                        if (fail == 0 && pass == items.size) R.color.color_rift_success
                        else R.color.color_rift_accent
                    )
                )
            }
        }
    }

    private fun renderRow(row: Row, item: LeakChecks.Item) {
        row.status.text = getString(
            when (item.status) {
                LeakChecks.Status.PASS -> R.string.leak_status_pass
                LeakChecks.Status.FAIL -> R.string.leak_status_fail
                LeakChecks.Status.WARN -> R.string.leak_status_warn
                LeakChecks.Status.UNKNOWN -> R.string.leak_status_unknown
            }
        )
        row.status.setTextColor(
            ContextCompat.getColor(
                requireContext(),
                when (item.status) {
                    LeakChecks.Status.PASS -> R.color.color_rift_success
                    LeakChecks.Status.FAIL -> R.color.color_rift_danger
                    LeakChecks.Status.WARN -> R.color.color_rift_accent
                    LeakChecks.Status.UNKNOWN -> android.R.color.darker_gray
                }
            )
        )
        row.detail.text = item.detail
        row.detail.isVisible = true
        row.hint.isVisible = !item.hint.isNullOrBlank()
        row.hint.text = item.hint
        // 出口 IP 行：IP 下划线可点，点按测速（网络页出口自检卡原样搬过来，-158）。
        // 测速行是详情末尾一行：初始“点 IP 测速”，点后变“测速中…”再变结果。
        if (item.ip != null) {
            egressDetailBase = item.detail
            egressIp = item.ip
            egressSpeedLine = getString(R.string.egress_speed_tap_hint)
            renderEgressDetail(row)
        }
    }

    /** 出口详情 + 测速行：IP 上挂可点 span（只下划线，不改字色，跟详情同色）。 */
    private fun renderEgressDetail(row: Row) {
        val base = egressDetailBase ?: return
        val ip = egressIp ?: return
        val text = buildString {
            append(base)
            egressSpeedLine?.let { append("\n"); append(it) }
        }
        val spanned = SpannableStringBuilder(text)
        val start = text.indexOf(ip)
        if (start >= 0) {
            spanned.setSpan(
                IpClickSpan { onEgressIpClicked() },
                start, start + ip.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        row.detail.text = spanned
        row.detail.movementMethod = LinkMovementMethod.getInstance()
    }

    /** 点 IP 用的 span：默认 ClickableSpan 会把字改成链接色，这里只加下划线。 */
    private class IpClickSpan(private val onClick: () -> Unit) : ClickableSpan() {
        override fun onClick(widget: View) = onClick()
        override fun updateDrawState(ds: TextPaint) {
            ds.isUnderlineText = true
        }
    }

    private fun onEgressIpClicked() {
        val row = egressRow ?: return
        if (speedTesting || egressDetailBase == null) return
        speedTesting = true
        egressSpeedLine = getString(R.string.egress_speed_testing)
        renderEgressDetail(row)
        runOnLifecycleDispatcher {
            val result = try {
                checkSpeed()
            } catch (e: Exception) {
                getString(R.string.egress_check_error, e.readableMessage)
            }
            onMainDispatcher {
                if (!isAdded) return@onMainDispatcher
                speedTesting = false
                egressSpeedLine = result
                renderEgressDetail(row)
            }
        }
    }

    // 点 IP 测速（网络页出口自检卡原样搬过来，-158）：5MB 下行测速。
    // Socks5Tunnel 走 mixed 入站（VPN 开时经节点，关时直连），与旧卡同一做法。
    private fun checkSpeed(): String {
        val connected = DataStore.serviceState.connected
        val mode = getString(if (connected) R.string.url_check_via_node else R.string.url_check_direct)
        val host = "speed.cloudflare.com"
        val path = "/__down?bytes=5000000"
        val start = SystemClock.elapsedRealtime()
        val socket = Socks5Tunnel.connect(host, 443, 10000)
        socket.use {
            val ssl = Socks5Tunnel.startTls(it, host, 443, 10000)
            ssl.use {
                val bytes = Socks5Tunnel.downloadBytes(it, host, path, 30000)
                val seconds = (SystemClock.elapsedRealtime() - start) / 1000.0
                if (seconds <= 0 || bytes <= 0) return getString(R.string.egress_check_error, "no data")
                val mbps = bytes * 8.0 / seconds / 1_000_000.0
                return getString(
                    R.string.egress_speed_result,
                    "%.1f Mbps".format(mbps),
                    "${bytes / 1024 / 1024}MB",
                    "%.1f s".format(seconds),
                ) + "（$mode）"
            }
        }
    }

    private fun setStartEnabled(binding: LayoutLeakCheckBinding, enabled: Boolean) {
        binding.leakCheckStart.isEnabled = enabled
        binding.leakCheckStart.setTextColor(
            ContextCompat.getColor(
                requireContext(),
                if (enabled) R.color.color_rift_accent else android.R.color.darker_gray
            )
        )
    }
}
