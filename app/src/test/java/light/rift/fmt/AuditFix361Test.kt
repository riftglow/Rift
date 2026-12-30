package light.rift.fmt

import light.rift.database.ProxyEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * 0.2.46 正式版前审核（361）修复的回归网：
 * - ShadowTLS SN 链接此前拼成 sn://null，TypeMap 补齐；
 * - 测速实例隔离收口：cache_file 关死、clash_api 摘掉。
 */
class AuditFix361Test {

    @Test
    fun shadowTlsInTypeMap() {
        assertEquals(ProxyEntity.TYPE_SHADOWTLS, TypeMap["shadowtls"])
        assertEquals("shadowtls", TypeMap.reversed[ProxyEntity.TYPE_SHADOWTLS])
    }

    @Test
    fun sanitizeForTestForcesCacheOffAndDropsClashApi() {
        val map = mutableMapOf<String, Any?>(
            "experimental" to mutableMapOf<String, Any?>(
                "cache_file" to mutableMapOf<String, Any?>(
                    "enabled" to true,
                    "path" to "cache.db",
                ),
                "clash_api" to mutableMapOf<String, Any?>(
                    "external_controller" to "127.0.0.1:9090",
                ),
            ),
        )
        sanitizeForTest(map)
        @Suppress("UNCHECKED_CAST")
        val experimental = map["experimental"] as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val cacheFile = experimental["cache_file"] as Map<String, Any?>
        assertEquals(false, cacheFile["enabled"])
        assertEquals("cache-test.db", cacheFile["path"])
        assertFalse(experimental.containsKey("clash_api"))
    }

    @Test
    fun sanitizeForTestCreatesExperimentalWhenMissing() {
        val map = mutableMapOf<String, Any?>()
        sanitizeForTest(map)
        @Suppress("UNCHECKED_CAST")
        val experimental = map["experimental"] as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val cacheFile = experimental["cache_file"] as Map<String, Any?>
        assertEquals(false, cacheFile["enabled"])
    }
}
