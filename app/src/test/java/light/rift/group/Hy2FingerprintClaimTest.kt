package light.rift.group

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 236 复核 M3：hy2 指纹认领过渡纯判定。一空一有忽略指纹差异
 * 认领（236 前导入的旧节点指纹为空、新订阅才带 fingerprint，
 * 或订阅撤掉指纹）；两边都有且不同是两张证书，不认领。
 * 其余连接参数全同由认领键保证，不在本判定内。
 */
class Hy2FingerprintClaimTest {

    private val fpA = "a".repeat(64)
    private val fpB = "b".repeat(64)

    @Test
    fun bothBlankCompatible() {
        assertTrue(hy2FingerprintClaimCompatible("", ""))
        assertTrue(hy2FingerprintClaimCompatible("  ", ""))
    }

    @Test
    fun oldBlankNewHasFingerprintCompatible() {
        // 过渡主场景：旧节点没指纹、新订阅带上了，改名也要认领。
        assertTrue(hy2FingerprintClaimCompatible("", fpA))
    }

    @Test
    fun oldHasFingerprintNewBlankCompatible() {
        // 反之：订阅撤掉指纹，仍是同一节点。
        assertTrue(hy2FingerprintClaimCompatible(fpA, ""))
    }

    @Test
    fun sameFingerprintCompatible() {
        assertTrue(hy2FingerprintClaimCompatible(fpA, fpA))
        assertTrue(hy2FingerprintClaimCompatible(" $fpA ", fpA))
    }

    @Test
    fun differentFingerprintsIncompatible() {
        // 两边都有且不同：可能不是同一台服务器，不认领。
        assertFalse(hy2FingerprintClaimCompatible(fpA, fpB))
        assertFalse(hy2FingerprintClaimCompatible(fpB, fpA))
    }
}
