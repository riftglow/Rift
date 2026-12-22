package light.rift.fmt

import light.rift.core.proxy.anytls.parseAnytls
import light.rift.core.proxy.anytls.toUri as anytlsToUri
import light.rift.fmt.http.parseHttp
import light.rift.fmt.http.toUri as httpToUri
import light.rift.fmt.hysteria.parseHysteria2
import light.rift.fmt.hysteria.toUri as hysteriaToUri
import light.rift.fmt.masque.parseMasque
import light.rift.fmt.masque.toUri as masqueToUri
import light.rift.fmt.shadowsocks.ShadowsocksBean
import light.rift.fmt.shadowsocks.parseShadowsocks
import light.rift.fmt.snell.parseSnell
import light.rift.fmt.snell.toUri as snellToUri
import light.rift.fmt.socks.SOCKSBean
import light.rift.fmt.socks.parseSOCKS
import light.rift.fmt.socks.toUri as socksToUri
import light.rift.fmt.trojan.parseTrojan
import light.rift.fmt.trojan.toUri as trojanToUri
import light.rift.fmt.tuic.parseTuic
import light.rift.fmt.tuic.toUri as tuicToUri
import light.rift.fmt.v2ray.parseV2RayStd
import light.rift.fmt.v2ray.toUri as vlessToUri
import light.rift.ktx.buildShadowTlsSibling
import light.rift.ktx.parseShadowTlsPluginOpts
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 协议链接黄金样本：解析 → 导出 → 再解析，关键字段往返不变。
 * 样本全部脱敏假数据（example.com / 假 UUID / fake-* 密码），
 * 不得换成真实节点。
 *
 * JVM 单测边界（无 returnDefaultValues、android stub 方法全抛）：
 * - parseV2Ray 先试 v2rayN/Kitsunebi 两形，走 Base64 与
 *   Logs.i → libcore native，JVM 里必炸；std 形本体是
 *   parseV2RayStd，这里直接测它，导出走 VMessBean.toUri
 *   （与 ProxyEntity 分享链接同一入口）。
 * - VMess 的 v2rayN base64 JSON 形解析与导出 toV2rayN、SS 导出
 *   toUri 都走 android.util.Base64，JVM 里不可测，只断言
 *   ducksoft 解析侧黄金字段；base64 形往返靠真机导入验。
 * - SS 的 base64 userinfo 形同理只测明文 method:password 形与
 *   JSONObject 形。
 */
class ProtocolLinkRoundTripTest {

    private val uuid = "11111111-2222-3333-4444-555555555555"

    private fun parseVless(link: String) = parseV2RayStd(link)

    @Test
    fun vlessRealityTcpRoundTrip() {
        val bean = parseVless(
            "vless://$uuid@example.com:443?encryption=none&security=reality" +
                "&sni=example.com&fp=chrome&pbk=FAKE-PUBLIC-KEY&sid=abcd1234" +
                "&type=tcp&flow=xtls-rprx-vision#golden-vless"
        )
        assertTrue(bean.isVLESS)
        assertEquals("example.com", bean.serverAddress)
        assertEquals(443, bean.serverPort)
        assertEquals(uuid, bean.uuid)
        assertEquals("xtls-rprx-vision", bean.encryption)
        assertEquals("tcp", bean.type)
        // reality 在库里存 security=tls + realityPubKey，导出再还原。
        assertEquals("tls", bean.security)
        assertEquals("example.com", bean.sni)
        assertEquals("chrome", bean.utlsFingerprint)
        assertEquals("FAKE-PUBLIC-KEY", bean.realityPubKey)
        assertEquals("abcd1234", bean.realityShortId)
        assertEquals("golden-vless", bean.name)

        val exported = bean.vlessToUri()
        // 导出链接带根路径斜杠（:443/?），与旧版一致；
        // 再解析不受影响，照实锁。
        assertTrue(exported.startsWith("vless://$uuid@example.com:443/?"))
        assertTrue(exported.contains("security=reality"))
        val again = parseVless(exported)
        assertEquals(bean.uuid, again.uuid)
        assertEquals(bean.encryption, again.encryption)
        assertEquals(bean.sni, again.sni)
        assertEquals(bean.utlsFingerprint, again.utlsFingerprint)
        assertEquals(bean.realityPubKey, again.realityPubKey)
        assertEquals(bean.realityShortId, again.realityShortId)
        assertEquals(bean.name, again.name)
    }

    @Test
    fun vlessWsTlsRoundTrip() {
        val bean = parseVless(
            "vless://$uuid@example.com:443?encryption=none&security=tls" +
                "&sni=cdn.example.com&type=ws&host=cdn.example.com" +
                "&path=%2Fws-path&alpn=h2#golden-vless-ws"
        )
        assertEquals("ws", bean.type)
        assertEquals("cdn.example.com", bean.host)
        assertEquals("/ws-path", bean.path)
        assertEquals("cdn.example.com", bean.sni)
        assertEquals("h2", bean.alpn)

        val again = parseVless(bean.vlessToUri())
        assertEquals("ws", again.type)
        assertEquals(bean.host, again.host)
        assertEquals(bean.path, again.path)
        assertEquals(bean.sni, again.sni)
        assertEquals(bean.alpn, again.alpn)
        assertEquals(bean.name, again.name)
    }

