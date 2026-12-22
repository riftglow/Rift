package light.rift.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/** 284 UI 打磨纯逻辑：端口胶囊状态 + 各节点流量同名区分。 */
class UiPolishLogicTest {

    @Test
    fun portToggle_default443NoWarn() {
        assertEquals("443" to false, portToggleState("443"))
        assertEquals("443" to false, portToggleState(""))
        assertEquals("443" to false, portToggleState("  "))
    }

    @Test
    fun portToggle_nonDefaultWarns() {
        assertEquals("80" to true, portToggleState("80"))
        assertEquals("1080" to true, portToggleState(" 1080 "))
    }

    @Test
    fun portToggle_invalidWarnsWithRawText() {
        assertEquals("0" to true, portToggleState("0"))
        assertEquals("70000" to true, portToggleState("70000"))
        assertEquals("abc" to true, portToggleState("abc"))
        assertEquals("123456…" to true, portToggleState("123456789"))
    }

    @Test
    fun nodeNames_uniqueUnchanged() {
        assertEquals(
            listOf("A" to "", "B" to ""),
            disambiguateNodeNames(listOf("A" to "G1", "B" to "G2")),
        )
    }

    @Test
    fun nodeNames_duplicateGetsGroup() {
        assertEquals(
            listOf("Wepc" to " · G1", "Wepc" to " · G2", "Solo" to ""),
            disambiguateNodeNames(
                listOf("Wepc" to "G1", "Wepc" to "G2", "Solo" to "G1")
            ),
        )
    }

    @Test
    fun nodeNames_sameGroupDuplicateGetsIndex() {
        assertEquals(
            listOf("Wepc" to " · G1 #1", "Wepc" to " · G1 #2"),
            disambiguateNodeNames(listOf("Wepc" to "G1", "Wepc" to "G1")),
        )
    }

    @Test
    fun nodeNames_missingGroupFallsBackToIndex() {
        assertEquals(
            listOf("Wepc" to " #1", "Wepc" to " #2"),
            disambiguateNodeNames(listOf("Wepc" to null, "Wepc" to "")),
        )
    }
}
