package light.rift.group

import light.rift.fmt.sudoku.SudokuBean
import light.rift.fmt.sudoku.parseClashSudoku
import light.rift.ktx.validateBean
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Sudoku v1（337）Clash / sing-box JSON 导入样本：
 * mihomo 字段、旧式 http-mask 平铺字段、字符串形数值，
 * 非法值与 v2 server-key 点名跳过（333 Naive 口径）。
 * 样本全部脱敏假数据。
 */
class SudokuImportTest {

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
        assertNull(validateBean(bean))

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
    fun clashSudokuInvalidAndV2NamedAtValidation() {
        fun base(extra: Map<String, Any?>) = parseClashSudoku(
            mapOf(
                "name" to "s",
                "server" to "sudoku.example.com",
                "port" to 443,
                "key" to "fake-key",
            ) + extra
        )
        // v2 server-key 明确点名不支持，不当 v1 导入。
        val v2 = validateBean(base(mapOf("server-key" to "fake-pub")))
        assertNotNull(v2)
        assertTrue(v2!!.contains("v2"))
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
                    """"tls":true,"host":"cdn.example.com",""" +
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
        assertEquals("true", bean.httpmaskTls)

        // v2 server_key 点名跳过，不静默当 v1。
        val skippedV2 = mutableListOf<String>()
        val beansV2 = RawUpdater.parseJSON(
            JSONObject(
                """{"outbounds":[{"type":"sudoku","tag":"s2",""" +
                    """"server":"sudoku.example.com","server_port":443,""" +
                    """"key":"fake-key","server_key":"fake-pub"}]}"""
            ),
            skippedV2,
        )
        assertEquals(0, beansV2.size)
        assertTrue(skippedV2.any { it.contains("v2") })
    }
}