    @Test
    fun vmessDuckSoftParseGolden() {
        // 导出走 Base64 的 v2rayN 形，JVM 不可测（见类注释），
        // 这里只锁解析侧字段。
        val bean = parseV2RayStd(
            "vmess://$uuid@example.com:443?type=ws&security=tls" +
                "&sni=example.com&host=example.com&path=%2Fvmess" +
                "&encryption=aes-128-gcm#golden-vmess"
        )
        assertFalse(bean.isVLESS)
        assertEquals(0, bean.alterId)
        assertEquals(uuid, bean.uuid)
        assertEquals("aes-128-gcm", bean.encryption)
        assertEquals("ws", bean.type)
        assertEquals("/vmess", bean.path)
        assertEquals("tls", bean.security)
        assertEquals("golden-vmess", bean.name)
    }

    @Test
    fun vlessGrpcHttpUpgradeAndWsEarlyDataRoundTrip() {
        // grpc：serviceName 入 path，导出 set 回 serviceName。
        val grpc = parseVless(
            "vless://$uuid@example.com:443?encryption=none&security=tls" +
                "&sni=example.com&type=grpc&serviceName=fake-service" +
                "#golden-vless-grpc"
        )
        assertEquals("grpc", grpc.type)
        assertEquals("fake-service", grpc.path)
        val grpcAgain = parseVless(grpc.vlessToUri())
        assertEquals(grpc.type, grpcAgain.type)
        assertEquals(grpc.path, grpcAgain.path)
        assertEquals(grpc.sni, grpcAgain.sni)
        assertEquals(grpc.name, grpcAgain.name)

        // httpupgrade：host/path 直通往返。
        val upgrade = parseVless(
            "vless://$uuid@example.com:8443?encryption=none&security=tls" +
                "&sni=example.com&type=httpupgrade&host=cdn.example.com" +
                "&path=%2Fupgrade#golden-vless-httpupgrade"
        )
        assertEquals("httpupgrade", upgrade.type)
        assertEquals("cdn.example.com", upgrade.host)
        assertEquals("/upgrade", upgrade.path)
        val upgradeAgain = parseVless(upgrade.vlessToUri())
        assertEquals(upgrade.host, upgradeAgain.host)
        assertEquals(upgrade.path, upgradeAgain.path)
        assertEquals(upgrade.serverPort, upgradeAgain.serverPort)

        // ws ed/eh：ed 入 wsMaxEarlyData，eh 须跟在 ed 后才认。
        val ws = parseVless(
            "vless://$uuid@example.com:443?encryption=none&security=tls" +
                "&sni=example.com&type=ws&host=example.com&path=%2Fws" +
                "&ed=2048&eh=Sec-WebSocket-Protocol#golden-vless-ws-ed"
        )
        assertEquals(2048, ws.wsMaxEarlyData)
        assertEquals("Sec-WebSocket-Protocol", ws.earlyDataHeaderName)
        val wsAgain = parseVless(ws.vlessToUri())
        assertEquals(ws.wsMaxEarlyData, wsAgain.wsMaxEarlyData)
        assertEquals(ws.earlyDataHeaderName, wsAgain.earlyDataHeaderName)
    }

    @Test
    fun vlessXhttpRoundTrip() {
        // extra 是 Xray 写法 JSON，入库换 sing-box 键名，导出换回。
        val extra = "%7B%22xPaddingBytes%22%3A%22100-1000%22%2C" +
            "%22xmux%22%3A%7B%22maxConcurrency%22%3A4%7D%7D"
        val bean = parseVless(
            "vless://$uuid@example.com:443?encryption=none&security=tls" +
                "&sni=example.com&type=xhttp&host=cdn.example.com" +
                "&path=%2Fxhttp&mode=stream-one&extra=$extra" +
                "#golden-vless-xhttp"
        )
        assertEquals("xhttp", bean.type)
        assertEquals("cdn.example.com", bean.host)
        assertEquals("/xhttp", bean.path)
        assertEquals("stream-one", bean.xhttpMode)
        assertTrue(bean.xhttpExtra.contains("x_padding_bytes"))
        assertTrue(bean.xhttpExtra.contains("max_concurrency"))

        val again = parseVless(bean.vlessToUri())
        assertEquals(bean.type, again.type)
        assertEquals(bean.host, again.host)
        assertEquals(bean.path, again.path)
        assertEquals(bean.xhttpMode, again.xhttpMode)
        assertEquals(bean.xhttpExtra, again.xhttpExtra)
        assertEquals(bean.name, again.name)

        // splithttp 是 xhttp 旧名，入库统一 xhttp；mode 非法归 auto。
        val split = parseVless(
            "vless://$uuid@example.com:443?type=splithttp&mode=bogus#x"
        )
        assertEquals("xhttp", split.type)
        assertEquals("auto", split.xhttpMode)
    }

    @Test
    fun vlessDefaultsFlowAndPacketEncoding() {
        // 端口/type/security 全缺省：443 / tcp / none，
        // 导出恒显式写端口。
        val bean = parseVless(
            "vless://$uuid@example.com?encryption=none" +
                "&flow=xtls-rprx-vision-udp443&packetEncoding=xudp" +
                "#golden-vless-default"
        )
        assertEquals(443, bean.serverPort)
        assertEquals("tcp", bean.type)
        assertEquals("none", bean.security)
        // flow 的 -udp443 后缀入库剥掉。
        assertEquals("xtls-rprx-vision", bean.encryption)
        assertEquals(2, bean.packetEncoding)

        val exported = bean.vlessToUri()
        assertTrue(exported.startsWith("vless://$uuid@example.com:443/?"))
        assertTrue(exported.contains("packetEncoding=xudp"))
        val again = parseVless(exported)
        assertEquals(bean.encryption, again.encryption)
        assertEquals(2, again.packetEncoding)
        assertEquals(bean.name, again.name)

        // packet 入库 1，导出写 packetaddr、解析不认，往返有损照旧。
        val packet = parseVless(
            "vless://$uuid@example.com:443?packetEncoding=packet#x"
        )
        assertEquals(1, packet.packetEncoding)
        assertTrue(packet.vlessToUri().contains("packetEncoding=packetaddr"))
        assertEquals(0, parseVless(packet.vlessToUri()).packetEncoding)
    }

