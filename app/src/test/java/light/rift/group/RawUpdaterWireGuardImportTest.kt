package light.rift.group

import light.rift.fmt.wireguard.WireGuardBean
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 263 审核：WireGuard 导入三路——.conf 坏 Peer/丢弃字段记
 * skipped、sing-box endpoints 真解析、wireguard outbound
 * 真解析。Clash wireguard 分支走 parseRaw 全链（需 Android
 * app），不在 JVM 单测覆盖，靠代码审查+真机。
 */
class RawUpdaterWireGuardImportTest {

    private val key = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="

    @Test
    fun confBadPeerAndDroppedFieldsRecorded() {
        val skipped = mutableListOf<String>()
        val beans = RawUpdater.parseWireGuard(
            """
            [Interface]
            PrivateKey = $key
            Address = 172.16.0.2/32
            DNS = 1.1.1.1
            MTU = 1280

            [Peer]
            PublicKey = $key
            Endpoint = engage.cloudflareclient.com:2408
            AllowedIPs = 0.0.0.0/0, ::/0
            PersistentKeepalive = 25

            [Peer]
            Endpoint = 162.159.192.1:2408
            """.trimIndent(),
            skipped,
        )
        assertEquals(1, beans.size)
        assertEquals("engage.cloudflareclient.com", beans[0].serverAddress)
        assertEquals(2408, beans[0].serverPort)
        // DNS 丢弃明示、坏 Peer（缺 PublicKey）点名。
        assertTrue(skipped.any { it.contains("DNS") })
        assertTrue(skipped.any { it.contains("Peer 2") && it.contains("PublicKey") })
    }

    @Test
    fun confSplitTunnelAndKeepaliveNoted() {
        val skipped = mutableListOf<String>()
        RawUpdater.parseWireGuard(
            """
            [Interface]
            PrivateKey = $key
            Address = 10.0.0.2/32

            [Peer]
            PublicKey = $key
            Endpoint = [2606:4700:d0::a29f:c001]:2408
            AllowedIPs = 10.0.0.0/8
            PersistentKeepalive = 0
            """.trimIndent(),
            skipped,
        )
        assertTrue(skipped.any { it.contains("AllowedIPs") })
        assertTrue(skipped.any { it.contains("PersistentKeepalive=0") })
    }

    @Test
    fun confV4OnlyAndMissingAllowedIpsNoted() {
        // 仅 v4 / 没写 AllowedIPs 以前静默变双栈全隧道，
        // 现在记 skipped 明示；双栈全路由仍不报（见首测）。
        val skipped = mutableListOf<String>()
        RawUpdater.parseWireGuard(
            """
            [Interface]
            PrivateKey = $key
            Address = 10.0.0.2/32

            [Peer]
            PublicKey = $key
            Endpoint = 162.159.192.1:2408
            AllowedIPs = 0.0.0.0/0

            [Peer]
            PublicKey = $key
            Endpoint = 162.159.192.2:2408
            """.trimIndent(),
            skipped,
        )
        assertTrue(
            skipped.any {
                it.contains("Peer 1") && it.contains("IPv4-only")
            }
        )
        assertTrue(
            skipped.any {
                it.contains("Peer 2") && it.contains("missing")
            }
        )
    }

    @Test
    fun confLowercaseKeysAndBadMtuNoted() {
        val skipped = mutableListOf<String>()
        val beans = RawUpdater.parseWireGuard(
            """
            [interface]
            privatekey = $key
            address = 172.16.0.2/32
            mtu = abc

            [peer]
            publickey = $key
            presharedkey = $key
            endpoint = 162.159.192.1:2408
            allowedips = 0.0.0.0/0
            """.trimIndent(),
            skipped,
        )
        assertEquals(1, beans.size)
        assertEquals(1420, beans[0].mtu)
        assertEquals(key, beans[0].peerPreSharedKey)
        assertTrue(skipped.any { it.contains("MTU=abc") })
    }

    @Test
    fun jsonAllowedIpsAndDnsNoted() {
        val skipped = mutableListOf<String>()
        val beans = RawUpdater.parseJSON(
            JSONObject(
                """
                {"dns":{"servers":["1.1.1.1"]},
                 "endpoints":[
                  {"type":"wireguard","tag":"warp","mtu":1280,
                   "address":["172.16.0.2/32"],
                   "private_key":"$key",
                   "peers":[{"address":"162.159.192.1","port":2408,
                             "public_key":"$key",
                             "allowed_ips":["10.0.0.0/8"]}]},
                  {"type":"wireguard","tag":"full","mtu":1280,
                   "address":["172.16.0.2/32"],
                   "private_key":"$key",
                   "peers":[{"address":"162.159.192.1","port":2408,
                             "public_key":"$key",
                             "allowed_ips":["0.0.0.0/0","::/0"]}]}
                ]}
                """.trimIndent()
            ),
            skipped,
        )
        assertEquals(2, beans.size)
        assertTrue(skipped.any { it.contains("dns (not imported)") })
        assertTrue(
            skipped.any {
                it.contains("warp") && it.contains("allowed_ips")
            }
        )
        // 全路由不报。不能只查 "full"：warp 那条记账文案
        // "(imported as full tunnel)" 本身含 full。
        assertTrue(skipped.none { it.contains("full allowed_ips") })
    }

