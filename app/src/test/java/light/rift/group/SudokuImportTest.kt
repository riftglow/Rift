package light.rift.group

import light.rift.core.proxy.config.ConfigBean
import light.rift.fmt.sudoku.SudokuBean
import light.rift.fmt.sudoku.parseClashSudoku
import light.rift.fmt.sudoku.parseSingBoxSudoku
import light.rift.fmt.sudoku.parseSudoku
import light.rift.ktx.validateBean
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Sudoku v1+v2（337/339）Clash / sing-box JSON 导入样本：
 * mihomo 字段、旧式 http-mask 平铺字段、字符串形数值，
 * 非法值点名跳过（333 Naive 口径）；有 server-key 即 v2，
 * 跨版本字段（v2 带非默认 v1 字段、v1 带非默认 udp/conns）
 * 导入期点名。样本全部脱敏假数据，v2 key/server-key 是
 * 43 字符 base64url 假值（32 字节）。
 */
class SudokuImportTest {

    private val v2Key = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
    private val v2ServerKey = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"

    @Test
    fun clashSudokuReadsMihomoFields() {
        val bean = parseClashSudoku(
            mapOf(
                "name" to "s1",
                "server" to "sudoku.example.com",
                "port" to 8443,
                "key" to "fake-key",
                "aead-method" to "aes-128-gcm",
                "table-type" to "prefer_ascii",
                "custom-table" to "xpxvvpvv",
                "custom-tables" to listOf("xpxvvpvv", "vvxpxpvv"),
                "padding-min" to 5,
                "padding-max" to 15,
                "enable-pure-downlink" to false,
                "multiplex" to "auto",
                "httpmask" to mapOf(
                    "disable" to false,
                    "mode" to "ws",
                    "tls" to true,
                    "host" to "cdn.example.com",
                    "path-root" to "aabbcc",
                ),
            )
        )
        assertEquals("fake-key", bean.key)
        assertEquals("aes-128-gcm", bean.aeadMethod)
        assertEquals("prefer_ascii", bean.tableType)
        assertEquals("xpxvvpvv\nvvxpxpvv", bean.customTables)
        assertEquals(5, bean.paddingMin)
        assertEquals(15, bean.paddingMax)
        assertFalse(bean.enablePureDownlink)
        assertEquals("auto", bean.multiplex)
        assertFalse(bean.httpmaskDisable)
        assertEquals("ws", bean.httpmaskMode)
        assertEquals("true", bean.httpmaskTls)
        assertEquals("cdn.example.com", bean.httpmaskHost)
        assertEquals("aabbcc", bean.httpmaskPathRoot)
        assertFalse(bean.isV2)
        // v1 + mask 启用 + tls=true 核心明确拒绝，导入/保存期
        // 点名（字段照常解析，校验才拦）。
        assertNotNull(validateBean(bean))

        // 旧式平铺 http-mask 字段 + 字符串形数值/布尔。
        val legacy = parseClashSudoku(
            mapOf(
                "name" to "s2",
                "server" to "sudoku.example.com",
                "port" to "443",
                "key" to 123456,
                "padding-min" to "40",
                "enable-pure-downlink" to "false",
                "http-mask" to true,
                "http-mask-mode" to "stream",
                "http-mask-tls" to false,
                "http-mask-host" to "cdn.example.com",
                "path-root" to "aabbcc",
            )
        )
        assertEquals(443, legacy.serverPort)
        assertEquals("123456", legacy.key)
        // 只写 padding-min=40：max 按 mihomo 语义补到 40，
        // 不因默认 max=30 被判 max<min。
        assertEquals(40, legacy.paddingMin)
        assertEquals(40, legacy.paddingMax)
        assertFalse(legacy.enablePureDownlink)
        assertFalse(legacy.httpmaskDisable)
        assertEquals("stream", legacy.httpmaskMode)
        assertEquals("false", legacy.httpmaskTls)
        assertNull(validateBean(legacy))

        // http-mask: false = 禁用伪装。
        val disabled = parseClashSudoku(
            mapOf(
                "name" to "s3",
                "server" to "sudoku.example.com",
                "port" to 443,
                "key" to "fake-key",
                "http-mask" to false,
            )
        )
        assertTrue(disabled.httpmaskDisable)
        assertNull(validateBean(disabled))
    }