    @Test
    fun vlessHttpPlainExportAndIpv6LiteralPercent() {
        // http 非 TLS 导出改 type=tcp + headerType=http（set 语义
        // 把 type 挪到 host/path 之后），再导入还原 http。
        val http = parseVless(
            "vless://$uuid@example.com:8080?encryption=none&security=none" +
                "&type=http&host=example.com&path=%2Fhttp" +
                "#golden-vless-http"
        )
        assertEquals("http", http.type)
        val exported = http.vlessToUri()
        assertTrue(exported.contains("&type=tcp&headerType=http"))
        val httpAgain = parseVless(exported)
        assertEquals("http", httpAgain.type)
        assertEquals(http.host, httpAgain.host)
        assertEquals(http.path, httpAgain.path)

        // IPv6 去方括号入库，导出加回方括号往返。
        val v6 = parseVless(
            "vless://$uuid@[2001:db8::6]:8443?encryption=none" +
                "&security=tls&sni=example.com#golden-vless-v6"
        )
        assertEquals("2001:db8::6", v6.serverAddress)
        assertEquals(8443, v6.serverPort)
        assertTrue(v6.vlessToUri().contains("@[2001:db8::6]:8443/"))
        assertEquals(
            v6.serverAddress,
            parseVless(v6.vlessToUri()).serverAddress
        )

        // uuid/名称含字面 %41：导出编码成 %2541，再导入不改义。
        val pct = parseVless(
            "vless://a%2541b@example.com:443?encryption=none" +
                "#golden%2541vless"
        )
        assertEquals("a%41b", pct.uuid)
        assertEquals("golden%41vless", pct.name)
        val pctAgain = parseVless(pct.vlessToUri())
        assertEquals(pct.uuid, pctAgain.uuid)
        assertEquals(pct.name, pctAgain.name)
    }

    @Test
    fun vmessPasswordFormAndXhttpRejection() {
        // userinfo 带密码形：protocol:uuid-aid@host，+tls 剥协议名
        // 但 type 存原样 ws+tls（旧版口径，照实锁）。
        val bean = parseV2RayStd(
            "vmess://ws+tls:$uuid-2@example.com:443" +
                "?host=cdn.example.com&path=%2Fws" +
                "&tlsServerName=sni.example.com#golden-vmess-pwform"
        )
        assertFalse(bean.isVLESS)
        assertEquals(2, bean.alterId)
        assertEquals(uuid, bean.uuid)
        assertEquals("ws+tls", bean.type)
        assertEquals("tls", bean.security)
        assertEquals("sni.example.com", bean.sni)
        assertEquals("cdn.example.com", bean.host)
        assertEquals("/ws", bean.path)
        assertEquals("golden-vmess-pwform", bean.name)

        // http 支 host 以 | 分隔，入库转逗号；无 +tls 时 security 空。
        val http = parseV2RayStd(
            "vmess://http:$uuid-0@example.com" +
                "?host=a.example.com|b.example.com&path=%2Fhttp#x"
        )
        assertEquals("http", http.type)
        assertEquals("a.example.com,b.example.com", http.host)
        assertEquals("", http.security)
        assertEquals(443, http.serverPort)

        // xhttp 只给 VLESS：ducksoft 形与密码形 VMess 都拒绝。
        var rejected = 0
        try {
            parseV2RayStd("vmess://$uuid@example.com:443?type=xhttp#x")
        } catch (_: IllegalStateException) {
            rejected++
        }
        try {
            parseV2RayStd("vmess://xhttp:$uuid-0@example.com:443#x")
        } catch (_: IllegalStateException) {
            rejected++
        }
        assertEquals(2, rejected)
    }

    @Test
    fun trojanWsTlsRoundTrip() {
        val bean = parseTrojan(
            "trojan://fake-password@example.com:443?security=tls" +
                "&sni=example.com&type=ws&host=example.com" +
                "&path=%2Ftrojan#golden-trojan"
        )
        assertEquals("fake-password", bean.password)
        assertEquals("example.com", bean.serverAddress)
        assertEquals(443, bean.serverPort)
        assertEquals("tls", bean.security)
        assertEquals("ws", bean.type)
        assertEquals("/trojan", bean.path)

        val exported = bean.trojanToUri()
        // 导出带根路径斜杠（:443/?），与旧版一致，照实锁。
        assertTrue(exported.startsWith("trojan://fake-password@example.com:443/?"))
        val again = parseTrojan(exported)
        assertEquals(bean.password, again.password)
        assertEquals(bean.sni, again.sni)
        assertEquals(bean.host, again.host)
        assertEquals(bean.path, again.path)
        assertEquals(bean.name, again.name)
    }

