package light.rift.group

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClashYamlSectionsTest {

    @Test
    fun `full clash config reports ignored sections in fixed order`() {
        val yaml = mapOf<String, Any?>(
            "proxies" to listOf(mapOf("name" to "a")),
            "dns" to mapOf("enable" to true),
            "rules" to listOf("MATCH,DIRECT"),
            "proxy-groups" to listOf(mapOf("name" to "g")),
            "port" to 7890,
            "mode" to "rule",
        )
        assertEquals(
            listOf("rules", "proxy-groups", "dns"),
            ClashYamlSections.ignoredSections(yaml)
        )
        assertFalse(ClashYamlSections.isProvidersOnly(yaml))
    }

    @Test
    fun `proxies only config reports nothing`() {
        val yaml = mapOf<String, Any?>(
            "proxies" to listOf(mapOf("name" to "a")),
            "global-client-fingerprint" to "chrome",
        )
        assertEquals(emptyList<String>(), ClashYamlSections.ignoredSections(yaml))
    }

    @Test
    fun `empty sections do not count`() {
        val yaml = mapOf<String, Any?>(
            "proxies" to listOf(mapOf("name" to "a")),
            "rules" to emptyList<String>(),
            "dns" to emptyMap<String, Any?>(),
        )
        assertEquals(emptyList<String>(), ClashYamlSections.ignoredSections(yaml))
    }

    @Test
    fun `providers only detected with missing or empty proxies`() {
        val providers = mapOf("p1" to mapOf("type" to "http", "url" to "https://x"))
        assertTrue(
            ClashYamlSections.isProvidersOnly(mapOf("proxy-providers" to providers))
        )
        assertTrue(
            ClashYamlSections.isProvidersOnly(
                mapOf(
                    "proxies" to emptyList<Any?>(),
                    "proxy-providers" to providers,
                )
            )
        )
        assertFalse(
            ClashYamlSections.isProvidersOnly(
                mapOf(
                    "proxies" to listOf(mapOf("name" to "a")),
                    "proxy-providers" to providers,
                )
            )
        )
        assertFalse(ClashYamlSections.isProvidersOnly(mapOf("proxies" to emptyList<Any?>())))
    }
}