    @Test
    fun clashSudokuInvalidNamedAtValidation() {
        fun base(extra: Map<String, Any?>) = parseClashSudoku(
            mapOf(
                "name" to "s",
                "server" to "sudoku.example.com",
                "port" to 443,
                "key" to "fake-key",
            ) + extra
        )
        // 非法枚举/数值/布尔/custom_table 逐个点名跳过。
        for (extra in listOf(
            mapOf("aead-method" to "rc4"),
            mapOf("table-type" to "prefer_utf8"),
            mapOf("multiplex" to "sometimes"),
            mapOf("padding-min" to "abc"),
            mapOf("padding-min" to 50, "padding-max" to 40),
            mapOf("padding-max" to 101),
            mapOf("enable-pure-downlink" to "yes"),
            mapOf("custom-table" to "xxxxxxxx"),
            mapOf("custom-tables" to listOf("xpxvvpvv", "bad")),
            mapOf(
                "httpmask" to mapOf("mode" to "carrier-pigeon"),
            ),
            mapOf("key" to ""),
        )) {
            assertNotNull(extra.toString(), validateBean(base(extra)))
        }
        // v1 httpmask tls=true + mask 启用点名拒绝（核心会让整份
        // 配置起不来）；mask 关时 tls 不下发，存量值放行。
        assertNotNull(
            validateBean(
                base(
                    mapOf(
                        "httpmask" to mapOf(
                            "disable" to false, "tls" to true,
                        )
                    )
                )
            )
        )
        assertNull(
            validateBean(
                base(
                    mapOf(
                        "httpmask" to mapOf(
                            "disable" to true, "tls" to true,
                        )
                    )
                )
            )
        )
        // 非字符串 server 不转垃圾串，点名。
        val garbage = parseClashSudoku(
            mapOf(
                "name" to "s",
                "server" to listOf("sudoku.example.com"),
                "port" to 443,
                "key" to "fake-key",
            )
        )
        assertEquals("invalid host", garbage.serverAddress)
        assertNotNull(validateBean(garbage))
    }

    @Test
    fun clashSudokuV2DefaultsAndFullFields() {
        fun v2Base(extra: Map<String, Any?> = emptyMap()) =
            parseClashSudoku(
                mapOf(
                    "name" to "s",
                    "server" to "sudoku.example.com",
                    "port" to 443,
                    "key" to v2Key,
                    "server-key" to v2ServerKey,
                ) + extra
            )

        // 只写 server-key：v2 默认落齐——table prefer_ascii、
        // httpmask 缺席即关且 mode 空、rate 0、udp on、conns 2。
        val defaults = v2Base()
        assertTrue(defaults.isV2)
        assertEquals(v2ServerKey, defaults.serverKey)
        assertEquals("prefer_ascii", defaults.tableType)
        assertTrue(defaults.httpmaskDisable)
        assertEquals("", defaults.httpmaskMode)
        assertEquals(0.0, defaults.paddingRate, 0.0)
        assertEquals("on", defaults.udpMode)
        assertEquals(2, defaults.conns)
        assertNull(validateBean(defaults))

        // 全字段：httpmask 对象在场即开（只 tls/host 有义），
        // force + 伪装开应用层不拦截（核心明确报错）。
        val full = v2Base(
            mapOf(
                "table-type" to "prefer_entropy",
                "padding-rate" to 0.25,
                "udp-mode" to "force",
                "conns" to 4,
                "httpmask" to mapOf(
                    "tls" to true,
                    "host" to "cdn.example.com",
                ),
            )
        )
        assertEquals("prefer_entropy", full.tableType)
        assertEquals(0.25, full.paddingRate, 0.0)
        assertEquals("force", full.udpMode)
        assertEquals(4, full.conns)
        assertFalse(full.httpmaskDisable)
        assertEquals("", full.httpmaskMode)
        assertEquals("true", full.httpmaskTls)
        assertEquals("cdn.example.com", full.httpmaskHost)
        assertNull(validateBean(full))

        // 下划线别名 + 字符串形数值 + udp 布尔形。
        val aliases = parseClashSudoku(
            mapOf(
                "name" to "s",
                "server" to "sudoku.example.com",
                "port" to 443,
                "key" to v2Key,
                "server_key" to v2ServerKey,
                "padding_rate" to "0.5",
                "udp_mode" to false,
                "conns" to "3",
            )
        )
        assertTrue(aliases.isV2)
        assertEquals(0.5, aliases.paddingRate, 0.0)
        assertEquals("off", aliases.udpMode)
        assertEquals(3, aliases.conns)
        assertNull(validateBean(aliases))

        // v1 专属字段写默认值容忍（面板整表下发不误杀）。
        val tolerated = v2Base(
            mapOf(
                "aead-method" to "chacha20-poly1305",
                "multiplex" to "off",
                "enable-pure-downlink" to true,
                "padding-min" to 10,
                "padding-max" to 30,
                "httpmask" to mapOf("mode" to "legacy"),
            )
        )
        assertFalse(tolerated.httpmaskDisable)
        assertEquals("", tolerated.httpmaskMode)
        assertNull(validateBean(tolerated))
    }

