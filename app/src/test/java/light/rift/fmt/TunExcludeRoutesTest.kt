package light.rift.fmt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TUN 排除网段路由相减单测（2026-12-21 夜批①）。
 */
class TunExcludeRoutesTest {

    private fun subtractText(base: List<String>, excludes: List<String>): List<String> =
        TunExcludeRoutes.subtract(base, excludes).map { it.toText() }

    @Test
    fun noExcludes_baseUnchanged() {
        assertEquals(
            listOf("0.0.0.0/0", "::/0"),
            subtractText(listOf("0.0.0.0/0", "::/0"), emptyList()),
        )
    }

    @Test
    fun excludePrivateFromDefault_v4() {
        val result = subtractText(listOf("0.0.0.0/0"), listOf("192.168.0.0/16"))
        // 互补段不含 192.168.0.0/16，且首尾覆盖其余空间。
        assertTrue(result.none { it.startsWith("192.168.") })
        assertEquals("0.0.0.0/1", result.first())
        assertTrue(result.contains("192.169.0.0/16"))
        assertTrue(result.contains("192.160.0.0/13"))
        assertEquals("224.0.0.0/3", result.last())
    }

    @Test
    fun excludeEverything_empty() {
        assertEquals(
            emptyList<String>(),
            subtractText(listOf("10.0.0.0/8"), listOf("0.0.0.0/0")),
        )
        assertEquals(
            emptyList<String>(),
            subtractText(listOf("10.0.0.0/8"), listOf("10.0.0.0/8")),
        )
    }

    @Test
    fun excludeNonOverlapping_baseUnchanged() {
        assertEquals(
            listOf("10.0.0.0/8"),
            subtractText(listOf("10.0.0.0/8"), listOf("192.168.0.0/16")),
        )
    }

    @Test
    fun excludeV6FromDefault() {
        val result = subtractText(listOf("::/0"), listOf("fd00::/8"))
        assertTrue(result.none { it.startsWith("fd00:") || it == "fd00::/8" })
        assertEquals("fe00::/7", result.last())
    }

    @Test
    fun v4ExcludeDoesNotTouchV6Base() {
        assertEquals(
            listOf("::/0"),
            subtractText(listOf("::/0"), listOf("192.168.0.0/16")),
        )
    }

    @Test
    fun multipleExcludesAndBypassBase() {
        // 绕过局域网基础段（节选）减一条公网排除段。
        val result = subtractText(
            listOf("1.0.0.0/8", "2.0.0.0/7"),
            listOf("1.2.3.0/24", "8.8.8.0/24"),
        )
        assertTrue(result.none { it == "1.2.3.0/24" })
        assertTrue(result.contains("2.0.0.0/7"))
        assertTrue(result.first() == "1.0.0.0/15")
    }

    @Test
    fun invalidInputIgnored() {
        assertEquals(
            listOf("0.0.0.0/0"),
            subtractText(listOf("0.0.0.0/0", "junk"), listOf("also-junk")),
        )
    }

    @Test
    fun hostBitsMasked() {
        // 排除段写了主机位，按网络地址算。
        val result = subtractText(listOf("192.168.1.0/24"), listOf("192.168.1.77/24"))
        assertEquals(emptyList<String>(), result)
    }
}