    @Test
    fun trojanGrpcAndPeerGolden() {
        // grpc 形：serviceName 入 path；peer 覆盖 sni（旧客户端别名）。
        val bean = parseTrojan(
            "trojan://p%40ss%3Aword@example.com?type=grpc" +
                "&serviceName=fake-service&sni=old.example.com" +
                "&peer=cdn.example.com&allowInsecure=true&fp=chrome" +
                "#golden-trojan-grpc"
        )
        assertEquals("p@ss:word", bean.password)
        // 端口与 security 缺省：443 / tls。
        assertEquals(443, bean.serverPort)
        assertEquals("tls", bean.security)
        assertEquals("grpc", bean.type)
        assertEquals("fake-service", bean.path)
        assertEquals("cdn.example.com", bean.sni)
        assertTrue(bean.allowInsecure)
        assertEquals("chrome", bean.utlsFingerprint)

        val again = parseTrojan(bean.trojanToUri())
        assertEquals(bean.password, again.password)
        assertEquals(bean.type, again.type)
        assertEquals(bean.path, again.path)
        assertEquals(bean.sni, again.sni)
        assertEquals(bean.allowInsecure, again.allowInsecure)
        assertEquals(bean.name, again.name)

        // 密码含字面 %41：导出须编码成 %2541，再导入不改义。
        val pct = parseTrojan("trojan://a%2541b@example.com:443#golden-trojan-pct")
        assertEquals("a%41b", pct.password)
        assertEquals("a%41b", parseTrojan(pct.trojanToUri()).password)

        // xhttp 只给 VLESS，trojan 带 xhttp 须拒绝。
        var rejected = false
        try {
            parseTrojan("trojan://fake-password@example.com:443?type=xhttp#x")
        } catch (_: IllegalStateException) {
            rejected = true
        }
        assertTrue(rejected)
    }

    @Test
    fun shadowsocksPlainAndJsonParseGolden() {
        // 明文 method:password 形不走 Base64；导出 toUri 走
        // android.util.Base64，JVM 不可测（见类注释）。
        val bean = parseShadowsocks(
            "ss://aes-256-gcm:fake-password@example.com:8388" +
                "?plugin=simple-obfs%3Bobfs%3Dhttp%3Bobfs-host%3Dexample.com" +
                "#golden-ss"
        )
        assertEquals("example.com", bean.serverAddress)
        assertEquals(8388, bean.serverPort)
        assertEquals("aes-256-gcm", bean.method)
        assertEquals("fake-password", bean.password)
        // simple-obfs 入库统一改名 obfs-local。
        assertEquals("obfs-local;obfs=http;obfs-host=example.com", bean.plugin)
        assertEquals("golden-ss", bean.name)

        val fromJson = JSONObject(
            """{"server":"example.com","server_port":8388,""" +
                """"method":"chacha20-ietf-poly1305","password":"fake-password",""" +
                """"remarks":"golden-ss-json","plugin":"obfs-local",""" +
                """"plugin_opts":"obfs=tls;obfs-host=example.com"}"""
        ).parseShadowsocks()
        assertEquals("example.com", fromJson.serverAddress)
        assertEquals(8388, fromJson.serverPort)
        assertEquals("chacha20-ietf-poly1305", fromJson.method)
        assertEquals("fake-password", fromJson.password)
        assertEquals("obfs-local;obfs=tls;obfs-host=example.com", fromJson.plugin)
        assertEquals("golden-ss-json", fromJson.name)
    }

    @Test
    fun shadowsocksPlainEdgeCases() {
        // 密码里的冒号/艾特符号百分号编码，解析须还原；无插件位。
        val bean = parseShadowsocks(
            "ss://aes-128-gcm:p%3Ass%40word@example.com:8388#golden-ss-edge"
        )
        assertEquals("aes-128-gcm", bean.method)
        assertEquals("p:ss@word", bean.password)
        assertEquals("", bean.plugin)
        assertEquals("golden-ss-edge", bean.name)

        // IPv6 服务器地址去方括号入库。
        val v6 = parseShadowsocks(
            "ss://aes-256-gcm:fake-password@[2001:db8::1]:8388#golden-ss-v6"
        )
        assertEquals("2001:db8::1", v6.serverAddress)
        assertEquals(8388, v6.serverPort)

        // JSON 形无 plugin_opts 时插件串带尾随分号（旧口径，照实锁）。
        val fromJson = JSONObject(
            """{"server":"example.com","server_port":8388,""" +
                """"method":"aes-256-gcm","password":"fake-password",""" +
                """"plugin":"obfs-local"}"""
        ).parseShadowsocks()
        assertEquals("obfs-local;", fromJson.plugin)
    }

    @Test
    fun socksEdgeCases() {
        // 无认证、默认端口 80、名称带空格往返。
        val bean = parseSOCKS("socks://example.com#golden socks")
        assertEquals(SOCKSBean.PROTOCOL_SOCKS5, bean.protocol)
        assertEquals("", bean.username)
        assertEquals(80, bean.serverPort)
        assertEquals("golden socks", bean.name)
        val again = parseSOCKS(bean.socksToUri())
        assertEquals(bean.serverPort, again.serverPort)
        assertEquals(bean.name, again.name)

        // 口令百分号编码还原，IPv6 去方括号。
        val v6 = parseSOCKS(
            "socks5://fake-user:p%40ss%3Aword@[2001:db8::2]:1080#golden-socks-v6"
        )
        assertEquals("p@ss:word", v6.password)
        assertEquals("2001:db8::2", v6.serverAddress)
        val v6Again = parseSOCKS(v6.socksToUri())
        assertEquals(v6.password, v6Again.password)
        assertEquals(v6.serverAddress, v6Again.serverAddress)
    }

