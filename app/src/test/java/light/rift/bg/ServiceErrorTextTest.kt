package light.rift.bg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServiceErrorTextTest {

    @Test
    fun `friendly and raw both kept`() {
        val text = ServiceErrorText.format(
            "失败:", "配置有误", "decode config: unknown field \"foo\""
        )
        assertEquals("失败:配置有误（decode config: unknown field \"foo\"）", text)
    }

    @Test
    fun `same friendly and raw not duplicated`() {
        val text = ServiceErrorText.format("Failed: ", "boom", "boom")
        assertEquals("Failed: boom", text)
    }

    @Test
    fun `server ip and subscription token scrubbed`() {
        val text = ServiceErrorText.forDisplay(
            "dial tcp 203.0.113.7:443 failed, see https://example.com/sub?token=secret"
        )
        assertFalse(text.contains("203.0.113.7"))
        assertFalse(text.contains("secret"))
        assertTrue(text.contains("•••:443"))
        assertTrue(text.contains("https://example.com"))
    }

    @Test
    fun `userinfo ipv6 uuid and share link scrubbed`() {
        val text = ServiceErrorText.forDisplay(
            "https://user:pass@example.com/x vless://550e8400-e29b-41d4-a716-" +
                "446655440000@host:443 dial [2001:db8::1]:443"
        )
        assertFalse(text.contains("pass"))
        assertFalse(text.contains("550e8400"))
        assertFalse(text.contains("2001:db8"))
        assertTrue(text.contains("https://example.com"))
    }

    @Test
    fun `long core reply truncated to one line`() {
        val text = ServiceErrorText.forDisplay("line1\n" + "x".repeat(500))
        assertFalse(text.contains("\n"))
        assertTrue(text.length <= ServiceErrorText.MAX_LENGTH)
        assertTrue(text.endsWith("…"))
    }
}
