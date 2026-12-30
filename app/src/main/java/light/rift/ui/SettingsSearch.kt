package light.rift.ui

import android.content.Context
import android.content.res.XmlResourceParser
import org.xmlpull.v1.XmlPullParser

// 设置搜索（364）：索引直接解析六个 settings_*.xml 的
// app:key/app:title/app:summary，与子页实际显示同源——
// 新增设置项只要进 XML 就自动可搜，不用维护第二份清单。
// 匹配标题/摘要/分组名/分类名，标题命中排前。
object SettingsSearch {

    data class Entry(
        val category: SettingsPreferenceFragment.Category,
        val categoryTitle: String,
        val groupTitle: String,
        val key: String,
        val title: String,
        val summary: String,
    )

    private const val APP_NS = "http://schemas.android.com/apk/res-auto"

    fun buildIndex(context: Context): List<Entry> {
        val entries = mutableListOf<Entry>()
        for (category in SettingsPreferenceFragment.Category.values()) {
            val categoryTitle = context.getString(category.titleRes)
            var groupTitle = ""
            val parser = context.resources.getXml(category.xmlRes)
            try {
                var event = parser.eventType
                while (event != XmlPullParser.END_DOCUMENT) {
                    if (event == XmlPullParser.START_TAG) {
                        val title = attrText(context, parser, "title")
                        if (parser.name == "PreferenceCategory") {
                            groupTitle = title
                        } else if (title.isNotBlank()) {
                            entries += Entry(
                                category = category,
                                categoryTitle = categoryTitle,
                                groupTitle = groupTitle,
                                key = parser.getAttributeValue(APP_NS, "key").orEmpty(),
                                title = title,
                                summary = attrText(context, parser, "summary"),
                            )
                        }
                    }
                    event = parser.next()
                }
            } finally {
                parser.close()
            }
        }
        return entries
    }

    // 属性可能是 @string 引用（编译后是资源 id）或字面量，
    // 两种都认；解析不到返回空串，不让一条坏属性拖垮索引。
    private fun attrText(context: Context, parser: XmlResourceParser, name: String): String {
        val resId = parser.getAttributeResourceValue(APP_NS, name, 0)
        if (resId != 0) {
            return runCatching { context.getString(resId) }.getOrDefault("")
        }
        return parser.getAttributeValue(APP_NS, name).orEmpty()
    }

    /**
     * 纯匹配（单测钉住）：不分大小写子串匹配标题/摘要/分组/
     * 分类；排序 标题前缀 > 标题包含 > 其它字段命中，同档
     * 保持索引原序（分类与页内顺序）。
     */
    fun search(entries: List<Entry>, query: String): List<Entry> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return emptyList()
        fun rank(entry: Entry): Int = when {
            entry.title.lowercase().startsWith(q) -> 0
            entry.title.lowercase().contains(q) -> 1
            entry.summary.lowercase().contains(q) ||
                entry.groupTitle.lowercase().contains(q) ||
                entry.categoryTitle.lowercase().contains(q) -> 2
            else -> -1
        }
        return entries
            .mapIndexedNotNull { index, entry ->
                rank(entry).takeIf { it >= 0 }?.let { it to index to entry }
            }
            .sortedWith(compareBy({ it.first.first }, { it.first.second }))
            .map { it.second }
    }
}
