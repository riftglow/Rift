package light.rift.fmt

import light.rift.fmt.sudoku.sudokuMaskPlaintextHint
import light.rift.fmt.sudoku.sudokuV2DefaultsOnServerKeyFilled
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 编辑页手动切 v2 的默认翻转（339，347 改默认开
 * 伪装）：新建默认 v1 形态只填 serverKey，mode 须
 * 置空（v2 无 mode）。纯函数口径：首次由空变
 * 非空、仍是 v1 默认的项翻 v2 默认，用户改过的不翻。
 */
class SudokuV2DefaultsTest {

    private fun flip(
        oldServerKey: String = "",
        newServerKey: String = "server-key",
        tableType: String = "prefer_entropy",
        httpmaskDisable: Boolean = false,
        httpmaskMode: String = "legacy",
        httpmaskHost: String = "",
        httpmaskTls: String = "",
        serverPort: Int = 0,
    ) = sudokuV2DefaultsOnServerKeyFilled(
        oldServerKey, newServerKey, tableType,
        httpmaskDisable, httpmaskMode, httpmaskHost, httpmaskTls,
        serverPort,
    )

    @Test
    fun manualNewV2FlipsV1Defaults() {
        val result = flip()!!
        assertEquals("prefer_ascii", result.tableType)
        assertFalse(result.httpmaskDisable)
        assertEquals("", result.httpmaskMode)
    }

    @Test
    fun userChangedMaskNotFlipped() {
        // host/tls 填过、mode 换过、mask 已关：任一都算
        // 用户改过，disable/mode 原样保留；table 仍按
        // prefer_entropy 翻（与 mask 独立）。
        for (result in listOf(
            flip(httpmaskHost = "cdn.example.com")!!,
            flip(httpmaskTls = "true")!!,
            flip(httpmaskMode = "stream")!!,
            flip(httpmaskDisable = true)!!,
        )) {
            assertEquals("prefer_ascii", result.tableType)
        }
        assertFalse(flip(httpmaskHost = "cdn.example.com")!!.httpmaskDisable)
        assertEquals(
            "legacy",
            flip(httpmaskTls = "false")!!.httpmaskMode,
        )
        assertEquals("stream", flip(httpmaskMode = "stream")!!.httpmaskMode)
        assertFalse(flip(httpmaskMode = "stream")!!.httpmaskDisable)
        // 已关 mask 时 mode 不动（切回 v1 还在）。
        val disabled = flip(httpmaskDisable = true)!!
        assertTrue(disabled.httpmaskDisable)
        assertEquals("legacy", disabled.httpmaskMode)
    }

    @Test
    fun userChangedTableNotFlipped() {
        for (table in listOf(
            "prefer_ascii",
            "up_ascii_down_entropy",
            "up_entropy_down_ascii",
        )) {
            val result = flip(tableType = table)!!
            assertEquals(table, result.tableType)
            // mask 默认开（347），不受 table 影响。
            assertFalse(result.httpmaskDisable)
            assertEquals("", result.httpmaskMode)
        }
    }

    @Test
    fun port443MaskOnTlsUnsetDefaultsTlsTrue() {
        // 348 H2：443 + 伪装开 + tls 未填翻 true，不让
        // 明文隧道占 443；显式 false/已填 true/非 443/
        // 伪装关都不动。
        assertEquals(
            "true", flip(serverPort = 443)!!.httpmaskTls,
        )
        assertEquals(
            "false",
            flip(httpmaskTls = "false", serverPort = 443)!!.httpmaskTls,
        )
        assertEquals(
            "true",
            flip(httpmaskTls = "true", serverPort = 443)!!.httpmaskTls,
        )
        assertEquals("", flip(serverPort = 8443)!!.httpmaskTls)
        assertEquals(
            "",
            flip(httpmaskDisable = true, serverPort = 443)!!.httpmaskTls,
        )
        // host 改过不影响 tls 默认（与 mode 翻转独立）。
        assertEquals(
            "true",
            flip(
                httpmaskHost = "cdn.example.com", serverPort = 443,
            )!!.httpmaskTls,
        )
    }

    @Test
    fun plaintextHintOnlyV2MaskOnTlsNotTrue() {
        assertTrue(sudokuMaskPlaintextHint(true, false, ""))
        assertTrue(sudokuMaskPlaintextHint(true, false, "false"))
        assertFalse(sudokuMaskPlaintextHint(true, false, "true"))
        assertFalse(sudokuMaskPlaintextHint(true, true, ""))
        assertFalse(sudokuMaskPlaintextHint(false, false, ""))
    }

    @Test
    fun onlyBlankToNonBlankFlips() {
        // 既有 v2 改 serverKey、清空 serverKey：不动存值。
        assertNull(flip(oldServerKey = "old-key"))
        assertNull(flip(newServerKey = ""))
        assertNull(flip(oldServerKey = "old-key", newServerKey = ""))
        // 空白视同空：旧空白填入照翻，新值纯空白不翻。
        assertFalse(flip(oldServerKey = "  ")!!.httpmaskDisable)
        assertNull(flip(newServerKey = "  "))
    }
}
