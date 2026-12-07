package light.rift.ui

import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import light.rift.R
import light.rift.databinding.LayoutLeakCheckBinding
import light.rift.ktx.app
import light.rift.ktx.onMainDispatcher
import light.rift.ktx.runOnLifecycleDispatcher

/**
 * 统一泄露检测页（工具页新标签，网络标签之后）：
 * DNS / WebRTC / IPv6 / 出口 IP 四项并行跑，每项只给状态 + 一行详情 +
 * 一行修复提示（点名要改的设置），不写说明段落。探针见 LeakChecks。
 * 检测中禁用开始按钮（NetworkFragment.setStartEnabled 同一做法：
 * TextView 禁用时字色不会自动变灰，手动换色）。
 */
class LeakCheckFragment : NamedFragment(R.layout.layout_leak_check) {

    override fun name0() = app.getString(R.string.leak_check_title)

    private var checking = false

    /** 一行检测项的三个控件。 */
    private data class Row(val status: TextView, val detail: TextView, val hint: TextView)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val binding = LayoutLeakCheckBinding.bind(view)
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
        runOnLifecycleDispatcher {
            val items: List<LeakChecks.Item>? = try {
                coroutineScope {
                    // 出口查询四项里三项共用（DNS 对照、WebRTC 对照、出口项本身），
                    // 只发一次；STUN 探针与它并行跑，不串行等。
                    val egressDeferred = async(Dispatchers.IO) {
                        runCatching { EgressIp.queryJson() }.getOrNull()
                    }
                    val dnsDeferred = async(Dispatchers.IO) {
                        LeakChecks.dnsItem(LeakChecks.checkDns())
                    }
                    val ipv6Deferred = async(Dispatchers.IO) { LeakChecks.ipv6Item() }
                    val probeDeferred = async(Dispatchers.IO) { LeakChecks.probeWebrtc() }
                    val webrtcDeferred = async(Dispatchers.IO) {
                        LeakChecks.webrtcItem(
                            probeDeferred.await(),
                            egressDeferred.await()?.optString("query")?.ifBlank { null }
                        )
                    }
                    val egressItemDeferred = async(Dispatchers.IO) {
                        LeakChecks.egressItem(egressDeferred.await())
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
