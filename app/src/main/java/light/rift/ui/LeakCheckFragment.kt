package light.rift.ui

import android.graphics.Paint
import android.os.Build
import android.os.Process
import android.os.Bundle
import android.os.SystemClock
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.View
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import light.rift.Key
import light.rift.R
import light.rift.RiftApp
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
 * 下面是证据行（-158 全量移植：网络页三张卡的详情行原样搬进来）。
 * -160：四项各一张卡（跟网络页一个做法，一项一卡）；之前一张卡塞四项
 * 只靠空行隔开，看不清楚。汇总 + 开始按钮在顶栏，不用滑到底才找得到。
 * 出口 IP 卡按旧出口自检卡摆法：国旗 + 大 IP 做主角。探针见 LeakChecks。
 * 检测中禁用开始按钮（NetworkFragment.setStartEnabled 同一做法：
 * TextView 禁用时字色不会自动变灰，手动换色）。
 */
class LeakCheckFragment : NamedFragment(R.layout.layout_leak_check) {

    override fun name0() = app.getString(R.string.leak_check_title)

    private var checking = false

    // 已完成的四项结果（或失败态）：完成落在无 view 间隙里也不丢，
    // view 重建时 onViewCreated 同步渲染回来，不停在初始空白。
    private var lastItems: List<LeakChecks.Item>? = null
    private var lastCheckFailed = false

    // 当前 view 的 binding：检测跑在 fragment 生命周期里，view 可先销毁重建，
    // 完成只渲染当前 view。写旧 binding 看不见，新页按钮还会停在禁用/可点错态。
    private var currentBinding: LayoutLeakCheckBinding? = null

    // 出口 IP 卡的点按测速状态（网络页出口自检卡原样搬过来，-158）：
    // egressSpeedView 是测速行（初始“点 IP 测速”，点后变“测速中…”再变结果）；
    // egressSpeedLine 是它当前内容；egressReady 表示卡里已有可点的 IP。
    private var egressSpeedView: TextView? = null
    private var egressSpeedLine: String? = null
    private var speedTesting = false
    private var egressReady = false