    @Test
    fun jsonEndpointsWireGuardParsedOthersSkipped() {
        val skipped = mutableListOf<String>()
        val beans = RawUpdater.parseJSON(
            JSONObject(
                """
                {"endpoints":[
                  {"type":"wireguard","tag":"warp","mtu":1280,
                   "address":["172.16.0.2/32","2606:4700::2/128"],
                   "private_key":"$key",
                   "peers":[{"address":"162.159.192.1","port":2408,
                             "public_key":"$key","reserved":[1,2,3]}]},
                  {"type":"tailscale","tag":"ts"}
                ]}
                """.trimIndent()
            ),
            skipped,
        )
        assertEquals(1, beans.size)
        val bean = beans[0] as WireGuardBean
        assertEquals("warp", bean.name)
        assertEquals("162.159.192.1", bean.serverAddress)
        assertEquals(2408, bean.serverPort)
        assertEquals("1,2,3", bean.reserved)
        assertTrue(skipped.any { it.contains("ts") && it.contains("tailscale") })
    }

    @Test
    fun jsonStringFormsParsed() {
        // reserved 字符串形（base64 三字节 / "1,2,3"）、address
        // 单字符串、allowed_ips 字符串形（非全路由须记账）。
        val skipped = mutableListOf<String>()
        val beans = RawUpdater.parseJSON(
            JSONObject(
                """
                {"endpoints":[
                  {"type":"wireguard","tag":"warp-str","mtu":1280,
                   "address":"172.16.0.2/32",
                   "private_key":"$key",
                   "peers":[{"address":"162.159.192.1","port":2408,
                             "public_key":"$key","reserved":"AQID",
                             "allowed_ips":"10.0.0.0/8"}]}
                ],
                 "outbounds":[
                  {"type":"wireguard","tag":"wg-str","server":"162.159.192.1",
                   "server_port":2408,"local_address":"172.16.0.2/32",
                   "private_key":"$key","peer_public_key":"$key",
                   "reserved":"1,2,3","mtu":1280,
                   "allowed_ips":"0.0.0.0/0, ::/0"}
                ]}
                """.trimIndent()
            ),
            skipped,
        )
        assertEquals(2, beans.size)
        // parseJSON 先 outbounds 后 endpoints。
        val outbound = beans[0] as WireGuardBean
        val endpoint = beans[1] as WireGuardBean
        assertEquals("172.16.0.2/32", endpoint.localAddress)
        assertEquals("AQID", endpoint.reserved)
        assertEquals("172.16.0.2/32", outbound.localAddress)
        assertEquals("1,2,3", outbound.reserved)
        // 字符串形 allowed_ips 非全路由记账、全路由不报。
        assertTrue(
            skipped.any {
                it.contains("warp-str") && it.contains("allowed_ips")
            }
        )
        assertTrue(skipped.none { it.contains("wg-str allowed_ips") })
    }

    @Test
    fun jsonWireGuardOutboundParsed() {
        val skipped = mutableListOf<String>()
        val beans = RawUpdater.parseJSON(
            JSONObject(
                """
                {"outbounds":[
                  {"type":"wireguard","tag":"wg-old","server":"162.159.192.1",
                   "server_port":2408,"local_address":["172.16.0.2/32"],
                   "private_key":"$key","peer_public_key":"$key","mtu":1280},
                  {"type":"direct","tag":"direct"}
                ]}
                """.trimIndent()
            ),
            skipped,
        )
        assertEquals(1, beans.size)
        assertTrue(beans[0] is WireGuardBean)
        assertEquals("wg-old", beans[0].name)
        // allowed_ips 没写：明示按全隧道导入，不静默双栈。
        assertTrue(
            skipped.any {
                it.contains("wg-old") && it.contains("missing")
            }
        )
    }

    @Test
    fun jsonV4OnlyAllowedIpsNotedDualStackSilent() {
        val skipped = mutableListOf<String>()
        RawUpdater.parseJSON(
            JSONObject(
                """
                {"endpoints":[
                  {"type":"wireguard","tag":"v4only","mtu":1280,
                   "address":["172.16.0.2/32"],
                   "private_key":"$key",
                   "peers":[{"address":"162.159.192.1","port":2408,
                             "public_key":"$key",
                             "allowed_ips":["0.0.0.0/0"]}]},
                  {"type":"wireguard","tag":"dual","mtu":1280,
                   "address":["172.16.0.2/32"],
                   "private_key":"$key",
                   "peers":[{"address":"162.159.192.1","port":2408,
                             "public_key":"$key",
                             "allowed_ips":["::/0","0.0.0.0/0"]}]}
                ]}
                """.trimIndent()
            ),
            skipped,
        )
        assertTrue(
            skipped.any {
                it.contains("v4only") && it.contains("IPv4-only")
            }
        )
        assertTrue(skipped.none { it.contains("dual allowed_ips") })
    }
}
