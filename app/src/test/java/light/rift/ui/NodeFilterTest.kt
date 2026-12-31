package light.rift.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 「只重测失败」口径、速度排序与吞吐预算。 */
class NodeFilterTest {

    @Test
    fun endpointNotReadyIsUnknownNotFailed() {
        // 370：等满等待窗仍未就绪只证明隧道没建好，
        // 落未知不判死；其它失败不沾边。
        assertTrue(
            NodeFilter.isEndpointNotReady(
                "Get \"http://cp.cloudflare.com/\": " +
                    "endpoint is not ready yet"
            )
        )
        assertFalse(
            NodeFilter.isEndpointNotReady("context deadline exceeded")
        )
        assertFalse(NodeFilter.isFailed(NodeFilter.STATUS_UNKNOWN))
        assertTrue(NodeFilter.isRetestable(NodeFilter.STATUS_UNKNOWN))
    }

    @Test
    fun speedSort_fastestFirstUntestedLastStable() {
        // (名字, status, 速度)：f 延迟失败但残留高速，不许参与排名。
        val items = listOf(
            Triple("a", 1, 0L),
            Triple("b", 1, 500L),
            Triple("c", 0, 0L),
            Triple("d", 1, 900L),
            Triple("e", 1, 500L),
            Triple("f", 3, 9999L),
        )
        assertEquals(
            listOf("d", "b", "e", "a", "c", "f"),
            SpeedSort.sorted(items, { it.second }, { it.third }).map { it.first }
        )
        assertTrue(SpeedSort.isThroughputCandidate(1))
        assertFalse(SpeedSort.isThroughputCandidate(0))
        assertFalse(SpeedSort.isThroughputCandidate(3))
        // M4：排名只认 status==1 且有速度。
        assertTrue(SpeedSort.isRanked(1, 1L))
        assertFalse(SpeedSort.isRanked(1, 0L))
        assertFalse(SpeedSort.isRanked(3, 9999L))
        assertFalse(SpeedSort.isRanked(0, 9999L))
    }

    @Test
    fun throughputBudget_estimateAndCap() {
        // H1 确认文案：N × 单节点封顶，合计被整轮上限封顶。
        assertEquals(265L, ThroughputBudget.estimateTotalMB(53, 5))
        assertEquals(265L, ThroughputBudget.effectiveTotalMB(53, 5))
        assertEquals(
            ThroughputBudget.TOTAL_CAP_MB.toLong(),
            ThroughputBudget.effectiveTotalMB(200, 5)
        )
        assertEquals(0L, ThroughputBudget.estimateTotalMB(0, 5))
    }

    @Test
    fun throughputBudget_confirmationOnlyExemptUnmeteredWifi() {
        assertFalse(ThroughputBudget.needsConfirmation(isWifi = true, isNotMetered = true))
        // 计量 WiFi 也要确认。
        assertTrue(ThroughputBudget.needsConfirmation(isWifi = true, isNotMetered = false))
        assertTrue(ThroughputBudget.needsConfirmation(isWifi = false, isNotMetered = true))
        assertTrue(ThroughputBudget.needsConfirmation(isWifi = false, isNotMetered = false))
    }

    @Test
    fun throughputBudget_canStartNextReservesPerNodeCap() {
        val mb = 1024L * 1024L
        val cap = ThroughputBudget.TOTAL_CAP_MB * mb
        assertTrue(ThroughputBudget.canStartNext(0, 5 * mb, cap))
        assertTrue(ThroughputBudget.canStartNext(cap - 5 * mb, 5 * mb, cap))
        assertFalse(ThroughputBudget.canStartNext(cap - 5 * mb + 1, 5 * mb, cap))
        assertFalse(ThroughputBudget.canStartNext(cap, 5 * mb, cap))
    }

    @Test
    fun throughputBudget_zeroBytesIsFailure() {
        assertTrue(ThroughputBudget.isSuccess(1000, 500))
        assertFalse(ThroughputBudget.isSuccess(0, 500))
        assertFalse(ThroughputBudget.isSuccess(1000, 0))
        assertFalse(ThroughputBudget.isSuccess(0, 0))
    }

    @Test
    fun retestFailed_selectsOnlyFailed() {
        val statuses = listOf(0, 1, 2, 3, 1, 0)
        assertEquals(
            listOf(2, 3),
            statuses.filter { NodeFilter.isFailed(it) }
        )
    }

    @Test
    fun unknown_isNotFailed() {
        // 298 未知（4）：不进清理不可用（不误杀），但只重测失败捞回。
        assertFalse(NodeFilter.isFailed(NodeFilter.STATUS_UNKNOWN))
        assertTrue(NodeFilter.isUnknown(NodeFilter.STATUS_UNKNOWN))
        assertFalse(NodeFilter.isUnknown(2))
        assertEquals(
            listOf(2, 3),
            listOf(0, 1, 2, 3, 4).filter { NodeFilter.isFailed(it) }
        )
        assertEquals(
            listOf(2, 3, 4),
            listOf(0, 1, 2, 3, 4).filter { NodeFilter.isRetestable(it) }
        )
    }

    @Test
    fun tcpFailure_alwaysUnknownNeverFailed() {
        // 301：TCP 直连一切失败落未知，清理跳过、只重测捞回。
        val status = TcpTestVerdict.failureStatus()
        assertEquals(NodeFilter.STATUS_UNKNOWN, status)
        assertFalse(NodeFilter.isFailed(status))
        assertTrue(NodeFilter.isRetestable(status))
    }

    @Test
    fun tcpFailureKind_mappingUnchanged() {
        assertEquals(
            TcpTestVerdict.FailureKind.TIMEOUT,
            TcpTestVerdict.failureKind("connect timed out")
        )
        assertEquals(
            TcpTestVerdict.FailureKind.REFUSED,
            TcpTestVerdict.failureKind("failed: connect ECONNREFUSED")
        )
        assertEquals(
            TcpTestVerdict.FailureKind.UNREACHABLE,
            TcpTestVerdict.failureKind("failed: connect ENETUNREACH")
        )
        assertEquals(
            TcpTestVerdict.FailureKind.OTHER,
            TcpTestVerdict.failureKind("failed: something else")
        )
    }

    @Test
    fun unknownDisplay_keepsShortTextMapsLong() {
        val friendly = { e: String ->
            if (e.contains("timeout")) "超时" else e
        }
        // 文案保留：超时/域名不存在原样灰显。
        assertEquals("超时", TcpTestVerdict.displayText("超时", "未知", friendly))
        assertEquals(
            "域名不存在",
            TcpTestVerdict.displayText("域名不存在", "未知", friendly)
        )
        assertEquals("未知", TcpTestVerdict.displayText(null, "未知", friendly))
        assertEquals("未知", TcpTestVerdict.displayText(" ", "未知", friendly))
        // 原始长报错映射短文案；映射不了显未知不贴原文。
        assertEquals(
            "超时",
            TcpTestVerdict.displayText(
                "dial tcp 1.2.3.4:443: i/o timeout", "未知", friendly
            )
        )
        assertEquals(
            "未知",
            TcpTestVerdict.displayText(
                "some very long raw failure message here", "未知", friendly
            )
        )
    }
}
