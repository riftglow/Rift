package light.rift.widget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WidgetStateTest {

    @Test
    fun `toggle mirrors tile and shortcut path`() {
        // canStop（Connecting/Connected）停、Stopped 启，同
        // TileService / QuickToggleShortcut，不自创一套。
        assertEquals(
            WidgetToggleAction.STOP,
            WidgetState.toggleAction(WidgetConnState.CONNECTED, true),
        )
        assertEquals(
            WidgetToggleAction.STOP,
            WidgetState.toggleAction(WidgetConnState.CONNECTING, true),
        )
        assertEquals(
            WidgetToggleAction.START,
            WidgetState.toggleAction(WidgetConnState.DISCONNECTED, true),
        )
        assertEquals(
            WidgetToggleAction.WAIT,
            WidgetState.toggleAction(WidgetConnState.STOPPING, true),
        )
    }

    @Test
    fun `toggle without profile or unknown state opens app instead of blind start`() {
        assertEquals(
            WidgetToggleAction.OPEN_APP,
            WidgetState.toggleAction(WidgetConnState.DISCONNECTED, false),
        )
        assertEquals(
            WidgetToggleAction.OPEN_APP,
            WidgetState.toggleAction(WidgetConnState.UNKNOWN, true),
        )
    }

    @Test
    fun `power looks on while connecting`() {
        assertTrue(WidgetState.powerOn(WidgetConnState.CONNECTED))
        assertTrue(WidgetState.powerOn(WidgetConnState.CONNECTING))
        assertFalse(WidgetState.powerOn(WidgetConnState.STOPPING))
        assertFalse(WidgetState.powerOn(WidgetConnState.DISCONNECTED))
        assertFalse(WidgetState.powerOn(WidgetConnState.UNKNOWN))
    }

    @Test
    fun `node name prefers running node when connected, selected when not`() {
        assertEquals(
            "跑着的",
            WidgetState.displayNodeName(WidgetConnState.CONNECTED, "跑着的", "选中的"),
        )
        assertEquals(
            "选中的",
            WidgetState.displayNodeName(WidgetConnState.DISCONNECTED, "跑着的", "选中的"),
        )
        // binder 无 proxy 时给占位 "Idle"，不能显示到桌面上。
        assertEquals(
            "选中的",
            WidgetState.displayNodeName(WidgetConnState.CONNECTED, "Idle", "选中的"),
        )
        assertNull(
            WidgetState.displayNodeName(WidgetConnState.DISCONNECTED, "Idle", null),
        )
        assertNull(
            WidgetState.displayNodeName(WidgetConnState.DISCONNECTED, "  ", " "),
        )
    }

    @Test
    fun `ping only shown connected and measured`() {
        assertEquals("86 ms", WidgetState.pingText(WidgetConnState.CONNECTED, 86))
        // 未连接时旧 ping 不冒充当前延时，同首页状态卡。
        assertNull(WidgetState.pingText(WidgetConnState.DISCONNECTED, 86))
        assertNull(WidgetState.pingText(WidgetConnState.CONNECTING, 86))
        assertNull(WidgetState.pingText(WidgetConnState.CONNECTED, 0))
        assertNull(WidgetState.pingText(WidgetConnState.CONNECTED, -1))
    }

    @Test
    fun `ping level matches status card thresholds`() {
        assertEquals(WidgetPingLevel.NONE, WidgetState.pingLevel(0))
        assertEquals(WidgetPingLevel.GOOD, WidgetState.pingLevel(199))
        assertEquals(WidgetPingLevel.OK, WidgetState.pingLevel(200))
        assertEquals(WidgetPingLevel.OK, WidgetState.pingLevel(400))
        assertEquals(WidgetPingLevel.BAD, WidgetState.pingLevel(401))
    }

    @Test
    fun `ping not borrowed from another node after selector switch`() {
        // selector 切到 B、selectedProxy 还停在 A：A 的 ping 不挂 B 名下。
        assertFalse(
            WidgetState.pingBelongsToShownNode("B节点", listOf("A节点", "[组] A节点")),
        )
        // genTitle 带分组前缀也算同一节点。
        assertTrue(
            WidgetState.pingBelongsToShownNode("[组] A节点", listOf("A节点", "[组] A节点")),
        )
        // binder 没给名字时显示的就是选中节点，ping 可用。
        assertTrue(WidgetState.pingBelongsToShownNode("Idle", listOf("A节点")))
        assertTrue(WidgetState.pingBelongsToShownNode(null, emptyList()))
    }

    @Test
    fun `error line only while disconnected`() {
        assertEquals(
            "核心拒绝",
            WidgetState.errorLine(WidgetConnState.DISCONNECTED, " 核心拒绝 "),
        )
        assertNull(WidgetState.errorLine(WidgetConnState.CONNECTED, "核心拒绝"))
        assertNull(WidgetState.errorLine(WidgetConnState.CONNECTING, "核心拒绝"))
        assertNull(WidgetState.errorLine(WidgetConnState.DISCONNECTED, ""))
        assertNull(WidgetState.errorLine(WidgetConnState.DISCONNECTED, null))
    }
}
