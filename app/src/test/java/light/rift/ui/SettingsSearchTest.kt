package light.rift.ui

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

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

    /**
     * 索引全覆盖（365）：六个 settings_*.xml 实文件喂纯索引
     * 构建，72 行全进、key 全非空且不重复（含 android:
     * 命名空间的 TUN 实现行与路由资源更新源行、373 新增的
     * 本地代理用户名行）；新增设置项忘给 key 或改名，这里
     * 先红。SDK<28 少 metered 一行。
     */
    @Test
    fun indexCoversAllSettingsXmlRows() {
        val xmlDir = listOf(
            File("src/main/res/xml"),
            File("app/src/main/res/xml"),
        ).firstOrNull { it.isDirectory }
            ?: error("settings xml dir not found from ${File(".").absolutePath}")
        val files = listOf(
            SettingsPreferenceFragment.Category.GENERAL to "settings_general.xml",
            SettingsPreferenceFragment.Category.ROUTE to "settings_route.xml",
            SettingsPreferenceFragment.Category.DNS to "settings_dns.xml",
            SettingsPreferenceFragment.Category.PROTOCOL to "settings_protocol.xml",
            SettingsPreferenceFragment.Category.INBOUND to "settings_inbound.xml",
            SettingsPreferenceFragment.Category.MISC to "settings_misc.xml",
        )
        fun entries(sdkInt: Int) = files.flatMap { (category, name) ->
            SettingsSearch.entriesFromTags(
                category = category,
                categoryTitle = category.name,
                tags = parseTags(File(xmlDir, name)),
                sdkInt = sdkInt,
            )
        }
        val all = entries(sdkInt = 28)
        assertEquals(72, all.size)
        assertTrue(all.all { it.key.isNotBlank() && it.title.isNotBlank() })
        assertEquals(72, all.map { it.key }.distinct().size)
        assertTrue(all.any { it.key == "tunImplementation" })
        assertTrue(all.any { it.key == "rulesProvider" })
        assertTrue(all.any { it.key == "egressAutoQuery" })
        assertTrue(all.any { it.key == "mixedInboundUser" })
        val sdk27 = entries(sdkInt = 27)
        assertEquals(71, sdk27.size)
        assertTrue(sdk27.none { it.key == "meteredNetwork" })
    }

    private fun parseTags(file: File): List<SettingsSearch.Tag> {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
        }
        val doc = factory.newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("*")
        val appNs = "http://schemas.android.com/apk/res-auto"
        val androidNs = "http://schemas.android.com/apk/res/android"
        fun Element.attr(name: String): String =
            getAttributeNS(appNs, name).ifEmpty {
                getAttributeNS(androidNs, name)
            }
        return (0 until nodes.length).map { i ->
            val element = nodes.item(i) as Element
            SettingsSearch.Tag(
                name = element.tagName,
                key = element.attr("key"),
                title = element.attr("title"),
                summary = element.attr("summary"),
            )
        }
    }

    @Test
    fun caseInsensitive() {
        val hits = SettingsSearch.search(
            listOf(entry("DNS 服务器", key = "remoteDns")), "dns"
        )
        assertEquals(listOf("remoteDns"), hits.map { it.key })
    }
}
