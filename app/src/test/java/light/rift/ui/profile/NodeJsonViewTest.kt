package light.rift.ui.profile

import org.json.JSONException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 373：单节点 JSON 查看——只留 outbounds/endpoints 两段，
 * 遮盖与导出日志脱敏同口径（password/uuid/IP/headers
 * 掩盖，server 域名保留），无段返回 null，解析失败抛错。
 */
class NodeJsonViewTest {

    private val config = """
        {
          "log": {"level": "info"},
          "inbounds": [{"type": "mixed", "listen_port": 2080}],
          "outbounds": [{
            "type": "vless",
            "tag": "proxy",
            "server": "node.example.com",
            "server_port": 443,
            "uuid": "11111111-2222-3333-4444-555555555555",
            "password": "s3cret-value",
            "headers": {"Authorization": "Bearer abcdef123456"}
          }, {
            "type": "direct",
            "tag": "direct",
            "server": "203.0.113.7"
          }],
          "route": {"final": "proxy"},
          "dns": {"servers": []}
        }
    """.trimIndent()

    @Test
    fun keepsOnlyOutboundsAndEndpoints() {
        val out = NodeJsonView.extractRedacted(config)!!
        assertTrue(out.contains("\"outbounds\""))
        assertFalse(out.contains("\"inbounds\""))
        assertFalse(out.contains("\"route\""))
        assertFalse(out.contains("\"dns\""))
        assertFalse(out.contains("\"log\""))
        // 无 endpoints 不写空段。
        assertFalse(out.contains("\"endpoints\""))
    }

    @Test
    fun endpointsKeptWhenPresent() {
        val withEndpoints = """
            {"outbounds": [{"type": "direct"}],
             "endpoints": [{"type": "wireguard", "tag": "wg"}]}
        """.trimIndent()
        val out = NodeJsonView.extractRedacted(withEndpoints)!!
        assertTrue(out.contains("\"outbounds\""))
        assertTrue(out.contains("\"endpoints\""))
        assertTrue(out.contains("\"wireguard\""))
    }

    @Test
    fun credentialsUuidIpAndHeadersRedactedDomainKept() {
        val out = NodeJsonView.extractRedacted(config)!!
        assertFalse(out.contains("s3cret-value"))
        assertFalse(out.contains("11111111-2222-3333-4444-555555555555"))
        assertFalse(out.contains("203.0.113.7"))
        assertFalse(out.contains("abcdef123456"))
        // server 域名保留供排障对照。
        assertTrue(out.contains("node.example.com"))
        assertTrue(out.contains("\"vless\""))
    }

    @Test
    fun snellAndNewCredentialFieldsRedacted() {
        // 373 审核致命项：Snell psk/userkey 原不在
        // redactLog 词干表，遮盖后明文；同批补的
        // public_key/short_id/pin/username/reserved
        // 一并断言（pretty print 多行数组形也要掩）。
        val config = """
            {"outbounds": [{
               "type": "snell", "tag": "proxy",
               "server": "snell.example.com", "server_port": 443,
               "psk": "fake-psk", "userkey": "fake-userkey",
               "version": 4,
               "tls": {"reality": {"enabled": true,
                 "public_key": "fake-pubkey",
                 "short_id": "fake-shortid"}}
             }, {
               "type": "socks", "tag": "socks",
               "server": "socks.example.com",
               "username": "fake-account", "password": "fake-pass"
             }],
             "endpoints": [{
               "type": "wireguard", "tag": "wg",
               "private_key": "fake-privkey",
               "peers": [{"address": "wg.example.com",
                 "public_key": "fake-wgpub",
                 "pre_shared_key": "fake-preshared",
                 "reserved": [11, 22, 33]}]
             }, {
               "type": "masque-client", "tag": "masque",
               "server": "masque.example.com",
               "username": "fake-masqueuser",
               "tls": {"certificate_public_key_sha256":
                 ["fake-masquepin"]}
             }]}
        """.trimIndent()
        val out = NodeJsonView.extractRedacted(config)!!
        for (secret in listOf(
            "fake-psk", "fake-userkey", "fake-pubkey",
            "fake-shortid", "fake-account", "fake-pass",
            "fake-privkey", "fake-wgpub", "fake-preshared",
            "fake-masqueuser", "fake-masquepin",
        )) {
            assertFalse(secret, out.contains(secret))
        }
        // reserved 整数数组（pretty print 多行）整体掩盖。
        assertFalse(out.contains("11"))
        assertTrue(out.contains("\"reserved\": ***"))
        // server 域名与协议名保留排障。
        assertTrue(out.contains("snell.example.com"))
        assertTrue(out.contains("\"snell\""))
        assertTrue(out.contains("wg.example.com"))
    }

