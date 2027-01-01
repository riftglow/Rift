package light.rift.group

import light.rift.database.ProxyEntity
import light.rift.fmt.masque.MasqueBean
import light.rift.fmt.parseUniversal
import light.rift.fmt.masque.hasFieldsOutsideStandardLink
import light.rift.fmt.masque.toUri
import light.rift.ktx.validateBean
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
        // tls.alpn 自 369 起正式导入落 Bean，不再记丢弃。
        assertEquals(1, beans.size)
        assertEquals("extra", beans[0].name)
        assertEquals("h3", (beans[0] as MasqueBean).tlsAlpn)
        assertTrue(
            skipped.any { it.contains("bad") && it.contains("version") }
        )
        assertTrue(
            skipped.any { it.contains("extra") && it.contains("network") }
        )
        assertTrue(
            skipped.none { it.contains("tls.alpn") }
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

    @Test
    fun masqueCertificateFieldsImported() {
        // 368 Issue #1：证书认证型节点整份 JSON 导入，
        // protocol/headers/address/mtu 与 tls 证书三件套
        // 全部落 Bean，不再记 not imported。样本脱敏假数据。
        val skipped = mutableListOf<String>()
        val beans = RawUpdater.parseJSON(
            JSONObject(
                """
                {"endpoints":[
                  {"type":"masque-client","tag":"cert-node",
                   "server":"masque.example.com","server_port":443,
                   "protocol":"cf-connect-ip",
                   "path":"https://example.com/masque",
                   "headers":{"Host":"example.com",
                              "cf-connect-proto":"cf-connect-ip"},
                   "address":["172.16.0.2/32","2606:4700::2/128"],
                   "mtu":1280,"version":3,
                   "tls":{"enabled":true,
                          "server_name":"masque.example.com",
                          "client_certificate":
                            "-----BEGIN CERTIFICATE-----\nFAKECERT\n-----END CERTIFICATE-----",
                          "client_key":
                            ["-----BEGIN PRIVATE KEY-----",
                             "FAKEKEY",
                             "-----END PRIVATE KEY-----"],
                          "certificate_public_key_sha256":
                            "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8="}}]}
                """.trimIndent()
            ),
            skipped,
        )
        assertEquals(1, beans.size)
        val bean = beans[0] as MasqueBean
        assertEquals("cf-connect-ip", bean.protocol)
        assertTrue(bean.headers.contains("Host: example.com"))
        assertTrue(
            bean.headers.contains("cf-connect-proto: cf-connect-ip")
        )
        assertEquals(
            "172.16.0.2/32\n2606:4700::2/128", bean.address
        )
        assertEquals(1280, bean.mtu)
        assertTrue(bean.clientCertificate.contains("FAKECERT"))
        // 数组形 PEM 按行拼回。
        assertTrue(
            bean.clientKey.contains(
                "-----BEGIN PRIVATE KEY-----\nFAKEKEY"
            )
        )
        assertEquals(
            "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=",
            bean.certificatePublicKeySha256,
        )
        assertTrue(skipped.none { it.contains("not imported") })
        // 复制链接不带私钥/证书/headers。
        val uri = bean.toUri()
        assertTrue(!uri.contains("FAKEKEY"))
        assertTrue(!uri.contains("FAKECERT"))
        assertTrue(!uri.contains("cf-connect-proto"))
    }

    @Test
    fun masqueCertificateFieldTypeErrorsSkipped() {
        // 新字段类型错逐个点名跳过整条；证书私钥不成对、
        // 坏 CIDR、坏 pin、mtu 越界由 validateBean 点名。
        fun entry(extra: String) =
            """{"type":"masque-client","tag":"bad",""" +
                """"server":"m.example.com","server_port":443""" +
                (if (extra.isEmpty()) "" else ",$extra") + "}"
        for ((extra, field) in listOf(
            """"protocol":123""" to "protocol",
            """"mtu":"1280" """ .trim() to "mtu",
            """"address":123""" to "address",
            """"address":["172.16.0.2/32",123]""" to "address",
            """"headers":"Host: x" """ .trim() to "headers",
            """"headers":{"Host":123}""" to "headers.Host",
            """"tls":{"client_key":123}""" to "tls.client_key",
            """"tls":{"client_certificate":[123]}""" to
                "tls.client_certificate",
            """"tls":{"certificate_public_key_sha256":123}""" to
                "tls.certificate_public_key_sha256",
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
        for (extra in listOf(
            // 只有私钥没证书。
            """"tls":{"client_key":"FAKEKEY"}""",
            // 坏 CIDR。
            """"address":["999.0.0.2/32"]""",
            // 坏 pin。
            """"tls":{"certificate_public_key_sha256":"not-a-pin"}""",
            // mtu 越界。
            """"mtu":100""",
        )) {
            val skipped = mutableListOf<String>()
            val beans = RawUpdater.parseJSON(
                JSONObject("""{"endpoints":[${entry(extra)}]}"""),
                skipped,
            )
            assertTrue(extra, beans.isEmpty())
            assertTrue(extra, skipped.any { it.contains("invalid") })
        }
    }

    @Test
    fun masqueH2AndTlsFieldsImported() {
        // 369 Issue #1 第二轮：http2_connect_mode（H2 需
        // plain）、两个 disable 开关、tls.engine/alpn
        // 全部落 Bean，不再记 not imported。
        val skipped = mutableListOf<String>()
        val beans = RawUpdater.parseJSON(
            JSONObject(
                """
                {"endpoints":[
                  {"type":"masque-client","tag":"h2-node",
                   "server":"masque.example.com","server_port":443,
                   "version":2,
                   "http2_connect_mode":"plain",
                   "disable_version_fallback":true,
                   "disable_capsule_context_id":true,
                   "on_demand":false,
                   "tls":{"enabled":true,
                          "server_name":"masque.example.com",
                          "engine":"go",
                          "alpn":["h2","http/1.1"]}}]}
                """.trimIndent()
            ),
            skipped,
        )
        assertEquals(1, beans.size)
        val bean = beans[0] as MasqueBean
        assertEquals("plain", bean.http2ConnectMode)
        assertTrue(bean.disableVersionFallback)
        assertTrue(bean.disableCapsuleContextId)
        assertEquals("go", bean.tlsEngine)
        assertEquals("h2\nhttp/1.1", bean.tlsAlpn)
        assertTrue(skipped.none { it.contains("not imported") })
    }

    @Test
    fun masqueH2AndTlsFieldErrorsSkipped() {
        // 类型错逐个点名；enum 坏值与带空白的 alpn 由
        // validateBean 点名跳过整条。
        fun entry(extra: String) =
            """{"type":"masque-client","tag":"bad",""" +
                """"server":"m.example.com","server_port":443""" +
                (if (extra.isEmpty()) "" else ",$extra") + "}"
        for ((extra, field) in listOf(
            """"http2_connect_mode":123""" to
                "http2_connect_mode",
            """"disable_version_fallback":"true" """ .trim() to
                "disable_version_fallback",
            """"disable_capsule_context_id":1""" to
                "disable_capsule_context_id",
            """"on_demand":"true" """ .trim() to
                "on_demand",
            """"tls":{"engine":123}""" to "tls.engine",
            """"tls":{"alpn":123}""" to "tls.alpn",
            """"tls":{"alpn":["h2",123]}""" to "tls.alpn",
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
        for (extra in listOf(
            """"http2_connect_mode":"bogus"""",
            """"tls":{"engine":"bogus"}""",
            """"tls":{"alpn":["h2 http/1.1"]}""",
        )) {
            val skipped = mutableListOf<String>()
            val beans = RawUpdater.parseJSON(
                JSONObject("""{"endpoints":[${entry(extra)}]}"""),
                skipped,
            )
            assertTrue(extra, beans.isEmpty())
            assertTrue(extra, skipped.any { it.contains("invalid") })
        }
    }

    @Test
    fun masqueHeadersPollutionSkipped() {
        // headers key/value 含 CR/LF、空 key、key 非
        // token 字符：落进多行文本会改义/注入，整条
        // 点名跳过，不静默改义导入。
        fun entry(headers: String) =
            """{"type":"masque-client","tag":"bad",""" +
                """"server":"m.example.com","server_port":443,""" +
                """"headers":$headers}"""
        for (headers in listOf(
            """{"X-Test":"a\nInjected: b"}""",
            """{"X-Test":"a\rInjected: b"}""",
            """{"X-Test":["ok","a\nInjected: b"]}""",
            """{"":"value"}""",
            """{"Bad Key":"value"}""",
            """{"Bad:Key":"value"}""",
        )) {
            val skipped = mutableListOf<String>()
            val beans = RawUpdater.parseJSON(
                JSONObject("""{"endpoints":[${entry(headers)}]}"""),
                skipped,
            )
            assertTrue(headers, beans.isEmpty())
            assertTrue(
                headers,
                skipped.any {
                    it.contains("bad") && it.contains("headers") &&
                        it.contains("invalid")
                },
            )
            // 不回显注入内容。
            assertTrue(skipped.none { it.contains("Injected") })
        }
    }

    @Test
    fun masqueProtocolNormalizedAndWhitelisted() {
        // protocol 导入 trim/小写落库；白名单外点名跳过。
        val skipped = mutableListOf<String>()
        val beans = RawUpdater.parseJSON(
            JSONObject(
                """{"endpoints":[{"type":"masque-client",""" +
                    """"tag":"p1","server":"m.example.com",""" +
                    """"server_port":443,""" +
                    """"protocol":" CF-Connect-IP "}]}"""
            ),
            skipped,
        )
        assertEquals(1, beans.size)
        assertEquals("cf-connect-ip", (beans[0] as MasqueBean).protocol)

        val badSkipped = mutableListOf<String>()
        val badBeans = RawUpdater.parseJSON(
            JSONObject(
                """{"endpoints":[{"type":"masque-client",""" +
                    """"tag":"p2","server":"m.example.com",""" +
                    """"server_port":443,"protocol":"bogus"}]}"""
            ),
            badSkipped,
        )
        assertTrue(badBeans.isEmpty())
        assertTrue(
            badSkipped.any {
                it.contains("protocol") && it.contains("bogus")
            }
        )
    }

    @Test
    fun masqueMtuOverflowAndOnDemandNote() {
        // mtu Long 溢出（2^32+1280）不许 toInt 回绕成
        // 1280 蒙混导入；on_demand=false 明示一条。
        val overflowSkipped = mutableListOf<String>()
        val overflowBeans = RawUpdater.parseJSON(
            JSONObject(
                """{"endpoints":[{"type":"masque-client",""" +
                    """"tag":"bad","server":"m.example.com",""" +
                    """"server_port":443,"mtu":4294968576}]}"""
            ),
            overflowSkipped,
        )
        assertTrue(overflowBeans.isEmpty())
        assertTrue(overflowSkipped.any { it.contains("mtu") })

        val skipped = mutableListOf<String>()
        val beans = RawUpdater.parseJSON(
            JSONObject(
                """{"endpoints":[{"type":"masque-client",""" +
                    """"tag":"od","server":"m.example.com",""" +
                    """"server_port":443,"on_demand":false}]}"""
            ),
            skipped,
        )
        assertEquals(1, beans.size)
        assertTrue(
            skipped.any { it.contains("on_demand=false") }
        )
    }

    @Test
    fun masqueValidateBeanNewRules() {
        fun bean(block: MasqueBean.() -> Unit) = MasqueBean().apply {
            serverAddress = "m.example.com"
            serverPort = 443
            block()
        }
        // 纯账号型与合法证书型放行。
        assertNull(validateBean(bean { username = "u" }))
        assertNull(
            validateBean(
                bean {
                    headers = "Host: example.com\nX-Test: v"
                    clientCertificate =
                        "-----BEGIN CERTIFICATE-----\n" +
                            "FAKECERT\n" +
                            "-----END CERTIFICATE-----"
                    clientKey =
                        "-----BEGIN PRIVATE KEY-----\n" +
                            "FAKEKEY\n" +
                            "-----END PRIVATE KEY-----"
                    protocol = " Connect-IP "
                }
            )
        )
        // headers 坏行点名且不回显值。
        val badHeaders = validateBean(
            bean { headers = "Bad Key: fake-secret" }
        )
        assertTrue(badHeaders!!.contains("headers"))
        assertFalse(badHeaders.contains("fake-secret"))
        assertTrue(
            validateBean(bean { headers = "no-colon-line" })!!
                .contains("headers")
        )
        // 证书/私钥非 PEM 点名。
        assertTrue(
            validateBean(
                bean {
                    clientCertificate = "FAKECERT"
                    clientKey =
                        "-----BEGIN PRIVATE KEY-----\n" +
                            "FAKEKEY\n" +
                            "-----END PRIVATE KEY-----"
                }
            )!!.contains("client certificate")
        )
        assertTrue(
            validateBean(
                bean {
                    clientCertificate =
                        "-----BEGIN CERTIFICATE-----\n" +
                            "FAKECERT\n" +
                            "-----END CERTIFICATE-----"
                    clientKey = "FAKEKEY"
                }
            )!!.contains("client key")
        )
        // pin Base64 形钉死 43 字符 + 尾 '='。
        assertTrue(
            validateBean(
                bean {
                    certificatePublicKeySha256 =
                        "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
                }
            )!!.contains("pin")
        )
        assertNull(
            validateBean(
                bean {
                    certificatePublicKeySha256 =
                        "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8="
                }
            )
        )
        // alpn 逗号形拒绝；tls.engine apple/windows
        // 安卓不支持点名拒，go 放行。
        assertTrue(
            validateBean(bean { tlsAlpn = "h2,http/1.1" })!!
                .contains("alpn")
        )
        for (engine in listOf("apple", "windows")) {
            assertTrue(
                engine,
                validateBean(bean { tlsEngine = engine })!!
                    .contains("tls engine"),
            )
        }
        assertNull(validateBean(bean { tlsEngine = "go" }))
    }

    @Test
    fun masqueStandardLinkFields() {
        // 纯账号密码型走标准链接；带任一链接外字段
        // 走 SN Link（hasFieldsOutsideStandardLink）。
        val plain = MasqueBean().apply {
            serverAddress = "m.example.com"
            serverPort = 443
            username = "u"
            password = "p"
            path = "/masque"
            version = 2
            serverName = "sni.example.com"
            allowInsecure = true
        }
        assertFalse(plain.hasFieldsOutsideStandardLink())
        // toStdLink 路径本身（单节点复制/整组导出直调
        // 它、不查 haveStandardLink）：纯账号型标准
        // 链接，haveStandardLink 与之一致。
        val plainEntity = ProxyEntity(
            type = ProxyEntity.TYPE_MASQUE, masqueBean = plain,
        )
        assertTrue(plainEntity.haveStandardLink())
        assertTrue(
            plainEntity.toStdLink().startsWith("masque://")
        )
        // mtu 是标量、标准链接带 mtu 参数：只带 mtu
        // 仍走标准链接且导出带上，不回退 SN Link。
        val mtuOnly = MasqueBean().apply {
            serverAddress = "m.example.com"
            serverPort = 443
            username = "u"
            mtu = 1280
        }
        assertFalse(mtuOnly.hasFieldsOutsideStandardLink())
        assertTrue(mtuOnly.toUri().contains("mtu=1280"))
        val variants: List<MasqueBean.() -> Unit> = listOf(
            { protocol = "cf-connect-ip" },
            { headers = "Host: example.com" },
            { address = "172.16.0.2/32" },
            { clientCertificate = "cert" },
            { clientKey = "key" },
            { certificatePublicKeySha256 = "pin" },
            { http2ConnectMode = "plain" },
            { disableVersionFallback = true },
            { disableCapsuleContextId = true },
            { tlsEngine = "go" },
            { tlsAlpn = "h3" },
        )
        for (mutate in variants) {
            val bean = MasqueBean().apply {
                serverAddress = "m.example.com"
                serverPort = 443
                username = "u"
                mutate()
            }
            assertTrue(bean.hasFieldsOutsideStandardLink())
            // 带链接外字段 toStdLink 直接回退 SN Link
            // 整 Bean，不走会丢字段的标准链接；
            // haveStandardLink 同口径为 false。
            val entity = ProxyEntity(
                type = ProxyEntity.TYPE_MASQUE, masqueBean = bean,
            )
            assertFalse(entity.haveStandardLink())
            assertTrue(entity.toStdLink().startsWith("sn://"))
        }
        // SN Link 整 Bean 往返不丢链接外字段。
        val withHeaders = MasqueBean().apply {
            serverAddress = "m.example.com"
            serverPort = 443
            username = "u"
            headers = "Host: example.com"
            address = "172.16.0.2/32"
        }
        val link = ProxyEntity(
            type = ProxyEntity.TYPE_MASQUE,
            masqueBean = withHeaders,
        ).toStdLink()
        val restored = parseUniversal(link) as MasqueBean
        assertEquals("Host: example.com", restored.headers)
        assertEquals("172.16.0.2/32", restored.address)
    }

    @Test
    fun masqueOnDemandNoteOnlyAfterValidatePasses() {
        // on_demand=false 明示等 validate 通过后才写：
        // 校验没过的节点整条跳过，不留「已按
        // on_demand=true 导入」假明示。
        val skipped = mutableListOf<String>()
        val beans = RawUpdater.parseJSON(
            JSONObject(
                """{"endpoints":[{"type":"masque-client",""" +
                    """"tag":"bad","server":"m.example.com",""" +
                    """"server_port":443,"on_demand":false,""" +
                    """"protocol":"bogus"}]}"""
            ),
            skipped,
        )
        assertTrue(beans.isEmpty())
        assertTrue(skipped.any { it.contains("protocol") })
        assertTrue(
            skipped.none { it.contains("on_demand=false") }
        )
    }

    @Test
    fun masqueHeadersValueDelRejected() {
        // headers 值含 DEL（0x7f）：validateBean 与
        // JSON 导入两处都点名拒绝，不进库不发核心。
        val bean = MasqueBean().apply {
            serverAddress = "m.example.com"
            serverPort = 443
            headers = "X-Test: a\u007fb"
        }
        assertTrue(
            validateBean(bean)!!.contains("masque headers")
        )
        val skipped = mutableListOf<String>()
        val beans = RawUpdater.parseJSON(
            JSONObject(
                """{"endpoints":[{"type":"masque-client",""" +
                    """"tag":"del","server":"m.example.com",""" +
                    """"server_port":443,"headers":""" +
                    """{"X-Test":"a\u007fb"}}]}"""
            ),
            skipped,
        )
        assertTrue(beans.isEmpty())
        assertTrue(
            skipped.any { it.contains("invalid header") }
        )
    }
}
