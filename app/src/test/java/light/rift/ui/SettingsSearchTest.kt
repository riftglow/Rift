package light.rift.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 设置搜索匹配（364）：标题前缀 > 标题包含 > 摘要/分组/分类。 */
class SettingsSearchTest {

    private fun entry(
        title: String,
        summary: String = "",
        group: String = "",
        categoryTitle: String = "通用设置",
        key: String = title,
    ) = SettingsSearch.Entry(
        category = SettingsPreferenceFragment.Category.GENERAL,
        categoryTitle = categoryTitle,
        groupTitle = group,
        key = key,
        title = title,
        summary = summary,
    )

    private val index = listOf(
        entry("出口 IP 自动查询", key = "egressAutoQuery"),
        entry("连接后 DNS 自检", summary = "出口异常时提醒", key = "dnsSelfCheck"),
        entry("自动测速", group = "测速", key = "autoSpeedTestEnabled"),
        entry("夜间模式", key = "nightTheme"),
    )

    @Test
    fun titlePrefixRanksBeforeSummaryHit() {
        val hits = SettingsSearch.search(index, "出口")
        assertEquals(
            listOf("egressAutoQuery", "dnsSelfCheck"),
            hits.map { it.key },
        )
    }

    @Test
    fun titleContainsAndGroupHit() {
        assertEquals(
            listOf("autoSpeedTestEnabled"),
            SettingsSearch.search(index, "测速").map { it.key },
        )
        // 「自动测速」标题前缀命中排在「出口 IP 自动查询」
        // 标题包含命中之前。
        assertEquals(
            listOf("autoSpeedTestEnabled", "egressAutoQuery"),
            SettingsSearch.search(index, "自动").map { it.key },
        )
    }

    @Test
    fun blankAndNoMatchReturnEmpty() {
        assertTrue(SettingsSearch.search(index, "  ").isEmpty())
        assertTrue(SettingsSearch.search(index, "不存在的设置").isEmpty())
    }

    @Test
    fun caseInsensitive() {
        val hits = SettingsSearch.search(
            listOf(entry("DNS 服务器", key = "remoteDns")), "dns"
        )
        assertEquals(listOf("remoteDns"), hits.map { it.key })
    }
}
