package light.rift.fmt

import com.google.gson.Gson
import light.rift.core.SingBoxOptions
import light.rift.fmt.http.HttpBean
import light.rift.fmt.hysteria.hopPortsToSingboxList
import light.rift.fmt.shadowsocks.ShadowsocksBean
import light.rift.fmt.shadowsocks.buildSingBoxOutboundShadowsocksBean
import light.rift.fmt.snell.SnellBean
import light.rift.fmt.snell.buildSingBoxOutboundSnellBean
import light.rift.fmt.naive.NaiveBean
import light.rift.fmt.naive.buildSingBoxOutboundNaiveBean
import light.rift.fmt.sudoku.SudokuBean
import light.rift.fmt.sudoku.buildSingBoxOutboundSudokuBean
import light.rift.fmt.socks.SOCKSBean
import light.rift.fmt.socks.buildSingBoxOutboundSocksBean
import light.rift.fmt.ssh.SSHBean
import light.rift.fmt.ssh.buildSingBoxOutboundSSHBean
import light.rift.fmt.v2ray.VMessBean
import light.rift.fmt.v2ray.buildSingBoxOutboundStandardV2RayBean
import light.rift.fmt.v2ray.buildSingBoxOutboundStreamSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 配置生成关键段黄金断言。ConfigBuilder.buildConfig 本体绑
 * Room/DataStore/Android，JVM 里跑不了；这里测它实际调用的
 * 可测入口 buildSingBoxOutbound* / buildSingBoxOutboundStreamSettings，
 * 锁下发给 sing-box 的关键字段名与取值。
 *
 * 边界：hy2/tuic/anytls/masque 与带 TLS 的 v2ray 出站构建会读
 * DataStore（全局 insecure、协议全局默认值），初始化即碰 Room，
 * JVM 单测不可测——只测其中纯函数 hopPortsToSingboxList，
 * 其余靠真机/预览包。样本全部脱敏假数据。
 */
class OutboundConfigGoldenTest {

    private val uuid = "11111111-2222-3333-4444-555555555555"

    @Test
    fun shadowsocksOutboundFieldsAndJsonKeys() {
        val outbound = buildSingBoxOutboundShadowsocksBean(
            ShadowsocksBean().apply {
                serverAddress = "example.com"
                serverPort = 8388
                method = "aes-256-gcm"
                password = "fake-password"
                plugin = "obfs-local;obfs=http;obfs-host=example.com"
            }
        )
        assertEquals("shadowsocks", outbound.type)
        assertEquals("example.com", outbound.server)
        assertEquals(8388, outbound.server_port)
        assertEquals("aes-256-gcm", outbound.method)
        assertEquals("fake-password", outbound.password)
        assertEquals("obfs-local", outbound.plugin)
        assertEquals("obfs=http;obfs-host=example.com", outbound.plugin_opts)

        // 下发 JSON 的键名就是字段名（snake_case），锁一遍防改名。
        val json = Gson().toJson(outbound)
        assertTrue(json.contains("\"type\":\"shadowsocks\""))
        assertTrue(json.contains("\"server\":\"example.com\""))
        assertTrue(json.contains("\"server_port\":8388"))
        assertTrue(json.contains("\"method\":\"aes-256-gcm\""))

        // plugin=none 视为没插件，不下发空插件给核心。
        val none = buildSingBoxOutboundShadowsocksBean(
            ShadowsocksBean().apply {
                serverAddress = "example.com"
                serverPort = 8388
                method = "aes-256-gcm"
                password = "fake-password"
                plugin = "none;"
            }
        )
        assertNull(none.plugin)
        assertNull(none.plugin_opts)
    }

    @Test
    fun socksOutboundVersionNames() {
        val socks5 = buildSingBoxOutboundSocksBean(
            SOCKSBean().apply {
                serverAddress = "example.com"
                serverPort = 1080
                username = "fake-user"
                password = "fake-password"
            }
        )
        assertEquals("socks", socks5.type)
        assertEquals("example.com", socks5.server)
        assertEquals(1080, socks5.server_port)
        assertEquals("5", socks5.version)
        assertEquals("fake-user", socks5.username)
        assertEquals("fake-password", socks5.password)

        val socks4a = buildSingBoxOutboundSocksBean(
            SOCKSBean().apply {
                protocol = SOCKSBean.PROTOCOL_SOCKS4A
                serverAddress = "example.com"
                serverPort = 1080
            }
        )
        assertEquals("4a", socks4a.version)
    }

