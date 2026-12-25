package light.rift.group

import light.rift.core.proxy.config.ConfigBean
import light.rift.core.proxy.shadowtls.ShadowTLSBean
import light.rift.database.preferNonManualByName
import light.rift.fmt.naive.NaiveBean
import light.rift.fmt.naive.parseClashNaive
import light.rift.fmt.shadowsocks.ShadowsocksBean
import light.rift.fmt.uniqueShadowTlsLayerTag
import light.rift.ktx.validateBean
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 327 后审核中高危修复的纯逻辑样本：ShadowTLS 过渡断边
 * 判定、兄弟链引用迁移、手动同名优先、Clash Naive 字段、
 * JSON naive TLS 拒绝字段、层 tag 防撞、MASQUE version。
 */
class AuditFix327Test {

    private fun mergedSs() = ShadowsocksBean().apply {
        shadowTlsEnabled = true
        shadowTlsHost = "www.example.com"
        shadowTlsPassword = "fake-pass"
        shadowTlsVersion = 3
    }

    private fun sibling() = ShadowTLSBean().apply {
        sni = "www.example.com"
        password = "fake-pass"
        version = 3
    }

    @Test
    fun shadowTlsLayerMatchesOnlyWhenAllFieldsEqual() {
        assertTrue(shadowTlsLayerMatches(sibling(), mergedSs()))
        // host 大小写不敏感。
        assertTrue(
            shadowTlsLayerMatches(
                sibling().apply { sni = "WWW.Example.COM" },
                mergedSs(),
            )
        )
        // 任一不同都是手设的另一层，不许断边/清理。
        assertFalse(
            shadowTlsLayerMatches(
                sibling().apply { sni = "other.example.com" },
                mergedSs(),
            )
        )
        assertFalse(
            shadowTlsLayerMatches(
                sibling().apply { password = "different" },
                mergedSs(),
            )
        )
        assertFalse(
            shadowTlsLayerMatches(
                sibling().apply { version = 2 },
                mergedSs(),
            )
        )
        assertFalse(
            shadowTlsLayerMatches(
                sibling().apply { sni = "" },
                mergedSs(),
            )
        )
    }

    @Test
    fun migrateChainIdsReplacesOrDropsSibling() {
        // 链里只有兄弟：原位换成合成 SS。
        assertEquals(
            listOf(1L, 9L, 2L),
            migrateChainIds(listOf(1L, 5L, 2L), 5L, 9L),
        )
        // 链里已有合成 SS：只删兄弟位，不让 SS 出现两次。
        assertEquals(
            listOf(9L),
            migrateChainIds(listOf(7L, 9L), 7L, 9L),
        )
        assertEquals(
            listOf(9L),
            migrateChainIds(listOf(9L, 7L), 7L, 9L),
        )
        // 不含兄弟原样返回。
        assertEquals(
            listOf(1L, 2L),
            migrateChainIds(listOf(1L, 2L), 5L, 9L),
        )
    }

    @Test
    fun manualSameNameDoesNotOverwriteSubscription() {
        data class Item(val id: Long, val name: String?)
        val items = listOf(
            Item(1L, "node"),
            Item(2L, "node"), // 手动同名，排在后面
            Item(3L, "manual-only"),
            Item(4L, null),
        )
        val byName = preferNonManualByName(
            items, manualIds = setOf(2L, 3L),
            idOf = { it.id }, nameOf = { it.name },
        )
        // 同名订阅优先，手动只兜底独有名字，坏名字跳过。
        assertEquals(1L, byName["node"]?.id)
        assertEquals(3L, byName["manual-only"]?.id)
        assertEquals(2, byName.size)
    }

