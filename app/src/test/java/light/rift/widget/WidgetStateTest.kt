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
        assertEquals("86 ms", WidgetState.pingText(WidgetConnState.CONNECTED, 86, 1))
        // 未连接时旧 ping 不冒充当前延时，落中性无数据档。
        assertNull(WidgetState.pingText(WidgetConnState.DISCONNECTED, 86, 1))
        assertNull(WidgetState.pingText(WidgetConnState.CONNECTING, 86, 1))
        assertNull(WidgetState.pingText(WidgetConnState.CONNECTED, 0, 0))
        assertNull(WidgetState.pingText(WidgetConnState.CONNECTED, -1, 1))
        // 测速失败后旧 ping 不冒充，显「超时」走高延迟档。
        assertNull(WidgetState.pingText(WidgetConnState.CONNECTED, 86, 2))
        assertTrue(WidgetState.pingTimedOut(WidgetConnState.CONNECTED, 2))
        assertTrue(WidgetState.pingTimedOut(WidgetConnState.CONNECTED, 3))
        assertFalse(WidgetState.pingTimedOut(WidgetConnState.DISCONNECTED, 2))
    }

    @Test
    fun `ping level thresholds 250 and 500 with timeout bad`() {
        val c = WidgetConnState.CONNECTED
        assertEquals(WidgetPingLevel.NONE, WidgetState.pingLevel(c, 0, 0))
        assertEquals(WidgetPingLevel.GOOD, WidgetState.pingLevel(c, 249, 1))
        assertEquals(WidgetPingLevel.OK, WidgetState.pingLevel(c, 250, 1))
        assertEquals(WidgetPingLevel.OK, WidgetState.pingLevel(c, 500, 1))
        assertEquals(WidgetPingLevel.BAD, WidgetState.pingLevel(c, 501, 1))
        assertEquals(WidgetPingLevel.BAD, WidgetState.pingLevel(c, 86, 2))
        assertEquals(
            WidgetPingLevel.NONE,
            WidgetState.pingLevel(WidgetConnState.DISCONNECTED, 86, 1),
        )
        assertEquals(
            WidgetPingLevel.NONE,
            WidgetState.pingLevel(WidgetConnState.DISCONNECTED, 86, 2),
        )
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

    @Test
    fun `shown profile id follows actual member while connected`() {
        // H5：failover/balancer 自动切成员时 selectedProxy 不动，
        // 已连接/连接中必须按 binder 实际成员 id 显示。
        assertEquals(
            42L,
            WidgetState.shownProfileId(WidgetConnState.CONNECTED, 42L, 7L),
        )
        assertEquals(
            42L,
            WidgetState.shownProfileId(WidgetConnState.CONNECTING, 42L, 7L),
        )
        // binder 没给 id（旧 :bg/核心未起）回落选中节点。
        assertEquals(
            7L,
            WidgetState.shownProfileId(WidgetConnState.CONNECTED, 0L, 7L),
        )
        // 未连接显示选中节点（点开关将连的那个），不看旧成员。
        assertEquals(
            7L,
            WidgetState.shownProfileId(WidgetConnState.DISCONNECTED, 42L, 7L),
        )
        assertEquals(
            7L,
            WidgetState.shownProfileId(WidgetConnState.UNKNOWN, 42L, 7L),
        )
    }

    @Test
    fun `refresh debounce window`() {
        // M10：窗口内不立刻广播（尾补发），满窗口立刻发。
        assertTrue(WidgetState.refreshDue(0L, 1_000L, 350L))
        assertFalse(WidgetState.refreshDue(1_000L, 1_100L, 350L))
        assertFalse(WidgetState.refreshDue(1_000L, 1_349L, 350L))
        assertTrue(WidgetState.refreshDue(1_000L, 1_350L, 350L))
        assertTrue(WidgetState.refreshDue(1_000L, 5_000L, 350L))
    }

    @Test
    fun `refresh gate drops stale generation per widget`() {
        // M12：旧刷新落地时号已过期就丢弃；按 id 独立，
        // 单 id 刷新不作废其它 id 的在途刷新。
        val gate = WidgetRefreshGate()
        val first = gate.next(1)
        val other = gate.next(2)
        assertTrue(gate.isCurrent(1, first))
        val second = gate.next(1)
        assertFalse(gate.isCurrent(1, first))
        assertTrue(gate.isCurrent(1, second))
        assertTrue(gate.isCurrent(2, other))
        gate.forget(intArrayOf(1))
        assertFalse(gate.isCurrent(1, second))
        assertTrue(gate.isCurrent(2, other))
    }

    @Test
    fun `route mode label mirrors core rule global direct`() {
        // 0=规则（默认）、1=全局、2=直连，同 ConfigBuilder；
        // 损坏值核心按规则跑，标签也报规则。
        assertEquals(WidgetRouteMode.RULE, WidgetState.routeMode(0))
        assertEquals(WidgetRouteMode.GLOBAL, WidgetState.routeMode(1))
        assertEquals(WidgetRouteMode.DIRECT, WidgetState.routeMode(2))
        assertEquals(WidgetRouteMode.RULE, WidgetState.routeMode(99))
        assertEquals(WidgetRouteMode.RULE, WidgetState.routeMode(-1))
    }

    @Test
    fun `resolveLayout fixed provider ignores size, legacy adsorbs`() {
        // 354 新三档恒固定布局，尺寸再怪也不变形。
        assertEquals(
            WidgetLayout.BAR,
            WidgetState.resolveLayout(WidgetLayout.BAR, false, 110, 110),
        )
        assertEquals(
            WidgetLayout.MINI,
            WidgetState.resolveLayout(WidgetLayout.MINI, false, 320, 110),
        )
        assertEquals(
            WidgetLayout.COMPACT,
            WidgetState.resolveLayout(WidgetLayout.COMPACT, false, 0, 0),
        )
        // 旧 provider 存量实例停在旧跨度时吸附渲染保画面。
        assertEquals(
            WidgetLayout.MINI,
            WidgetState.resolveLayout(WidgetLayout.WIDE, true, 110, 52),
        )
        assertEquals(
            WidgetLayout.WIDE,
            WidgetState.resolveLayout(WidgetLayout.WIDE, true, 320, 110),
        )
        assertEquals(
            WidgetLayout.WIDE,
            WidgetState.resolveLayout(WidgetLayout.WIDE, true, 0, 0),
        )
        // 名义 4x2（250dp 宽）不被紧凑阈值误吞。
        assertEquals(
            WidgetLayout.WIDE,
            WidgetState.resolveLayout(WidgetLayout.WIDE, true, 250, 110),
        )
        assertEquals(300, WidgetState.nominalWidthDp(WidgetLayout.BAR, 0))
        assertEquals(150, WidgetState.nominalWidthDp(WidgetLayout.MINI, 0))
        assertEquals(280, WidgetState.nominalWidthDp(WidgetLayout.BAR, 280))
    }

    @Test
    fun `layout picks bar by height before compact by width`() {
        // 1 行高走条形系，不能落进紧凑布局裁字（高度判定
        // 先于宽度）：4x1 满宽条形，2x1 窄条专用迷你。
        assertEquals(WidgetLayout.BAR, WidgetState.layout(320, 52))
        assertEquals(WidgetLayout.MINI, WidgetState.layout(110, 40))
        assertEquals(WidgetLayout.MINI, WidgetState.layout(110, 52))
        assertEquals(WidgetLayout.BAR, WidgetState.layout(320, 79))
        // 352 固定四档吸附：1 行高 <200 迷你（2x1，延时
        // 第二行常显）、200 起条形（3x1/4x1 降级渲染）。
        assertEquals(WidgetLayout.MINI, WidgetState.layout(169, 52))
        assertEquals(WidgetLayout.MINI, WidgetState.layout(199, 52))
        assertEquals(WidgetLayout.BAR, WidgetState.layout(200, 52))
        assertEquals(170, WidgetState.MINI_WIDTH_LIMIT_DP)
        // 宽度未知但高度已知是 1 行：仍条形、不猜迷你。
        assertEquals(WidgetLayout.BAR, WidgetState.layout(0, 52))
        // 352 吸附：2 行高 <270 紧凑（2x2/3x2，不套宽
        // 布局出空胶囊）、270 起宽（4x2），80 是高分界。
        assertEquals(WidgetLayout.WIDE, WidgetState.layout(320, 80))
        assertEquals(WidgetLayout.WIDE, WidgetState.layout(270, 110))
        assertEquals(WidgetLayout.COMPACT, WidgetState.layout(269, 110))
        assertEquals(WidgetLayout.COMPACT, WidgetState.layout(250, 110))
        assertEquals(WidgetLayout.COMPACT, WidgetState.layout(200, 110))
        assertEquals(WidgetLayout.COMPACT, WidgetState.layout(110, 110))
        // 2 格宽 + 80dp 高（分界上）：紧凑，不是条形。
        assertEquals(WidgetLayout.COMPACT, WidgetState.layout(110, 80))
        // 尺寸未知（0）不猜条形/紧凑，回落宽布局。
        assertEquals(WidgetLayout.WIDE, WidgetState.layout(0, 0))
        assertEquals(WidgetLayout.WIDE, WidgetState.layout(320, 0))
        assertEquals(WidgetLayout.COMPACT, WidgetState.layout(110, 0))
    }

    @Test
    fun `bar narrow width hides up speed below full second row width`() {
        // 353 协议移第一行：第二行完整需总宽 >=286，
        // 4x1 约 300dp 上下行都显；以下藏上行保下行读全。
        assertTrue(WidgetState.barShowUpSpeed(340))
        assertTrue(WidgetState.barShowUpSpeed(300))
        assertTrue(WidgetState.barShowUpSpeed(286))
        assertFalse(WidgetState.barShowUpSpeed(285))
        assertTrue(WidgetState.barShowProtocol(260))
        assertFalse(WidgetState.barShowProtocol(259))
        assertTrue(WidgetState.barShowProtocol(0))
        assertFalse(WidgetState.barShowUpSpeed(110))
        // <260 再隐藏模式胶囊，260 起显。
        assertTrue(WidgetState.barShowMode(320))
        assertTrue(WidgetState.barShowMode(289))
        assertTrue(WidgetState.barShowMode(260))
        assertFalse(WidgetState.barShowMode(259))
        assertFalse(WidgetState.barShowMode(110))
        // 宽度未知按满宽全显，不误藏。
        assertTrue(WidgetState.barShowUpSpeed(0))
        assertTrue(WidgetState.barShowMode(0))
    }

    @Test
    fun `wide narrow width hides protocol pill to keep mode whole`() {
        assertTrue(WidgetState.wideShowProtocol(330))
        assertTrue(WidgetState.wideShowProtocol(270))
        assertFalse(WidgetState.wideShowProtocol(269))
        assertFalse(WidgetState.wideShowProtocol(200))
        assertTrue(WidgetState.wideShowProtocol(0))
    }

    @Test
    fun `wide protocol max width shrinks before mode pill is squeezed`() {
        // 366 真机：约 320dp 宽、延时胶囊约 74dp、模式
        // 胶囊约 50dp，协议静态上限 76dp 超左列、模式被
        // 挤成空白药丸；动态上限收到 54dp 保模式完整。
        assertEquals(54, WidgetState.wideProtocolMaxWidthDp(320, 74, 50))
        // 够宽给满上限，不误截。
        assertEquals(74, WidgetState.wideProtocolMaxWidthDp(340, 74, 50))
        assertEquals(76, WidgetState.wideProtocolMaxWidthDp(342, 74, 50))
        assertEquals(76, WidgetState.wideProtocolMaxWidthDp(400, 74, 50))
        // 预算刚够成形（40dp）显，再窄整颗藏。
        assertEquals(40, WidgetState.wideProtocolMaxWidthDp(306, 74, 50))
        assertEquals(null, WidgetState.wideProtocolMaxWidthDp(305, 74, 50))
        assertEquals(null, WidgetState.wideProtocolMaxWidthDp(300, 74, 50))
        // 英文模式文案更宽（约 70dp），同宽先藏协议。
        assertEquals(null, WidgetState.wideProtocolMaxWidthDp(320, 74, 70))
        assertEquals(44, WidgetState.wideProtocolMaxWidthDp(330, 74, 70))
        // 字体放大胶囊变宽，预算跟着收。
        assertEquals(null, WidgetState.wideProtocolMaxWidthDp(320, 90, 60))
        // 宽度未知照旧口径给满上限，不误藏/误截。
        assertEquals(76, WidgetState.wideProtocolMaxWidthDp(0, 74, 50))
    }

    @Test
    fun `bar narrowest widths hide down speed and status then ping pill`() {
        // <200 ↓ 速度与状态文案一起让位（第二行整行空），
        // 200 起显（此时 ↑/模式仍按旧档隐藏）。
        assertTrue(WidgetState.barShowDownSpeed(320))
        assertTrue(WidgetState.barShowDownSpeed(200))
        assertFalse(WidgetState.barShowDownSpeed(199))
        assertFalse(WidgetState.barShowDownSpeed(110))
        assertTrue(WidgetState.barShowStatus(320))
        assertTrue(WidgetState.barShowStatus(200))
        assertFalse(WidgetState.barShowStatus(199))
        assertFalse(WidgetState.barShowStatus(110))
        // barShowPing 阈值与迷你界同源：>=170 条形胶囊显；
        // <170 已是迷你布局（延时第二行常显、不走本守卫），
        // 本函数对该区间报 false 不等于 2x1 藏延时。
        assertTrue(WidgetState.barShowPing(320))
        assertTrue(WidgetState.barShowPing(170))
        assertFalse(WidgetState.barShowPing(169))
        assertFalse(WidgetState.barShowPing(110))
        assertEquals(WidgetLayout.MINI, WidgetState.layout(110, 52))
        // 宽度未知按满宽全显，不误藏。
        assertTrue(WidgetState.barShowDownSpeed(0))
        assertTrue(WidgetState.barShowStatus(0))
        assertTrue(WidgetState.barShowPing(0))
    }

    @Test
    fun `size uses portrait minWidth maxHeight landscape maxWidth minHeight`() {
        // 348 M5：options min/max 是两方向尺寸不是上下限。
        // 4x1 竖屏 320x52、横屏更宽更矮的同一部件。
        assertEquals(
            320 to 52,
            WidgetState.sizeDp(320, 480, 52, 52, landscape = false),
        )
        assertEquals(
            480 to 52,
            WidgetState.sizeDp(320, 480, 52, 110, landscape = true),
        )
        // 竖屏高取 maxHeight：4x2 竖 320x110 不误判条形
        // （旧版拿 minHeight=52 横屏高判成条形）。
        val (w, h) = WidgetState.sizeDp(320, 480, 52, 110, landscape = false)
        assertEquals(WidgetLayout.WIDE, WidgetState.layout(w, h))
        // max 为 0 回落 min（启动器没给时同旧行为）。
        assertEquals(
            320 to 52,
            WidgetState.sizeDp(320, 0, 52, 0, landscape = false),
        )
        assertEquals(
            320 to 52,
            WidgetState.sizeDp(320, 0, 52, 0, landscape = true),
        )
    }

    @Test
    fun `speed frame gates generation and layout mismatch`() {
        // 348 M7：断开迟到帧丢弃、布局不一致转全量、
        // 首帧与同布局局部更新。
        assertEquals(
            WidgetSpeedAction.SKIP,
            WidgetState.speedFrameAction(
                connected = false,
                generationCurrent = true,
                lastLayout = WidgetLayout.BAR,
                layout = WidgetLayout.BAR,
            ),
        )
        assertEquals(
            WidgetSpeedAction.SKIP,
            WidgetState.speedFrameAction(
                connected = true,
                generationCurrent = false,
                lastLayout = WidgetLayout.BAR,
                layout = WidgetLayout.BAR,
            ),
        )
        assertEquals(
            WidgetSpeedAction.FULL_REFRESH,
            WidgetState.speedFrameAction(
                connected = true,
                generationCurrent = true,
                lastLayout = WidgetLayout.WIDE,
                layout = WidgetLayout.BAR,
            ),
        )
        assertEquals(
            WidgetSpeedAction.PARTIAL,
            WidgetState.speedFrameAction(
                connected = true,
                generationCurrent = true,
                lastLayout = null,
                layout = WidgetLayout.BAR,
            ),
        )
        assertEquals(
            WidgetSpeedAction.PARTIAL,
            WidgetState.speedFrameAction(
                connected = true,
                generationCurrent = true,
                lastLayout = WidgetLayout.BAR,
                layout = WidgetLayout.BAR,
            ),
        )
    }

    @Test
    fun `protocol label hides unknown instead of faking`() {
        assertEquals("Hysteria2", WidgetState.protocolLabel("Hysteria2"))
        assertEquals("VLESS", WidgetState.protocolLabel(" VLESS "))
        assertNull(WidgetState.protocolLabel(null))
        assertNull(WidgetState.protocolLabel("  "))
        // displayType() 未知类型占位不能上桌面。
        assertNull(WidgetState.protocolLabel("Undefined type 42"))
    }
}