    @Test
    fun httpEdgeCases() {
        // 默认端口：http 80 / https 443，导出不写默认端口。
        val http = parseHttp("http://example.com#golden-http-default")
        assertEquals(80, http.serverPort)
        assertFalse(http.httpToUri().contains(":80"))
        val https = parseHttp("https://example.com#golden-https-default")
        assertEquals(443, https.serverPort)
        assertEquals("tls", https.security)
        assertFalse(https.httpToUri().contains(":443"))

        // 带路径的是普通网址不是代理，须拒绝（上层按订阅处理）。
        var rejected = false
        try {
            parseHttp("https://example.com/subscribe?token=fake")
        } catch (_: IllegalStateException) {
            rejected = true
        }
        assertTrue(rejected)
    }

    @Test
    fun hysteria2RoundTrip() {
        val pin = "0123456789abcdef".repeat(4)
        val bean = parseHysteria2(
            "hysteria2://fake-auth@example.com:443?mport=24000-32000" +
                "&sni=example.com&insecure=1&obfs=salamander" +
                "&obfs-password=fake-obfs&pinSHA256=$pin#golden-hy2"
        )
        assertEquals(2, bean.protocolVersion)
        assertEquals("example.com", bean.serverAddress)
        assertEquals("443", bean.serverPorts)
        assertEquals("24000-32000", bean.hopPorts)
        assertEquals("fake-auth", bean.authPayload)
        assertEquals("example.com", bean.sni)
        assertTrue(bean.allowInsecure)
        assertEquals("fake-obfs", bean.obfuscation)
        assertEquals(pin, bean.certificateSha256)
        assertEquals("golden-hy2", bean.name)

        val exported = bean.hysteriaToUri()
        assertTrue(exported.startsWith("hy2://"))
        val again = parseHysteria2(exported)
        assertEquals(bean.serverPorts, again.serverPorts)
        assertEquals(bean.hopPorts, again.hopPorts)
        assertEquals(bean.authPayload, again.authPayload)
        assertEquals(bean.sni, again.sni)
        assertEquals(bean.allowInsecure, again.allowInsecure)
        assertEquals(bean.obfuscation, again.obfuscation)
        assertEquals(bean.certificateSha256, again.certificateSha256)
        assertEquals(bean.name, again.name)
    }

    @Test
    fun hysteria2HopRangeInAuthority() {
        // 跳跃范围直接写在端口位（无 mport）的写法。
        val bean = parseHysteria2(
            "hy2://fake-auth@example.com:24000-32000?sni=example.com#golden-hy2-hop"
        )
        assertEquals("24000", bean.serverPorts)
        assertEquals("24000-32000", bean.hopPorts)
        assertEquals("golden-hy2-hop", bean.name)
    }

    @Test
    fun hysteria2EdgeCases() {
        // auth 带冒号（用户名:密码形）、逗号分隔 mport、默认端口。
        val bean = parseHysteria2(
            "hy2://fake-user:fake-pass@example.com" +
                "?mport=20000,21000-22000&obfs=salamander" +
                "&obfs-password=fake-obfs#golden-hy2-edge"
        )
        assertEquals("fake-user:fake-pass", bean.authPayload)
        assertEquals("443", bean.serverPorts)
        assertEquals("20000,21000-22000", bean.hopPorts)
        assertEquals("fake-obfs", bean.obfuscation)
        assertFalse(bean.allowInsecure)

        val again = parseHysteria2(bean.hysteriaToUri())
        assertEquals(bean.authPayload, again.authPayload)
        assertEquals(bean.hopPorts, again.hopPorts)
        assertEquals(bean.obfuscation, again.obfuscation)
        assertEquals(bean.name, again.name)

        // auth 含字面 %41 同理，导出编码后往返不改义。
        val pct = parseHysteria2("hy2://a%2541b@example.com:443#golden-hy2-pct")
        assertEquals("a%41b", pct.authPayload)
        assertEquals("a%41b", parseHysteria2(pct.hysteriaToUri()).authPayload)

        // IPv6 服务器去方括号入库，导出加回方括号往返。
        val v6 = parseHysteria2(
            "hy2://fake-auth@[2001:db8::3]:8443?sni=example.com#golden-hy2-v6"
        )
        assertEquals("2001:db8::3", v6.serverAddress)
        assertEquals("8443", v6.serverPorts)
        val v6Again = parseHysteria2(v6.hysteriaToUri())
        assertEquals(v6.serverAddress, v6Again.serverAddress)
        assertEquals(v6.serverPorts, v6Again.serverPorts)
    }

    @Test
    fun tuicRoundTrip() {
        val bean = parseTuic(
            "tuic://$uuid:fake-token@example.com:443?sni=example.com" +
                "&congestion_control=bbr&udp_relay_mode=quic&alpn=h3" +
                "&allow_insecure=1&disable_sni=1#golden-tuic"
        )
        assertEquals(5, bean.protocolVersion)
        assertEquals(uuid, bean.uuid)
        assertEquals("fake-token", bean.token)
        assertEquals("example.com", bean.serverAddress)
        assertEquals(443, bean.serverPort)
        assertEquals("bbr", bean.congestionController)
        assertEquals("quic", bean.udpRelayMode)
        assertEquals("h3", bean.alpn)
        assertTrue(bean.allowInsecure)
        assertTrue(bean.disableSNI)

        val again = parseTuic(bean.tuicToUri())
        assertEquals(bean.uuid, again.uuid)
        assertEquals(bean.token, again.token)
        assertEquals(bean.sni, again.sni)
        assertEquals(bean.congestionController, again.congestionController)
        assertEquals(bean.udpRelayMode, again.udpRelayMode)
        assertEquals(bean.alpn, again.alpn)
        assertEquals(bean.allowInsecure, again.allowInsecure)
        assertEquals(bean.disableSNI, again.disableSNI)
        assertEquals(bean.name, again.name)
    }

