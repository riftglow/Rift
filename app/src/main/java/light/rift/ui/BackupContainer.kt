package light.rift.ui

import org.json.JSONArray
import org.json.JSONObject

/**
 * 备份容器 v4（201 第 1 批）：JSON 分段带版本，容忍未知段/未知
 * 字段，单条损坏只跳过该条。v4 是最后一次备份不兼容——0.2.35
 * 及更早版本读到 version=4 会明确拒绝（旧版已有「版本太新」
 * 提示），此后只许在 v4 内加段、加字段、加旁路键，旧版（指
 * 首个 v4 版起）导入新备份只是少新功能，不错位、不整包失败。
 *
 * 结构：
 * ```
 * {
 *   "version": 4,
 *   "anonymous": true,            // 仅匿名档
 *   "sections": {
 *     "profiles":           {"version": 1, "items": ["<base64>", ...]},
 *     "groups":             {"version": 1, "items": ["<base64>", ...]},
 *     "rules":              {"version": 1, "items": ["<base64>", ...]},
 *     "settings":           {"version": 1, "items": ["<base64>", ...]},
 *     "subscriptionExtras": {"version": 1, "items": [
 *         {"subscriptionId": 12, "data": { ...任意 JSON... }}]}
 *   }
 * }
 * ```
 *
 * version 语义定死（学 OwnBox 反面教材：它改了格式却不校验
 * version，旧版硬读错位）：
 * - 顶层 version 只在语义变化（字段改义、改名删旧键、段结构
 *   变化）时才升；升了旧版明确拒绝并提示升级，绝不硬读。
 * - 同一顶层 version 内只许加段、加字段、加旁路键；读侧一律
 *   忽略不认识的段与字段，缺字段给默认。段 version 同理：
 *   只许加字段，读侧不因段 version 更高而拒绝整段。
 * - 字段改名时读侧保留旧键名回退（学 Karing），不破旧备份。
 * - 只写新、能读旧：写侧永远写 v4；读侧保留 v1–v3 顶层
 *   数组结构（{"version":3,"profiles":[...],...}）的迁移路。
 *
 * 节点/分组/规则/设置的二进制内芯（Parcel+Kryo 顺序写）自
 * v4 起冻结、不再加字段——顺序写中间插字段会静默错位，这正是
 * v3 升版的原因。新功能数据一律走 JSON 旁路（见
 * subscriptionExtras 段与 DataStore.subscriptionExtras），
 * 不再往内芯里塞。内芯里已有的版本头（如 ProxyEntity 的
 * version>2 明确报错）保留：未来真要动内芯，那一条节点会被
 * 逐条跳过并计数提示，而不是整包失败或错位。
 *
 * 本文件只依赖 org.json，不碰 Android API，可在 JVM 单测里跑
 * （见 BackupContainerTest）。
 */
object BackupContainer {

    const val VERSION = 4
    const val SECTION_VERSION = 1

    const val SECTION_PROFILES = "profiles"
    const val SECTION_GROUPS = "groups"
    const val SECTION_RULES = "rules"
    const val SECTION_SETTINGS = "settings"

    /**
     * JSON 旁路段：新功能数据按订阅 id 挂靠。订阅没有独立 id，
     * 挂在分组上，故 subscriptionId 即分组 id。每条的 data 是
     * 自由 JSON 对象：读侧原样保存、原样再导出，不认识的键也
     * 保留——旧版导入带新旁路键的备份再导出，新功能数据不丢，
     * 只是旧版不用它。第 2 批的订阅多镜像/不安全过滤数据进
     * 这里，键名由使用方定（如 "mirrorLinks"、"unsafeFilter"）。
     */
    const val SECTION_SUBSCRIPTION_EXTRAS = "subscriptionExtras"

    /** 写一段：{"version":1,"items":[...]}。 */
    fun section(items: JSONArray): JSONObject = JSONObject().apply {
        put("version", SECTION_VERSION)
        put("items", items)
    }

    /**
     * 这份备份里有没有某段。v4 看 sections 对象，v1–v3 看顶层
     * 数组键。段存在但结构不对（如不是对象/数组）视为没有，
     * 不让导入对话框勾一个恢复不了的段。
     */
    fun hasSection(root: JSONObject, name: String): Boolean =
        sectionItems(root, name) != null

