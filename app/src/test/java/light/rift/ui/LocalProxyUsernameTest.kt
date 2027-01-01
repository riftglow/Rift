package light.rift.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 373：本地代理用户名校验——trim 后非空、≤64 字符、
 * 无空白/冒号/控制字符；合法返回 trim 值。
 */
class LocalProxyUsernameTest {

    @Test
    fun validNamesPass() {
        assertEquals("rift", LocalProxyUsername.normalize("rift"))
        assertEquals("user-1_x.y", LocalProxyUsername.normalize("user-1_x.y"))
        assertEquals("a".repeat(64), LocalProxyUsername.normalize("a".repeat(64)))
    }

    @Test
    fun surroundingWhitespaceTrimmed() {
        assertEquals("rift", LocalProxyUsername.normalize("  rift  "))
    }

    @Test
    fun emptyRejected() {
        assertNull(LocalProxyUsername.normalize(null))
        assertNull(LocalProxyUsername.normalize(""))
        assertNull(LocalProxyUsername.normalize("   "))
    }

    @Test
    fun innerWhitespaceColonAndControlRejected() {
        assertNull(LocalProxyUsername.normalize("a b"))
        assertNull(LocalProxyUsername.normalize("a\tb"))
        assertNull(LocalProxyUsername.normalize("a:b"))
        assertNull(LocalProxyUsername.normalize("a\u0001b"))
        assertNull(LocalProxyUsername.normalize("a\u007Fb"))
    }

    @Test
    fun tooLongRejected() {
        assertNull(LocalProxyUsername.normalize("a".repeat(65)))
    }

    @Test
    fun healedFallsBackToDefaultOnIllegalStoredValue() {
        // 373 审核：备份恢复带进的非法存值自愈回退 "rift"，
        // 合法存值原样（trim 后）保留。
        assertEquals("rift", LocalProxyUsername.healed(null))
        assertEquals("rift", LocalProxyUsername.healed(""))
        assertEquals("rift", LocalProxyUsername.healed("   "))
        assertEquals("rift", LocalProxyUsername.healed("a:b"))
        assertEquals("rift", LocalProxyUsername.healed("a b"))
        assertEquals("rift", LocalProxyUsername.healed("a".repeat(65)))
        assertEquals("alice", LocalProxyUsername.healed("alice"))
        assertEquals("alice", LocalProxyUsername.healed("  alice  "))
    }
}