    @Test
    fun snellOutboundFields() {
        val v3 = buildSingBoxOutboundSnellBean(
            SnellBean().apply {
                serverAddress = "example.com"
                serverPort = 443
                psk = "fake-psk"
                version = 3
                obfsMode = "http"
                obfsHost = "example.com"
                network = "tcp"
                reuse = true
            }
        )
        assertEquals("snell", v3.type)
        assertEquals("example.com", v3.server)
        assertEquals(443, v3.server_port)
        assertEquals("fake-psk", v3.psk)
        assertEquals(3, v3.version)
        assertEquals("http", v3.obfs_mode)
        assertEquals("example.com", v3.obfs_host)
        assertEquals("tcp", v3.network)
        assertEquals(true, v3.reuse)

        // v4+ 的 tls obfs 不下发 obfs_mode/host（核心侧无此形态），
        // 锁住现有口径，改口径时这里先红。
        val v4tls = buildSingBoxOutboundSnellBean(
            SnellBean().apply {
                serverAddress = "example.com"
                serverPort = 443
                psk = "fake-psk"
                version = 4
                obfsMode = "tls"
                obfsHost = "example.com"
            }
        )
        assertEquals("", v4tls.obfs_mode)
        assertNull(v4tls.obfs_host)
    }

    @Test
    fun naiveOutboundFields() {
        val outbound = buildSingBoxOutboundNaiveBean(
            NaiveBean().apply {
                serverAddress = "example.com"
                serverPort = 443
                proto = "quic"
                username = "fake-user"
                password = "fake-password"
                sni = "example.com"
                extraHeaders = "X-Test: 1\nbad-line"
                insecureConcurrency = 2
                udpOverTcp = true
            }
        )
        assertEquals("naive", outbound.type)
        assertEquals("example.com", outbound.server)
        assertEquals(443, outbound.server_port)
        assertEquals("fake-user", outbound.username)
        assertEquals("fake-password", outbound.password)
        assertEquals(2, outbound.insecure_concurrency)
        assertEquals(mapOf("X-Test" to "1"), outbound.extra_headers)
        assertEquals(true, outbound.udp_over_tcp?.enabled)
        assertEquals(true, outbound.quic)
        assertEquals(true, outbound.tls?.enabled)
        assertEquals("example.com", outbound.tls?.server_name)
        assertNull(outbound.tls?.insecure)

        // https 缺省不写 quic/udp_over_tcp，TLS 仍恒开。
        val https = buildSingBoxOutboundNaiveBean(
            NaiveBean().apply {
                serverAddress = "example.com"
                serverPort = 443
            }
        )
        assertNull(https.quic)
        assertNull(https.udp_over_tcp)
        assertEquals(true, https.tls?.enabled)
    }

    @Test
    fun sudokuOutboundFields() {
        val outbound = buildSingBoxOutboundSudokuBean(
            SudokuBean().apply {
                serverAddress = "example.com"
                serverPort = 8443
                key = "fake-key"
                aeadMethod = "aes-128-gcm"
                tableType = "prefer_ascii"
                customTable = "xpxvvpvv"
                customTables = "xpxvvpvv\nvvxpxpvv"
                paddingMin = 5
                paddingMax = 15
                enablePureDownlink = false
                multiplex = "on"
                httpmaskMode = "ws"
                httpmaskTls = "false"
                httpmaskHost = "cdn.example.com"
                httpmaskPathRoot = "aabbcc"
            }
        )
        assertEquals("sudoku", outbound.type)
        assertEquals("example.com", outbound.server)
        assertEquals(8443, outbound.server_port)
        assertEquals("fake-key", outbound.key)
        assertEquals("aes-128-gcm", outbound.aead_method)
        assertEquals("prefer_ascii", outbound.table_type)
        assertEquals("xpxvvpvv", outbound.custom_table)
        assertEquals(
            listOf("xpxvvpvv", "vvxpxpvv"),
            outbound.custom_tables,
        )
        assertEquals(5, outbound.padding_min)
        assertEquals(15, outbound.padding_max)
        assertEquals(false, outbound.enable_pure_downlink)
        assertEquals("on", outbound.multiplex)
        assertEquals(false, outbound.httpmask?.disable)
        assertEquals("ws", outbound.httpmask?.mode)
        assertEquals(false, outbound.httpmask?.tls)
        assertEquals("cdn.example.com", outbound.httpmask?.host)
        assertEquals("aabbcc", outbound.httpmask?.path_root)

        // 默认值显式写（pure downlink 默认开、httpmask 默认
        // 启用 legacy），tls 三态未设不写、host/path_root
        // 空不写，custom 表空不写。
        val defaults = buildSingBoxOutboundSudokuBean(
            SudokuBean().apply {
                serverAddress = "example.com"
                serverPort = 443
                key = "fake-key"
            }
        )
        assertEquals("chacha20-poly1305", defaults.aead_method)
        assertEquals("prefer_entropy", defaults.table_type)
        assertNull(defaults.custom_table)
        assertNull(defaults.custom_tables)
        assertEquals(10, defaults.padding_min)
        assertEquals(30, defaults.padding_max)
        assertEquals(true, defaults.enable_pure_downlink)
        assertEquals("off", defaults.multiplex)
        assertEquals(false, defaults.httpmask?.disable)
        assertEquals("legacy", defaults.httpmask?.mode)
        assertNull(defaults.httpmask?.tls)
        assertNull(defaults.httpmask?.host)
        assertNull(defaults.httpmask?.path_root)
    }