    @Test
    fun noSectionsReturnsNull() {
        assertNull(NodeJsonView.extractRedacted("""{"route": {"final": "direct"}}"""))
        assertNull(NodeJsonView.extractRedacted("""{"outbounds": null}"""))
    }

    @Test
    fun groupModeAndRuleTargetsFilteredToMainChainOnly() {
        // 373 审核：组模式（urltest 全组）+ 规则引用目标同在
        // 一份配置里时，按主链 tag 闭包过滤只剩本节点与其
        // 前置链成员；同组成员、组出站、规则目标、direct/
        // bypass 兜底都不进显示。
        val grouped = """
            {"outbounds": [
              {"type": "urltest", "tag": "proxy",
               "outbounds": ["c-5-5", "c-6-6"]},
              {"type": "vless", "tag": "c-5-5",
               "server": "mine.example.com", "detour": "g-7"},
              {"type": "trojan", "tag": "g-7",
               "server": "front.example.com"},
              {"type": "vless", "tag": "c-6-6",
               "server": "sibling.example.com"},
              {"type": "shadowsocks", "tag": "g-9",
               "server": "ruletarget.example.com"},
              {"type": "direct", "tag": "direct"},
              {"type": "direct", "tag": "bypass"}
            ],
            "endpoints": [
              {"type": "wireguard", "tag": "g-11",
               "peers": [{"address": "otherwg.example.com"}]}
            ]}
        """.trimIndent()
        val out = NodeJsonView.extractRedacted(grouped, "c-5-5")!!
        assertTrue(out.contains("mine.example.com"))
        // 链式/前置成员保留。
        assertTrue(out.contains("front.example.com"))
        assertFalse(out.contains("sibling.example.com"))
        assertFalse(out.contains("ruletarget.example.com"))
        assertFalse(out.contains("otherwg.example.com"))
        assertFalse(out.contains("\"urltest\""))
        assertFalse(out.contains("\"direct\""))
        assertFalse(out.contains("\"bypass\""))
        // endpoints 过滤后为空，整段省略。
        assertFalse(out.contains("\"endpoints\""))
    }

    @Test
    fun endpointMainChainKeepsDetourEndpointOnly() {
        // MASQUE/WireGuard 节点本体在 endpoints，detour 指
        // 前置 endpoint；outbounds 只剩兜底时整段省略。
        val endpointNode = """
            {"outbounds": [
               {"type": "direct", "tag": "direct"},
               {"type": "direct", "tag": "bypass"}
             ],
             "endpoints": [
               {"type": "masque-client", "tag": "proxy",
                "server": "masque.example.com", "detour": "g-3"},
               {"type": "wireguard", "tag": "g-3",
                "peers": [{"address": "frontwg.example.com"}]},
               {"type": "wireguard", "tag": "g-4",
                "peers": [{"address": "unrelated.example.com"}]}
             ]}
        """.trimIndent()
        val out = NodeJsonView.extractRedacted(endpointNode, "proxy")!!
        assertTrue(out.contains("masque.example.com"))
        assertTrue(out.contains("frontwg.example.com"))
        assertFalse(out.contains("unrelated.example.com"))
        assertFalse(out.contains("\"outbounds\""))
    }

    @Test
    fun selectorMainTagKeepsMembersAndTheirChains() {
        // 整份自定义配置节点：主出站是 selector，成员与其
        // detour 链都是节点本体，保留；无关出站过滤。
        val custom = """
            {"outbounds": [
              {"type": "selector", "tag": "proxy",
               "outbounds": ["a", "b"], "default": "a"},
              {"type": "vless", "tag": "a",
               "server": "a.example.com", "detour": "front"},
              {"type": "trojan", "tag": "front",
               "server": "front.example.com"},
              {"type": "vless", "tag": "b",
               "server": "b.example.com"},
              {"type": "vless", "tag": "stray",
               "server": "stray.example.com"}
            ]}
        """.trimIndent()
        val out = NodeJsonView.extractRedacted(custom, "proxy")!!
        assertTrue(out.contains("a.example.com"))
        assertTrue(out.contains("b.example.com"))
        assertTrue(out.contains("front.example.com"))
        assertFalse(out.contains("stray.example.com"))
    }

    @Test
    fun unknownMainTagKeepsWholeSections() {
        // 主链 tag 找不到（形状外配置）退回整段保留，
        // 不把节点显示成空。
        val out = NodeJsonView.extractRedacted(config, "no-such-tag")!!
        assertTrue(out.contains("node.example.com"))
        assertTrue(out.contains("\"direct\""))
    }

    @Test
    fun invalidJsonThrows() {
        assertThrows(JSONException::class.java) {
            NodeJsonView.extractRedacted("not json")
        }
    }
}
