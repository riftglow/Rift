package light.rift.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 出口 IP 首轮探测退避重试判定（329）：只救 endpoint 未就绪的快速失败。 */
class EgressRetryTest {

    @Test
    fun fastFailureWhileConnectedRetries() {
        // MASQUE 握手未完时三源立刻 EOF，整链几十毫秒全灭。
        assertTrue(EgressIp.shouldRetryAfterFastFailure(connected = true, elapsedMs = 50))
        assertTrue(EgressIp.shouldRetryAfterFastFailure(connected = true, elapsedMs = 1999))
    }

    @Test
    fun slowFailureDoesNotRetry() {
        // 源超时说明节点真不通，重试只把等待翻倍。
        assertFalse(EgressIp.shouldRetryAfterFastFailure(connected = true, elapsedMs = 2000))
        assertFalse(EgressIp.shouldRetryAfterFastFailure(connected = true, elapsedMs = 9000))
    }

    @Test
    fun directQueryDoesNotRetry() {
        assertFalse(EgressIp.shouldRetryAfterFastFailure(connected = false, elapsedMs = 50))
    }
}