    @Test
    fun anytlsRoundTrip() {
        val bean = parseAnytls(
            "anytls://fake-password@example.com:443?sni=example.com" +
                "&insecure=1&fp=chrome#golden-anytls"
        )
        assertEquals("fake-password", bean.password)
        assertEquals("example.com", bean.serverAddress)
        assertEquals(443, bean.serverPort)
        assertEquals("example.com", bean.sni)
        assertTrue(bean.allowInsecure)
        assertEquals("chrome", bean.utlsFingerprint)

        val again = parseAnytls(bean.anytlsToUri())
        assertEquals(bean.password, again.password)
        assertEquals(bean.sni, again.sni)
        assertEquals(bean.allowInsecure, again.allowInsecure)
        assertEquals(bean.utlsFingerprint, again.utlsFingerprint)
        assertEquals(bean.name, again.name)
    }

    @Test
    fun anytlsEdgeCases() {
        // 端口缺省 443，导出恒显式写端口；insecure=true 也认。
        val bean = parseAnytls(
            "anytls://fake-password@example.com?sni=example.com" +
                "&insecure=true#golden-anytls-default"
        )
        assertEquals(443, bean.serverPort)
        assertTrue(bean.allowInsecure)
        val exported = bean.anytlsToUri()
        assertTrue(exported.startsWith("anytls://fake-password@example.com:443/?"))
        // 参数顺序 insecure、sni、fp，与旧版导出一致。
        assertTrue(exported.contains("?insecure=1&sni=example.com#"))

        // insecure 非 1/true 不开。
        assertFalse(
            parseAnytls("anytls://fake-password@example.com:443?insecure=0#x")
                .allowInsecure
        )

        // 密码含字面 %41：导出须编码成 %2541，再导入不改义。
        val pct = parseAnytls("anytls://a%2541b@example.com:443#golden-anytls-pct")
        assertEquals("a%41b", pct.password)
        assertEquals("a%41b", parseAnytls(pct.anytlsToUri()).password)

        // %3A 编码的冒号完整保留在密码里并往返；未编码冒号
        // 后段旧版丢弃，照实锁。
        val colon = parseAnytls("anytls://p%3Ass@example.com:443#golden-anytls-colon")
        assertEquals("p:ss", colon.password)
        assertEquals("p:ss", parseAnytls(colon.anytlsToUri()).password)
        assertEquals(
            "fake",
            parseAnytls("anytls://fake:tail@example.com:443#x").password
        )

        // IPv6 服务器去方括号入库，导出加回方括号往返。
        val v6 = parseAnytls(
            "anytls://fake-password@[2001:db8::4]:8443?sni=example.com" +
                "#golden-anytls-v6"
        )
        assertEquals("2001:db8::4", v6.serverAddress)
        assertEquals(8443, v6.serverPort)
        val v6Again = parseAnytls(v6.anytlsToUri())
        assertEquals(v6.serverAddress, v6Again.serverAddress)
        assertEquals(v6.serverPort, v6Again.serverPort)
        assertEquals(v6.password, v6Again.password)
    }

    @Test
    fun tuicEdgeCases() {
        // %3A 形：uuid:token 整段编码在 username 位，拆开入字段；
        // 端口缺省 443，导出恒显式写端口。
        val bean = parseTuic(
            "tuic://$uuid%3Afake-token@example.com?sni=example.com" +
                "#golden-tuic-encoded"
        )
        assertEquals(5, bean.protocolVersion)
        assertEquals(uuid, bean.uuid)
        assertEquals("fake-token", bean.token)
        assertEquals(443, bean.serverPort)
        assertTrue(bean.tuicToUri().startsWith("tuic://$uuid:fake-token@example.com:443/?"))
        val again = parseTuic(bean.tuicToUri())
        assertEquals(bean.uuid, again.uuid)
        assertEquals(bean.token, again.token)
        assertEquals(bean.name, again.name)

        // congestion_control / udp_relay_mode 空值也恒加导出。
        val empty = parseTuic(
            "tuic://$uuid:fake-token@example.com:443" +
                "?congestion_control=&udp_relay_mode=#golden-tuic-empty"
        )
        assertEquals("", empty.congestionController)
        assertEquals("", empty.udpRelayMode)
        assertTrue(
            empty.tuicToUri().contains("?congestion_control=&udp_relay_mode=#")
        )
        val emptyAgain = parseTuic(empty.tuicToUri())
        assertEquals("", emptyAgain.congestionController)
        assertEquals("", emptyAgain.udpRelayMode)

        // token 含字面 %41 同理，导出编码后往返不改义。
        val pct = parseTuic("tuic://$uuid:a%2541b@example.com:443#golden-tuic-pct")
        assertEquals("a%41b", pct.token)
        assertEquals("a%41b", parseTuic(pct.tuicToUri()).token)

        // IPv6 服务器去方括号入库，导出加回方括号往返。
        val v6 = parseTuic(
            "tuic://$uuid:fake-token@[2001:db8::5]:8443?sni=example.com" +
                "#golden-tuic-v6"
        )
        assertEquals("2001:db8::5", v6.serverAddress)
        assertEquals(8443, v6.serverPort)
        val v6Again = parseTuic(v6.tuicToUri())
        assertEquals(v6.serverAddress, v6Again.serverAddress)
        assertEquals(v6.serverPort, v6Again.serverPort)
        assertEquals(v6.uuid, v6Again.uuid)
        assertEquals(v6.token, v6Again.token)
    }

