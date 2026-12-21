package light.rift.ui

import android.os.Bundle
import android.widget.TextView
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import light.rift.R
import light.rift.core.utils.Socks5Tunnel
import light.rift.databinding.LayoutUdpProbeBinding
import light.rift.ktx.getColorAttr
import light.rift.ktx.readableMessage
import light.rift.ktx.onMainDispatcher
import light.rift.ktx.runOnIoDispatcher

/**
 * UDP/QUIC 探测页：进页自动测一轮，「重新检测」再测。口径在 [UdpProbe]
 * （直连绑底层网络测当前网络、经 mixed 入站测核心路由），卡片标题
 * 明示哪条是哪条；结论卡只看直连那条——Hy2/TUIC 的包走的就是它。
 * 判不了报无法判断，不假绿。经核心路由那条钉不住出站（H6），
 * 卡名与小字披露可能被分流改道；直连模式整卡明示未测。
 */
class UdpProbeActivity : ThemedActivity() {

    private lateinit var binding: LayoutUdpProbeBinding
    private var testJob: Job? = null
    private var testing = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = LayoutUdpProbeBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.apply {
            setTitle(R.string.udp_probe_title)
            setDisplayHomeAsUpEnabled(true)
            setHomeAsUpIndicator(R.drawable.baseline_arrow_back_24)
        }
        binding.udpRetest.setOnClickListener { doTest() }
        doTest()
    }

    override fun onDestroy() {
        testJob?.cancel()
        // 取消不停阻塞 IO：关活跃 socket 让探测线程立即退出（247 H3 同款）。
        UdpProbe.closeActive()
        Socks5Tunnel.closeActiveSockets()
        super.onDestroy()
    }

    private fun doTest() {
        if (testing) return
        testing = true
        binding.udpRetest.alpha = 0.5f
        setTesting()
        testJob = runOnIoDispatcher {
            try {
                val report = UdpProbe.probeAll()
                onMainDispatcher { render(report) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onMainDispatcher { renderError(e.readableMessage) }
            } finally {
                // 取消后 onMainDispatcher 会抛 CancellationException，
                // testing 不复位页面永久卡「检测中」（247 M1 同款）。
                withContext(NonCancellable) {
                    onMainDispatcher {
                        testing = false
                        if (!isDestroyed) binding.udpRetest.alpha = 1f
                    }
                }
            }
        }
    }

    private fun setTesting() {
        val testingText = getString(R.string.diagnostics_testing)
        binding.udpSummary.text = testingText
        for ((sub, pill) in listOf(
            binding.directQuicSub to binding.directQuicPill,
            binding.directLossSub to binding.directLossPill,
            binding.nodeQuicSub to binding.nodeQuicPill,
            binding.nodeLossSub to binding.nodeLossPill,
        )) {
            sub.text = testingText
            setPill(pill, testingText, UdpProbe.State.UNKNOWN)
        }
    }

    private fun render(report: UdpProbe.Report) {
        if (isDestroyed) return
        binding.udpSummary.text = getString(
            when (UdpProbe.summarize(report.direct)) {
                UdpProbe.Summary.GOOD -> R.string.udp_probe_summary_good
                UdpProbe.Summary.LOSSY -> R.string.udp_probe_summary_lossy
                UdpProbe.Summary.UNSTABLE -> R.string.udp_probe_summary_unstable
                UdpProbe.Summary.QUIC443_BLOCKED_UDP_OK ->
                    R.string.udp_probe_summary_443_blocked
                UdpProbe.Summary.UDP_BLOCKED -> R.string.udp_probe_summary_udp_blocked
                UdpProbe.Summary.UNKNOWN -> R.string.udp_probe_summary_unknown
            },
        )
        renderPath(
            report.direct,
            binding.directQuicSub, binding.directQuicPill,
            binding.directLossSub, binding.directLossPill,
        )
        val node = report.node
        if (node == null) {
            // 未连接：明示没测，不拿直连结果冒充节点出口。
            val notConnected = getString(R.string.udp_probe_not_connected)
            binding.nodeQuicSub.text = notConnected
            binding.nodeLossSub.text = notConnected
            setPill(
                binding.nodeQuicPill,
                getString(R.string.streaming_unknown),
                UdpProbe.State.UNKNOWN,
            )
            setPill(
                binding.nodeLossPill,
                getString(R.string.streaming_unknown),
                UdpProbe.State.UNKNOWN,
            )
        } else if (node.skipReason != null) {
            // 直连路由模式：明示未测、报无法判断，不拿直连结果
            // 冒充经节点（H6 假归属）。
            val skipped = getString(
                when (node.skipReason!!) {
                    UdpProbe.SkipReason.DIRECT_ROUTE_MODE ->
                        R.string.udp_probe_direct_mode_not_tested
                },
            )
            binding.nodeQuicSub.text = skipped
            binding.nodeLossSub.text = skipped
            setPill(
                binding.nodeQuicPill,
                getString(R.string.streaming_unknown),
                UdpProbe.State.UNKNOWN,
            )
            setPill(
                binding.nodeLossPill,
                getString(R.string.streaming_unknown),
                UdpProbe.State.UNKNOWN,
            )
        } else {
            renderPath(
                node,
                binding.nodeQuicSub, binding.nodeQuicPill,
                binding.nodeLossSub, binding.nodeLossPill,
            )
        }
    }

    private fun renderPath(
        result: UdpProbe.PathResult,
        quicSub: TextView,
        quicPill: TextView,
        lossSub: TextView,
        lossPill: TextView,
    ) {
        quicSub.text = when {
            result.quicTarget != null -> getString(
                R.string.udp_probe_quic_ok_detail,
                result.quicTarget,
                result.quicRttMs ?: 0,
            )
            result.quicError != null -> result.quicError
            result.quicState == UdpProbe.State.BLOCKED ->
                getString(R.string.udp_probe_quic_no_reply)
            else -> getString(R.string.udp_probe_no_network_detail)
        }
        setPill(
            quicPill,
            getString(
                when (result.quicState) {
                    UdpProbe.State.OPEN -> R.string.udp_probe_open
                    UdpProbe.State.BLOCKED -> R.string.udp_probe_blocked
                    UdpProbe.State.UNKNOWN -> R.string.streaming_unknown
                },
            ),
            result.quicState,
        )

        lossSub.text = when {
            result.ntpReceived > 0 -> getString(
                R.string.udp_probe_loss_detail,
                result.ntpSent,
                result.ntpReceived,
                result.ntpAvgRttMs ?: 0,
            )
            result.lossError != null -> result.lossError
            result.lossState == UdpProbe.State.BLOCKED ->
                getString(R.string.udp_probe_udp_no_reply)
            result.quicState == UdpProbe.State.OPEN ->
                getString(R.string.udp_probe_loss_unmeasurable)
            else -> getString(R.string.udp_probe_no_network_detail)
        }
        setPill(
            lossPill,
            when {
                result.lossPercent != null ->
                    getString(R.string.udp_probe_loss_percent, result.lossPercent)
                result.lossState == UdpProbe.State.BLOCKED ->
                    getString(R.string.udp_probe_blocked)
                else -> getString(R.string.streaming_unknown)
            },
            // 丢包率胶囊颜色：≤10% 绿、>40% 红、中间灰（能用但打折）。
            when {
                result.lossPercent == null -> result.lossState
                result.lossPercent <= 10 -> UdpProbe.State.OPEN
                result.lossPercent > 40 -> UdpProbe.State.BLOCKED
                else -> UdpProbe.State.UNKNOWN
            },
        )
    }

    private fun renderError(message: String) {
        if (isDestroyed) return
        binding.udpSummary.text = getString(R.string.udp_probe_summary_unknown)
        for ((sub, pill) in listOf(
            binding.directQuicSub to binding.directQuicPill,
            binding.directLossSub to binding.directLossPill,
            binding.nodeQuicSub to binding.nodeQuicPill,
            binding.nodeLossSub to binding.nodeLossPill,
        )) {
            sub.text = message
            setPill(pill, getString(R.string.streaming_unknown), UdpProbe.State.UNKNOWN)
        }
    }

    private fun setPill(pill: TextView, text: String, state: UdpProbe.State) {
        pill.text = text
        when (state) {
            UdpProbe.State.OPEN -> {
                pill.background = ContextCompat.getDrawable(
                    this, R.drawable.bg_state_pill_success,
                )
                pill.setTextColor(ContextCompat.getColor(this, R.color.color_rift_success))
            }
            UdpProbe.State.BLOCKED -> {
                pill.background = ContextCompat.getDrawable(
                    this, R.drawable.bg_state_pill_danger,
                )
                pill.setTextColor(ContextCompat.getColor(this, R.color.color_rift_danger))
            }
            UdpProbe.State.UNKNOWN -> {
                pill.background = ContextCompat.getDrawable(this, R.drawable.bg_grey_pill)
                pill.setTextColor(getColorAttr(android.R.attr.textColorSecondary))
            }
        }
    }
}
