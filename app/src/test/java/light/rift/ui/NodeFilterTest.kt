package light.rift.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 250：节点状态筛选与「只重测失败」口径。 */
class NodeFilterTest {

    @Test
    fun matches_byStatus() {
        assertTrue(NodeStatusFilter.ALL.matches(0))
        assertTrue(NodeStatusFilter.ALL.matches(1))
        assertTrue(NodeStatusFilter.ALL.matches(3))

        assertTrue(NodeStatusFilter.AVAILABLE.matches(1))
        assertFalse(NodeStatusFilter.AVAILABLE.matches(0))
        assertFalse(NodeStatusFilter.AVAILABLE.matches(2))

        assertTrue(NodeStatusFilter.FAILED.matches(2))
        assertTrue(NodeStatusFilter.FAILED.matches(3))
        assertFalse(NodeStatusFilter.FAILED.matches(0))
        assertFalse(NodeStatusFilter.FAILED.matches(1))

        assertTrue(NodeStatusFilter.UNTESTED.matches(0))
        assertFalse(NodeStatusFilter.UNTESTED.matches(1))
    }

    @Test
    fun chipsRow_showsOnlyAfterTestResults() {
        // 平时没测过：不占一行。
        assertFalse(NodeStatusFilter.shouldShowChips(listOf(0, 0), NodeStatusFilter.ALL))
        assertFalse(NodeStatusFilter.shouldShowChips(emptyList(), NodeStatusFilter.ALL))
        // 有任一结果（可用或失败）即出现。
        assertTrue(NodeStatusFilter.shouldShowChips(listOf(0, 1), NodeStatusFilter.ALL))
        assertTrue(NodeStatusFilter.shouldShowChips(listOf(0, 3), NodeStatusFilter.ALL))
        // 筛选激活时保持显示，哪怕结果已被清掉。
        assertTrue(NodeStatusFilter.shouldShowChips(listOf(0, 0), NodeStatusFilter.FAILED))
        // 清理后重置为 ALL：收起。
        assertFalse(NodeStatusFilter.shouldShowChips(listOf(0, 0), NodeStatusFilter.ALL))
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
    fun filterRestore_fromSavedName() {
        assertEquals(NodeStatusFilter.FAILED, NodeStatusFilter.fromSavedName("FAILED"))
        assertEquals(NodeStatusFilter.ALL, NodeStatusFilter.fromSavedName(null))
        assertEquals(NodeStatusFilter.ALL, NodeStatusFilter.fromSavedName("bogus"))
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
            statuses.filter { NodeStatusFilter.isFailed(it) }
        )
    }
}