    @Test
    fun sudokuV2OutboundFields() {
        val v2Key = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
        val v2ServerKey = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
        // v1 专属字段故意填非默认值：v2 出站一个不写。
        val outbound = buildSingBoxOutboundSudokuBean(
            SudokuBean().apply {
                serverAddress = "example.com"
                serverPort = 8443
                key = v2Key
                serverKey = v2ServerKey
                aeadMethod = "none"
                tableType = "prefer_entropy"
                customTable = "xpxvvpvv"
                customTables = "xpxvvpvv"
                paddingMin = 5
                paddingMax = 15
                paddingRate = 0.25
                enablePureDownlink = false
                multiplex = "on"
                udpMode = "force"
                conns = 4
                httpmaskDisable = false
                httpmaskMode = "ws"
                httpmaskTls = "true"
                httpmaskHost = "cdn.example.com"
                httpmaskPathRoot = "aabbcc"
            }
        )
        assertEquals("sudoku", outbound.type)
        assertEquals(v2Key, outbound.key)
        assertEquals(v2ServerKey, outbound.server_key)
        assertEquals("prefer_entropy", outbound.table_type)
        assertEquals(0.25, outbound.padding_rate!!, 0.0)
        assertEquals("force", outbound.udp_mode)
        assertEquals(4, outbound.conns)
        // httpmask 开时只写 tls/host。
        assertNull(outbound.httpmask?.disable)
        assertNull(outbound.httpmask?.mode)
        assertEquals(true, outbound.httpmask?.tls)
        assertEquals("cdn.example.com", outbound.httpmask?.host)
        assertNull(outbound.httpmask?.path_root)
        // 不写清单：v1 专属字段全 null，JSON 里也不出现。
        assertNull(outbound.aead_method)
        assertNull(outbound.custom_table)
        assertNull(outbound.custom_tables)
        assertNull(outbound.padding_min)
        assertNull(outbound.padding_max)
        assertNull(outbound.enable_pure_downlink)
        assertNull(outbound.multiplex)
        val json = Gson().toJson(outbound)
        assertTrue(json.contains("\"server_key\":\"$v2ServerKey\""))
        assertTrue(json.contains("\"padding_rate\":0.25"))
        assertTrue(json.contains("\"udp_mode\":\"force\""))
        assertTrue(json.contains("\"conns\":4"))
        for (absent in listOf(
            "aead_method", "custom_table", "custom_tables",
            "padding_min", "padding_max", "enable_pure_downlink",
            "multiplex", "path_root", "\"mode\"", "\"disable\"",
        )) {
            assertFalse(absent, json.contains(absent))
        }

        // v2 默认：udp/conns 显式写（含默认 on/2），rate=0
        // 不写，伪装关整个 httpmask 不写。
        val defaults = buildSingBoxOutboundSudokuBean(
            SudokuBean().apply {
                serverAddress = "example.com"
                serverPort = 443
                key = v2Key
                serverKey = v2ServerKey
                tableType = "prefer_ascii"
                httpmaskDisable = true
                httpmaskMode = ""
            }
        )
        assertEquals("prefer_ascii", defaults.table_type)
        assertNull(defaults.padding_rate)
        assertEquals("on", defaults.udp_mode)
        assertEquals(2, defaults.conns)
        assertNull(defaults.httpmask)
        val defaultsJson = Gson().toJson(defaults)
        assertTrue(defaultsJson.contains("\"udp_mode\":\"on\""))
        assertTrue(defaultsJson.contains("\"conns\":2"))
        assertFalse(defaultsJson.contains("padding_rate"))
        assertFalse(defaultsJson.contains("httpmask"))

        // v1 输出与 338 一致（rate=0 不写新字段）。不断言
        // 整串：Gson 反射字段序（子类在前、父类 type 在后）
        // 不是线格式的一部分，生产路径经 serializer 转 Map。
        val v1Defaults = buildSingBoxOutboundSudokuBean(
            SudokuBean().apply {
                serverAddress = "example.com"
                serverPort = 443
                key = "fake-key"
            }
        )
        val v1Json = Gson().toJson(v1Defaults)
        for (present in listOf(
            "\"type\":\"sudoku\"",
            "\"server\":\"example.com\"",
            "\"server_port\":443",
            "\"key\":\"fake-key\"",
            "\"aead_method\":\"chacha20-poly1305\"",
            "\"table_type\":\"prefer_entropy\"",
            "\"padding_min\":10",
            "\"padding_max\":30",
            "\"enable_pure_downlink\":true",
            "\"multiplex\":\"off\"",
            "\"httpmask\":{\"disable\":false,\"mode\":\"legacy\"}",
        )) {
            assertTrue(present, v1Json.contains(present))
        }
        for (absent in listOf(
            "server_key", "padding_rate", "udp_mode", "conns",
            "custom_table", "custom_tables",
        )) {
            assertFalse(absent, v1Json.contains(absent))
        }

        // v1 rate>0：只写 padding_rate，不写 min/max。
        val v1Rate = buildSingBoxOutboundSudokuBean(
            SudokuBean().apply {
                serverAddress = "example.com"
                serverPort = 443
                key = "fake-key"
                paddingRate = 0.5
            }
        )
        assertEquals(0.5, v1Rate.padding_rate!!, 0.0)
        assertNull(v1Rate.padding_min)
        assertNull(v1Rate.padding_max)
        assertNull(v1Rate.server_key)
        assertNull(v1Rate.udp_mode)
        assertNull(v1Rate.conns)
    }