    /**
     * 取某段的 items 数组，取不到返回 null。容忍形态：
     * - v4：sections.<name> 是对象，取其 "items" 数组（对象里
     *   其它字段一律忽略，段 version 更高也照读）；
     * - sections.<name> 直接是数组（容忍写法）；
     * - v1–v3：顶层 <name> 数组。
     * 不认识的段从不被调用方索取，自然跳过。
     */
    fun sectionItems(root: JSONObject, name: String): JSONArray? {
        val sections = root.optJSONObject("sections")
        if (sections != null && sections.has(name)) {
            return when (val raw = sections.opt(name)) {
                is JSONObject -> raw.optJSONArray("items")
                is JSONArray -> raw
                else -> null
            }
        }
        return root.optJSONArray(name)
    }

    /**
     * 容器是否可识别：有 sections 对象，或有任一旧版顶层段。
     * version 合法但两样都没有的（如手改坏的 v4）按损坏处理，
     * 不进导入对话框摆一排空勾选。
     */
    fun isRecognized(root: JSONObject): Boolean =
        root.optJSONObject("sections") != null ||
            listOf(
                SECTION_PROFILES, SECTION_GROUPS,
                SECTION_RULES, SECTION_SETTINGS
            ).any { root.optJSONArray(it) != null }

    /** 逐条解析结果：成功条目 + 跳过条数（损坏/非字符串）。 */
    class ParseResult<T>(val items: List<T>, val skipped: Int)

    /**
     * 旁路段解析结果：items 是按订阅 id 挂靠的 map（不是列表，
     * 与 ParseResult 分开定型，免得两端类型对不上）。
     */
    class ExtrasResult(
        val items: Map<Long, JSONObject>,
        val skipped: Int
    )

    /**
     * 逐条解析 Base64 内芯段：单条坏（非字符串、Base64 坏、
     * 内芯版本太新、字段错位抛错）只跳过该条并计数，其余照常
     * 导入——不整包失败。调用方须把 skipped 告知用户，不静默。
     */
    fun <T> parseItems(items: JSONArray, parse: (String) -> T): ParseResult<T> {
        val out = ArrayList<T>(items.length())
        var skipped = 0
        for (i in 0 until items.length()) {
            val raw = items.opt(i)
            if (raw !is String) {
                skipped++
                continue
            }
            try {
                out.add(parse(raw))
            } catch (e: Exception) {
                skipped++
            }
        }
        return ParseResult(out, skipped)
    }

    /**
     * 去重：同 id/key 保留第一条，后续重复计入 skipped。旧
     * 写法是整包报错；v4 容忍口径下重复条与损坏条同等对待，
     * 跳过并计数告知，不让一条重复毁掉整份恢复。
     */
    fun <T> dedup(items: List<T>, keyOf: (T) -> Any?): ParseResult<T> {
        val seen = HashSet<Any?>()
        val out = ArrayList<T>(items.size)
        var skipped = 0
        for (item in items) {
            if (seen.add(keyOf(item))) out.add(item) else skipped++
        }
        return ParseResult(out, skipped)
    }

    /**
     * H1 守卫（2026-12-18 正式版前审核）：容忍解析下单条坏只
     * 跳过，但覆盖恢复是先 reset 本机表再插入——整段损坏或
     * 未来版本条目全被跳过时，空/残缺结果会把本机数据清掉，
     * 事后报跳过数也救不回来。判定：段原始条数 >0，而最终
     * 能恢复的为 0（全损坏、或解析后全被过滤/无处可落），或
     * 解析跳过数多于保留数（丢的比留的多，比例异常），即
     * 视为整段不可信，调用方须在写库前中止并报错。原始为 0
     * 的空段不拦：那是备份本身就没有，覆盖清空是用户勾选的
     * 本意。合并恢复不清本机，残缺段只少加、不丢本机数据，
     * 调用方不对合并模式套此守卫，用户可改用合并导入残缺段。
     * [keptCount] 传去重/过滤后的最终条数，[skippedCount] 只
     * 传解析跳过数——重复条去重后数据还在，不算丢失。
     */
    fun sectionLossIsSuspicious(
        rawCount: Int, keptCount: Int, skippedCount: Int
    ): Boolean =
        rawCount > 0 && (keptCount == 0 || skippedCount > keptCount)

    /**
     * H2 守卫（2026-12-18 正式版前审核）：订阅旁路存在 kv 表
     * 的 subExtras_* 键里，只恢复设置（覆盖）时 settings 事务
     * reset 全表会把本机旁路一并清掉，而旁路段只在勾节点段
     * 时才解析回填——镜像/过滤开关静默丢失。修法：设置覆盖
     * 事务保留本机 subExtras_*（同备份密码/WebDAV 的保留
     * 路）。分组段同时被覆盖时只保留导入分组的旁路：已删
     * 分组的旁路不留孤儿，导入分组的最终值随后由旁路段
     * 应用覆盖/清除（备份无旁路段时保留同 id 分组的本机
     * 值）；分组未被覆盖（[importedGroupIds] 为 null，如只
     * 恢复设置）则全保留，旁路属于节点/分组、不属于设置，
     * 不该被设置恢复动到。
     */
    fun preserveLocalSubscriptionExtras(
        groupId: Long, importedGroupIds: Set<Long>?
    ): Boolean =
        importedGroupIds == null || groupId in importedGroupIds

