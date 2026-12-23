package light.rift.fmt

import light.rift.fmt.wireguard.WarpMetaIdentity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 263 审核 H-B2：warpMeta 身份绑定纯判定。 */
class WarpMetaIdentityTest {

    private val key = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="

    @Test
    fun hashStableAndTrimmed() {
        assertEquals(WarpMetaIdentity.keyHash(key), WarpMetaIdentity.keyHash(" $key "))
        assertEquals(64, WarpMetaIdentity.keyHash(key).length)
    }

    @Test
    fun matchesOnlySameKey() {
        val meta = """{"device_id":"d","key_hash":"${WarpMetaIdentity.keyHash(key)}"}"""
        assertTrue(WarpMetaIdentity.matches(meta, key))
        assertFalse(WarpMetaIdentity.matches(meta, "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB="))
    }

    @Test
    fun legacyMetaWithoutHashNeverMatches() {
        // 旧版 meta 无 key_hash：恢复保留时判不匹配丢弃，
        // 正常使用路径回填后才算数。
        assertFalse(WarpMetaIdentity.matches("""{"device_id":"d"}""", key))
        assertFalse(WarpMetaIdentity.matches(null, key))
        assertNull(WarpMetaIdentity.storedKeyHash("""{"device_id":"d"}"""))
    }

    @Test
    fun keyHashNormalizesKeySpelling() {
        // 同一把钥匙的 url-safe/缺 padding 写法同哈希。
        val canonical = "+//+AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
        val urlSafeNoPad = "-__-AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
        assertEquals(
            WarpMetaIdentity.keyHash(canonical),
            WarpMetaIdentity.keyHash(urlSafeNoPad),
        )
        assertEquals(
            WarpMetaIdentity.keyHash(canonical),
            WarpMetaIdentity.keyHash(" $canonical "),
        )
    }

    @Test
    fun matchesLegacyRawHashAndNormalizedHash() {
        val canonical = "+//+AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
        val urlSafeNoPad = "-__-AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
        // 存量 meta：旧口径对变体原文算的哈希（双算兼容）。
        val legacyDigest = java.security.MessageDigest
            .getInstance("SHA-256")
            .digest(urlSafeNoPad.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val legacyMeta = """{"key_hash":"$legacyDigest"}"""
        assertTrue(WarpMetaIdentity.matches(legacyMeta, urlSafeNoPad))
        // 新口径 meta（归一哈希）对变体写法也认。
        val newMeta =
            """{"key_hash":"${WarpMetaIdentity.keyHash(canonical)}"}"""
        assertTrue(WarpMetaIdentity.matches(newMeta, urlSafeNoPad))
        assertFalse(WarpMetaIdentity.matches(newMeta, key))
    }

    @Test
    fun deviceCredentialsNeedWellFormedMeta() {
        // 完好 meta（有/无 key_hash 都算带凭据，回填另判）。
        assertTrue(
            WarpMetaIdentity.hasDeviceCredentials(
                """{"device_id":"d","token":"t"}"""
            )
        )
        assertTrue(
            WarpMetaIdentity.hasDeviceCredentials(
                """ {"device_id" : "d", "token" : "t", "license_bound":true} """
            )
        )
        // 损坏 meta：非 JSON/截断/缺字段/空值一律不算，
        // hasMeta 据此清除判无，不再误判有 meta。
        assertFalse(WarpMetaIdentity.hasDeviceCredentials(null))
        assertFalse(WarpMetaIdentity.hasDeviceCredentials(""))
        assertFalse(WarpMetaIdentity.hasDeviceCredentials("not json"))
        assertFalse(
            WarpMetaIdentity.hasDeviceCredentials(
                "{\"device_id\":\"d\",\"token\":\"t\""
            )
        )
        assertFalse(
            WarpMetaIdentity.hasDeviceCredentials("""{"device_id":"d"}""")
        )
        assertFalse(
            WarpMetaIdentity.hasDeviceCredentials("""{"token":"t"}""")
        )
        assertFalse(
            WarpMetaIdentity.hasDeviceCredentials(
                """{"device_id":" ","token":"t"}"""
            )
        )
        assertFalse(
            WarpMetaIdentity.hasDeviceCredentials(
                """{"device_id":"d","token":""}"""
            )
        )
        assertFalse(
            WarpMetaIdentity.hasDeviceCredentials(
                """{"device_id":"d","token":"t"} trailing"""
            )
        )
    }

    @Test
    fun licenseBoundDetection() {
        assertTrue(WarpMetaIdentity.licenseBound("""{"license_bound":true}"""))
        assertTrue(WarpMetaIdentity.licenseBound("""{"license_bound": true}"""))
        assertFalse(WarpMetaIdentity.licenseBound("""{"license_bound":false}"""))
        assertFalse(WarpMetaIdentity.licenseBound(null))
    }
}