    @Test
    fun clashSudokuV2InvalidNamed() {
        fun v2Base(extra: Map<String, Any?>) = parseClashSudoku(
            mapOf(
                "name" to "s",
                "server" to "sudoku.example.com",
                "port" to 443,
                "key" to v2Key,
                "server-key" to v2ServerKey,
            ) + extra
        )
        // 非法 rate/udp/conns/table 逐个点名（消息含字段名）。
        val cases = listOf(
            mapOf("padding-rate" to 1.5) to "padding_rate",
            mapOf("padding-rate" to -0.1) to "padding_rate",
            mapOf("padding-rate" to "abc") to "padding_rate",
            mapOf("padding-rate" to "NaN") to "padding_rate",
            mapOf("udp-mode" to "sometimes") to "udp_mode",
            mapOf("conns" to 0) to "conns",
            mapOf("conns" to 65) to "conns",
            mapOf("conns" to "abc") to "conns",
            mapOf("conns" to 2.5) to "conns",
            mapOf("table-type" to "up_ascii_down_entropy") to "table_type",
            mapOf("table-type" to "prefer_utf8") to "table_type",
        )
        for ((extra, field) in cases) {
            val reason = validateBean(v2Base(extra))
            assertNotNull(extra.toString(), reason)
            assertTrue(extra.toString(), reason!!.contains(field))
        }
        // key/server-key 格式非法给可读报错。
        val badKey = validateBean(v2Base(mapOf("key" to "fake-key")))
        assertTrue(badKey!!.contains("v2 key"))
        val badServerKey = parseClashSudoku(
            mapOf(
                "name" to "s",
                "server" to "sudoku.example.com",
                "port" to 443,
                "key" to v2Key,
                "server-key" to "fake-pub",
            )
        )
        assertTrue(validateBean(badServerKey)!!.contains("server_key"))
    }

    @Test
    fun clashSudokuCrossVersionFieldsNamed() {
        fun v2Base(extra: Map<String, Any?>) = parseClashSudoku(
            mapOf(
                "name" to "s",
                "server" to "sudoku.example.com",
                "port" to 443,
                "key" to v2Key,
                "server-key" to v2ServerKey,
            ) + extra
        )
        // v2 带非默认 v1 专属字段逐个点名，不静默丢弃。
        val v2Cases = listOf(
            mapOf("aead-method" to "aes-128-gcm") to "aead_method",
            mapOf("custom-table" to "xpxvvpvv") to "custom_table",
            mapOf("custom-tables" to listOf("xpxvvpvv")) to "custom_tables",
            // 348 M3：multiplex 只在伪装开时点名（伪装关
            // 存量值容忍，见下方样本），故带空 httpmask
            // 对象把伪装打开。
            mapOf(
                "multiplex" to "on",
                "httpmask" to emptyMap<String, Any?>(),
            ) to "multiplex",
            mapOf("enable-pure-downlink" to false) to
                "enable_pure_downlink",
            mapOf("padding-min" to 5) to "padding_min",
            mapOf("padding-max" to 40) to "padding_min",
            mapOf("httpmask" to mapOf("mode" to "ws")) to "httpmask mode",
            mapOf("path-root" to "aabbcc") to "path_root",
        )
        for ((extra, field) in v2Cases) {
            val reason = validateBean(v2Base(extra))
            assertNotNull(extra.toString(), reason)
            assertTrue(extra.toString(), reason!!.contains(field))
        }

        fun v1Base(extra: Map<String, Any?>) = parseClashSudoku(
            mapOf(
                "name" to "s",
                "server" to "sudoku.example.com",
                "port" to 443,
                "key" to "fake-key",
            ) + extra
        )
        // 无 server-key 带非默认 udp/conns 点名（多半漏了
        // server-key），不静默降级 v1。
        for ((extra, field) in listOf(
            mapOf("udp-mode" to "off") to "udp_mode",
            mapOf("udp-mode" to "force") to "udp_mode",
            mapOf("conns" to 3) to "conns",
        )) {
            val reason = validateBean(v1Base(extra))
            assertNotNull(extra.toString(), reason)
            assertTrue(extra.toString(), reason!!.contains(field))
        }
        // v1 带 padding_rate 正常（两版通用）；udp 默认值容忍。
        val v1Rate = v1Base(
            mapOf("padding-rate" to 0.5, "udp-mode" to true, "conns" to 2)
        )
        assertEquals(0.5, v1Rate.paddingRate, 0.0)
        assertEquals("on", v1Rate.udpMode)
        assertNull(validateBean(v1Rate))
    }

