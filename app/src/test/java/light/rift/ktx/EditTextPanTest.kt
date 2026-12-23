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
    }

    @Test
    fun `clamp stays in range`() {
        assertEquals(0, panClamp(-50, 300))
        assertEquals(150, panClamp(150, 300))
        assertEquals(300, panClamp(999, 300))
        assertEquals(0, panClamp(10, 0))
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