    @Test
    fun shadowTlsPluginSiblingGolden() {
        // 无 shadowtls:// 标准链接，只测 SS 插件串解析与兄弟
        // 节点构建（validateBean 在 JVM 可跑，纯字段校验）。
        val opts = parseShadowTlsPluginOpts(
            "shadow-tls;host=cdn.example.com;password=Zm9v==;version=3" +
                ";fingerprint=firefox"
        )
        assertEquals("cdn.example.com", opts?.get("host"))
        // 值保留第一个 = 之后全部（base64 密码可带 =）。
        assertEquals("Zm9v==", opts?.get("password"))
        assertEquals("3", opts?.get("version"))
        assertEquals("firefox", opts?.get("fingerprint"))
        assertNull(parseShadowTlsPluginOpts("obfs-local;obfs=http"))

        fun ssBean(plugin: String) = ShadowsocksBean().apply {
            name = "golden-ss"
            serverAddress = "example.com"
            serverPort = 8388
            this.plugin = plugin
        }

        // host→sni、version 缺省 2、fingerprint 缺省 chrome。
        val skipped = mutableListOf<String>()
        val sibling = buildShadowTlsSibling(
            ssBean("shadow-tls;host=cdn.example.com;password=fake-password"),
            emptySet(),
            skipped
        )
        assertTrue(skipped.isEmpty())
        assertEquals("example.com", sibling?.serverAddress)
        assertEquals(8388, sibling?.serverPort)
        assertEquals("fake-password", sibling?.password)
        assertEquals(2, sibling?.version)
        assertEquals("cdn.example.com", sibling?.sni)
        assertEquals("tls", sibling?.security)
        assertEquals("chrome", sibling?.utlsFingerprint)
        assertEquals("golden-ss (ShadowTLS)", sibling?.name)

        // version / fingerprint 显式值照单全收。
        val explicit = buildShadowTlsSibling(
            ssBean(
                "shadow-tls;host=cdn.example.com;password=fake-password" +
                    ";version=3;fingerprint=firefox"
            ),
            emptySet(),
            mutableListOf()
        )
        assertEquals(3, explicit?.version)
        assertEquals("firefox", explicit?.utlsFingerprint)

        // version 非法（越界/非数字）拒绝并记 skipped，不静默改写。
        val badSkipped = mutableListOf<String>()
        assertNull(
            buildShadowTlsSibling(
                ssBean(
                    "shadow-tls;host=cdn.example.com" +
                        ";password=fake-password;version=9"
                ),
                emptySet(),
                badSkipped
            )
        )
        assertEquals(1, badSkipped.size)
        assertNull(
            buildShadowTlsSibling(
                ssBean(
                    "shadow-tls;host=cdn.example.com" +
                        ";password=fake-password;version=abc"
                ),
                emptySet(),
                mutableListOf()
            )
        )

        // 缺 host 建不出兄弟节点（无伪装域名）。
        assertNull(
            buildShadowTlsSibling(
                ssBean("shadow-tls;password=fake-password;version=3"),
                emptySet(),
                mutableListOf()
            )
        )
    }

    @Test
    fun socksRoundTrip() {
        val bean = parseSOCKS(
            "socks5://fake-user:fake-password@example.com:1080#golden-socks"
        )
        assertEquals(SOCKSBean.PROTOCOL_SOCKS5, bean.protocol)
        assertEquals("fake-user", bean.username)
        assertEquals("fake-password", bean.password)
        assertEquals("example.com", bean.serverAddress)
        assertEquals(1080, bean.serverPort)

        val exported = bean.socksToUri()
        assertTrue(exported.startsWith("socks5://"))
        val again = parseSOCKS(exported)
        assertEquals(bean.protocol, again.protocol)
        assertEquals(bean.username, again.username)
        assertEquals(bean.password, again.password)
        assertEquals(bean.name, again.name)

        val socks4 = parseSOCKS("socks4://example.com:1080#golden-socks4")
        assertEquals(SOCKSBean.PROTOCOL_SOCKS4, socks4.protocol)
        assertTrue(socks4.socksToUri().startsWith("socks4://"))
        // socks4a 导出只写 socks4（protocolVersion 不带 a），
        // 已知有损，只锁解析侧。
        val socks4a = parseSOCKS("socks4a://example.com:1080#golden-socks4a")
        assertEquals(SOCKSBean.PROTOCOL_SOCKS4A, socks4a.protocol)
        assertEquals("4a", socks4a.protocolVersionName())
    }

    @Test
    fun httpAndHttpsRoundTrip() {
        val https = parseHttp(
            "https://fake-user:fake-password@example.com:8443" +
                "?sni=example.com#golden-https"
        )
        assertEquals("tls", https.security)
        assertEquals("fake-user", https.username)
        assertEquals("fake-password", https.password)
        assertEquals(8443, https.serverPort)
        assertEquals("example.com", https.sni)

        val exported = https.httpToUri()
        assertTrue(exported.startsWith("https://"))
        val again = parseHttp(exported)
        assertEquals(https.security, again.security)
        assertEquals(https.username, again.username)
        assertEquals(https.password, again.password)
        assertEquals(https.sni, again.sni)
        assertEquals(https.name, again.name)

        val http = parseHttp("http://example.com:8080#golden-http")
        assertEquals("", http.security)
        assertEquals(8080, http.serverPort)
        assertTrue(http.httpToUri().startsWith("http://"))
    }

