package light.rift.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** WARP 优选端口与绑 license 刷新完整性纯判定。 */
class WarpHelpersTest {

    private val defaults = listOf(2408, 500, 1701, 4500)

    @Test
    fun rescanPortsIncludeCurrentFirst() {
        assertEquals(
            listOf(854, 2408, 500, 1701, 4500),
            warpRescanPorts(854, defaults),
        )
        // 当前口已在默认里不重复。
        assertEquals(
            listOf(2408, 500, 1701, 4500),
            warpRescanPorts(2408, defaults),
        )
        // 非法当前口滤掉，只剩默认。
        assertEquals(defaults, warpRescanPorts(0, defaults))
        assertEquals(defaults, warpRescanPorts(70000, defaults))
    }

    @Test
    fun refreshCompleteNeedsV4AndPeer() {
        assertTrue(warpRefreshComplete("172.16.0.2/32", "peerkey"))
        // 部分刷新：缺一即不完整，报失败。
        assertFalse(warpRefreshComplete("172.16.0.2/32", ""))
        assertFalse(warpRefreshComplete("", "peerkey"))
        assertFalse(warpRefreshComplete("", ""))
        assertFalse(warpRefreshComplete("  ", "peerkey"))
    }
}