    @Test
    fun clashNaiveReadsMihomoFields() {
        val bean = parseClashNaive(
            mapOf(
                "name" to "n1",
                "server" to "naive.example.com",
                "port" to 443,
                "username" to "u",
                "password" to "p",
                "protocol" to "quic",
                "sni" to "sni.example.com",
                "insecure-concurrency" to 2,
                "ca" to "-----BEGIN CERTIFICATE-----\nfake\n" +
                    "-----END CERTIFICATE-----",
                "extra-headers" to "X-One: 1\r\nX-Two: 2",
                // mihomo udp 对 naive 不生效，不映射 UoT。
                "udp" to true,
            )
        )
        assertEquals("quic", bean.proto)
        assertEquals(2, bean.insecureConcurrency)
        assertTrue(bean.certificates.contains("BEGIN CERTIFICATE"))
        assertEquals("X-One: 1\nX-Two: 2", bean.extraHeaders)
        assertFalse(bean.udpOverTcp)
        // quic 不可 TCP 测速。
        assertFalse(bean.canTCPing())
    }

    @Test
    fun clashNaiveHeadersMapAndExplicitUdpOverTcp() {
        val bean = parseClashNaive(
            mapOf(
                "name" to "n2",
                "server" to "naive.example.com",
                "port" to "8443",
                "extra-headers" to mapOf(
                    "X-One" to "1",
                    "X-Multi" to listOf("a", "b"),
                ),
                "udp" to false,
                "udp-over-tcp" to true,
            )
        )
        assertEquals("https", bean.proto)
        assertEquals(8443, bean.serverPort)
        assertEquals("X-One: 1\nX-Multi: a, b", bean.extraHeaders)
        assertTrue(bean.udpOverTcp)
        assertTrue(bean.canTCPing())
        assertTrue(NaiveBean().apply { proto = "https" }.canTCPing())
        assertFalse(
            NaiveBean().apply { proto = " QUIC " }.canTCPing()
        )
    }

    @Test
    fun clashNaiveInvalidValuesLeftForValidation() {
        val bean = parseClashNaive(
            mapOf(
                "name" to "n3",
                "server" to "naive.example.com",
                "protocol" to "http",
                "insecure-concurrency" to -1,
            )
        )
        // 不静默改写，validateBean 点名跳过。
        assertNotNull(validateBean(bean))
    }

    @Test
    fun clashNaiveStringIllegalAndNonStringFields() {
        // 字符串形非法 insecure-concurrency 点名跳过，
        // 不静默当 0 导入；合法字符串整数原样。
        for (bad in listOf("abc", "2.5", "-1")) {
            val bean = parseClashNaive(
                mapOf(
                    "name" to "n",
                    "server" to "naive.example.com",
                    "insecure-concurrency" to bad,
                )
            )
            assertNotNull(bad, validateBean(bean))
        }
        assertEquals(
            3,
            parseClashNaive(
                mapOf(
                    "name" to "n",
                    "server" to "naive.example.com",
                    "insecure-concurrency" to "3",
                )
            ).insecureConcurrency,
        )
        // 非字符串 name/server/protocol 不转垃圾串：
        // server 置空、protocol 置空，validateBean 点名。
        val garbage = parseClashNaive(
            mapOf(
                "name" to mapOf("x" to 1),
                "server" to listOf("naive.example.com"),
                "protocol" to true,
                "password" to 123456,
            )
        )
        assertEquals("", garbage.name)
        assertEquals("invalid host", garbage.serverAddress)
        assertEquals("invalid", garbage.proto)
        assertNotNull(validateBean(garbage))
        // YAML 未加引号的数字密码是合法标量，保留。
        assertEquals("123456", garbage.password)
    }

    @Test
    fun jsonNaiveRejectedTlsFieldsSkippedAtImport() {
        fun config(tls: String) = ConfigBean().apply {
            type = 1
            config = """{"type":"naive","tag":"n",""" +
                """"server":"naive.example.com","server_port":443,""" +
                """"tls":$tls}"""
        }
        // 核心拒绝的四字段逐个点名。
        for (tls in listOf(
            """{"enabled":true,"insecure":true}""",
            """{"enabled":true,"disable_sni":true}""",
            """{"enabled":true,"alpn":["h2"]}""",
            """{"enabled":true,"utls":{"enabled":false}}""",
        )) {
            val reason = validateBean(config(tls))
            assertNotNull(tls, reason)
            assertTrue(reason!!.contains("naive tls."))
        }
        // false/空值核心接受，照常导入。
        assertNull(
            validateBean(
                config(
                    """{"enabled":true,"insecure":false,""" +
                        """"disable_sni":false,"alpn":[],""" +
                        """"server_name":"naive.example.com"}"""
                )
            )
        )
    }