    @Test
    fun v2MaskDisabledToleratesV1MaskFields() {
        // 348 M3：伪装关时 mode/path_root/multiplex 是
        // 存量值、不下发，整台节点不因它们被跳过；伪装
        // 开时仍点名（上一测试）。
        fun v2(extra: Map<String, Any?>) = parseClashSudoku(
            mapOf(
                "name" to "s",
                "server" to "sudoku.example.com",
                "port" to 443,
                "key" to v2Key,
                "server-key" to v2ServerKey,
            ) + extra
        )
        val disabled = v2(
            mapOf(
                "multiplex" to "on",
                "httpmask" to mapOf(
                    "disable" to true,
                    "mode" to "ws",
                    "path-root" to "aabbcc",
                ),
            )
        )
        assertTrue(disabled.httpmaskDisable)
        assertNull(validateBean(disabled))
        // 无 httpmask 对象 = 伪装关，multiplex 存量同样容忍。
        assertNull(validateBean(v2(mapOf("multiplex" to "on"))))
    }

    @Test
    fun jsonSudokuOutboundExtracted() {
        val skipped = mutableListOf<String>()
        val beans = RawUpdater.parseJSON(
            JSONObject(
                """{"outbounds":[{"type":"sudoku","tag":"s1",""" +
                    """"server":"sudoku.example.com","server_port":8443,""" +
                    """"key":"fake-key","aead_method":"aes-128-gcm",""" +
                    """"table_type":"prefer_ascii",""" +
                    """"custom_tables":["xpxvvpvv","vvxpxpvv"],""" +
                    """"padding_min":5,"padding_max":15,""" +
                    """"enable_pure_downlink":false,"multiplex":"on",""" +
                    """"httpmask":{"disable":false,"mode":"ws",""" +
                    """"tls":false,"host":"cdn.example.com",""" +
                    """"path_root":"aabbcc"}}]}"""
            ),
            skipped,
        )
        assertEquals(1, beans.size)
        val bean = beans[0] as SudokuBean
        assertEquals("s1", bean.name)
        assertEquals("fake-key", bean.key)
        assertEquals("xpxvvpvv\nvvxpxpvv", bean.customTables)
        assertEquals("ws", bean.httpmaskMode)
        assertEquals("false", bean.httpmaskTls)

        // v1 + mask 启用 + tls=true：导入进 skipped 点名，不进库
        // 让整份配置起不来。
        val skippedTls = mutableListOf<String>()
        val beansTls = RawUpdater.parseJSON(
            JSONObject(
                """{"outbounds":[{"type":"sudoku","tag":"s1-tls",""" +
                    """"server":"sudoku.example.com","server_port":8443,""" +
                    """"key":"fake-key",""" +
                    """"httpmask":{"disable":false,"mode":"legacy",""" +
                    """"tls":true}}]}"""
            ),
            skippedTls,
        )
        assertEquals(0, beansTls.size)
        assertTrue(
            skippedTls.toString(),
            skippedTls.any { it.contains("httpmask tls") },
        )

        // v2 server_key 真导入（339 翻转 337 的点名跳过）：
        // snake 字段齐读，httpmask 在场即开。
        val skippedV2 = mutableListOf<String>()
        val beansV2 = RawUpdater.parseJSON(
            JSONObject(
                """{"outbounds":[{"type":"sudoku","tag":"s2",""" +
                    """"server":"sudoku.example.com","server_port":443,""" +
                    """"key":"$v2Key","server_key":"$v2ServerKey",""" +
                    """"table_type":"prefer_entropy",""" +
                    """"padding_rate":0.25,"udp_mode":"off",""" +
                    """"conns":4,""" +
                    """"httpmask":{"tls":true,""" +
                    """"host":"cdn.example.com"}}]}"""
            ),
            skippedV2,
        )
        assertEquals(skippedV2.toString(), 1, beansV2.size)
        val beanV2 = beansV2[0] as SudokuBean
        assertTrue(beanV2.isV2)
        assertEquals(v2ServerKey, beanV2.serverKey)
        assertEquals("prefer_entropy", beanV2.tableType)
        assertEquals(0.25, beanV2.paddingRate, 0.0)
        assertEquals("off", beanV2.udpMode)
        assertEquals(4, beanV2.conns)
        assertFalse(beanV2.httpmaskDisable)
        assertEquals("cdn.example.com", beanV2.httpmaskHost)

        // v2 不写 httpmask 即关、table 缺省 prefer_ascii。
        val skippedV2Defaults = mutableListOf<String>()
        val beansV2Defaults = RawUpdater.parseJSON(
            JSONObject(
                """{"outbounds":[{"type":"sudoku","tag":"s3",""" +
                    """"server":"sudoku.example.com","server_port":443,""" +
                    """"key":"$v2Key","server_key":"$v2ServerKey"}]}"""
            ),
            skippedV2Defaults,
        )
        assertEquals(1, beansV2Defaults.size)
        val defaultsV2 = beansV2Defaults[0] as SudokuBean
        assertEquals("prefer_ascii", defaultsV2.tableType)
        assertTrue(defaultsV2.httpmaskDisable)
        assertEquals("", defaultsV2.httpmaskMode)
    }

