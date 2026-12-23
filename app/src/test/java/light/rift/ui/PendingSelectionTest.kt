package light.rift.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 299 复核 L1：服务分流 apply 排队选择的判定。页面 detach 时
 * 完成回调同样按此判定应用排队选择的数据侧，不再先 remove
 * 排队再因 !isAdded 静默丢弃用户最后一次选择。
 */
class PendingSelectionTest {

    @Test
    fun pendingDifferentFromApplied_applies() {
        assertTrue(shouldApplyPendingSelection(true, -1L, 0L))
        assertTrue(shouldApplyPendingSelection(true, null, 0L))
        assertTrue(shouldApplyPendingSelection(true, 0L, null))
    }

    @Test
    fun pendingSameAsApplied_skips() {
        assertFalse(shouldApplyPendingSelection(true, 0L, 0L))
        assertFalse(shouldApplyPendingSelection(true, null, null))
        assertFalse(shouldApplyPendingSelection(true, -2L, -2L))
    }

    @Test
    fun noPending_skips() {
        assertFalse(shouldApplyPendingSelection(false, null, 0L))
        assertFalse(shouldApplyPendingSelection(false, -1L, 0L))
    }
}
