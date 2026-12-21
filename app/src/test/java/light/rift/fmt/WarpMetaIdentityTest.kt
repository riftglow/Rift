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
    fun licenseBoundDetection() {
        assertTrue(WarpMetaIdentity.licenseBound("""{"license_bound":true}"""))
        assertTrue(WarpMetaIdentity.licenseBound("""{"license_bound": true}"""))
        assertFalse(WarpMetaIdentity.licenseBound("""{"license_bound":false}"""))
        assertFalse(WarpMetaIdentity.licenseBound(null))
    }
}