    @Test
    fun configBeanSudokuMirrorValidation() {
        fun config(json: String) = ConfigBean().apply {
            type = 1
            config = json
        }
        val base = """"type":"sudoku","server":"example.com",""" +
            """"server_port":443"""
        // v2 自定义 JSON 照常过（339 删 server_key 拒绝）。
        assertNull(
            validateBean(
                config(
                    """{$base,"key":"$v2Key",""" +
                        """"server_key":"$v2ServerKey",""" +
                        """"padding_rate":0.25,"udp_mode":"force",""" +
                        """"conns":4}"""
                )
            )
        )
        // server_key 非字符串不误判 v2，直接点名。
        val numeric = validateBean(
            config("""{$base,"key":"fake-key","server_key":123}""")
        )
        assertTrue(numeric!!.contains("server_key"))
        // v2 table up_* 仍拒；rate/udp/conns 非法点名。
        for ((extra, field) in listOf(
            """"table_type":"up_ascii_down_entropy"""" to "table_type",
            """"padding_rate":1.5""" to "padding_rate",
            """"udp_mode":"sometimes"""" to "udp_mode",
            """"conns":0""" to "conns",
        )) {
            val reason = validateBean(
                config(
                    """{$base,"key":"$v2Key",""" +
                        """"server_key":"$v2ServerKey",$extra}"""
                )
            )
            assertNotNull(extra, reason)
            assertTrue(extra, reason!!.contains(field))
        }
        // v1 自定义 JSON 带 rate 正常。
        assertNull(
            validateBean(
                config("""{$base,"key":"fake-key","padding_rate":0.5}""")
            )
        )
    }

    @Test
    fun configBeanSudokuMaskAliasEnabledMultiplex() {
        // 348 M2：http_mask 别名/enabled/multiplex/类型
        // 与核心同口径，enabled 时才查 mode/path_root/
        // multiplex/host。
        fun config(json: String) = ConfigBean().apply {
            type = 1
            config = json
        }
        val v2 = """"type":"sudoku","server":"example.com",""" +
            """"server_port":443,"key":"$v2Key",""" +
            """"server_key":"$v2ServerKey""""
        val v1 = """"type":"sudoku","server":"example.com",""" +
            """"server_port":443,"key":"fake-key""""
        // http_mask 没写 enabled = 关：存量 mode/host 不查。
        assertNull(
            validateBean(
                config(
                    """{$v2,"http_mask":{"mode":"ws",""" +
                        """"host":"bad host"}}"""
                )
            )
        )
        // http_mask enabled=true 开：mode 点名。
        val aliasMode = validateBean(
            config(
                """{$v2,"http_mask":{"enabled":true,"mode":"ws"}}"""
            )
        )
        assertTrue(aliasMode!!.contains("mode"))
        // enabled=false 关：mode/multiplex/host 全不查。
        assertNull(
            validateBean(
                config(
                    """{$v2,"httpmask":{"enabled":false,""" +
                        """"mode":"ws","multiplex":"on",""" +
                        """"host":"bad host"}}"""
                )
            )
        )
        // 伪装开 multiplex 点名（旧版漏查）。
        val maskMux = validateBean(
            config("""{$v2,"httpmask":{"multiplex":"on"}}""")
        )
        assertTrue(maskMux!!.contains("multiplex"))
        // 类型：enabled/multiplex 非法类型、http_mask
        // 非对象、tls 对象内 enabled 非布尔都点名；
        // tls 对象形合法。
        for ((json, field) in listOf(
            """{$v2,"http_mask":{"enabled":"yes"}}""" to "enabled",
            """{$v2,"httpmask":{"multiplex":1}}""" to "multiplex",
            """{$v2,"http_mask":"on"}""" to "http_mask",
            """{$v2,"httpmask":{"tls":{"enabled":"yes"}}}""" to "tls",
        )) {
            val reason = validateBean(config(json))
            assertNotNull(json, reason)
            assertTrue(json, reason!!.contains(field))
        }
        assertNull(
            validateBean(
                config(
                    """{$v2,"http_mask":{"enabled":true,""" +
                        """"tls":{"enabled":true},""" +
                        """"host":"cdn.example.com"}}"""
                )
            )
        )
        // v1：httpmask.multiplex 覆盖顶层查生效值；
        // 伪装关时 mode/tls 存量不查、开时 tls 点名。
        val v1Mux = validateBean(
            config(
                """{$v1,"multiplex":"off",""" +
                    """"httpmask":{"multiplex":"sometimes"}}"""
            )
        )
        assertTrue(v1Mux!!.contains("multiplex"))
        assertNull(
            validateBean(
                config(
                    """{$v1,"httpmask":{"disable":true,""" +
                        """"mode":"bogus","tls":true}}"""
                )
            )
        )
        val v1Tls = validateBean(
            config("""{$v1,"http_mask":{"enabled":true,"tls":true}}""")
        )
        assertTrue(v1Tls!!.contains("httpmask tls"))
    }

