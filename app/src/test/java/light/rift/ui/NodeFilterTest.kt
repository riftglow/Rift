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
        val items = listOf("a" to 0L, "b" to 500L, "c" to 0L, "d" to 900L, "e" to 500L)
        assertEquals(
            listOf("d", "b", "e", "a", "c"),
            SpeedSort.sorted(items) { it.second }.map { it.first }
        )
        assertTrue(SpeedSort.isThroughputCandidate(1))
        assertFalse(SpeedSort.isThroughputCandidate(0))
        assertFalse(SpeedSort.isThroughputCandidate(3))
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
