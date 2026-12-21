package light.rift.core.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * mergeMap 的 +列表按 tag 合并单测（2026-12-21 夜批①）：
 * 自定义配置常用项 TUN 补丁靠它并进生成的 tun-in。
 */
class UtilMergeMapTest {

    @Test
    fun plusInboundsTunPatch_mergesIntoExistingTunKeepsMixed() {
        val dst = mutableMapOf<String, Any?>(
            "inbounds" to listOf(
                mapOf("type" to "tun", "tag" to "tun-in", "mtu" to 1400L),
                mapOf("type" to "mixed", "tag" to "mixed-in", "listen_port" to 59253L),
            )
        )
        val src = mapOf<String, Any?>(
            "+inbounds" to listOf(
                mapOf(
                    "type" to "tun", "tag" to "tun-in",
                    "route_exclude_address" to listOf("192.168.0.0/16"),
                    "strict_route" to true,
                )
            )
        )
        val merged = Util.mergeMap(dst, src)
        @Suppress("UNCHECKED_CAST")
        val inbounds = merged["inbounds"] as List<Map<String, Any?>>
        assertEquals(2, inbounds.size)
        assertEquals(1400L, inbounds[0]["mtu"])
        assertEquals(listOf("192.168.0.0/16"), inbounds[0]["route_exclude_address"])
        assertEquals(true, inbounds[0]["strict_route"])
        assertEquals("mixed-in", inbounds[1]["tag"])
        assertEquals(59253L, inbounds[1]["listen_port"])
    }

    @Test
    fun plusInboundsTunPatch_droppedWhenNoTunInbound() {
        // 仅代理模式：只有 mixed，tun 补丁不能硬插出一个 TUN。
        val dst = mutableMapOf<String, Any?>(
            "inbounds" to listOf(mapOf("type" to "mixed", "tag" to "mixed-in"))
        )
        val src = mapOf<String, Any?>(
            "+inbounds" to listOf(
                mapOf("type" to "tun", "tag" to "tun-in", "strict_route" to true)
            )
        )
        val merged = Util.mergeMap(dst, src)
        @Suppress("UNCHECKED_CAST")
        val inbounds = merged["inbounds"] as List<Map<String, Any?>>
        assertEquals(1, inbounds.size)
        assertEquals("mixed-in", inbounds[0]["tag"])
    }

    @Test
    fun plusListUntaggedAndNewTag_prependAsBefore() {
        val dst = mutableMapOf<String, Any?>(
            "dns" to mutableMapOf<String, Any?>(
                "servers" to listOf(mapOf("type" to "udp", "tag" to "dns-remote")),
                "rules" to listOf(mapOf("server" to "dns-remote")),
            )
        )
        val src = mapOf<String, Any?>(
            "dns" to mapOf(
                "+servers" to listOf(
                    mapOf("type" to "hosts", "tag" to "dns-hosts-rift"),
                ),
                "+rules" to listOf(mapOf("server" to "dns-hosts-rift")),
            )
        )
        val merged = Util.mergeMap(dst, src)
        @Suppress("UNCHECKED_CAST")
        val dns = merged["dns"] as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val servers = dns["servers"] as List<Map<String, Any?>>
        assertEquals(listOf("dns-hosts-rift", "dns-remote"), servers.map { it["tag"] })
        @Suppress("UNCHECKED_CAST")
        val rules = dns["rules"] as List<Map<String, Any?>>
        assertEquals(listOf("dns-hosts-rift", "dns-remote"), rules.map { it["server"] })
    }

    @Test
    fun appendListTagged_mergesIntoExisting() {
        val dst = mutableMapOf<String, Any?>(
            "outbounds" to listOf(mapOf("type" to "direct", "tag" to "direct"))
        )
        val src = mapOf<String, Any?>(
            "outbounds+" to listOf(mapOf("tag" to "direct", "domain_strategy" to "ipv4_only"))
        )
        val merged = Util.mergeMap(dst, src)
        @Suppress("UNCHECKED_CAST")
        val outbounds = merged["outbounds"] as List<Map<String, Any?>>
        assertEquals(1, outbounds.size)
        assertEquals("ipv4_only", outbounds[0]["domain_strategy"])
        assertTrue(outbounds[0]["type"] == "direct")
    }

    @Test
    fun plainList_stillReplaces() {
        val dst = mutableMapOf<String, Any?>("inbounds" to listOf(mapOf("tag" to "tun-in")))
        val src = mapOf<String, Any?>("inbounds" to listOf(mapOf("tag" to "only")))
        val merged = Util.mergeMap(dst, src)
        @Suppress("UNCHECKED_CAST")
        val inbounds = merged["inbounds"] as List<Map<String, Any?>>
        assertEquals(listOf("only"), inbounds.map { it["tag"] })
    }
}