    @Test
    fun vlessPlainOutboundFields() {
        // security=none 不进 TLS 构建（不读 DataStore），JVM 可测。
        val outbound = buildSingBoxOutboundStandardV2RayBean(
            VMessBean().apply {
                alterId = -1
                serverAddress = "example.com"
                serverPort = 443
                uuid = this@OutboundConfigGoldenTest.uuid
                encryption = "xtls-rprx-vision"
                type = "tcp"
                security = "none"
                packetEncoding = 2
            }
        ) as SingBoxOptions.Outbound_VLESSOptions
        assertEquals("vless", outbound.type)
        assertEquals("example.com", outbound.server)
        assertEquals(443, outbound.server_port)
        assertEquals(uuid, outbound.uuid)
        assertEquals("xtls-rprx-vision", outbound.flow)
        assertEquals("xudp", outbound.packet_encoding)
        assertNull(outbound.tls)
        assertNull(outbound.transport)
    }

    @Test
    fun vmessPlainOutboundFields() {
        val outbound = buildSingBoxOutboundStandardV2RayBean(
            VMessBean().apply {
                alterId = 0
                serverAddress = "example.com"
                serverPort = 443
                uuid = this@OutboundConfigGoldenTest.uuid
                encryption = ""
                type = "tcp"
                security = "none"
                packetEncoding = 1
            }
        ) as SingBoxOptions.Outbound_VMessOptions
        assertEquals("vmess", outbound.type)
        assertEquals(uuid, outbound.uuid)
        assertEquals(0, outbound.alter_id)
        // encryption 空下发 auto，不发空串给核心。
        assertEquals("auto", outbound.security)
        assertEquals("packetaddr", outbound.packet_encoding)
        assertNull(outbound.tls)
    }

    @Test
    fun httpPlainOutboundFields() {
        val outbound = buildSingBoxOutboundStandardV2RayBean(
            HttpBean().apply {
                serverAddress = "example.com"
                serverPort = 8080
                username = "fake-user"
                password = "fake-password"
                security = ""
            }
        ) as SingBoxOptions.Outbound_HTTPOptions
        assertEquals("http", outbound.type)
        assertEquals("example.com", outbound.server)
        assertEquals(8080, outbound.server_port)
        assertEquals("fake-user", outbound.username)
        assertEquals("fake-password", outbound.password)
        assertNull(outbound.tls)
    }

