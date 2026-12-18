package light.rift.database

import org.json.JSONArray
import org.json.JSONObject

/**
 * 订阅 JSON 旁路的具名键（201 第 2 批）：多镜像链接、不安全节点
 * 过滤开关、上次成功来源。数据挂在 DataStore.subscriptionExtras
 * （备份 subscriptionExtras 段），不动 SubscriptionBean 二进制
 * （v4 已冻结）。只认领下面四个键，读写都走
 * updateSubscriptionExtras，未知键原样保留。
 *
 * 键：
 * - mirrorLinks: JSONArray<String>，镜像 URL（不含主链接，
 *   主链接仍在 SubscriptionBean.link）；
 * - filterUnsafe: Boolean，更新时跳过不安全节点（口径见
 *   AbstractBean.insecureReason，与列表徽标一致）；
 * - lastGoodSource: Int，上次成功更新用的来源序号
 *   （0 = 主链接，1..n = 第 n 个镜像）；校验头（ETag/
 *   Last-Modified）属于这个来源，条件请求只发给它；
 * - lastGoodAt: Long，上次成功更新时间（秒）。
 */
object SubscriptionExtras {

    const val KEY_MIRROR_LINKS = "mirrorLinks"
    const val KEY_FILTER_UNSAFE = "filterUnsafe"
    const val KEY_LAST_GOOD_SOURCE = "lastGoodSource"
    const val KEY_LAST_GOOD_AT = "lastGoodAt"

    /** 镜像个数上限：再多也只是把失败拖长（每个来源最长等
     *  libcore 30s 超时），8 个足够覆盖机场多域名。 */
    const val MAX_MIRRORS = 8

    // ---- 纯解析（可单测，不碰 DataStore） ----

    /** 从旁路对象读镜像列表；缺失/类型不对/坏条目一律容忍跳过。 */
    fun mirrorsFrom(extras: JSONObject?): List<String> {
        val array = extras?.optJSONArray(KEY_MIRROR_LINKS) ?: return emptyList()
        val out = ArrayList<String>()
        for (i in 0 until array.length()) {
            val link = array.optString(i).trim()
            if (link.isNotEmpty() && link !in out) out.add(link)
            if (out.size >= MAX_MIRRORS) break
        }
        return out
    }

    fun filterUnsafeFrom(extras: JSONObject?): Boolean =
        extras?.optBoolean(KEY_FILTER_UNSAFE, false) ?: false

    fun lastGoodSourceFrom(extras: JSONObject?): Int =
        extras?.optInt(KEY_LAST_GOOD_SOURCE, -1) ?: -1

    /**
     * 编辑框文本（一行一个）→ 镜像列表：去空白、去重、剔除与
     * 主链接相同者、截到上限。合法性（http/https）由编辑页
     * 校验，这里只做归一化，更新侧再过滤一次非 http(s)。
     */
    fun parseMirrorText(text: String, mainLink: String = ""): List<String> {
        val out = ArrayList<String>()
        for (line in text.lineSequence()) {
            val link = line.trim()
            if (link.isEmpty() || link == mainLink.trim() || link in out) continue
            out.add(link)
            if (out.size >= MAX_MIRRORS) break
        }
        return out
    }

    /** 更新时的候选来源：主链接在前，镜像依次在后，去重，
     *  只保留 http(s)（content:// 本地文件订阅不走镜像）。
     *  scheme 大小写不敏感（HTTPS:// 是合法写法，机场面板复制
     *  出来常见；此前大小写敏感会把主链接静默跳过、只剩镜像
     *  或候选为空回退原链接，lastGoodSource 序号全错位）。 */
    fun candidateLinks(mainLink: String, mirrors: List<String>): List<String> {
        val out = ArrayList<String>()
        for (link in listOf(mainLink) + mirrors) {
            val trimmed = link.trim()
            if (!trimmed.startsWith("http://", ignoreCase = true) &&
                !trimmed.startsWith("https://", ignoreCase = true)
            ) {
                continue
            }
            if (trimmed !in out) out.add(trimmed)
        }
        return out
    }

    // ---- DataStore 读写 ----

    fun mirrorLinks(groupId: Long): List<String> =
        if (groupId == 0L) emptyList()
        else mirrorsFrom(DataStore.subscriptionExtras(groupId))

    fun filterUnsafe(groupId: Long): Boolean =
        groupId != 0L && filterUnsafeFrom(DataStore.subscriptionExtras(groupId))

    fun lastGoodSource(groupId: Long): Int =
        if (groupId == 0L) -1
        else lastGoodSourceFrom(DataStore.subscriptionExtras(groupId))

    /**
     * 编辑页保存：写入镜像列表与过滤开关。空列表/关开关即删键，
     * 旁路回到干净状态（未知键与 lastGood 记录不动）。镜像列表
     * 变了，旧 lastGoodSource 序号可能指向别的链接，一并清掉，
     * 下次更新从主链接全量拉（校验头由调用方同步清）。
     */
    fun applySettings(groupId: Long, mirrors: List<String>, filterUnsafe: Boolean) {
        if (groupId == 0L) return
        // 旧镜像列表在 updateSubscriptionExtras 的锁内从同一份
        // 快照读：锁外先读再进锁写，中间更新线程记的
        // lastGoodSource/另一处改的镜像会让比对失真。
        DataStore.updateSubscriptionExtras(groupId) { extras ->
            val oldMirrors = mirrorsFrom(extras)
            if (mirrors.isEmpty()) {
                extras.remove(KEY_MIRROR_LINKS)
            } else {
                extras.put(KEY_MIRROR_LINKS, JSONArray(mirrors))
            }
            if (filterUnsafe) {
                extras.put(KEY_FILTER_UNSAFE, true)
            } else {
                extras.remove(KEY_FILTER_UNSAFE)
            }
            if (mirrors != oldMirrors) {
                extras.remove(KEY_LAST_GOOD_SOURCE)
                extras.remove(KEY_LAST_GOOD_AT)
            }
        }
    }

    /** 更新成功后记录来源序号与时间；序号没变也刷新时间。 */
    fun recordLastGoodSource(groupId: Long, sourceIndex: Int) {
        if (groupId == 0L) return
        DataStore.updateSubscriptionExtras(groupId) { extras ->
            extras.put(KEY_LAST_GOOD_SOURCE, sourceIndex)
            extras.put(KEY_LAST_GOOD_AT, System.currentTimeMillis() / 1000)
        }
    }
}
