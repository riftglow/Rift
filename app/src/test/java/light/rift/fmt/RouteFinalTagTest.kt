package light.rift.fmt

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 263 审核 H-B1：链/分组落地为 WG/MASQUE endpoint 时不在
 * outbounds 里，route.final 必须显式写 proxy，不能靠核心
 * 「第一个 outbound」默认（会落到 direct 整机直连）。
 */
class RouteFinalTagTest {

    @Test
    fun proxyModesFinalIsProxy() {
        assertEquals(TAG_PROXY, routeFinalTag(routeMode = 0, forTest = false))
        assertEquals(TAG_PROXY, routeFinalTag(routeMode = 1, forTest = false))
    }

    @Test
    fun directModeFinalIsDirect() {
        assertEquals(TAG_DIRECT, routeFinalTag(routeMode = 2, forTest = false))
    }

    @Test
    fun testInstanceAlwaysProxy() {
        assertEquals(TAG_PROXY, routeFinalTag(routeMode = 2, forTest = true))
        assertEquals(TAG_PROXY, routeFinalTag(routeMode = 0, forTest = true))
    }
}
