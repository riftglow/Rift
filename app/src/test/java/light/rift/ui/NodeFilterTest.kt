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
    fun retestFailed_selectsOnlyFailed() {
        val statuses = listOf(0, 1, 2, 3, 1, 0)
        assertEquals(
            listOf(2, 3),
            statuses.filter { NodeStatusFilter.isFailed(it) }
        )
    }
}
