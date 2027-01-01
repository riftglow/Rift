package light.rift.ui.profile

import light.rift.core.utils.SendLog
import org.json.JSONArray
import org.json.JSONObject

/**
 * 单节点 JSON 查看（373）：从单链构建的配置里只留
 * outbounds 与 endpoints 两段（节点本体），pretty print
 * 后过 SendLog.redactLog 遮盖——与导出日志同一脱敏口径
 * （IP/UUID/凭证/headers/PEM 掩盖，server 域名保留供
 * 排障对照）。查看与复制都只用遮盖后文本；未遮盖的整份
 * 配置仍走导出卡原有的剪贴板/文件导出，不受影响。
 *
 * 373 审核名实修正：调用方改走单链构建（buildConfig 的
 * singleChain，不建分组全组/规则引用），这里再按主链 tag
 * 做可达闭包过滤——customConfigJson 注入的无关出站、
 * direct/bypass 兜底出站不进显示；链式/前置成员经
 * detour 链保留，selector/urltest 经 outbounds/default
 * 引用保留成员（整份自定义配置节点的主出站即此类）。
 */
internal object NodeJsonView {

    /**
     * 输入配置 JSON，输出遮盖后的节点 JSON。[mainTag] 为
     * 主链出站/endpoint 的 tag：给了且在两段里找得到时，
     * 只留从它可达（detour / outbounds / default 引用）的
     * 条目；没给或找不到（整份自定义配置无 proxy tag 等
     * 形状外情形）退回整段保留，不把节点显示成空。两段都
     * 没有（或过滤后为空）返回 null，由调用方明示；解析
     * 失败抛 JSONException，不静默吞。
     */
    fun extractRedacted(configJson: String, mainTag: String? = null): String? {
        val root = JSONObject(configJson)
        val sections = listOf("outbounds", "endpoints").mapNotNull { name ->
            if (root.has(name) && !root.isNull(name)) name to root.get(name)
            else null
        }
        if (sections.isEmpty()) return null
        val arrays = sections.mapNotNull { (name, value) ->
            (value as? JSONArray)?.let { name to it }
        }
        val reachable = mainTag?.let { reachableTags(arrays, it) }
        val node = JSONObject()
        if (reachable == null) {
            for ((name, value) in sections) node.put(name, value)
        } else {
            for ((name, array) in arrays) {
                val kept = JSONArray()
                for (i in 0 until array.length()) {
                    val entry = array.optJSONObject(i) ?: continue
                    if (entry.optString("tag") in reachable) kept.put(entry)
                }
                // 过滤后空段不写（endpoint 节点的 outbounds
                // 只剩 direct/bypass 时整段省略）。
                if (kept.length() > 0) node.put(name, kept)
            }
            if (node.length() == 0) return null
        }
        return SendLog.redactLog(node.toString(2))
    }

    /**
     * 从 [mainTag] 出发的可达 tag 集合；[mainTag] 不在两段
     * 里返回 null（调用方退回整段保留）。引用边：detour
     * （链式/前置下一跳）、outbounds 与 default
     * （selector/urltest 成员）。同 tag 多条（核心本会拒）
     * 引用取并集，不漏成员。
     */
    private fun reachableTags(
        arrays: List<Pair<String, JSONArray>>,
        mainTag: String,
    ): Set<String>? {
        val byTag = HashMap<String, MutableList<JSONObject>>()
        for ((_, array) in arrays) {
            for (i in 0 until array.length()) {
                val entry = array.optJSONObject(i) ?: continue
                val tag = entry.optString("tag")
                if (tag.isNotEmpty()) {
                    byTag.getOrPut(tag) { mutableListOf() }.add(entry)
                }
            }
        }
        if (mainTag !in byTag) return null
        val reachable = HashSet<String>()
        val stack = ArrayDeque<String>().apply { addLast(mainTag) }
        while (stack.isNotEmpty()) {
            val tag = stack.removeLast()
            if (!reachable.add(tag)) continue
            for (entry in byTag[tag].orEmpty()) {
                entry.optString("detour").takeIf { it.isNotEmpty() }
                    ?.let { stack.addLast(it) }
                entry.optString("default").takeIf { it.isNotEmpty() }
                    ?.let { stack.addLast(it) }
                val members = entry.optJSONArray("outbounds") ?: continue
                for (i in 0 until members.length()) {
                    members.optString(i).takeIf { it.isNotEmpty() }
                        ?.let { stack.addLast(it) }
                }
            }
        }
        return reachable
    }
}