    @Test
    fun shadowTlsLayerTagAvoidsSelectorNames() {
        // 无撞名用默认形。
        assertEquals(
            "X-shadowtls",
            uniqueShadowTlsLayerTag("X", setOf("X"), listOf("X")),
        )
        // 真有节点叫 X-shadowtls（已登记）时层 tag 让位。
        assertEquals(
            "X-shadowtls-2",
            uniqueShadowTlsLayerTag(
                "X", setOf("X"), listOf("X", "X-shadowtls")
            ),
        )
        // 本链 usedTags 与 selectorNames 同时避。
        assertEquals(
            "X-shadowtls-3",
            uniqueShadowTlsLayerTag(
                "X",
                setOf("X", "X-shadowtls"),
                listOf("X-shadowtls-2"),
            ),
        )
    }

    @Test
    fun masqueVersionFloatNotTruncated() {
        assertEquals(3, parseMasqueVersion(null))
        assertEquals(3, parseMasqueVersion(0))
        assertEquals(2, parseMasqueVersion(2))
        assertEquals(3, parseMasqueVersion(3.0))
        assertEquals(1, parseMasqueVersion("1"))
        // 浮点不截断成合法版本。
        assertNull(parseMasqueVersion(2.5))
        assertNull(parseMasqueVersion(3.9))
        assertNull(parseMasqueVersion("2.0"))
        assertNull(parseMasqueVersion(9))
        assertNull(parseMasqueVersion(true))
        // JSON 导入路径同样点名跳过，不截断成 version 2。
        val skipped = mutableListOf<String>()
        val beans = RawUpdater.parseJSON(
            JSONObject(
                """{"endpoints":[{"type":"masque-client",""" +
                    """"tag":"m","server":"m.example.com",""" +
                    """"server_port":443,"version":2.5}]}"""
            ),
            skipped,
        )
        assertTrue(beans.isEmpty())
        assertTrue(skipped.any { it.contains("version") })
    }

    @Test
    fun clashNaiveDroppedFieldsNoted() {
        // 审核 B M4：ech-opts/idle-timeout/tunnel-timeout
        // 核心 naive 无对应字段，非空明示丢弃，节点照常导入。
        val skipped = mutableListOf<String>()
        val bean = parseClashNaive(
            mapOf(
                "name" to "n-ech",
                "server" to "naive.example.com",
                "port" to 443,
                "ech-opts" to mapOf("enable" to true),
                "idle-timeout" to 30,
                "tunnel-timeout" to "60s",
            ),
            skipped,
        )
        assertNull(validateBean(bean))
        assertTrue(
            skipped.any {
                it.contains("n-ech") && it.contains("ech-opts") &&
                    it.contains("idle-timeout") &&
                    it.contains("tunnel-timeout") &&
                    it.contains("not imported")
            }
        )
        // 空值视同没写，不记账。
        val emptySkipped = mutableListOf<String>()
        parseClashNaive(
            mapOf(
                "name" to "n-plain",
                "server" to "naive.example.com",
                "ech-opts" to emptyMap<String, Any?>(),
                "idle-timeout" to "",
                "tunnel-timeout" to null,
            ),
            emptySkipped,
        )
        assertTrue(emptySkipped.isEmpty())
    }