    /** 一行检测项的三个控件。 */
    private data class Row(val status: TextView, val detail: TextView, val hint: TextView)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val binding = LayoutLeakCheckBinding.bind(view)
        currentBinding = binding
        egressSpeedView = binding.leakEgressSpeed
        // 出口 IP 下划线表示可点（旧出口自检卡同一做法），点按测速。
        binding.leakEgressIp.paintFlags =
            binding.leakEgressIp.paintFlags or Paint.UNDERLINE_TEXT_FLAG
        binding.leakEgressIp.setOnClickListener { onEgressIpClicked() }
        binding.leakCheckStart.setOnClickListener { runChecks() }
        updateScopeStatus(binding)
        // 检测中 view 重建：新页按钮同步禁用、四项状态同步“检测中”，
        // checking 完成渲染当前 view 时才恢复。非检测中则把已存的
        // 上一轮结果同步渲染回来（完成落在无 view 间隙时靠这条）。
        if (checking) {
            setStartEnabled(binding, false)
            renderChecking(binding)
        } else {
            renderStored(binding)
        }
    }

    override fun onDestroyView() {
        currentBinding = null
        egressSpeedView = null
        super.onDestroyView()
    }

    override fun onResume() {
        super.onResume()
        // 从设置页切模式/拨保护开关回来时，范围行要跟着变。
        currentBinding?.let { updateScopeStatus(it) }
    }

    /** 前三项的三个控件；出口 IP 卡是结构化展示，另走 renderEgressCard。 */
    private fun rows(binding: LayoutLeakCheckBinding) = listOf(
        Row(binding.leakDnsStatus, binding.leakDnsDetail, binding.leakDnsHint),
        Row(binding.leakWebrtcStatus, binding.leakWebrtcDetail, binding.leakWebrtcHint),
        Row(binding.leakIpv6Status, binding.leakIpv6Detail, binding.leakIpv6Hint),
    )

    /**
     * 头部状态行（设计图原样）：标题下只一行「范围：… · Private DNS：…」，
     * 两段都填真实状态（模式/分应用/系统保护、Private DNS 开关与服务器名），
     * 不再单独一张范围卡、不写解释。Private DNS 开时该段琥珀色提示，
     * 只提示、不判 FAIL、不拦截；系统包绕过警告多一行红字，不等四项 PASS。
     */
    private fun updateScopeStatus(binding: LayoutLeakCheckBinding) {
        val scope = when {
            DataStore.serviceMode == Key.MODE_PROXY ->
                getString(R.string.leak_scope_proxy_only)
            !DataStore.proxyApps -> getString(
                R.string.leak_scope_global,
                getString(
                    if (DataStore.systemTrafficProtection) R.string.leak_state_on
                    else R.string.leak_state_off
                )
            )
            else -> getString(R.string.leak_scope_per_app)
        }
        val privateDns = privateDnsState()
        val privateDnsText = when {
            privateDns == null -> getString(R.string.leak_private_dns_unknown)
            privateDns.first && !privateDns.second.isNullOrBlank() -> getString(
                R.string.leak_private_dns_active_server, privateDns.second
            )
            privateDns.first -> getString(R.string.leak_private_dns_active)
            else -> getString(R.string.leak_private_dns_off)
        }
        val text = SpannableStringBuilder(scope).append(" · ")
        val privateDnsStart = text.length
        text.append(privateDnsText)
        if (privateDns?.first == true) {
            text.setSpan(
                ForegroundColorSpan(
                    ContextCompat.getColor(requireContext(), R.color.color_rift_accent_dark)
                ),
                privateDnsStart, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        // 保护关闭且系统包还在绕过直连名单里：直接警告，不等四项 PASS。
        // 188：按 uid 1000 判（VPN 按 uid 生效，同胞包任一进名单即整体绕 TUN），
        // 不只认字面 android。
        if (DataStore.serviceMode == Key.MODE_VPN && DataStore.proxyApps && DataStore.bypass &&
            !DataStore.systemTrafficProtection &&
            DataStore.individual.lineSequence().any { line ->
                val pkg = line.trim()
                pkg == "android" || try {
                    requireContext().packageManager
                        .getApplicationInfo(pkg, 0).uid == Process.SYSTEM_UID
                } catch (_: Exception) {
                    false
                }
            }
        ) {
            text.append("\n")
            val warningStart = text.length
            text.append(getString(R.string.leak_scope_system_bypass_warning))
            text.setSpan(
                ForegroundColorSpan(
                    ContextCompat.getColor(requireContext(), R.color.color_rift_danger)
                ),
                warningStart, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        binding.leakScopeLine.text = text
    }

    /**
     * 系统 Private DNS 状态：null = 读不到（API < 28、无活动网络或无
     * LinkProperties）；否则 (是否开启, 服务器名)。isPrivateDnsActive 与
     * privateDnsServerName 都是 API 28，低版本直接回退未知，不崩。
     * 只读检测，不改任何流量路径。
     */
    private fun privateDnsState(): Pair<Boolean, String?>? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        return runCatching {
            val network = RiftApp.connectivity.activeNetwork ?: return null
            val linkProperties = RiftApp.connectivity.getLinkProperties(network) ?: return null
            linkProperties.isPrivateDnsActive to linkProperties.privateDnsServerName
        }.getOrNull()
    }

    /** 四项置“检测中…”（开始检测与检测中 view 重建同步共用）。 */
    private fun renderChecking(binding: LayoutLeakCheckBinding) {
        binding.leakSummary.isVisible = false
        for (row in rows(binding)) {
            row.status.text = getString(R.string.egress_check_testing)
            row.status.setTextColor(
                ContextCompat.getColor(binding.root.context, android.R.color.darker_gray)
            )
            row.detail.isVisible = false
            row.hint.isVisible = false
        }
        // 出口卡：状态置“检测中…”，内容区与提示藏起。
        binding.leakEgressStatus.text = getString(R.string.egress_check_testing)
        binding.leakEgressStatus.setTextColor(
            ContextCompat.getColor(binding.root.context, android.R.color.darker_gray)
        )
        binding.leakEgressBody.isVisible = false
        binding.leakEgressDetail.isVisible = false
        binding.leakEgressHint.isVisible = false
        egressReady = false
    }

    /** 把已存的上一轮结果（或失败态）渲染到给定 view；无存量不动。 */
    private fun renderStored(binding: LayoutLeakCheckBinding) {
        val items = lastItems
        if (items == null) {
            if (lastCheckFailed) {
                binding.leakSummary.isVisible = true
                binding.leakSummary.text = getString(R.string.leak_check_failed)
            }
            return
        }
        for ((row, item) in rows(binding).zip(items.take(3))) {
            renderRow(row, item)
        }
        renderEgressCard(binding, items[3], preserveSpeedLine = true)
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
                binding.root.context,
                if (fail == 0 && pass == items.size) R.color.color_rift_success
                else R.color.color_rift_accent
            )
        )
    }

    private fun runChecks() {
        if (checking) return
        val binding = currentBinding ?: return
        checking = true
        // 新一轮覆盖上一轮存量：取消后重建不摆旧结果冒充本轮。
        lastItems = null
        lastCheckFailed = false
        egressSpeedLine = null
        updateScopeStatus(binding)
        setStartEnabled(binding, false)
        renderChecking(binding)
        // A12：MainActivity 引用在主线程取好再进后台协程，
        // 后台里调 requireActivity 可能在 detach 时抛错。
        val activity = requireActivity() as MainActivity
        runOnLifecycleDispatcher {
          try {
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
                        // 审核 #14：FAIL 前 routeMatch 核探针域名是否
                        // 被规则判直连，合法直连不误报。
                        LeakChecks.dnsItemChecked(activity)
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
            // 先存结果再渲染：完成落在无 view 间隙里，下一页
            // onViewCreated 靠存量同步渲染，不丢这一轮。
            lastItems = items
            lastCheckFailed = items == null
            // 上一轮 IP 的测速行不带到这一轮（测速可能在本轮
            // 检测期间才完成、把旧结果写回来）。
            egressSpeedLine = null
            onMainDispatcher {
                // checking 先无条件清掉：完成落在无 view 间隙里也不能把
                // 下一页按钮永久禁用。渲染只写当前 view。
                checking = false
                val current = currentBinding ?: return@onMainDispatcher
                setStartEnabled(current, true)
                if (!isAdded) return@onMainDispatcher
                renderStored(current)
            }
          } catch (e: CancellationException) {
            // 被取消也要恢复 checking 与当前 view 按钮，不留永久禁用。
            checking = false
            withContext(NonCancellable) {
                onMainDispatcher {
                    // 按钮恢复不被 isAdded 门控：detach 间隙里
                    // currentBinding 还在却不恢复，回来按钮永久禁用。
                    currentBinding?.let { setStartEnabled(it, true) }
                }
            }
            throw e
          }
        }
    }

    /** 状态字 + 状态色（四张卡共用）。 */
    private fun setStatus(statusView: TextView, status: LeakChecks.Status) {
        statusView.text = getString(
            when (status) {
                LeakChecks.Status.PASS -> R.string.leak_status_pass
                LeakChecks.Status.FAIL -> R.string.leak_status_fail
                LeakChecks.Status.WARN -> R.string.leak_status_warn
                LeakChecks.Status.UNKNOWN -> R.string.leak_status_unknown
            }
        )
        statusView.setTextColor(
            ContextCompat.getColor(
                statusView.context,
                when (status) {
                    LeakChecks.Status.PASS -> R.color.color_rift_success
                    LeakChecks.Status.FAIL -> R.color.color_rift_danger
                    LeakChecks.Status.WARN -> R.color.color_rift_accent
                    LeakChecks.Status.UNKNOWN -> android.R.color.darker_gray
                }
            )
        )
    }

    private fun renderRow(row: Row, item: LeakChecks.Item) {
        setStatus(row.status, item.status)
        row.detail.text = item.detail
        row.detail.isVisible = true
        row.hint.isVisible = !item.hint.isNullOrBlank()
        row.hint.text = item.hint
    }

    /** 出口 IP 卡：结构化展示（旧出口自检卡摆法）——国旗 + 大 IP 做主角，
     * 下面再排地区、运营商、模式、来源耗时、点 IP 测速。查不到结构化数据
     *（查询失败）时详情原文兜底显示。 */
    private fun renderEgressCard(
        binding: LayoutLeakCheckBinding, item: LeakChecks.Item,
        preserveSpeedLine: Boolean = false
    ) {
        setStatus(binding.leakEgressStatus, item.status)
        binding.leakEgressHint.isVisible = !item.hint.isNullOrBlank()
        binding.leakEgressHint.text = item.hint
        val info = item.egress
        if (info == null || item.ip == null) {
            binding.leakEgressBody.isVisible = false
            binding.leakEgressDetail.isVisible = true
            binding.leakEgressDetail.text = item.detail
            egressReady = false
            return
        }
        binding.leakEgressDetail.isVisible = false
        binding.leakEgressBody.isVisible = true
        binding.leakEgressFlag.text = EgressIp.flagEmoji(info.countryCode)
        binding.leakEgressIp.text = item.ip
        binding.leakEgressIpVersion.text = info.ipVersion
        binding.leakEgressPlace.text =
            info.place.ifBlank { getString(R.string.egress_check_unknown) }
        binding.leakEgressIsp.text =
            info.isp.ifBlank { getString(R.string.egress_check_unknown) }
        binding.leakEgressMode.text = info.modeLine
        binding.leakEgressSource.isVisible = info.sourceLine != null
        binding.leakEgressSource.text = info.sourceLine
        // 重建同步渲染时保留已有测速行（结果/测速中）；新一轮
        // 开始时已清掉，存量渲染落到这里仍是「点 IP 测速」。
        if (!preserveSpeedLine || egressSpeedLine == null) {
            egressSpeedLine = getString(R.string.egress_speed_tap_hint)
        }
        binding.leakEgressSpeed.isVisible = true
        binding.leakEgressSpeed.text = egressSpeedLine
        egressReady = true
    }

    /** 点 IP 测速（网络页出口自检卡原样搬过来，-158）：测速结果复用测速行。 */
    private fun onEgressIpClicked() {
        if (speedTesting || !egressReady) return
        speedTesting = true
        egressSpeedLine = getString(R.string.egress_speed_testing)
        egressSpeedView?.text = egressSpeedLine
        runOnLifecycleDispatcher {
            val result = try {
                checkSpeed()
            } catch (e: CancellationException) {
                // 取消不吞成错误结果；speedTesting 必须恢复，
                // 否则重建后的新页点 IP 永远没反应。
                speedTesting = false
                throw e
            } catch (e: Exception) {
                getString(R.string.egress_check_error, e.readableMessage)
            }
            onMainDispatcher {
                // 先无条件恢复再渲染当前 view（egressSpeedView 随 view 更新/清理）。
                speedTesting = false
                egressSpeedLine = result
                if (!isAdded) return@onMainDispatcher
                egressSpeedView?.text = egressSpeedLine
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
                binding.root.context,
                if (enabled) R.color.color_rift_button_light_text else android.R.color.darker_gray
            )
        )
    }
}
