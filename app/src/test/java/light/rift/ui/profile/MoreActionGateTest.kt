package light.rift.ui.profile

import org.junit.Assert.assertEquals
import org.junit.Test

/** 更多操作移动分组/前置代理守卫：未就绪先明示、有改动先弹
 * 未保存提示、皆无才打开选择弹窗（选完 finish 不静默丢编辑）。 */
class MoreActionGateTest {

    @Test
    fun decide_notReadyFirstEvenWhenDirty() {
        assertEquals(
            MoreActionGate.Decision.NOT_READY,
            MoreActionGate.decide(ready = false, dirty = false),
        )
        assertEquals(
            MoreActionGate.Decision.NOT_READY,
            MoreActionGate.decide(ready = false, dirty = true),
        )
    }

    @Test
    fun decide_dirtyPromptsUnsaved() {
        assertEquals(
            MoreActionGate.Decision.UNSAVED,
            MoreActionGate.decide(ready = true, dirty = true),
        )
    }

    @Test
    fun decide_readyAndCleanProceeds() {
        assertEquals(
            MoreActionGate.Decision.PROCEED,
            MoreActionGate.decide(ready = true, dirty = false),
        )
    }
}
