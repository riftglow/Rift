package light.rift.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 284 UI 打磨纯逻辑：端口胶囊状态 + 各节点流量同名区分。 */
class UiPolishLogicTest {

    @Test
    fun portToggle_default443NoWarn() {
        assertEquals("443" to false, portToggleState("443"))
        assertEquals("443" to false, portToggleState(""))
        assertEquals("443" to false, portToggleState("  "))
    }

    @Test
    fun portToggle_nonDefaultWarns() {
        assertEquals("80" to true, portToggleState("80"))
        assertEquals("1080" to true, portToggleState(" 1080 "))
    }

    @Test
    fun portToggle_invalidWarnsWithRawText() {
        assertEquals("0" to true, portToggleState("0"))
        assertEquals("70000" to true, portToggleState("70000"))
        assertEquals("abc" to true, portToggleState("abc"))
        assertEquals("123456…" to true, portToggleState("123456789"))
    }

    @Test
    fun nodeNames_uniqueUnchanged() {
        assertEquals(
            listOf("A" to "", "B" to ""),
            disambiguateNodeNames(listOf("A" to "G1", "B" to "G2")),
        )
    }

    @Test
    fun nodeNames_duplicateGetsGroup() {
        assertEquals(
            listOf("Wepc" to " · G1", "Wepc" to " · G2", "Solo" to ""),
            disambiguateNodeNames(
                listOf("Wepc" to "G1", "Wepc" to "G2", "Solo" to "G1")
            ),
        )
    }

    @Test
    fun nodeNames_sameGroupDuplicateGetsIndex() {
        assertEquals(
            listOf("Wepc" to " · G1 #1", "Wepc" to " · G1 #2"),
            disambiguateNodeNames(listOf("Wepc" to "G1", "Wepc" to "G1")),
        )
    }

    @Test
    fun nodeNames_missingGroupFallsBackToIndex() {
        assertEquals(
            listOf("Wepc" to " #1", "Wepc" to " #2"),
            disambiguateNodeNames(listOf("Wepc" to null, "Wepc" to "")),
        )
    }
    @Test
    fun groupCategory_byNameAndType() {
        assertEquals(GroupCategory.RELAY, groupCategory("Raksmart 中转", false))
        assertEquals(GroupCategory.CHAIN, groupCategory("Raksmart 链式代理", false))
        assertEquals(GroupCategory.SELF, groupCategory("自建节点", false))
        assertEquals(GroupCategory.SELF, groupCategory("未分组", false))
        assertEquals(GroupCategory.SUBSCRIPTION, groupCategory("花海云", true))
        // 订阅优先于名字关键词；链式优先于中转。
        assertEquals(GroupCategory.SUBSCRIPTION, groupCategory("中转订阅", true))
        assertEquals(GroupCategory.CHAIN, groupCategory("中转链式", false))
    }

    @Test
    fun kernelVersion_oneLine() {
        assertEquals(
            "v1.15.0-beta.2 · go1.26.11 @ arm64",
            formatKernelVersion(
                "sing-box: v1.15.0-beta.2\n" +
                    "go1.26.11@android/arm64\n" +
                    "with_conntrack,with_gvisor,with_quic"
            ),
        )
        assertEquals("v1.15.0", formatKernelVersion("sing-box: v1.15.0"))
        assertEquals("unknown", formatKernelVersion("sing-box: unknown\nwith_x"))
    }

    @Test
    fun trafficProgress_permille() {
        assertEquals(4, trafficProgressPermille(4, 897))
        assertEquals(500, trafficProgressPermille(50, 100))
        assertEquals(1000, trafficProgressPermille(120, 100))
        assertNull(trafficProgressPermille(10, 0))
    }

    @Test
    fun trafficProgress_remainingUnknownNoBar() {
        // 剩余已知：按已用/(已用+剩余) 画。
        assertEquals(500, trafficProgressPermilleWithRemaining(50, 50))
        assertEquals(0, trafficProgressPermilleWithRemaining(0, 100))
        // 剩余 0/负数是未知或不限量，不是已用完：不画满格。
        assertNull(trafficProgressPermilleWithRemaining(50, 0))
        assertNull(trafficProgressPermilleWithRemaining(50, -1))
    }
}
