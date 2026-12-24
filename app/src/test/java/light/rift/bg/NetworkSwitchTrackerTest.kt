package light.rift.bg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NetworkSwitchTrackerTest {

    @Test
    fun firstNetworkOnlySetsBaseline() {
        val tracker = NetworkSwitchTracker()
        assertNull(tracker.onNetwork(1L, "wlan0", 0L))
        // reload 后重新注册监听先收到当前网络：同网络不重建，防自循环。
        assertNull(tracker.onNetwork(1L, "wlan0", 100L))
    }

    @Test
    fun interfaceChangeSchedulesDebouncedReload() {
        val tracker = NetworkSwitchTracker()
        tracker.onNetwork(1L, "wlan0", 0L)
        assertEquals(
            NetworkSwitchTracker.DEBOUNCE_MS,
            tracker.onNetwork(2L, "rmnet_data1", 1_000L),
        )
    }

    @Test
    fun sameInterfaceDifferentHandleCountsAsSwitch() {
        // 接口名不变但网络句柄变了（重连/换 AP）：旧会话同样绑死。
        val tracker = NetworkSwitchTracker()
        tracker.onNetwork(1L, "wlan0", 0L)
        assertEquals(
            NetworkSwitchTracker.DEBOUNCE_MS,
            tracker.onNetwork(2L, "wlan0", 1_000L),
        )
    }

    @Test
    fun capabilitiesUpdateOnSameNetworkIgnored() {
        val tracker = NetworkSwitchTracker()
        tracker.onNetwork(1L, "rmnet_data1", 0L)
        repeat(5) {
            assertNull(tracker.onNetwork(1L, "rmnet_data1", 1_000L + it))
        }
    }

    @Test
    fun lostThenSameNetworkReturnsSchedulesReload() {
        val tracker = NetworkSwitchTracker()
        tracker.onNetwork(1L, "wlan0", 0L)
        tracker.onLost()
        assertEquals(
            NetworkSwitchTracker.DEBOUNCE_MS,
            tracker.onNetwork(1L, "wlan0", 5_000L),
        )
        // 回来之后的能力回调不再重复触发。
        assertNull(tracker.onNetwork(1L, "wlan0", 6_000L))
    }

    @Test
    fun lostBeforeBaselineIgnored() {
        val tracker = NetworkSwitchTracker()
        tracker.onLost()
        assertNull(tracker.onNetwork(1L, "wlan0", 0L))
    }

    @Test
    fun flappingIsDelayedByMinIntervalNotDropped() {
        val tracker = NetworkSwitchTracker()
        tracker.onNetwork(1L, "wlan0", 0L)
        tracker.onNetwork(2L, "rmnet_data1", 1_000L)
        tracker.markReloaded(2_500L)
        // 3 秒后又跳回 WiFi：推迟到距上次重建满最小间隔，
        // 而不是丢弃——最终要落在最新网络上。
        val delay = tracker.onNetwork(3L, "wlan0", 5_500L)
        assertEquals(
            2_500L + NetworkSwitchTracker.MIN_INTERVAL_MS - 5_500L,
            delay,
        )
    }

    @Test
    fun resetClearsBaselineAndLost() {
        // 真停止后换网新启动：首个网络只记基线，不多建一次；
        // lost 残留也不得让同网络重启触发。
        val tracker = NetworkSwitchTracker()
        tracker.onNetwork(1L, "wlan0", 0L)
        tracker.onLost()
        tracker.reset()
        assertNull(tracker.onNetwork(2L, "rmnet_data1", 10_000L))
        tracker.onLost()
        tracker.reset()
        assertNull(tracker.onNetwork(2L, "rmnet_data1", 20_000L))
    }

    @Test
    fun switchAfterCooldownUsesPlainDebounce() {
        val tracker = NetworkSwitchTracker()
        tracker.onNetwork(1L, "wlan0", 0L)
        tracker.onNetwork(2L, "rmnet_data1", 1_000L)
        tracker.markReloaded(2_500L)
        assertEquals(
            NetworkSwitchTracker.DEBOUNCE_MS,
            tracker.onNetwork(3L, "wlan0", 60_000L),
        )
    }
}
