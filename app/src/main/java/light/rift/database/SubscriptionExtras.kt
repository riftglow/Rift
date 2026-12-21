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
    // 250：订阅响应头里的服务商入口（profile-web-page-url /
    // support-url / plan-name，Remnawave 等面板规范）。只存
    // http/https 链接，解析不到就不显示、不猜。
    const val KEY_PROFILE_WEB_PAGE_URL = "profileWebPageUrl"
    const val KEY_SUPPORT_URL = "supportUrl"
    const val KEY_PLAN_NAME = "planName"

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

    /** 服务商入口信息；任一字段可空，UI 按有无显示。 */
    data class ProviderInfo(
        val webPageUrl: String? = null,
        val supportUrl: String? = null,
        val planName: String? = null,
    ) {
        val isEmpty: Boolean
            get() = webPageUrl == null && supportUrl == null && planName == null
    }

    /**
     * 响应头值 → 安全链接：只放 http/https 且带主机名，
     * 防恶意订阅头塞 intent:/file:/javascript: 等 scheme
     * 借点击入口注入。空白/控制字符直接拒。
     */
    fun sanitizeProviderUrl(raw: String?): String? {
        val url = raw?.trim().orEmpty()
        if (url.isEmpty() || url.length > 2048) return null
        if (url.any { it <= ' ' || it == '\u007F' }) return null
        val lower = url.lowercase()
        val rest = when {
            lower.startsWith("https://") -> url.substring(8)
            lower.startsWith("http://") -> url.substring(7)
            else -> return null
        }
        val host = rest.substringBefore('/').substringBefore('?')
            .substringBefore('#').substringAfter('@')
        if (host.isBlank() || host.startsWith(".") || host.startsWith("-")) {
            return null
        }
        return url
    }

    /** plan-name 归一化：去空白、截长、拒控制字符。 */
    fun sanitizePlanName(raw: String?): String? {
        val name = raw?.trim().orEmpty()
        if (name.isEmpty()) return null
        if (name.any { it < ' ' || it == '\u007F' }) return null
        return name.take(64)
    }

    /** 三个响应头 → ProviderInfo（纯解析，可单测）。 */
    fun providerInfoFromHeaders(
        webPageUrl: String?,
        supportUrl: String?,
        planName: String?,
    ): ProviderInfo = ProviderInfo(
        webPageUrl = sanitizeProviderUrl(webPageUrl),
        supportUrl = sanitizeProviderUrl(supportUrl),
        planName = sanitizePlanName(planName),
    )

    /**
     * M2：一次响应带来的服务商头更新，按字段分别判断 present。
     * 字段为 null = 本次响应没带这个头（缺失/空白），保留旧值；
     * 非 null = 带了，sanitize 后合法则更新、不合法则删该字段
     * （给了坏值不留旧的冒充）。此前三头任一 present 就整表
     * 覆盖，部分缺失会把已有入口洗掉。
     */
    data class ProviderHeaderUpdate(
        val webPageUrl: String? = null,
        val supportUrl: String? = null,
        val planName: String? = null,
    ) {
        val isEmpty: Boolean
            get() = webPageUrl == null && supportUrl == null && planName == null
    }

    /** 原始响应头 → 更新（空白按缺失处理，纯解析可单测）。 */
    fun providerUpdateFromHeaders(
        webPageUrl: String?,
        supportUrl: String?,
        planName: String?,
    ): ProviderHeaderUpdate = ProviderHeaderUpdate(
        webPageUrl = webPageUrl?.takeIf { it.isNotBlank() },
        supportUrl = supportUrl?.takeIf { it.isNotBlank() },
        planName = planName?.takeIf { it.isNotBlank() },
    )

    /** 把更新合并进旁路对象（纯逻辑可单测，不碰 DataStore）。 */
    fun applyProviderUpdate(extras: JSONObject, update: ProviderHeaderUpdate) {
        fun applyField(key: String, raw: String?, sanitize: (String?) -> String?) {
            if (raw == null) return // 缺失：保留旧值
            val value = sanitize(raw)
            if (value == null) extras.remove(key) else extras.put(key, value)
        }
        applyField(KEY_PROFILE_WEB_PAGE_URL, update.webPageUrl, ::sanitizeProviderUrl)
        applyField(KEY_SUPPORT_URL, update.supportUrl, ::sanitizeProviderUrl)
        applyField(KEY_PLAN_NAME, update.planName, ::sanitizePlanName)
    }

    fun providerInfoFrom(extras: JSONObject?): ProviderInfo {
        if (extras == null) return ProviderInfo()
        return ProviderInfo(
            webPageUrl = sanitizeProviderUrl(
                extras.optString(KEY_PROFILE_WEB_PAGE_URL)
            ),
            supportUrl = sanitizeProviderUrl(
                extras.optString(KEY_SUPPORT_URL)
            ),
            planName = sanitizePlanName(extras.optString(KEY_PLAN_NAME)),
        )
    }

    // ---- DataStore 读写 ----

    fun providerInfo(groupId: Long): ProviderInfo =
        if (groupId == 0L) ProviderInfo()
        else providerInfoFrom(DataStore.subscriptionExtras(groupId))

    /**
     * 更新成功后落盘服务商入口：按字段合并（M2），缺失字段
     * 保留旧值（镜像/304 可能只带部分头），给了但不合法的
     * 字段删键。三头全缺失时不动旁路。
     */
    fun recordProviderInfo(groupId: Long, update: ProviderHeaderUpdate) {
        if (groupId == 0L || update.isEmpty) return
        DataStore.updateSubscriptionExtras(groupId) { extras ->
            applyProviderUpdate(extras, update)
        }
    }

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
