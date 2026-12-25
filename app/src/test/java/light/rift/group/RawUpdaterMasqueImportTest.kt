package light.rift.group

import light.rift.fmt.masque.MasqueBean
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 324：MASQUE 整份 sing-box JSON 配置导入。生成工具下发的是
 * log/dns/inbounds/endpoints/outbounds/route 整份配置，节点在
 * endpoints 的 masque-client 里；此前 endpoints 只认
 * wireguard，MASQUE 节点被 skipped 丢掉、导入不进来。
 * 样本为脱敏形（假服务器/假凭据），只保留字段形状。
 */
class RawUpdaterMasqueImportTest {

    @Test
    fun fullConfigEndpointsMasqueParsed() {
        val skipped = mutableListOf<String>()
        val beans = RawUpdater.parseJSON(
            JSONObject(
                """
                {"log":{"level":"info"},
                 "dns":{"servers":[{"type":"https","tag":"remote",
                        "server":"8.8.8.8","detour":"masque-out"}],
                        "final":"remote"},
                 "inbounds":[{"type":"tun","tag":"tun-in",
                        "address":["172.19.0.1/30"],"mtu":1280,
                        "auto_route":true,"strict_route":true}],
                 "endpoints":[
                  {"type":"masque-client","tag":"masque-out",
                   "server":"masque.example.com","server_port":34504,
                   "username":"user","password":"pass","version":3,
                   "tls":{"enabled":true,
                          "server_name":"masque.example.com"}}],
                 "outbounds":[{"type":"direct","tag":"direct"}],
                 "route":{"final":"masque-out",
                          "auto_detect_interface":true}}
                """.trimIndent()
            ),
            skipped,
        )
        assertEquals(1, beans.size)
        val bean = beans[0] as MasqueBean
        assertEquals("masque-out", bean.name)
        assertEquals("masque.example.com", bean.serverAddress)
        assertEquals(34504, bean.serverPort)
        assertEquals("user", bean.username)
        assertEquals("pass", bean.password)
        assertEquals(3, bean.version)
        assertEquals("masque.example.com", bean.serverName)
        // dns 段不导入明示；direct 非节点不污染 skipped。
        assertTrue(skipped.any { it.contains("dns (not imported)") })
        assertTrue(skipped.none { it.contains("masque-client") })
    }

    @Test
    fun masqueOutboundAndSingleObjectParsed() {
        val outboundSkipped = mutableListOf<String>()
        val outboundBeans = RawUpdater.parseJSON(
            JSONObject(
                """
                {"outbounds":[
                  {"type":"masque-client","tag":"m1",
                   "server":"m.example.com","server_port":443,
                   "username":"u","password":"p","path":"/masque",
                   "tls":{"server_name":"sni.example.com",
                          "insecure":true}}]}
                """.trimIndent()
            ),
            outboundSkipped,
        )
        assertEquals(1, outboundBeans.size)
        val outbound = outboundBeans[0] as MasqueBean
        // version 缺省默认 3，path/insecure/sni 落字段。
        assertEquals(3, outbound.version)
        assertEquals("/masque", outbound.path)
        assertEquals(true, outbound.allowInsecure)
        assertEquals("sni.example.com", outbound.serverName)

        val singleBeans = RawUpdater.parseJSON(
            JSONObject(
                """
                {"type":"masque-client","tag":"m2",
                 "server":"m.example.com","server_port":8443,
                 "version":0}
                """.trimIndent()
            ),
            mutableListOf(),
        )
        assertEquals(1, singleBeans.size)
        // version 0 = 核心默认，归一 3。
        assertEquals(3, (singleBeans[0] as MasqueBean).version)
    }

    @Test
    fun masqueInvalidVersionAndDroppedFieldsNoted() {
        val skipped = mutableListOf<String>()
        val beans = RawUpdater.parseJSON(
            JSONObject(
                """
                {"endpoints":[
                  {"type":"masque-client","tag":"bad",
                   "server":"m.example.com","server_port":443,
                   "version":9},
                  {"type":"masque-client","tag":"extra",
                   "server":"m.example.com","server_port":443,
                   "network":"udp",
                   "tls":{"enabled":false,"alpn":["h3"]}}]}
                """.trimIndent()
            ),
            skipped,
        )
        // 非法 version 整条跳过点名；存不下的字段明示丢弃，
        // tls 关按开导入明示，节点本身照常进来。
        assertEquals(1, beans.size)
        assertEquals("extra", beans[0].name)
        assertTrue(
            skipped.any { it.contains("bad") && it.contains("version") }
        )
        assertTrue(
            skipped.any { it.contains("extra") && it.contains("network") }
        )
        assertTrue(
            skipped.any { it.contains("extra") && it.contains("tls.alpn") }
        )
        assertTrue(
            skipped.any { it.contains("tls.enabled=false") }
        )
    }

    @Test
    fun masqueKnownFieldTypeErrorsSkipped() {
        // 审核 B M5：已知字段类型错误逐个点名跳过整条，
        // 不静默丢弃/截断（password 数字、tls.insecure
        // 字符串、tls 非对象、server_port 浮点等）。
        fun entry(extra: String) =
            """{"type":"masque-client","tag":"bad",""" +
                """"server":"m.example.com","server_port":443""" +
                (if (extra.isEmpty()) "" else ",$extra") + "}"
        for ((extra, field) in listOf(
            """"password":123456""" to "password",
            """"username":123""" to "username",
            """"path":123""" to "path",
            """"detour":123""" to "detour",
            """"tls":"enabled"""" to "tls",
            """"tls":{"insecure":"true"}""" to "tls.insecure",
            """"tls":{"enabled":"true"}""" to "tls.enabled",
            """"tls":{"server_name":123}""" to "tls.server_name",
        )) {
            val skipped = mutableListOf<String>()
            val beans = RawUpdater.parseJSON(
                JSONObject("""{"endpoints":[${entry(extra)}]}"""),
                skipped,
            )
            assertTrue(extra, beans.isEmpty())
            assertTrue(
                extra,
                skipped.any {
                    it.contains("bad") && it.contains(field) &&
                        it.contains("invalid type")
                },
            )
        }
        // server_port 浮点/字符串不截断不强转。
        for (port in listOf("443.5", "\"443\"")) {
            val skipped = mutableListOf<String>()
            val beans = RawUpdater.parseJSON(
                JSONObject(
                    """{"endpoints":[{"type":"masque-client",""" +
                        """"tag":"bad","server":"m.example.com",""" +
                        """"server_port":$port}]}"""
                ),
                skipped,
            )
            assertTrue(port, beans.isEmpty())
            assertTrue(
                port,
                skipped.any { it.contains("server_port") },
            )
        }
        // 类型正确照常导入（null 视同没写）。
        val okSkipped = mutableListOf<String>()
        val okBeans = RawUpdater.parseJSON(
            JSONObject(
                """{"endpoints":[${entry(
                    """"password":null,"tls":{"insecure":true}"""
                )}]}"""
            ),
            okSkipped,
        )
        assertEquals(1, okBeans.size)
        assertTrue((okBeans[0] as MasqueBean).allowInsecure)
    }
}
