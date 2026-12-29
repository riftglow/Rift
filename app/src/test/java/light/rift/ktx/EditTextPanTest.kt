package light.rift.ktx

import android.view.Gravity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EditTextPanTest {

    @Test
    fun `max scroll is overflow only`() {
        // 内容比框宽才有得滑，刚好放下/更窄为 0。
        assertEquals(300, panMaxScroll(600, 32, 332))
        assertEquals(0, panMaxScroll(300, 32, 332))
        assertEquals(0, panMaxScroll(100, 32, 332))
        // 尾部余量只在真溢出时加：溢出能多拉一截离尾图标，
        // 放得下仍为 0 不空滑（357 密码弹窗拉不到尾）。
        assertEquals(348, panMaxScroll(600, 32, 332, endSlack = 48))
        assertEquals(0, panMaxScroll(300, 32, 332, endSlack = 48))
        // 余量只留光标宽 2dp（359 量图校准）：compound
        // padding 已含眼睛预留，16dp 重复计算尾后空白多。
        assertEquals(2, panEndSlackPx(1f))
        assertEquals(6, panEndSlackPx(2.75f))
        assertEquals(2, panEndSlackPx(0.5f))
    }

    @Test
    fun `clamp stays in range`() {
        assertEquals(0, panClamp(-50, 300))
        assertEquals(150, panClamp(150, 300))
        assertEquals(300, panClamp(999, 300))
        assertEquals(0, panClamp(10, 0))
    }

    @Test
    fun `tap collapses selection only for a real tap`() {
        // 选中后轻点：收起选中落光标。
        assertTrue(
            shouldCollapseSelectionOnTap(
                hadSelectionAtDown = true, wasPanning = false,
                durationMs = 80, longPressTimeoutMs = 400,
                dx = 2f, dy = 1f, touchSlop = 24,
            )
        )
        // 没选中/横滑过/长按/位移超阈值：都不收。
        assertFalse(
            shouldCollapseSelectionOnTap(
                hadSelectionAtDown = false, wasPanning = false,
                durationMs = 80, longPressTimeoutMs = 400,
                dx = 0f, dy = 0f, touchSlop = 24,
            )
        )
        assertFalse(
            shouldCollapseSelectionOnTap(
                hadSelectionAtDown = true, wasPanning = true,
                durationMs = 80, longPressTimeoutMs = 400,
                dx = 0f, dy = 0f, touchSlop = 24,
            )
        )
        assertFalse(
            shouldCollapseSelectionOnTap(
                hadSelectionAtDown = true, wasPanning = false,
                durationMs = 400, longPressTimeoutMs = 400,
                dx = 0f, dy = 0f, touchSlop = 24,
            )
        )
        assertFalse(
            shouldCollapseSelectionOnTap(
                hadSelectionAtDown = true, wasPanning = false,
                durationMs = 80, longPressTimeoutMs = 400,
                dx = 25f, dy = 0f, touchSlop = 24,
            )
        )
    }

    @Test
    fun `single line judgement spares multiline`() {
        val center = Gravity.CENTER_VERTICAL or Gravity.START
        assertTrue(isSingleLineField(1, center))
        assertTrue(isSingleLineField(0, center))
        // 镜像链接/hosts minLines=3、源码编辑器顶对齐：不装。
        assertFalse(isSingleLineField(3, center))
        assertFalse(
            isSingleLineField(1, Gravity.TOP or Gravity.START)
        )
    }
}