    @Test
    fun naiveBeanHeadersCertSniValidation() {
        fun naive(extra: NaiveBean.() -> Unit) = NaiveBean().apply {
            serverAddress = "naive.example.com"
            serverPort = 443
            extra()
        }
        // extraHeaders 每行形：无冒号/头名非法点名；
        // 重复头名是合法多值头，不拒绝（构建取舍保持）。
        for (bad in listOf(
            "X-No-Colon",
            "Bad Key: value",
            ": value",
        )) {
            val reason = validateBean(
                naive { extraHeaders = bad }
            )
            assertNotNull(bad, reason)
            assertTrue(bad, reason!!.contains("extra-headers"))
        }
        assertNull(
            validateBean(
                naive {
                    extraHeaders = "X-One: 1\n\nAuthorization: Bearer x"
                }
            )
        )
        assertNull(
            validateBean(
                naive { extraHeaders = "X-One: 1\nx-one: 2" }
            )
        )
        // certificates PEM 头尾：截断/体内垃圾点名，完整过。
        val pem = "-----BEGIN CERTIFICATE-----\n" +
            "Zm9vYmFy\n-----END CERTIFICATE-----"
        assertNull(validateBean(naive { certificates = pem }))
        assertNull(
            validateBean(naive { certificates = "$pem\n$pem" })
        )
        for (bad in listOf(
            "not a pem",
            "-----BEGIN CERTIFICATE-----\nZm9v",
            "-----BEGIN CERTIFICATE-----\n!!!\n" +
                "-----END CERTIFICATE-----",
            "-----END CERTIFICATE-----",
        )) {
            val reason = validateBean(
                naive { certificates = bad }
            )
            assertNotNull(bad, reason)
            assertTrue(bad, reason!!.contains("certificates"))
        }
        // sni host 归一落库；带端口/空格非法点名。
        val normalized = naive { sni = "SNI.Example.COM." }
        assertNull(validateBean(normalized))
        assertEquals("sni.example.com", normalized.sni)
        for (bad in listOf("sni.example.com:443", "bad host")) {
            val reason = validateBean(naive { sni = bad })
            assertNotNull(bad, reason)
            assertTrue(bad, reason!!.contains("sni"))
        }
    }

    @Test
    fun configBeanNaiveTypeValidation() {
        fun config(extra: String) = ConfigBean().apply {
            type = 1
            config = """{"type":"naive","tag":"n",""" +
                """"server":"naive.example.com","server_port":443""" +
                (if (extra.isEmpty()) "" else ",$extra") + "}"
        }
        assertNull(validateBean(config("")))
        assertNull(
            validateBean(
                config(
                    """"quic":true,"insecure_concurrency":2,""" +
                        """"udp_over_tcp":{"enabled":true},""" +
                        """"tls":{"enabled":true,""" +
                        """"server_name":"sni.example.com"}"""
                )
            )
        )
        // 数字须整数、布尔须布尔、tls 须对象、凭据须字符串。
        for ((extra, field) in listOf(
            """"password":123456""" to "password",
            """"insecure_concurrency":1.5""" to
                "insecure_concurrency",
            """"insecure_concurrency":-1""" to
                "insecure_concurrency",
            """"quic":"true"""" to "quic",
            """"udp_over_tcp":"true"""" to "udp_over_tcp",
            """"tls":"enabled"""" to "tls",
            """"tls":{"enabled":"true"}""" to "tls.enabled",
            """"tls":{"insecure":"false"}""" to "tls.insecure",
            """"tls":{"server_name":123}""" to "tls.server_name",
            """"tls":{"alpn":[123]}""" to "tls.alpn",
            """"tls":{"certificate":[123]}""" to "tls.certificate",
            """"tls":{"certificate":123}""" to "tls.certificate",
        )) {
            val reason = validateBean(config(extra))
            assertNotNull(extra, reason)
            assertTrue(extra, reason!!.contains(field))
        }
        // tls.certificate 是 Listable：字符串与字符串
        // 数组都认（同 alpn）。
        for (extra in listOf(
            """"tls":{"certificate":"fake-pem"}""",
            """"tls":{"certificate":["fake-pem-1","fake-pem-2"]}""",
        )) {
            assertNull(extra, validateBean(config(extra)))
        }
        // server_port 浮点不截断。
        val floatPort = ConfigBean().apply {
            type = 1
            config = """{"type":"naive",""" +
                """"server":"naive.example.com","server_port":443.5}"""
        }
        assertTrue(
            validateBean(floatPort)!!.contains("server_port")
        )
    }
}