    // ---- subscriptionExtras 旁路段 ----

    /** 写旁路段：按 subscriptionId 升序，data 原样放入。 */
    fun subscriptionExtrasSection(
        entries: Map<Long, JSONObject>
    ): JSONObject {
        val items = JSONArray()
        for ((id, data) in entries.toSortedMap()) {
            items.put(JSONObject().apply {
                put("subscriptionId", id)
                put("data", data)
            })
        }
        return section(items)
    }

    /**
     * 读旁路段。返回 null 表示备份里没有这一段（v3 旧备份或
     * 未导节点段）——调用方此时不动本机旁路数据；返回空 map
     * 表示段在但为空，覆盖恢复时以备份为准清掉对应分组的
     * 旁路。单条坏（缺 id、data 不是对象、id 重复）只跳过
     * 该条并计数。data 里的未知键原样保留。
     */
    fun parseSubscriptionExtras(root: JSONObject): ExtrasResult? {
        val items = sectionItems(root, SECTION_SUBSCRIPTION_EXTRAS)
            ?: return null
        val out = LinkedHashMap<Long, JSONObject>()
        var skipped = 0
        for (i in 0 until items.length()) {
            val entry = items.optJSONObject(i)
            val id = entry?.optLong("subscriptionId", 0L) ?: 0L
            val data = entry?.optJSONObject("data")
            if (entry == null || id == 0L || data == null ||
                out.containsKey(id)
            ) {
                skipped++
                continue
            }
            out[id] = data
        }
        return ExtrasResult(out, skipped)
    }

    /**
     * 匿名档旁路白名单：只有明确列入的键才进匿名备份，新键
     * 默认不进（与 sanitizeGroup/设置白名单同一安全方向）。
     * 多镜像链接与订阅链接同级敏感，永远不要进白名单。当前
     * 无已知安全键，匿名档整段省略；将来加键时先想清楚它
     * 是否含链接/凭据/名单，再往这里加，并同步补测试。
     */
    private val ANONYMOUS_EXTRAS_KEYS = emptySet<String>()

    /**
     * 匿名化旁路数据：只留白名单键，且留下的值再过一遍
     * [maskSensitiveJson]——白名单键里嵌套的 password/token
     * 等 JSON 形式凭据也要掩掉（导出脱敏 LESSON：JSON 里
     * "password": "..." 这种形式正则容易漏，这里按结构掩）。
     * 结果为空的条目整条丢弃。
     */
    fun sanitizeSubscriptionExtras(
        entries: Map<Long, JSONObject>
    ): Map<Long, JSONObject> {
        if (ANONYMOUS_EXTRAS_KEYS.isEmpty()) return emptyMap()
        val out = LinkedHashMap<Long, JSONObject>()
        for ((id, data) in entries) {
            val clean = JSONObject()
            for (key in ANONYMOUS_EXTRAS_KEYS) {
                if (data.has(key)) {
                    clean.put(key, maskSensitiveJson(data.opt(key)))
                }
            }
            if (clean.length() > 0) out[id] = clean
        }
        return out
    }

    private val SENSITIVE_KEY_PARTS = listOf(
        "password", "passwd", "token", "secret", "authorization",
        "auth", "link", "url", "privatekey", "private_key", "psk",
        "uuid", "cookie"
    )

    /**
     * 按结构递归掩码：键名含敏感词（不分大小写）的值整段换
     * "***"，其余对象/数组递归处理，标量原样返回。覆盖
     * {"password":"..."} 这类 JSON 形式凭据，不靠文本正则。
     */
    fun maskSensitiveJson(value: Any?): Any? = when (value) {
        is JSONObject -> {
            val out = JSONObject()
            val keys = value.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val lower = key.lowercase()
                if (SENSITIVE_KEY_PARTS.any { lower.contains(it) }) {
                    out.put(key, "***")
                } else {
                    out.put(key, maskSensitiveJson(value.opt(key)))
                }
            }
            out
        }
        is JSONArray -> {
            val out = JSONArray()
            for (i in 0 until value.length()) {
                out.put(maskSensitiveJson(value.opt(i)))
            }
            out
        }
        else -> value
    }
}
