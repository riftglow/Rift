package light.rift.fmt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 236 失效目标警告纯判定：规则出口节点/分组已删（本次构建没建成
 * 对应出站）才算失效；主代理/直连/拦截/当前主节点永不失效。
 */
class RuleOutboundStaleTest {

    private val mainId = 9L
    private val builtProfiles = setOf(7L, 9L)
    private val builtGroups = setOf(3L)

    private fun stale(outbound: Long) =
        ruleOutboundStale(outbound, mainId, builtProfiles, builtGroups)

    @Test
    fun fixedOutboundsNeverStale() {
        assertFalse(stale(0L))   // 主代理
        assertFalse(stale(-1L))  // 直连
        assertFalse(stale(-2L))  // 拦截
    }

    @Test
    fun profileOutbound() {
        assertFalse(stale(9L))   // 当前主节点，走 TAG_PROXY
        assertFalse(stale(7L))   // 已建成的规则节点
        assertTrue(stale(404L))  // 节点已删除
    }

    @Test
    fun groupOutbound() {
        assertFalse(stale(groupOutboundId(3L)))   // 已建成的分组
        assertTrue(stale(groupOutboundId(404L)))  // 分组已删除/已空
    }

    @Test
    fun namesLabelCapsAtFive() {
        assertEquals("a、b", staleRuleNamesLabel(listOf("a", "b")))
        assertEquals(
            "a、b、c、d、e…",
            staleRuleNamesLabel(listOf("a", "b", "c", "d", "e", "f"))
        )
        assertEquals("", staleRuleNamesLabel(emptyList()))
    }
}