    @Test
    fun configBeanSudokuV1UdpConnsPresenceNamed() {
        fun config(json: String) = ConfigBean().apply {
            type = 1
            config = json
        }
        val base = """"type":"sudoku","server":"example.com",""" +
            """"server_port":443,"key":"fake-key""""
        // 自定义 JSON 原样进核心，核心按字段在场拒绝无
        // server_key 的 udp_mode/conns，默认值 on/2 也
        // 不例外，导入期点名（339 审查修复）。
        for ((extra, field) in listOf(
            """"udp_mode":"on"""" to "udp_mode",
            """"udp_mode":"off"""" to "udp_mode",
            """"conns":2""" to "conns",
            """"conns":3""" to "conns",
        )) {
            val reason = validateBean(config("""{$base,$extra}"""))
            assertNotNull(extra, reason)
            assertTrue(extra, reason!!.contains(field))
            assertTrue(extra, reason.contains("server_key"))
        }
        // udp_mode 空串、conns null 核心视同没写，照常过。
        assertNull(
            validateBean(config("""{$base,"udp_mode":""}"""))
        )
        assertNull(
            validateBean(config("""{$base,"conns":null}"""))
        )
    }

    @Test
    fun configBeanSudokuHttpMaskBothSpellings() {
        fun config(json: String) = ConfigBean().apply {
            type = 1
            config = json
        }
        val base = "\"type\":\"sudoku\",\"server\":\"example.com\"," +
            "\"server_port\":443,\"key\":\"fake-key\""
        // 双写都开内容冲突、显式启用标志互斥：导入期点名
        // （378，与核心同口径）。
        for (extra in listOf(
            "\"httpmask\":{\"host\":\"example.com\"}," +
                "\"http_mask\":{\"enabled\":true," +
                "\"host\":\"other.example.com\"}",
            "\"httpmask\":{\"disable\":true," +
                "\"host\":\"example.com\"}," +
                "\"http_mask\":{\"enabled\":true," +
                "\"host\":\"example.com\"}",
        )) {
            val reason = validateBean(config("{$base,$extra}"))
            assertNotNull(extra, reason)
            assertTrue(extra, reason!!.contains("http_mask"))
        }
        // 归一等价副本、禁用侧存量值：照常过不误伤。
        for (extra in listOf(
            "\"httpmask\":{\"mode\":\"legacy\"," +
                "\"host\":\" example.com \"}," +
                "\"http_mask\":{\"enabled\":true," +
                "\"host\":\"example.com\"}",
            "\"httpmask\":{\"disable\":true," +
                "\"host\":\"old.example.com\"}," +
                "\"http_mask\":{\"host\":\"new.example.com\"}",
        )) {
            assertNull(extra, validateBean(config("{$base,$extra}")))
        }
    }

