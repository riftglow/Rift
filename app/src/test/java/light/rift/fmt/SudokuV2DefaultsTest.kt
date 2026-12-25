package light.rift.fmt

import light.rift.fmt.sudoku.sudokuV2DefaultsOnServerKeyFilled
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 编辑页手动切 v2 的默认翻转（339 审查修复）：新建
 * 默认 v1 形态只填 serverKey 不翻存值，build 写出
 * httpmask:{} 必被核心拒绝。纯函数口径：首次由空变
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
    ) = sudokuV2DefaultsOnServerKeyFilled(
        oldServerKey, newServerKey, tableType,
        httpmaskDisable, httpmaskMode, httpmaskHost, httpmaskTls,
    )

    @Test
    fun manualNewV2FlipsV1Defaults() {
        val result = flip()!!
        assertEquals("prefer_ascii", result.tableType)
        assertTrue(result.httpmaskDisable)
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
            // mask 默认形态照翻，不受 table 影响。
            assertTrue(result.httpmaskDisable)
            assertEquals("", result.httpmaskMode)
        }
    }

    @Test
    fun onlyBlankToNonBlankFlips() {
        // 既有 v2 改 serverKey、清空 serverKey：不动存值。
        assertNull(flip(oldServerKey = "old-key"))
        assertNull(flip(newServerKey = ""))
        assertNull(flip(oldServerKey = "old-key", newServerKey = ""))
        // 空白视同空：旧空白填入照翻，新值纯空白不翻。
        assertTrue(flip(oldServerKey = "  ")!!.httpmaskDisable)
        assertNull(flip(newServerKey = "  "))
    }
}
