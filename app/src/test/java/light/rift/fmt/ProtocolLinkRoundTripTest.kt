package light.rift.fmt

import light.rift.core.proxy.anytls.AnyTLSBean
import light.rift.core.proxy.anytls.parseAnytls
import light.rift.core.proxy.config.ConfigBean
import light.rift.core.proxy.shadowtls.ShadowTLSBean
import light.rift.core.proxy.anytls.toUri as anytlsToUri
import light.rift.fmt.http.HttpBean
import light.rift.fmt.http.parseHttp
import light.rift.fmt.http.toUri as httpToUri
import light.rift.fmt.hysteria.HysteriaBean
import light.rift.fmt.hysteria.parseHysteria2
import light.rift.fmt.hysteria.toUri as hysteriaToUri
import light.rift.fmt.masque.MasqueBean
import light.rift.fmt.masque.parseMasque
import light.rift.fmt.masque.toUri as masqueToUri
import light.rift.fmt.naive.parseNaive
import light.rift.fmt.naive.toUri as naiveToUri
import light.rift.fmt.sudoku.parseSudoku
import light.rift.fmt.sudoku.toUri as sudokuToUri
import light.rift.fmt.shadowsocks.ShadowsocksBean
import light.rift.fmt.shadowsocks.parseShadowsocks
import light.rift.fmt.shadowsocks.shadowTlsPluginExportError
import light.rift.fmt.shadowsocks.toUri
import light.rift.fmt.snell.SnellBean
import light.rift.fmt.snell.parseSnell
import light.rift.fmt.snell.toUri as snellToUri
import light.rift.fmt.socks.SOCKSBean
import light.rift.fmt.socks.parseSOCKS
import light.rift.fmt.ssh.SSHBean
import light.rift.fmt.socks.toUri as socksToUri
import light.rift.fmt.trojan.TrojanBean
import light.rift.fmt.trojan.parseTrojan
import light.rift.fmt.trojan.toUri as trojanToUri
import light.rift.fmt.tuic.TuicBean
import light.rift.fmt.tuic.parseTuic
import light.rift.fmt.tuic.toUri as tuicToUri
import light.rift.fmt.v2ray.VMessBean
import light.rift.fmt.v2ray.parseV2RayStd
import light.rift.fmt.v2ray.parseVmessQRCodeJson
import light.rift.fmt.v2ray.vmessQRCodeOf
import light.rift.fmt.v2ray.toUri as vlessToUri
import light.rift.ktx.mergeShadowTlsPlugin
import light.rift.ktx.parseShadowTlsPluginOpts
import light.rift.ktx.validateBean
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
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
    fun vmessAllowInsecureAliasesAndRoundTrip() {
        // base64 JSON 三拼写 × 布尔/字符串/数字形都认，
        // 不只认脚本格式；导出恒写 allowInsecure 布尔形。
        fun json(extra: String) =
            """{"v":"2","ps":"golden","add":"example.com","port":"443",""" +
                """"id":"$uuid","aid":"0","scy":"auto","net":"ws","type":"none",""" +
                """"host":"example.com","path":"/vmess","tls":"tls",""" +
                """"sni":"example.com",$extra}"""
        assertTrue(parseVmessQRCodeJson(json(""""allowInsecure":true""")).allowInsecure)
        assertTrue(parseVmessQRCodeJson(json(""""allowInsecure":"true"""")).allowInsecure)
        assertTrue(parseVmessQRCodeJson(json(""""insecure":1""")).allowInsecure)
        assertTrue(parseVmessQRCodeJson(json(""""allow_insecure":"1"""")).allowInsecure)
        assertFalse(parseVmessQRCodeJson(json(""""allowInsecure":false""")).allowInsecure)
        assertFalse(parseVmessQRCodeJson(json(""""allowInsecure":"0"""")).allowInsecure)
        // 多拼写冲突：主拼写优先，显式关不被别名盖掉。
        assertFalse(
            parseVmessQRCodeJson(
                json(""""allowInsecure":false,"insecure":true""")
            ).allowInsecure
        )
        assertTrue(
            parseVmessQRCodeJson(
                json(""""allowInsecure":true,"insecure":false""")
            ).allowInsecure
        )

        val bean = parseVmessQRCodeJson(json(""""insecure":true"""))
        assertEquals(true, bean.vmessQRCodeOf().allowInsecure)
        bean.allowInsecure = false
        assertEquals(false, bean.vmessQRCodeOf().allowInsecure)

        // ducksoft 查询形三拼写同认。
        for (key in listOf("allowInsecure", "insecure", "allow_insecure")) {
            val duck = parseV2RayStd(
                "vmess://$uuid@example.com:443?type=ws&security=tls&$key=1#x"
            )
            assertTrue(key, duck.allowInsecure)
        }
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

        // packet 与 packetaddr 同为 1：导出写 packetaddr，
        // 再导入不丢，往返无损（Trojan 同口径）。
        val packet = parseVless(
            "vless://$uuid@example.com:443?packetEncoding=packet#x"
        )
        assertEquals(1, packet.packetEncoding)
        assertTrue(packet.vlessToUri().contains("packetEncoding=packetaddr"))
        assertEquals(1, parseVless(packet.vlessToUri()).packetEncoding)
        assertEquals(
            1,
            parseVless(
                "vless://$uuid@example.com:443?packetEncoding=packetaddr#x"
            ).packetEncoding
        )
        val trojanPacket = parseTrojan(
            "trojan://fake-pass@example.com:443?packetEncoding=packetaddr#x"
        )
        assertEquals(1, trojanPacket.packetEncoding)
        assertTrue(
            trojanPacket.trojanToUri().contains("packetEncoding=packetaddr")
        )
        assertEquals(
            1, parseTrojan(trojanPacket.trojanToUri()).packetEncoding
        )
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
        // userinfo 带密码形：protocol:uuid-aid@host，+tls 剥进
        // security，type 存归一传输名 ws（旧口径存 ws+tls 会被
        // validateBean 传输白名单整条拒掉）。
        val bean = parseV2RayStd(
            "vmess://ws+tls:$uuid-2@example.com:443" +
                "?host=cdn.example.com&path=%2Fws" +
                "&tlsServerName=sni.example.com#golden-vmess-pwform"
        )
        assertFalse(bean.isVLESS)
        assertEquals(2, bean.alterId)
        assertEquals(uuid, bean.uuid)
        assertEquals("ws", bean.type)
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
                "&insecure=1&alpn=h2,http/1.1&fp=chrome#golden-anytls"
        )
        assertEquals("fake-password", bean.password)
        assertEquals("example.com", bean.serverAddress)
        assertEquals(443, bean.serverPort)
        assertEquals("example.com", bean.sni)
        assertTrue(bean.allowInsecure)
        assertEquals("h2,http/1.1", bean.alpn)
        assertEquals("chrome", bean.utlsFingerprint)

        // 导出字面形：逗号/斜杠百分号编码，生态通行形。
        assertTrue(bean.anytlsToUri().contains("alpn=h2%2Chttp%2F1.1"))
        val again = parseAnytls(bean.anytlsToUri())
        assertEquals(bean.password, again.password)
        assertEquals(bean.sni, again.sni)
        assertEquals(bean.allowInsecure, again.allowInsecure)
        assertEquals(bean.alpn, again.alpn)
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
        // 参数顺序 insecure、sni、alpn、fp。
        assertTrue(exported.contains("?insecure=1&sni=example.com#"))

        // alpn 多行存值导出逗号形，往返不丢（376）。
        val multi = parseAnytls(
            "anytls://fake-password@example.com:443?alpn=h2#x"
        ).apply { alpn = "h2\nhttp/1.1" }
        assertEquals("h2,http/1.1", parseAnytls(multi.anytlsToUri()).alpn)
        // 无 alpn 不导出空参数。
        assertFalse(
            parseAnytls("anytls://fake-password@example.com:443#x")
                .anytlsToUri().contains("alpn=")
        )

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

    private fun ssBean(plugin: String) = ShadowsocksBean().apply {
        name = "golden-ss"
        serverAddress = "example.com"
        serverPort = 8388
        method = "aes-256-gcm"
        password = "fake-ss-password"
        this.plugin = plugin
    }

    @Test
    fun shadowTlsPluginMergeGolden() {
        // 无 shadowtls:// 标准链接，只测 SS 插件串解析与合成
        // 单节点合并（327，validateBean 在 JVM 可跑）。
        val opts = parseShadowTlsPluginOpts(
            "shadow-tls;host=cdn.example.com;password=Zm9v==" +
                ";version=3;fingerprint=firefox"
        )
        assertEquals("cdn.example.com", opts?.get("host"))
        // 值保留第一个 = 之后全部（base64 密码可带 =）。
        assertEquals("Zm9v==", opts?.get("password"))
        assertEquals("3", opts?.get("version"))
        assertEquals("firefox", opts?.get("fingerprint"))
        assertNull(parseShadowTlsPluginOpts("obfs-local;obfs=http"))


        // host/password/version/fingerprint 并入同一节点，
        // version 缺省 2、fingerprint 缺省 chrome、plugin 清空。
        val skipped = mutableListOf<String>()
        val merged = ssBean(
            "shadow-tls;host=cdn.example.com;password=fake-password"
        )
        assertTrue(mergeShadowTlsPlugin(merged, skipped))
        assertTrue(skipped.isEmpty())
        assertTrue(merged.shadowTlsEnabled)
        assertTrue(merged.shadowTlsActive)
        assertEquals("cdn.example.com", merged.shadowTlsHost)
        assertEquals("fake-password", merged.shadowTlsPassword)
        assertEquals(2, merged.shadowTlsVersion)
        assertEquals("chrome", merged.shadowTlsFingerprint)
        assertEquals("", merged.plugin)

    }

    @Test
    fun shadowTlsExplicitAndRoundTrip() {
        val merged = ssBean(
            "shadow-tls;host=cdn.example.com;password=fake-password"
        )
        assertTrue(mergeShadowTlsPlugin(merged, mutableListOf()))
        // version / fingerprint 显式值照单全收。
        val explicit = ssBean(
            "shadow-tls;host=cdn.example.com;password=Zm9v==" +
                ";version=3;fingerprint=firefox"
        )
        assertTrue(mergeShadowTlsPlugin(explicit, mutableListOf()))
        assertEquals(3, explicit.shadowTlsVersion)
        assertEquals("firefox", explicit.shadowTlsFingerprint)

    }

    @Test
    fun shadowTlsCloneRoundTrip() {
        val merged = ssBean(
            "shadow-tls;host=cdn.example.com;password=fake-password"
        )
        assertTrue(mergeShadowTlsPlugin(merged, mutableListOf()))
        // 序列化往返（v3 尾部字段）不丢层。
        val cloned = merged.clone()
        assertTrue(cloned.shadowTlsEnabled)
        assertEquals("cdn.example.com", cloned.shadowTlsHost)
        assertEquals("fake-password", cloned.shadowTlsPassword)
    }

    @Test
    fun shadowTlsLinkRoundTrip() {
        val merged = ssBean(
            "shadow-tls;host=cdn.example.com;password=fake-password"
        )
        assertTrue(mergeShadowTlsPlugin(merged, mutableListOf()))
        // 链接形往返不丢层（toUri 走 android.util.Base64，
        // JVM 单测跑不了，手写导出形链接验解析+合并）。
        val exported = "ss://aes-256-gcm:fake-ss-password" +
            "@example.com:8388?plugin=shadow-tls%3Bhost%3D" +
            "cdn.example.com%3Bpassword%3Dfake-password" +
            "%3Bversion%3D2%3Bfingerprint%3Dchrome#golden-ss"
        val reparsed = parseShadowsocks(exported)
        assertTrue(mergeShadowTlsPlugin(reparsed, mutableListOf()))
        assertEquals("cdn.example.com", reparsed.shadowTlsHost)
        assertEquals(2, reparsed.shadowTlsVersion)

    }

    @Test
    fun shadowTlsRejectsBadPlugin() {
        // version 非法（越界/非数字）拒绝并记 skipped。
        val badSkipped = mutableListOf<String>()
        assertFalse(
            mergeShadowTlsPlugin(
                ssBean(
                    "shadow-tls;host=cdn.example.com" +
                        ";password=fake-password;version=9"
                ),
                badSkipped
            )
        )
        assertEquals(1, badSkipped.size)
        assertFalse(
            mergeShadowTlsPlugin(
                ssBean(
                    "shadow-tls;host=cdn.example.com" +
                        ";password=fake-password;version=x"
                ),
                mutableListOf()
            )
        )

        // 缺 host 合并不了（无伪装域名），整节点跳过。
        assertFalse(
            mergeShadowTlsPlugin(
                ssBean("shadow-tls;password=fake-password"),
                mutableListOf()
            )
        )
        // v2 缺密码同样拒绝。
        assertFalse(
            mergeShadowTlsPlugin(
                ssBean("shadow-tls;host=cdn.example.com"),
                mutableListOf()
            )
        )
    }

    @Test
    fun shadowTlsMissingHostAndTruncationShapesRejected() {
        // 审核 B M1：Clash shadow-tls 缺/空 host 现无条件
        // 写标记进 plugin 串，尾部 merge 按缺 host 跳过
        // 整节点并记账，不静默成普通 SS（Clash 全链需
        // Android，此处验尾部记账机制本身）。
        for (plugin in listOf(
            "shadow-tls",
            "shadow-tls;host=",
            "shadow-tls;host=;password=fake-pass;version=3",
            "shadow-tls;password=fake-pass",
        )) {
            val skipped = mutableListOf<String>()
            assertFalse(
                plugin,
                mergeShadowTlsPlugin(ssBean(plugin), skipped),
            )
            assertTrue(
                plugin,
                skipped.any { it.contains("missing host") },
            )
        }
        // 存量误杀收窄：password 含 ';'/首尾空格是合法
        // 凭据、核心能连，validateBean 保存期不拦（只拦
        // host 含 ';'）；只有拼 plugin 串的两处拒绝——
        // Clash 导入拼接（RawUpdater，需 Android 不在此
        // 验）与链接导出（shadowTlsPluginExportError）。
        fun merged(host: String, password: String) =
            ShadowsocksBean().apply {
                name = "st"
                serverAddress = "example.com"
                serverPort = 8388
                method = "aes-256-gcm"
                this.password = "fake-ss-password"
                shadowTlsEnabled = true
                shadowTlsHost = host
                shadowTlsPassword = password
                shadowTlsVersion = 3
                shadowTlsFingerprint = "chrome"
            }
        assertNull(
            validateBean(merged("cdn.example.com", "fake-pass"))
        )
        assertNull(
            merged("cdn.example.com", "fake-pass")
                .shadowTlsPluginExportError()
        )
        val hostReason = validateBean(
            merged("cdn.example.com;evil", "fake-pass")
        )
        assertNotNull(hostReason)
        assertTrue(hostReason!!.contains("shadowtls"))
        for (password in listOf(
            "fake;pass", " fake-pass", "fake-pass ",
        )) {
            val bean = merged("cdn.example.com", password)
            assertNull(password, validateBean(bean))
            val exportError = bean.shadowTlsPluginExportError()
            assertNotNull(password, exportError)
            assertTrue(
                password,
                exportError!!.contains("shadowtls"),
            )
        }
        // plugin 串里的密码首尾空格原样保留导入（合法
        // 凭据不 trim 成另一个），导出时才拒绝。
        val spacedPassword = ssBean(
            "shadow-tls;host=cdn.example.com" +
                ";password= fake-pass ;version=3"
        )
        assertTrue(
            mergeShadowTlsPlugin(spacedPassword, mutableListOf())
        )
        assertEquals(" fake-pass ", spacedPassword.shadowTlsPassword)
        assertNotNull(
            spacedPassword.shadowTlsPluginExportError()
        )
        // 分隔符旁空格容忍：host/version/fingerprint trim。
        val spaced = ssBean(
            "shadow-tls; host=cdn.example.com" +
                "; password=fake-pass; version=3" +
                "; version=3; fingerprint=firefox"
        )
        assertTrue(mergeShadowTlsPlugin(spaced, mutableListOf()))
        assertEquals("cdn.example.com", spaced.shadowTlsHost)
        assertEquals("fake-pass", spaced.shadowTlsPassword)
        assertEquals(3, spaced.shadowTlsVersion)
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
                "&allowInsecure=1&mtu=1280#golden-masque"
        )
        assertEquals("fake-user", bean.username)
        assertEquals("fake-password", bean.password)
        assertEquals("/masque", bean.path)
        assertEquals(2, bean.version)
        assertEquals("example.com", bean.serverName)
        assertTrue(bean.allowInsecure)
        assertEquals(1280, bean.mtu)

        val again = parseMasque(bean.masqueToUri())
        assertEquals(bean.username, again.username)
        assertEquals(bean.password, again.password)
        assertEquals(bean.path, again.path)
        assertEquals(bean.version, again.version)
        assertEquals(bean.serverName, again.serverName)
        assertEquals(bean.allowInsecure, again.allowInsecure)
        assertEquals(bean.mtu, again.mtu)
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
    fun naiveRoundTrip() {
        val bean = parseNaive(
            "naive+quic://fake-user:fake-password@example.com:443" +
                "?sni=example.com&insecure-concurrency=2&udp-over-tcp=true" +
                "#golden-naive"
        )
        assertEquals("quic", bean.proto)
        assertEquals("fake-user", bean.username)
        assertEquals("fake-password", bean.password)
        assertEquals("example.com", bean.sni)
        assertEquals(2, bean.insecureConcurrency)
        assertTrue(bean.udpOverTcp)

        val exported = bean.naiveToUri()
        assertTrue(exported.startsWith("naive+quic://"))
        val again = parseNaive(exported)
        assertEquals(bean.proto, again.proto)
        assertEquals(bean.username, again.username)
        assertEquals(bean.password, again.password)
        assertEquals(bean.sni, again.sni)
        assertEquals(bean.insecureConcurrency, again.insecureConcurrency)
        assertEquals(bean.udpOverTcp, again.udpOverTcp)
        assertEquals(bean.name, again.name)

        // naive:// 等同 https、缺省端口 443、导出写 naive+https。
        val plain = parseNaive("naive://fake-user:fake-password@example.com")
        assertEquals("https", plain.proto)
        assertEquals(443, plain.serverPort)
        assertTrue(plain.naiveToUri().startsWith("naive+https://"))
        assertTrue(plain.naiveToUri().contains("@example.com:443"))
    }

    @Test
    fun sudokuQueryRoundTrip() {
        val bean = parseSudoku(
            "sudoku://fake-key@example.com:8443" +
                "?aead_method=aes-128-gcm&table_type=prefer_ascii" +
                "&custom_table=xpxvvpvv" +
                "&custom_tables=xpxvvpvv,vvxpxpvv" +
                "&padding_min=5&padding_max=15" +
                "&enable_pure_downlink=false&multiplex=on" +
                "&httpmask_mode=ws&httpmask_tls=false" +
                "&httpmask_host=cdn.example.com" +
                "&httpmask_path_root=aabbcc#golden-sudoku"
        )
        assertEquals("fake-key", bean.key)
        assertEquals("aes-128-gcm", bean.aeadMethod)
        assertEquals("prefer_ascii", bean.tableType)
        assertEquals("xpxvvpvv", bean.customTable)
        assertEquals("xpxvvpvv\nvvxpxpvv", bean.customTables)
        assertEquals(5, bean.paddingMin)
        assertEquals(15, bean.paddingMax)
        assertFalse(bean.enablePureDownlink)
        assertEquals("on", bean.multiplex)
        assertFalse(bean.httpmaskDisable)
        assertEquals("ws", bean.httpmaskMode)
        assertEquals("false", bean.httpmaskTls)
        assertEquals("cdn.example.com", bean.httpmaskHost)
        assertEquals("aabbcc", bean.httpmaskPathRoot)
        assertNull(validateBean(bean))

        val again = parseSudoku(bean.sudokuToUri())
        assertEquals(bean.key, again.key)
        assertEquals(bean.aeadMethod, again.aeadMethod)
        assertEquals(bean.tableType, again.tableType)
        assertEquals(bean.customTable, again.customTable)
        assertEquals(bean.customTables, again.customTables)
        assertEquals(bean.paddingMin, again.paddingMin)
        assertEquals(bean.paddingMax, again.paddingMax)
        assertEquals(bean.enablePureDownlink, again.enablePureDownlink)
        assertEquals(bean.multiplex, again.multiplex)
        assertEquals(bean.httpmaskDisable, again.httpmaskDisable)
        assertEquals(bean.httpmaskMode, again.httpmaskMode)
        assertEquals(bean.httpmaskTls, again.httpmaskTls)
        assertEquals(bean.httpmaskHost, again.httpmaskHost)
        assertEquals(bean.httpmaskPathRoot, again.httpmaskPathRoot)
        assertEquals(bean.name, again.name)
        assertEquals(bean.serverAddress, again.serverAddress)
        assertEquals(bean.serverPort, again.serverPort)

        // 全默认只写 key@host:port，导入端默认值补齐。
        val plain = parseSudoku("sudoku://fake-key@example.com")
        assertEquals(443, plain.serverPort)
        assertEquals("chacha20-poly1305", plain.aeadMethod)
        assertEquals("prefer_entropy", plain.tableType)
        assertEquals(10, plain.paddingMin)
        assertEquals(30, plain.paddingMax)
        assertTrue(plain.enablePureDownlink)
        assertEquals("off", plain.multiplex)
        assertFalse(plain.httpmaskDisable)
        assertEquals("legacy", plain.httpmaskMode)
        assertEquals(
            "sudoku://fake-key@example.com:443",
            plain.sudokuToUri(),
        )
    }

    @Test
    fun sudokuV2QueryRoundTrip() {
        val v2Key = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
        val v2ServerKey = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
        // query 形 server_key 必须读（339 修静默降级 bug）：
        // 在场即 v2，httpmask 参数在场即伪装开。
        val bean = parseSudoku(
            "sudoku://$v2Key@example.com:8443" +
                "?server_key=$v2ServerKey" +
                "&table_type=prefer_entropy&padding_rate=0.25" +
                "&udp_mode=force&conns=4" +
                "&httpmask_tls=true&httpmask_host=cdn.example.com" +
                "#golden-sudoku-v2"
        )
        assertTrue(bean.isV2)
        assertEquals(v2ServerKey, bean.serverKey)
        assertEquals("prefer_entropy", bean.tableType)
        assertEquals(0.25, bean.paddingRate, 0.0)
        assertEquals("force", bean.udpMode)
        assertEquals(4, bean.conns)
        assertFalse(bean.httpmaskDisable)
        assertEquals("", bean.httpmaskMode)
        assertEquals("true", bean.httpmaskTls)
        assertEquals("cdn.example.com", bean.httpmaskHost)
        assertNull(validateBean(bean))

        val uri = bean.sudokuToUri()
        assertTrue(uri.contains("server_key=$v2ServerKey"))
        assertTrue(uri.contains("table_type=prefer_entropy"))
        assertTrue(uri.contains("padding_rate=0.25"))
        assertTrue(uri.contains("udp_mode=force"))
        assertTrue(uri.contains("conns=4"))
        // v1 专属字段一个不写。
        assertFalse(uri.contains("aead_method"))
        assertFalse(uri.contains("padding_min"))
        assertFalse(uri.contains("padding_max"))
        assertFalse(uri.contains("multiplex"))
        assertFalse(uri.contains("httpmask_mode"))
        assertFalse(uri.contains("httpmask_path_root"))

        val again = parseSudoku(uri)
        assertTrue(again.isV2)
        assertEquals(bean.serverKey, again.serverKey)
        assertEquals(bean.tableType, again.tableType)
        assertEquals(bean.paddingRate, again.paddingRate, 0.0)
        assertEquals(bean.udpMode, again.udpMode)
        assertEquals(bean.conns, again.conns)
        assertEquals(bean.httpmaskDisable, again.httpmaskDisable)
        assertEquals(bean.httpmaskTls, again.httpmaskTls)
        assertEquals(bean.httpmaskHost, again.httpmaskHost)
        assertEquals(bean.name, again.name)
        assertNull(validateBean(again))

        // v2 全默认：table prefer_ascii 抑制、伪装缺席即关，
        // 导出恒写 server_key + httpmask_disable=true。
        val plain = parseSudoku(
            "sudoku://$v2Key@example.com?server-key=$v2ServerKey"
        )
        assertTrue(plain.isV2)
        assertEquals("prefer_ascii", plain.tableType)
        assertTrue(plain.httpmaskDisable)
        assertEquals("", plain.httpmaskMode)
        assertEquals(0.0, plain.paddingRate, 0.0)
        assertEquals("on", plain.udpMode)
        assertEquals(2, plain.conns)
        assertEquals(
            "sudoku://$v2Key@example.com:443" +
                "?server_key=$v2ServerKey&httpmask_disable=true",
            plain.sudokuToUri(),
        )
        val plainAgain = parseSudoku(plain.sudokuToUri())
        assertTrue(plainAgain.isV2)
        assertTrue(plainAgain.httpmaskDisable)
        assertEquals("prefer_ascii", plainAgain.tableType)

        // 伪装开但 host/tls 都空：脚本口径
        // httpmask_disable=false 导入为开，导出同口径，
        // 往返不被误判缺席关掉。
        val maskOn = parseSudoku(
            "sudoku://$v2Key@example.com" +
                "?server_key=$v2ServerKey&httpmask_disable=false"
        )
        assertFalse(maskOn.httpmaskDisable)
        assertTrue(
            maskOn.sudokuToUri().contains("httpmask_disable=false")
        )
        val maskAgain = parseSudoku(maskOn.sudokuToUri())
        assertFalse(maskAgain.httpmaskDisable)

        // v1 带 padding_rate 往返；格式化去尾零、防科学计数。
        val v1Rate = parseSudoku(
            "sudoku://fake-key@example.com?padding_rate=0.10"
        )
        assertFalse(v1Rate.isV2)
        assertEquals(0.1, v1Rate.paddingRate, 0.0)
        assertTrue(v1Rate.sudokuToUri().contains("padding_rate=0.1"))
        assertFalse(v1Rate.sudokuToUri().contains("padding_rate=0.10"))
        val tiny = parseSudoku(
            "sudoku://fake-key@example.com?padding-rate=0.0000001"
        )
        assertTrue(
            tiny.sudokuToUri().contains("padding_rate=0.0000001")
        )
        assertFalse(tiny.sudokuToUri().contains("E-"))
    }

    @Test
    fun sudokuShortLink() {
        // 官方短链：base64(JSON 配置)，aead/ascii/n 别名。
        val bean = parseSudoku(
            "sudoku://eyJuIjoiZ29sZGVuLXN1ZG9rdSIsInNlcnZlcl9hZGRyZXNz" +
                "IjoiZXhhbXBsZS5jb206ODQ0MyIsImtleSI6ImZha2Uta2V5IiwiYWVh" +
                "ZCI6ImFlcy0xMjgtZ2NtIiwiYXNjaWkiOiJwcmVmZXJfYXNjaWkiLCJw" +
                "YWRkaW5nX21pbiI6NSwicGFkZGluZ19tYXgiOjE1LCJlbmFibGVfcHVy" +
                "ZV9kb3dubGluayI6ZmFsc2UsIm11bHRpcGxleCI6ImF1dG8iLCJodHRw" +
                "bWFzayI6eyJkaXNhYmxlIjpmYWxzZSwibW9kZSI6IndzIiwidGxzIjp0" +
                "cnVlLCJob3N0IjoiY2RuLmV4YW1wbGUuY29tIiwicGF0aF9yb290Ijoi" +
                "YWFiYmNjIn19"
        )
        assertEquals("golden-sudoku", bean.name)
        assertEquals("example.com", bean.serverAddress)
        assertEquals(8443, bean.serverPort)
        assertEquals("fake-key", bean.key)
        assertEquals("aes-128-gcm", bean.aeadMethod)
        assertEquals("prefer_ascii", bean.tableType)
        assertEquals(5, bean.paddingMin)
        assertEquals(15, bean.paddingMax)
        assertFalse(bean.enablePureDownlink)
        assertEquals("auto", bean.multiplex)
        assertEquals("ws", bean.httpmaskMode)
        assertEquals("true", bean.httpmaskTls)
        assertEquals("cdn.example.com", bean.httpmaskHost)
        assertEquals("aabbcc", bean.httpmaskPathRoot)
        // v1 + mask 启用 + tls=true 导入期点名拒绝（核心不支持，
        // 整份配置起不来），字段解析不受影响。
        assertNotNull(validateBean(bean))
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

        val v6 = parseMasque("masque://[2001:db8::2]:8443?version=2")
        assertEquals("2001:db8::2", v6.serverAddress)
        assertEquals(8443, v6.serverPort)
        assertEquals(2, v6.version)
        // version 非法点名报错，不 coerceIn 静默改写成 3；
        // 0 = 核心默认 3（同 JSON 导入口径）。
        assertEquals(
            3,
            parseMasque("masque://example.com:443?version=0").version,
        )
        for (bad in listOf("9", "-1", "abc", "2.5")) {
            assertThrows(bad, IllegalStateException::class.java) {
                parseMasque("masque://example.com:443?version=$bad")
            }
        }
        // mtu=0 = 核心默认保持 0；非法/越界点名报错，
        // 不静默丢弃（脚本链接带 mtu=1280 须落 Bean）。
        assertEquals(
            0,
            parseMasque("masque://example.com:443?mtu=0").mtu,
        )
        for (bad in listOf("-1", "575", "16001", "abc", "1280.5")) {
            assertThrows(bad, IllegalStateException::class.java) {
                parseMasque("masque://example.com:443?mtu=$bad")
            }
        }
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

    private fun assertParseRejected(block: () -> Unit) {
        var rejected = false
        try {
            block()
        } catch (_: IllegalStateException) {
            rejected = true
        } catch (_: IllegalArgumentException) {
            rejected = true
        }
        assertTrue("expected parse rejection", rejected)
    }

    @Test
    fun hostValidationNegatives() {
        // 方括号里必须是合法 IPv6：域名/IPv4/坏组数/zone 一律拒。
        for (host in listOf(
            "[example.com]", "[999.1.1.1]", "[::ffff:999.1.1.1]",
            "[1:2:3:4:5:6:7:8:9]", "[fe80::1%25eth0]", "[v1.fe]",
            "[1:2:3]", "[::ffff:01.2.3.4]",
        )) {
            assertParseRejected { parseTrojan("trojan://pw@$host:443#x") }
        }
        // 合法 IPv6（含内嵌 v4）照常。
        assertEquals(
            "::ffff:1.2.3.4",
            parseTrojan("trojan://pw@[::ffff:1.2.3.4]:443#x").serverAddress
        )
        assertEquals(
            "::",
            parseTrojan("trojan://pw@[::]:443#x").serverAddress
        )
        // 非方括号 host 解码含冒号拒（%3A 偷渡同理）。
        assertParseRejected {
            parseTrojan("trojan://pw@example%3A443.com#x")
        }
        assertParseRejected { parseTrojan("trojan://pw@host%3A443#x") }
        // 域名 LDH：连字符打头/结尾、空标签、空格、坏 IPv4 拒。
        for (host in listOf(
            "-bad.example.com", "bad-.example.com", "a..example.com",
            ".example.com", "example.com..", "999.1.1.1", "1.2.3",
            "01.2.3.4", "0x7f.1", "host!.example.com", "exa mple.com",
        )) {
            assertParseRejected { parseTrojan("trojan://pw@$host:443#x") }
        }
        // 下划线、尾点、大写、国际化域名：接受并规范化。
        assertEquals(
            "my_host.example.com",
            parseTrojan("trojan://pw@my_host.example.com:443#x").serverAddress
        )
        assertEquals(
            "example.com",
            parseTrojan("trojan://pw@EXAMPLE.COM.:443#x").serverAddress
        )
        assertEquals(
            "xn--mnchen-3ya.example",
            parseTrojan("trojan://pw@münchen.example:443#x").serverAddress
        )
        // 端口只认 ASCII 数字 1..65535；冒号后为空用默认端口。
        for (port in listOf("0", "65536", "+443", "443x", "٤٤٣")) {
            assertParseRejected {
                parseTrojan("trojan://pw@example.com:$port#x")
            }
        }
        assertEquals(
            443,
            parseTrojan("trojan://pw@example.com:#x").serverPort
        )
    }

    @Test
    fun socksBase64UsernameNotMangled() {
        // 无密码用户名恰好是合法 base64 但解出无冒号：保持原样，
        // 不改写成解码值（M2）。
        val plain = parseSOCKS("socks5://YWxpY2U=@example.com:1080#x")
        assertEquals("YWxpY2U=", plain.username)
        assertEquals("", plain.password)
        // 解出含控制字符同样保持原样。
        val ctrl = parseSOCKS("socks5://YToBYg==@example.com:1080#x")
        assertEquals("YToBYg==", ctrl.username)
        assertEquals("", ctrl.password)
        // 普通用户名不动；真 v2rayN 形（解出 user:pass）才拆。
        assertEquals(
            "fake-user",
            parseSOCKS("socks5://fake-user@example.com:1080#x").username
        )
        val packed = parseSOCKS(
            "socks5://YWxpY2U6c2VjcmV0@example.com:1080#x"
        )
        assertEquals("alice", packed.username)
        assertEquals("secret", packed.password)
    }

    @Test
    fun exportHostNormalizationAndIllegalThrows() {
        val bean = parseTrojan("trojan://pw@example.com:443#x")
        bean.serverAddress = "EXAMPLE.com."
        assertTrue(bean.trojanToUri().contains("@example.com:443/"))
        bean.serverAddress = "[2001:DB8::1]"
        assertTrue(bean.trojanToUri().contains("@[2001:db8::1]:443/"))
        bean.serverAddress = "münchen.example"
        assertTrue(
            bean.trojanToUri().contains("@xn--mnchen-3ya.example:443/")
        )
        // 非法 host 导出抛错，不生成坏链接。
        for (host in listOf("bad host!", "999.1.1.1", "", "[example.com]")) {
            bean.serverAddress = host
            assertParseRejected { bean.trojanToUri() }
        }
        // HTTP 越界端口抛错，不静默省略成默认端口（M3）。
        val http = parseHttp("http://example.com:8080#x")
        http.serverPort = 0
        assertParseRejected { http.httpToUri() }
        http.serverPort = 70000
        assertParseRejected { http.httpToUri() }
        // Hy2 首端口非法抛错；范围形取首端口 + mport。
        val hy2 = parseHysteria2("hy2://auth@example.com:443#x")
        hy2.serverPorts = "abc"
        assertParseRejected { hy2.hysteriaToUri() }
        hy2.serverPorts = "24000-32000"
        hy2.hopPorts = ""
        val exported = hy2.hysteriaToUri()
        assertTrue(exported.contains("@example.com:24000/"))
        assertTrue(exported.contains("mport=24000-32000"))
    }

    @Test
    fun caseNormalizationPreventsTlsDowngrade() {
        // security=TLS/type=WS/fp=Chrome：归一后 TLS 字段读得进来。
        val vless = parseVless(
            "vless://$uuid@example.com:443?encryption=none&security=TLS" +
                "&sni=example.com&type=WS&host=example.com" +
                "&path=%2Fws&fp=Chrome&packetEncoding=XUDP#x"
        )
        assertEquals("ws", vless.type)
        assertEquals("tls", vless.security)
        assertEquals("example.com", vless.sni)
        assertEquals("chrome", vless.utlsFingerprint)
        assertEquals(2, vless.packetEncoding)
        val exported = vless.vlessToUri()
        assertTrue(exported.contains("type=ws"))
        assertTrue(exported.contains("security=tls"))

        // headerType=HTTP + security=None。
        val http = parseVless(
            "vless://$uuid@example.com:8080?type=TCP&headerType=HTTP" +
                "&security=None&host=example.com&path=%2Fh#x"
        )
        assertEquals("http", http.type)
        assertEquals("none", http.security)

        // security=Reality 归一 tls + pbk 保留。
        val reality = parseVless(
            "vless://$uuid@example.com:443?security=Reality" +
                "&pbk=FAKE-PUBLIC-KEY&type=tcp#x"
        )
        assertEquals("tls", reality.security)
        assertEquals("FAKE-PUBLIC-KEY", reality.realityPubKey)

        // type=XHTTP/mode 大小写归一（VLESS 合法）。
        val xhttp = parseVless(
            "vless://$uuid@example.com:443?type=XHTTP&mode=Stream-One#x"
        )
        assertEquals("xhttp", xhttp.type)
        assertEquals("stream-one", xhttp.xhttpMode)

        // Trojan 同口径；大写 XHTTP 仍拒绝。
        val trojan = parseTrojan(
            "trojan://pw@example.com:443?security=TLS&sni=example.com" +
                "&type=GRPC&serviceName=fake-service#x"
        )
        assertEquals("grpc", trojan.type)
        assertEquals("tls", trojan.security)
        assertEquals("example.com", trojan.sni)
        assertParseRejected {
            parseTrojan("trojan://pw@example.com:443?type=XHTTP#x")
        }
        // 密码形 WS+TLS 大小写归一。
        val pwForm = parseV2RayStd(
            "vmess://WS+TLS:$uuid-0@example.com:443?host=example.com#x"
        )
        assertEquals("ws", pwForm.type)
        assertEquals("tls", pwForm.security)
    }

    @Test
    fun tuicTokenPriorityAndHy2MportEmpty() {
        // 显式密码段 token 优先于 username 内嵌的旧 token。
        val both = parseTuic(
            "tuic://$uuid%3Aold-token:new-token@example.com:443#x"
        )
        assertEquals(uuid, both.uuid)
        assertEquals("new-token", both.token)
        // query token= 兜底。
        val query = parseTuic(
            "tuic://$uuid@example.com:443?token=query-token#x"
        )
        assertEquals("query-token", query.token)
        // mport 空值不覆盖 URL 端口位范围；显式 mport 仍优先。
        val empty = parseHysteria2(
            "hy2://auth@example.com:24000-32000?mport=#x"
        )
        assertEquals("24000-32000", empty.hopPorts)
        val explicit = parseHysteria2(
            "hy2://auth@example.com:24000-32000?mport=20000#x"
        )
        assertEquals("20000", explicit.hopPorts)
    }

    @Test
    fun userinfoPlusAmpersandEqualsEncoded() {
        val bean = parseTrojan("trojan://a%2Bb%26c%3Dd@example.com:443#x")
        assertEquals("a+b&c=d", bean.password)
        val exported = bean.trojanToUri()
        assertTrue(exported.contains("a%2Bb%26c%3Dd@"))
        assertEquals("a+b&c=d", parseTrojan(exported).password)
    }

    @Test
    fun stockRealityExportKeepsPbkAndHttp() {
        // 存量 security=reality（未归一）导出同 tls 分支：
        // pbk/sid/sni 不丢，http 传输不降级成 tcp+headerType。
        val vless = parseVless(
            "vless://$uuid@example.com:443?encryption=none&security=tls" +
                "&type=http&host=example.com&path=%2Fhttp" +
                "&sni=example.com&fp=chrome#x"
        ).apply {
            security = "reality"
            realityPubKey = "FAKE-PUBLIC-KEY"
            realityShortId = "abcd1234"
        }
        val exported = vless.vlessToUri()
        assertTrue(exported.contains("type=http"))
        assertFalse(exported.contains("headerType=http"))
        assertTrue(exported.contains("security=reality"))
        assertTrue(exported.contains("pbk=FAKE-PUBLIC-KEY"))
        assertTrue(exported.contains("sid=abcd1234"))
        assertTrue(exported.contains("sni=example.com"))
        val again = parseVless(exported)
        assertEquals("http", again.type)
        assertEquals("FAKE-PUBLIC-KEY", again.realityPubKey)

        // reality 无 pbk 归一成 tls 导出，不发必被拒的链接。
        val noPbk = parseVless(
            "vless://$uuid@example.com:443?security=tls&sni=example.com#x"
        ).apply { security = "reality" }
        assertTrue(noPbk.vlessToUri().contains("security=tls"))
        assertFalse(noPbk.vlessToUri().contains("security=reality"))

        // Trojan 同口径。
        val trojan = parseTrojan(
            "trojan://fake-pass@example.com:443?type=http" +
                "&host=example.com&path=%2Fhttp&sni=example.com#x"
        ).apply {
            security = "reality"
            realityPubKey = "FAKE-PUBLIC-KEY"
            realityShortId = "abcd1234"
        }
        val trojanExported = trojan.trojanToUri()
        assertTrue(trojanExported.contains("type=http"))
        assertFalse(trojanExported.contains("headerType=http"))
        assertTrue(trojanExported.contains("security=reality"))
        assertTrue(trojanExported.contains("pbk=FAKE-PUBLIC-KEY"))
        assertEquals(
            "FAKE-PUBLIC-KEY",
            parseTrojan(trojanExported).realityPubKey
        )

        // initializeDefaultValues 把存量 reality 归一成库内
        // 规范形 tls（序列化只在 tls 分支写 pbk）。
        val stock = parseVless(
            "vless://$uuid@example.com:443?security=tls#x"
        ).apply {
            security = "reality"
            realityPubKey = "FAKE-PUBLIC-KEY"
        }
        stock.initializeDefaultValues()
        assertEquals("tls", stock.security)
        assertEquals("FAKE-PUBLIC-KEY", stock.realityPubKey)
    }

    @Test
    fun validateBeanMportAndEnumWhitelists() {
        fun hy2(hop: String, ports: String = "443") = HysteriaBean().apply {
            serverAddress = "example.com"
            serverPorts = ports
            hopPorts = hop
        }
        // 合法段表：单端口、范围、逗号组合、空格与起:止归一。
        assertNull(validateBean(hy2("24000-32000")))
        assertNull(validateBean(hy2("20000,21000-22000")))
        val spaced = hy2("20000, 21000 : 22000")
        assertNull(validateBean(spaced))
        assertEquals("20000,21000-22000", spaced.hopPorts)
        assertNull(validateBean(hy2("", ports = "24000-32000")))
        // 非法段表整条拒绝（进 skipped）：越界、起>止、非数字、
        // 空段、0 端口；serverPorts 范围同口径。
        assertNotNull(validateBean(hy2("99999")))
        assertNotNull(validateBean(hy2("32000-24000")))
        assertNotNull(validateBean(hy2("20000-abc")))
        assertNotNull(validateBean(hy2("20000,,21000")))
        assertNotNull(validateBean(hy2("0")))
        assertNotNull(validateBean(hy2("", ports = "443-99999")))

        fun tuic(cc: String, udp: String) = TuicBean().apply {
            serverAddress = "example.com"
            serverPort = 443
            uuid = "fake-uuid"
            congestionController = cc
            udpRelayMode = udp
        }
        assertNull(validateBean(tuic("bbr", "quic")))
        assertNull(validateBean(tuic("", ""))) // 空 = 未设
        assertNull(validateBean(tuic("BBR", "Native"))) // 大小写归一
        assertNotNull(validateBean(tuic("reno", "native")))
        assertNotNull(validateBean(tuic("cubic", "udp")))

        fun snell(
            network: String, obfs: String, mode: String
        ) = SnellBean().apply {
            serverAddress = "example.com"
            serverPort = 443
            psk = "fake-psk"
            this.network = network
            obfsMode = obfs
            this.mode = mode
        }
        assertNull(validateBean(snell("", "", "default")))
        assertNull(validateBean(snell("tcp,udp", "http", "")))
        val spacedNet = snell("tcp, udp", "TLS", "unshaped")
        assertNull(validateBean(spacedNet))
        assertEquals("tcp,udp", spacedNet.network)
        assertEquals("tls", spacedNet.obfsMode)
        assertNotNull(validateBean(snell("sctp", "", "default")))
        assertNotNull(validateBean(snell("tcp", "ws", "default")))
        assertNotNull(validateBean(snell("tcp", "", "raw")))
    }

    @Test
    fun validateBeanRequiredCredentials() {
        fun <T : AbstractBean> beanOf(bean: T, block: T.() -> Unit): T =
            bean.apply {
                serverAddress = "example.com"
                serverPort = 443
                block()
            }

        // VMess/VLESS uuid、Trojan/AnyTLS 密码、SS method+密码、
        // TUIC uuid、Snell psk 必填。
        assertNotNull(validateBean(beanOf(VMessBean()) {}))
        assertNull(validateBean(beanOf(VMessBean()) { uuid = "fake-uuid" }))
        assertNotNull(validateBean(beanOf(TrojanBean()) {}))
        assertNull(validateBean(beanOf(TrojanBean()) { password = "pw" }))
        assertNotNull(validateBean(beanOf(AnyTLSBean()) {}))
        assertNull(validateBean(beanOf(AnyTLSBean()) { password = "pw" }))
        assertNotNull(
            validateBean(beanOf(ShadowsocksBean()) { method = "" })
        )
        assertNotNull(
            validateBean(beanOf(ShadowsocksBean()) {
                method = "AES-256-GCM"
            })
        )
        val ss = beanOf(ShadowsocksBean()) {
            method = "AES-256-GCM"
            password = "pw"
        }
        assertNull(validateBean(ss))
        assertEquals("aes-256-gcm", ss.method)
        // method=none 密码可空。
        assertNull(
            validateBean(beanOf(ShadowsocksBean()) { method = "none" })
        )
        assertNotNull(validateBean(beanOf(TuicBean()) {}))
        // TUIC token 可空。
        assertNull(validateBean(beanOf(TuicBean()) { uuid = "fake-uuid" }))
        assertNotNull(validateBean(beanOf(SnellBean()) {}))
        assertNull(validateBean(beanOf(SnellBean()) { psk = "fake-psk" }))

        // 可空协议不误杀：SOCKS/HTTP/MASQUE 无认证、Hy2 无 auth。
        assertNull(validateBean(beanOf(SOCKSBean()) {}))
        assertNull(validateBean(beanOf(HttpBean()) {}))
        assertNull(validateBean(beanOf(MasqueBean()) {}))
        assertNull(
            validateBean(HysteriaBean().apply {
                serverAddress = "example.com"
                serverPorts = "443"
            })
        )
        // ShadowTLS v1 密码可空，v3 必填。
        assertNull(
            validateBean(beanOf(ShadowTLSBean()) { version = 1 })
        )
        assertNotNull(
            validateBean(beanOf(ShadowTLSBean()) { version = 3 })
        )
        // SSH 按认证方式判。
        assertNotNull(validateBean(beanOf(SSHBean()) {}))
        assertNull(
            validateBean(beanOf(SSHBean()) {
                authType = SSHBean.AUTH_TYPE_NONE
            })
        )
        assertNotNull(
            validateBean(beanOf(SSHBean()) {
                authType = SSHBean.AUTH_TYPE_PRIVATE_KEY
            })
        )
        assertNull(
            validateBean(beanOf(SSHBean()) {
                authType = SSHBean.AUTH_TYPE_PRIVATE_KEY
                privateKey = "fake-key"
            })
        )

        // validateBean 归一落库：WS/TLS/Chrome + host 规范化。
        val vless = beanOf(VMessBean()) {
            uuid = "fake-uuid"
            type = "WS"
            security = "TLS"
            utlsFingerprint = "Chrome"
            serverAddress = "EXAMPLE.com."
        }
        assertNull(validateBean(vless))
        assertEquals("ws", vless.type)
        assertEquals("tls", vless.security)
        assertEquals("chrome", vless.utlsFingerprint)
        assertEquals("example.com", vless.serverAddress)
        // 非法 host 点名拒绝。
        assertNotNull(
            validateBean(beanOf(SOCKSBean()) {
                serverAddress = "bad host!"
            })
        )

        // ConfigBean JSON 形同口径。
        fun config(json: String) = ConfigBean().apply {
            type = 1
            config = json
        }
        assertNotNull(
            validateBean(
                config(
                    """{"type":"vless","server":"example.com",""" +
                        """"server_port":443}"""
                )
            )
        )
        assertNull(
            validateBean(
                config(
                    """{"type":"vless","server":"example.com",""" +
                        """"server_port":443,"uuid":"fake-uuid"}"""
                )
            )
        )
        assertNull(
            validateBean(
                config(
                    """{"type":"shadowsocks","server":"example.com",""" +
                        """"server_port":8388,"method":"none"}"""
                )
            )
        )
        assertNull(
            validateBean(
                config(
                    """{"type":"socks","server":"example.com",""" +
                        """"server_port":1080}"""
                )
            )
        )
        val upper = config(
            """{"type":"VLESS","server":"EXAMPLE.com.",""" +
                """"server_port":443,"uuid":"fake-uuid"}"""
        )
        assertNull(validateBean(upper))
        assertTrue(upper.config.contains("\"type\":\"vless\""))
        assertTrue(upper.config.contains("\"server\":\"example.com\""))
    }
}