    @Test
    fun sudokuTableAliasNormalizedOnImport() {
        // 核心两版都认 ascii/entropy 别名，导入三路归一
        // 为规范值（339 审查修复），不被 validate 跳过。
        fun clash(extra: Map<String, Any?>) = parseClashSudoku(
            mapOf(
                "name" to "s",
                "server" to "sudoku.example.com",
                "port" to 443,
                "key" to "fake-key",
            ) + extra
        )
        assertEquals(
            "prefer_ascii",
            clash(mapOf("table-type" to "ascii")).tableType,
        )
        assertEquals(
            "prefer_entropy",
            clash(mapOf("table-type" to "entropy")).tableType,
        )
        val clashV2 = parseClashSudoku(
            mapOf(
                "name" to "s",
                "server" to "sudoku.example.com",
                "port" to 443,
                "key" to v2Key,
                "server-key" to v2ServerKey,
                "table-type" to "entropy",
            )
        )
        assertEquals("prefer_entropy", clashV2.tableType)
        assertNull(validateBean(clashV2))

        fun json(extra: String) = parseSingBoxSudoku(
            JSONObject(
                """{"type":"sudoku","server":"sudoku.example.com",""" +
                    """"server_port":443,"key":"fake-key",$extra}"""
            )
        )
        assertEquals(
            "prefer_ascii",
            json(""""table_type":"ascii"""").tableType,
        )
        val jsonV2 = parseSingBoxSudoku(
            JSONObject(
                """{"type":"sudoku","server":"sudoku.example.com",""" +
                    """"server_port":443,"key":"$v2Key",""" +
                    """"server_key":"$v2ServerKey",""" +
                    """"table_type":"ascii"}"""
            )
        )
        assertEquals("prefer_ascii", jsonV2.tableType)
        assertNull(validateBean(jsonV2))

        val linkV1 = parseSudoku(
            "sudoku://fake-key@sudoku.example.com:443" +
                "?table_type=entropy#s"
        )
        assertEquals("prefer_entropy", linkV1.tableType)
        assertNull(validateBean(linkV1))
        val linkV2 = parseSudoku(
            "sudoku://$v2Key@sudoku.example.com:443" +
                "?server_key=$v2ServerKey&table_type=ascii#s"
        )
        assertEquals("prefer_ascii", linkV2.tableType)
        assertNull(validateBean(linkV2))

        // validate 本身只认规范值：不走导入归一的别名
        // （自定义 JSON / 手填 Bean）照样点名。
        val configReason = validateBean(
            ConfigBean().apply {
                type = 1
                config = """{"type":"sudoku",""" +
                    """"server":"example.com","server_port":443,""" +
                    """"key":"fake-key","table_type":"ascii"}"""
            }
        )
        assertTrue(configReason!!.contains("table_type"))
        val beanReason = validateBean(
            SudokuBean().apply {
                serverAddress = "sudoku.example.com"
                serverPort = 443
                key = "fake-key"
                tableType = "entropy"
            }
        )
        assertTrue(beanReason!!.contains("table_type"))
    }

    @Test
    fun sudokuDroppedUnknownAndDialerFieldsNoted() {
        // 审核 B M6：Clash/JSON 未知与拨号字段明示丢弃
        // （同 MASQUE 口径），节点照常导入；已知/调用方
        // 处理键（dialer-proxy/detour）不记账，null 不记。
        val clashSkipped = mutableListOf<String>()
        val clashBean = parseClashSudoku(
            mapOf(
                "name" to "s-dial",
                "type" to "sudoku",
                "server" to "sudoku.example.com",
                "port" to 443,
                "key" to "fake-key",
                "interface-name" to "wlan0",
                "routing-mark" to 1234,
                "dialer-proxy" to "front",
                "httpmask" to mapOf(
                    "mode" to "ws",
                    "unknown-sub" to true,
                ),
            ),
            clashSkipped,
        )
        assertNull(validateBean(clashBean))
        assertTrue(
            clashSkipped.any {
                it.contains("s-dial") &&
                    it.contains("interface-name") &&
                    it.contains("routing-mark") &&
                    it.contains("httpmask.unknown-sub") &&
                    it.contains("not imported")
            }
        )
        assertTrue(
            clashSkipped.none { it.contains("dialer-proxy") }
        )

        val jsonSkipped = mutableListOf<String>()
        val jsonBean = parseSingBoxSudoku(
            JSONObject(
                """{"type":"sudoku","tag":"s-json",""" +
                    """"server":"sudoku.example.com",""" +
                    """"server_port":443,"key":"fake-key",""" +
                    """"domain_resolver":"local",""" +
                    """"bind_interface":"wlan0",""" +
                    """"routing_mark":1234,"detour":"front",""" +
                    """"network_strategy":null}"""
            ),
            jsonSkipped,
        )
        assertNull(validateBean(jsonBean))
        assertTrue(
            jsonSkipped.any {
                it.contains("s-json") &&
                    it.contains("domain_resolver") &&
                    it.contains("bind_interface") &&
                    it.contains("routing_mark") &&
                    it.contains("not imported")
            }
        )
        assertTrue(
            jsonSkipped.none {
                it.contains("detour") ||
                    it.contains("network_strategy")
            }
        )
    }

    @Test
    fun configBeanSudokuTypeValidation() {
        // 审核 B M7：数字须整数、布尔须布尔、httpmask
        // 须对象、key/padding 类型逐个点名。
        fun config(extra: String) = ConfigBean().apply {
            type = 1
            config = """{"type":"sudoku","server":"example.com",""" +
                """"server_port":443,"key":"fake-key"""" +
                (if (extra.isEmpty()) "" else ",$extra") + "}"
        }
        assertNull(
            validateBean(
                config(
                    """"padding_min":5,"padding_max":15,""" +
                        """"enable_pure_downlink":false,""" +
                        // v1 伪装开 tls=true 本就点名拒绝
                        // （348 M2 起 ConfigBean 同口径），
                        // 合法样本 tls 须 false。
                        """"httpmask":{"disable":false,""" +
                        """"mode":"ws","tls":false,""" +
                        """"host":"cdn.example.com"}"""
                )
            )
        )
        for ((extra, field) in listOf(
            """"padding_min":5.5""" to "padding_min",
            """"padding_max":"15"""" to "padding_max",
            """"enable_pure_downlink":"false"""" to
                "enable_pure_downlink",
            """"httpmask":"legacy"""" to "httpmask",
            """"httpmask":{"disable":"true"}""" to
                "httpmask.disable",
            """"httpmask":{"tls":"true"}""" to "httpmask.tls",
            """"httpmask":{"host":123}""" to "httpmask.host",
            """"aead_method":123""" to "aead_method",
            """"table_type":true""" to "table_type",
        )) {
            val reason = validateBean(config(extra))
            assertNotNull(extra, reason)
            assertTrue(extra, reason!!.contains(field))
        }
        // key 数字不转串当 v1 共享密钥；server_port 浮点
        // 不截断。
        val numericKey = ConfigBean().apply {
            type = 1
            config = """{"type":"sudoku","server":"example.com",""" +
                """"server_port":443,"key":123456}"""
        }
        assertTrue(validateBean(numericKey)!!.contains("key"))
        val floatPort = ConfigBean().apply {
            type = 1
            config = """{"type":"sudoku","server":"example.com",""" +
                """"server_port":443.5,"key":"fake-key"}"""
        }
        assertTrue(
            validateBean(floatPort)!!.contains("server_port")
        )
    }

    @Test
    fun sudokuCustomTablesDistinctLimitAndHttpmaskHost() {
        // 17 个 distinct 合法 pattern：同 Go 上限 16，
        // SudokuBean 与 ConfigBean 两分支都点名；重复
        // pattern 不重复计数，16 个 distinct 放行。
        val patterns17 = listOf(
            "xxppvvvv", "xxpvpvvv", "xxpvvpvv", "xxpvvvpv",
            "xxpvvvvp", "xxvppvvv", "xxvpvpvv", "xxvpvvpv",
            "xxvpvvvp", "xxvvppvv", "xxvvpvpv", "xxvvpvvp",
            "xxvvvppv", "xxvvvpvp", "xxvvvvpp", "xpxpvvvv",
            "xpxvpvvv",
        )
        fun bean(tables: List<String>) = parseClashSudoku(
            mapOf(
                "name" to "s-tables",
                "server" to "sudoku.example.com",
                "port" to 443,
                "key" to "fake-key",
                "custom-tables" to tables,
            )
        )
        val beanReason = validateBean(bean(patterns17))
        assertNotNull(beanReason)
        assertTrue(beanReason!!.contains("custom_tables"))
        assertTrue(beanReason.contains("16"))
        assertNull(validateBean(bean(patterns17.take(16))))
        assertNull(
            validateBean(
                bean(patterns17.take(16) + patterns17.first())
            )
        )
        fun config(tables: List<String>) = ConfigBean().apply {
            type = 1
            config = """{"type":"sudoku","server":"example.com",""" +
                """"server_port":443,"key":"fake-key",""" +
                """"custom_tables":[""" +
                tables.joinToString(",") { "\"$it\"" } + "]}"
        }
        val configReason = validateBean(config(patterns17))
        assertNotNull(configReason)
        assertTrue(configReason!!.contains("custom_tables"))
        assertNull(validateBean(config(patterns17.take(16))))
        assertNull(
            validateBean(
                config(patterns17.take(16) + patterns17.first())
            )
        )

        // httpmaskHost 内部空格/控制字符同 Go 点名；
        // mask 关时存量值不拦。
        fun maskBean(host: String, disable: Boolean) =
            parseClashSudoku(
                mapOf(
                    "name" to "s-mask",
                    "server" to "sudoku.example.com",
                    "port" to 443,
                    "key" to "fake-key",
                    "httpmask" to mapOf(
                        "disable" to disable,
                        "host" to host,
                    ),
                )
            )
        for (host in listOf(
            "bad host.example.com",
            "cdn.example.com\r\nInjected: x",
            "cdn\u0007.example.com",
        )) {
            val reason = validateBean(maskBean(host, false))
            assertNotNull(host, reason)
            assertTrue(host, reason!!.contains("httpmask host"))
        }
        assertNull(
            validateBean(maskBean("bad host.example.com", true))
        )
        assertNull(
            validateBean(maskBean("cdn.example.com", false))
        )
    }

    @Test
    fun clashSudokuGenericKeysNotNoted() {
        // mihomo 通用节点键不记账噪声；拨号键照常明示
        // （见 sudokuDroppedUnknownAndDialerFieldsNoted）。
        val skipped = mutableListOf<String>()
        val bean = parseClashSudoku(
            mapOf(
                "name" to "s-generic",
                "type" to "sudoku",
                "server" to "sudoku.example.com",
                "port" to 443,
                "key" to "fake-key",
                "udp" to true,
                "tfo" to true,
                "mptcp" to false,
                "ip-version" to "ipv4-prefer",
            ),
            skipped,
        )
        assertNull(validateBean(bean))
        assertTrue(skipped.isEmpty())
    }
}
