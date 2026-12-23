package light.rift.bg

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 298 测速未知态网络判据：断网/未验证/切网疑似网络问题。 */
class TestNetworkGuardTest {

    private fun snap(handles: Set<Long>, validated: Boolean) =
        TestNetworkGuard.Snapshot(handles, validated)

    @Test
    fun sameValidatedNetwork_failureIsNodeFault() {
        assertFalse(
            TestNetworkGuard.networkSuspect(snap(setOf(1L), true), snap(setOf(1L), true))
        )
    }

    @Test
    fun noNetwork_unknown() {
        assertTrue(
            TestNetworkGuard.networkSuspect(snap(setOf(1L), true), snap(emptySet(), false))
        )
        // 一开始就没网也未知，不许把整轮标红。
        assertTrue(
            TestNetworkGuard.networkSuspect(snap(emptySet(), false), snap(emptySet(), false))
        )
    }

    @Test
    fun unvalidatedNetwork_unknown() {
        // 连上 Wi-Fi 但无外网（门户）：失败分不清是谁的错。
        assertTrue(
            TestNetworkGuard.networkSuspect(snap(setOf(1L), true), snap(setOf(1L), false))
        )
    }

    @Test
    fun networkChangedMidRound_unknown() {
        // 切网：句柄集合变了，本轮失败全未知。
        assertTrue(
            TestNetworkGuard.networkSuspect(snap(setOf(1L), true), snap(setOf(2L), true))
        )
        assertTrue(
            TestNetworkGuard.networkSuspect(
                snap(setOf(1L), true), snap(setOf(1L, 2L), true)
            )
        )
    }
}
