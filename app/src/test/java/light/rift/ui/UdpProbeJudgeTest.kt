package light.rift.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** UDP/QUIC 探测判定：判不了报 UNKNOWN，绝不宽松报绿、也不硬说封锁。 */
class UdpProbeJudgeTest {

    @Test
    fun quicVerdict() {
        assertEquals(
            UdpProbe.State.OPEN,
            UdpProbe.judgeQuic(replied = true, otherUdpReplied = false, tcpOk = false),
        )
        // 443 无应答但 NTP 通：443 单独不通。
        assertEquals(
            UdpProbe.State.BLOCKED,
            UdpProbe.judgeQuic(replied = false, otherUdpReplied = true, tcpOk = null),
        )
        // 443 无应答、UDP 全灭但 TCP 通：UDP 被封。
        assertEquals(
            UdpProbe.State.BLOCKED,
            UdpProbe.judgeQuic(replied = false, otherUdpReplied = false, tcpOk = true),
        )
        // 什么都不通：可能是没网，判不了，不硬说封锁。
        assertEquals(
            UdpProbe.State.UNKNOWN,
            UdpProbe.judgeQuic(replied = false, otherUdpReplied = false, tcpOk = false),
        )
        assertEquals(
            UdpProbe.State.UNKNOWN,
            UdpProbe.judgeQuic(replied = false, otherUdpReplied = false, tcpOk = null),
        )
    }

    @Test
    fun lossVerdict() {
        assertEquals(
            UdpProbe.State.OPEN to 0,
            UdpProbe.judgeLoss(sent = 10, received = 10, quicOpen = true, tcpOk = true),
        )
        assertEquals(
            UdpProbe.State.OPEN to 30,
            UdpProbe.judgeLoss(sent = 10, received = 7, quicOpen = false, tcpOk = true),
        )
        // 一包没回但 QUIC 通：123 可能被单独封，测不出，不报 100% 丢包。
        val unmeasurable =
            UdpProbe.judgeLoss(sent = 10, received = 0, quicOpen = true, tcpOk = true)
        assertEquals(UdpProbe.State.UNKNOWN, unmeasurable.first)
        assertNull(unmeasurable.second)
        // UDP 全灭、TCP 通：整体不通，不给假丢包率。
        val blocked =
            UdpProbe.judgeLoss(sent = 10, received = 0, quicOpen = false, tcpOk = true)
        assertEquals(UdpProbe.State.BLOCKED, blocked.first)
        assertNull(blocked.second)
        // 网络本身不通：判不了。
        assertEquals(
            UdpProbe.State.UNKNOWN,
            UdpProbe.judgeLoss(sent = 10, received = 0, quicOpen = false, tcpOk = false).first,
        )
        assertEquals(
            UdpProbe.State.UNKNOWN,
            UdpProbe.judgeLoss(sent = 0, received = 0, quicOpen = false, tcpOk = null).first,
        )
    }

    private fun direct(
        quicState: UdpProbe.State,
        lossPercent: Int?,
        ntpReceived: Int,
        quicAttempts: Int = 1,
    ) = UdpProbe.PathResult(
        kind = UdpProbe.PathKind.DIRECT,
        quicState = quicState,
        quicTarget = if (quicState == UdpProbe.State.OPEN) "1.1.1.1" else null,
        quicRttMs = null,
        lossState = UdpProbe.State.UNKNOWN,
        lossPercent = lossPercent,
        ntpSent = 10,
        ntpReceived = ntpReceived,
        ntpAvgRttMs = null,
        tcpOk = true,
        quicAttempts = quicAttempts,
    )

    @Test
    fun summaryVerdict() {
        assertEquals(
            UdpProbe.Summary.GOOD,
            UdpProbe.summarize(direct(UdpProbe.State.OPEN, 0, 10)),
        )
        assertEquals(
            UdpProbe.Summary.GOOD,
            UdpProbe.summarize(direct(UdpProbe.State.OPEN, 10, 9)),
        )
        assertEquals(
            UdpProbe.Summary.LOSSY,
            UdpProbe.summarize(direct(UdpProbe.State.OPEN, 30, 7)),
        )
        assertEquals(
            UdpProbe.Summary.UNSTABLE,
            UdpProbe.summarize(direct(UdpProbe.State.OPEN, 60, 4)),
        )
        // 443 通但丢包测不出：不报放心用。
        assertEquals(
            UdpProbe.Summary.UNSTABLE,
            UdpProbe.summarize(direct(UdpProbe.State.OPEN, null, 0)),
        )
        // UDP 通、443 被封：非 443 端口节点不受影响，不说 Hy2 整体连不上。
        assertEquals(
            UdpProbe.Summary.QUIC443_BLOCKED_UDP_OK,
            UdpProbe.summarize(direct(UdpProbe.State.BLOCKED, 0, 10)),
        )
        assertEquals(
            UdpProbe.Summary.UDP_BLOCKED,
            UdpProbe.summarize(direct(UdpProbe.State.BLOCKED, null, 0)),
        )
        assertEquals(
            UdpProbe.Summary.UNKNOWN,
            UdpProbe.summarize(direct(UdpProbe.State.UNKNOWN, null, 0)),
        )
    }

    @Test
    fun quicErrorOnlyWhenBothTargetsFail() {
        // 单目标出错、另一目标干净无应答：不带 error，无应答走
        // judgeQuic 判 BLOCKED/UNKNOWN，不被毒化成没测成。
        assertNull(UdpProbe.reportedQuicError(listOf("icmp unreachable", null)))
        assertNull(UdpProbe.reportedQuicError(listOf(null, "icmp unreachable")))
        assertNull(UdpProbe.reportedQuicError(listOf(null, null)))
        // 两目标都出错：带出判 UNKNOWN（没测成）。
        assertEquals(
            "bind failed",
            UdpProbe.reportedQuicError(listOf("bind failed", "icmp unreachable")),
        )
        assertNull(UdpProbe.reportedQuicError(emptyList()))
    }

    @Test
    fun summaryCountsQuicSuccessRate() {
        // M21：quicAttempts 是应答目标自身发数（前一目标静默、
        // 后一目标首发即通记 1，不记总发数 4）。自身第 2 发就通
        // 不降档；第 3 发才通至少 LOSSY，哪怕 NTP 丢包为 0。
        // 4/6 为防御档（单目标上限调高时仍成立）。
        assertEquals(
            UdpProbe.Summary.GOOD,
            UdpProbe.summarize(direct(UdpProbe.State.OPEN, 0, 10, quicAttempts = 2)),
        )
        assertEquals(
            UdpProbe.Summary.LOSSY,
            UdpProbe.summarize(direct(UdpProbe.State.OPEN, 0, 10, quicAttempts = 3)),
        )
        assertEquals(
            UdpProbe.Summary.LOSSY,
            UdpProbe.summarize(direct(UdpProbe.State.OPEN, 0, 10, quicAttempts = 4)),
        )
        assertEquals(
            UdpProbe.Summary.UNSTABLE,
            UdpProbe.summarize(direct(UdpProbe.State.OPEN, 0, 10, quicAttempts = 6)),
        )
        // 丢包档更差时取丢包档，不被 QUIC 成功率抬高。
        assertEquals(
            UdpProbe.Summary.UNSTABLE,
            UdpProbe.summarize(direct(UdpProbe.State.OPEN, 60, 4, quicAttempts = 1)),
        )
    }
}
