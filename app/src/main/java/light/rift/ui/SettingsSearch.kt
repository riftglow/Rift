package light.rift.ui

import android.content.Context
import android.content.res.XmlResourceParser
import android.os.Build
import light.rift.ktx.Logs
import org.xmlpull.v1.XmlPullParser

// 设置搜索（364）：索引直接解析六个 settings_*.xml 的
// key/title/summary，与子页实际显示同源——新增设置项只要
// 进 XML 就自动可搜，不用维护第二份清单。title/summary/key
// 认 app: 与 android: 两种命名空间（TUN 实现行用 android:）。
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

    /** XML 里一个标签的已解析属性（纯数据，单测可直接喂）。 */
    data class Tag(
        val name: String,
        val key: String,
        val title: String,
        val summary: String,
    )

    private const val APP_NS = "http://schemas.android.com/apk/res-auto"
    private const val ANDROID_NS = "http://schemas.android.com/apk/res/android"

    // meteredNetwork 在 SDK<28 的子页里被移除（SettingsPreference
    // Fragment），索引同步排除，搜到也落不到的行不给结果。
    private const val METERED_KEY = "meteredNetwork"
    private const val METERED_MIN_SDK = 28

    fun buildIndex(
        context: Context,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): List<Entry> =
        SettingsPreferenceFragment.Category.values().flatMap { category ->
            // 单个子页 XML 解析失败只丢该页索引，不崩搜索输入；
            // 其余五页照常可搜。
            runCatching {
                entriesFromTags(
                    category = category,
                    categoryTitle = context.getString(category.titleRes),
                    tags = parseTags(context, category),
                    sdkInt = sdkInt,
                )
            }.onFailure {
                // 日志本身失败也不能击穿单页隔离。
                runCatching {
                    Logs.w(
                        "SettingsSearch index failed " +
                            "for ${category.name}",
                        it,
                    )
                }
            }.getOrDefault(emptyList())
        }

    private fun parseTags(
        context: Context,
        category: SettingsPreferenceFragment.Category,
    ): List<Tag> {
        val tags = mutableListOf<Tag>()
        val parser = context.resources.getXml(category.xmlRes)
        try {
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG) {
                    tags += Tag(
                        name = parser.name.orEmpty(),
                        key = attrText(context, parser, "key"),
                        title = attrText(context, parser, "title"),
                        summary = attrText(context, parser, "summary"),
                    )
                }
                event = parser.next()
            }
        } finally {
            parser.close()
        }
        return tags
    }

    /**
     * 纯索引构建（单测钉住）：PreferenceCategory 定分组名，
     * 其余带标题的标签成一行；SDK<28 排除 meteredNetwork。
     */
    fun entriesFromTags(
        category: SettingsPreferenceFragment.Category,
        categoryTitle: String,
        tags: List<Tag>,
        sdkInt: Int,
    ): List<Entry> {
        val entries = mutableListOf<Entry>()
        var groupTitle = ""
        for (tag in tags) {
            if (tag.name == "PreferenceCategory") {
                groupTitle = tag.title
            } else if (tag.title.isNotBlank() &&
                !(tag.key == METERED_KEY && sdkInt < METERED_MIN_SDK)
            ) {
                entries += Entry(
                    category = category,
                    categoryTitle = categoryTitle,
                    groupTitle = groupTitle,
                    key = tag.key,
                    title = tag.title,
                    summary = tag.summary,
                )
            }
        }
        return entries
    }

    // 属性可能是 @string 引用（编译后是资源 id）或字面量，
    // app:/android: 两种命名空间都认；解析不到返回空串，
    // 不让一条坏属性拖垮索引。
    private fun attrText(
        context: Context,
        parser: XmlResourceParser,
        name: String,
    ): String {
        for (ns in listOf(APP_NS, ANDROID_NS)) {
            val resId = parser.getAttributeResourceValue(ns, name, 0)
            if (resId != 0) {
                return runCatching { context.getString(resId) }
                    .getOrDefault("")
            }
            val value = parser.getAttributeValue(ns, name)
            if (!value.isNullOrEmpty()) return value
        }
        return ""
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