    @Test
    fun snellRoundTrip() {
        val bean = parseSnell(
            "snell://fake-psk@example.com:443?version=4&obfs-mode=http" +
                "&obfs-host=example.com&reuse=true&network=tcp#golden-snell"
        )
        assertEquals("fake-psk", bean.psk)
        assertEquals(4, bean.version)
        assertEquals("http", bean.obfsMode)
        assertEquals("example.com", bean.obfsHost)
        assertTrue(bean.reuse)
        assertEquals("tcp", bean.network)

        val again = parseSnell(bean.snellToUri())
        assertEquals(bean.psk, again.psk)
        assertEquals(bean.version, again.version)
        assertEquals(bean.obfsMode, again.obfsMode)
        assertEquals(bean.obfsHost, again.obfsHost)
        assertEquals(bean.reuse, again.reuse)
        assertEquals(bean.network, again.network)
        assertEquals(bean.name, again.name)
    }

    @Test
    fun masqueRoundTrip() {
        val bean = parseMasque(
            "masque://fake-user:fake-password@example.com:443" +
                "?path=%2Fmasque&version=2&sni=example.com" +
                "&allowInsecure=1#golden-masque"
        )
        assertEquals("fake-user", bean.username)
        assertEquals("fake-password", bean.password)
        assertEquals("/masque", bean.path)
        assertEquals(2, bean.version)
        assertEquals("example.com", bean.serverName)
        assertTrue(bean.allowInsecure)

        val again = parseMasque(bean.masqueToUri())
        assertEquals(bean.username, again.username)
        assertEquals(bean.password, again.password)
        assertEquals(bean.path, again.path)
        assertEquals(bean.version, again.version)
        assertEquals(bean.serverName, again.serverName)
        assertEquals(bean.allowInsecure, again.allowInsecure)
        assertEquals(bean.name, again.name)
    }

    @Test
    fun snellV6DefaultPortAndLiteralPsk() {
        // 缺省端口 443；v6 写 mode/userkey，不写 obfs。
        val bean = parseSnell(
            "snell://fake%2Bpsk%2541@example.com?version=6" +
                "&userkey=fake-userkey&mode=unshaped&reuse=1#golden-snell6"
        )
        assertEquals(443, bean.serverPort)
        // 单次解码：%2B 是字面 +，%2541 是字面 %41，不再二次解码。
        assertEquals("fake+psk%41", bean.psk)
        assertEquals(6, bean.version)
        assertEquals("fake-userkey", bean.userKey)
        assertEquals("unshaped", bean.mode)
        assertTrue(bean.reuse)

        val exported = bean.snellToUri()
        assertTrue(exported.contains("version=6"))
        assertTrue(exported.contains("mode=unshaped"))
        assertFalse(exported.contains("obfs"))
        val again = parseSnell(exported)
        assertEquals(bean.psk, again.psk)
        assertEquals(bean.userKey, again.userKey)
        assertEquals(bean.mode, again.mode)
        assertEquals(bean.name, again.name)

        // psk 放 query 的订阅形；version 别名 v 与越界钳制。
        val queryPsk = parseSnell(
            "snell://example.com:8443?psk=fake-psk&v=9&obfs=tls&host=example.com"
        )
        assertEquals("fake-psk", queryPsk.psk)
        assertEquals(8443, queryPsk.serverPort)
        assertEquals(6, queryPsk.version)
        assertEquals("tls", queryPsk.obfsMode)
        assertEquals("example.com", queryPsk.obfsHost)

        // IPv6 导出加方括号、再导入一致。
        val v6 = parseSnell("snell://fake-psk@[2001:db8::1]:443?version=4")
        assertEquals("2001:db8::1", v6.serverAddress)
        assertTrue(v6.snellToUri().contains("@[2001:db8::1]:443"))
        assertEquals(
            v6.serverAddress,
            parseSnell(v6.snellToUri()).serverAddress
        )
    }

    @Test
    fun masqueDefaultPortAndLiteralPassword() {
        val bean = parseMasque(
            "masque://fake-user:fake%2Bpass%2541@example.com" +
                "?sni=example.com#golden-masque-default"
        )
        assertEquals(443, bean.serverPort)
        assertEquals("fake+pass%41", bean.password)
        assertEquals(3, bean.version)

        val exported = bean.masqueToUri()
        // version=3 缺省不写；端口恒显式。
        assertFalse(exported.contains("version="))
        assertTrue(exported.contains("@example.com:443"))
        val again = parseMasque(exported)
        assertEquals(bean.username, again.username)
        assertEquals(bean.password, again.password)
        assertEquals(bean.serverName, again.serverName)
        assertEquals(bean.name, again.name)

        val v6 = parseMasque("masque://[2001:db8::2]:8443?version=9")
        assertEquals("2001:db8::2", v6.serverAddress)
        assertEquals(8443, v6.serverPort)
        assertEquals(3, v6.version)
        // 无凭据不写 userinfo 与 @，与旧版一致。
        assertTrue(v6.masqueToUri().contains("://[2001:db8::2]:8443"))

        // userinfo 含字面 ? 导出必须编码，否则再导入串位。
        val question = parseMasque(
            "masque://fake-user:fake%3Fpass@example.com:443"
        )
        assertEquals("fake?pass", question.password)
        assertEquals(
            question.password,
            parseMasque(question.masqueToUri()).password
        )
        val snellQuestion = parseSnell(
            "snell://fake%3Fpsk@example.com:443?version=4"
        )
        assertEquals("fake?psk", snellQuestion.psk)
        assertEquals(
            snellQuestion.psk,
            parseSnell(snellQuestion.snellToUri()).psk
        )
    }
}