    @Test
    fun streamSettingsWsGrpcXhttp() {
        val ws = buildSingBoxOutboundStreamSettings(
            VMessBean().apply {
                alterId = -1
                type = "ws"
                host = "cdn.example.com"
                path = "/ws-path"
                wsMaxEarlyData = 2048
                earlyDataHeaderName = "Sec-WebSocket-Protocol"
            }
        ) as SingBoxOptions.V2RayTransportOptions_WebsocketOptions
        assertEquals("ws", ws.type)
        assertEquals("cdn.example.com", ws.headers?.get("Host"))
        assertEquals("/ws-path", ws.path)
        assertEquals(2048, ws.max_early_data)
        assertEquals("Sec-WebSocket-Protocol", ws.early_data_header_name)

        val grpc = buildSingBoxOutboundStreamSettings(
            VMessBean().apply {
                alterId = -1
                type = "grpc"
                path = "fake-service"
            }
        ) as SingBoxOptions.V2RayTransportOptions_GRPCOptions
        assertEquals("grpc", grpc.type)
        assertEquals("fake-service", grpc.service_name)

        val xhttp = buildSingBoxOutboundStreamSettings(
            VMessBean().apply {
                alterId = -1
                type = "xhttp"
                host = "example.com"
                path = "/xhttp"
                xhttpMode = "packet-up"
            }
        ) as SingBoxOptions.V2RayTransportOptions_XHTTPOptions
        assertEquals("xhttp", xhttp.type)
        assertEquals("packet-up", xhttp.mode)
        assertEquals("example.com", xhttp.host)
        assertEquals("/xhttp", xhttp.path)
        assertEquals(true, xhttp.no_grpc_header?.asBoolean)

        // H1：xhttp 只接 VLESS，VMess 带 xhttp 不下发 transport。
        assertNull(
            buildSingBoxOutboundStreamSettings(
                VMessBean().apply {
                    alterId = 0
                    type = "xhttp"
                    path = "/xhttp"
                }
            )
        )
        // tcp 无 transport 段。
        assertNull(
            buildSingBoxOutboundStreamSettings(
                VMessBean().apply { alterId = -1; type = "tcp" }
            )
        )
    }

    @Test
    fun hysteria2HopPortsListGolden() {
        // hy2 出站本体读 DataStore 不可测；server_ports 的纯转换锁这里。
        assertEquals(
            listOf("24000:32000"),
            hopPortsToSingboxList("24000-32000")
        )
        assertEquals(
            listOf("443", "8443:8445"),
            hopPortsToSingboxList("443, 8443-8445")
        )
        // 非数字段丢弃，不把脏输入发给核心。
        assertEquals(
            listOf("443"),
            hopPortsToSingboxList("443,abc,1-2-3")
        )
        assertEquals(emptyList<String>(), hopPortsToSingboxList(""))
    }

    @Test
    fun sshOutboundAuthBranches() {
        // SSH 无标准链接，只锁出站构建：密码认证 + 主机公钥拆分。
        val passwordAuth = buildSingBoxOutboundSSHBean(
            SSHBean().apply {
                serverAddress = "example.com"
                serverPort = 22
                username = "fake-user"
                authType = SSHBean.AUTH_TYPE_PASSWORD
                password = "fake-password"
                publicKey = "ssh-ed25519 FAKEKEY1, ssh-rsa FAKEKEY2"
            }
        )
        assertEquals("ssh", passwordAuth.type)
        assertEquals("example.com", passwordAuth.server)
        assertEquals(22, passwordAuth.server_port)
        assertEquals("fake-user", passwordAuth.user)
        assertEquals("fake-password", passwordAuth.password)
        assertEquals(
            listOf("ssh-ed25519 FAKEKEY1", "ssh-rsa FAKEKEY2"),
            passwordAuth.host_key
        )
        assertNull(passwordAuth.private_key)

        val keyAuth = buildSingBoxOutboundSSHBean(
            SSHBean().apply {
                serverAddress = "example.com"
                serverPort = 2222
                username = "fake-user"
                authType = SSHBean.AUTH_TYPE_PRIVATE_KEY
                privateKey = "FAKE-PRIVATE-KEY"
                privateKeyPassphrase = "fake-passphrase"
            }
        )
        assertEquals(2222, keyAuth.server_port)
        assertEquals("FAKE-PRIVATE-KEY", keyAuth.private_key)
        assertEquals("fake-passphrase", keyAuth.private_key_passphrase)
        assertNull(keyAuth.password)
        assertNull(keyAuth.host_key)

        // 无认证走 else 分支，password 字段照写（旧版口径）。
        val noAuth = buildSingBoxOutboundSSHBean(
            SSHBean().apply {
                serverAddress = "example.com"
                serverPort = 22
                username = "fake-user"
                authType = SSHBean.AUTH_TYPE_NONE
            }
        )
        assertEquals("", noAuth.password)
        assertNull(noAuth.private_key)
    }
}
