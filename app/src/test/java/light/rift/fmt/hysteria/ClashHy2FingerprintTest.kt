package light.rift.fmt.hysteria

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 236：Clash/mihomo YAML hysteria2 fingerprint 字段映射纯判定。
 * 合法 hex（可带冒号/大小写）归一化为 64 位小写；非法值原样保留，
 * 让 validateBean 跳过并明示，不静默丢指纹；空/缺失为未设置。
 */
class ClashHy2FingerprintTest {

    private val hex = "0123456789abcdef".repeat(4)

    @Test
    fun plainHexNormalized() {
        assertEquals(hex, certificateSha256FromClashFingerprint(hex))
        assertEquals(hex, certificateSha256FromClashFingerprint(hex.uppercase()))
        assertEquals(hex, certificateSha256FromClashFingerprint("  $hex  "))
    }

    @Test
    fun colonSeparatedHexNormalized() {
        val colon = hex.chunked(2).joinToString(":").uppercase()
        assertEquals(hex, certificateSha256FromClashFingerprint(colon))
    }

    @Test
    fun invalidKeptVerbatimForValidation() {
        // 非法值不能被吞成 ""（那等于静默关闭证书校验），
        // 须原样存下由 validateBean 拦截并明示。
        assertEquals("not-a-fingerprint", certificateSha256FromClashFingerprint("not-a-fingerprint"))
        assertEquals("abcd", certificateSha256FromClashFingerprint(" abcd "))
        assertEquals("z".repeat(64), certificateSha256FromClashFingerprint("z".repeat(64)))
    }

    @Test
    fun blankMeansUnset() {
        assertEquals("", certificateSha256FromClashFingerprint(null))
        assertEquals("", certificateSha256FromClashFingerprint(""))
        assertEquals("", certificateSha256FromClashFingerprint("   "))
    }
}
