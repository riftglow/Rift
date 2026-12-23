package light.rift.fmt

import java.math.BigInteger
import java.net.Inet6Address
import java.net.InetAddress
import org.json.JSONArray
import org.json.JSONObject

/**
 * 自定义配置「常用项」模型（2026-12-21 夜批①）。
 *
 * 数据源只有一个：`DataStore.globalCustomConfig` 那份 JSON。
 * 常用项页每项对应 JSON 里一棵子树，拨开关/填空 = 写入或删除
 * 该子树，源码页看到的就是同一份。未知字段一字不动；清单项被
 * 手写成认不出的形状时该项报 [ItemState.Customized]，界面置灰
 * 显示「已在源码中自定义」，不猜、不覆盖。
 *
 * 清单只收设置页没有的项（防重复入口）：hosts 映射、DNS 缓存
 * 模式/容量、ECS、TUN 排除网段/UDP 超时/严格路由、保存
 * FakeIP/DNS 缓存、NTP、日志时间戳。
 *
 * TUN 三项写 `+inbounds` 前插一条只有 type/tag/这三项的 tun
 * 段——合并时 Util.mergeMap 按 tag 把它并进生成的 tun-in，
 * 不顶掉 mixed、也不产生第二个 TUN；仅代理模式没有 tun-in
 * 时这条补丁被合并层丢弃（见 Util.mergeMap 注释）。其中
 * route_exclude_address 在 Android 上靠平台层落实：Rift 的
 * VpnService 不读核心传来的 tun options、路由是自己 addRoute
 * 的，所以排除网段由 VpnService 读本模型 [tunExcludeAddress]
 * 后做路由相减（TunExcludeRoutes），只写 JSON 不生效。
 * strict_route 在 Android 上核心未实现（SFA 功能表同口径），
 * 开关只把字段写进配置，界面小字明示。
 */
object CustomConfigItems {

    /** hosts 服务器保留 tag：与生成的 dns-remote/direct/local/fake 不撞。 */
    const val HOSTS_TAG = "dns-hosts-rift"

    /** 生成的 TUN 入站 tag（ConfigBuilder 写死）。 */
    const val TUN_TAG = "tun-in"

    sealed interface ItemState<out T> {
        data class Value<T>(val value: T) : ItemState<T>
        data object Customized : ItemState<Nothing>
    }

    enum class DnsCacheMode { DEFAULT, OFF, INDEPENDENT }

    data class HostEntry(val domain: String, val ips: List<String>)

    data class NtpConfig(
        val server: String,
        val port: Int?,
        val intervalMinutes: Int?,
        val enabled: Boolean,
    )

    /**
     * 解析存量 JSON。空白 = 空文档；解析失败或顶层不是对象
     * 返回 null（界面整页置灰、引导去源码页修，不猜）。
     */
    fun parse(text: String): CustomConfigDocument? {
        if (text.isBlank()) return CustomConfigDocument(JSONObject())
        // 重复键/尾随垃圾 JSONObject 会静默吞掉（重复键后值盖
        // 前值、尾随内容直接忽略），先过严格检查再解析，不让
        // 常用项页把一份会被改写的文本当正常文档显示。
        if (strictJsonError(text) != null) return null
        return try {
            CustomConfigDocument(JSONObject(text))
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 严格 JSON 检查：重复键、尾随垃圾、非法转义/数字一律报
     * 错（返回中文原因，合法返回 null）。JSONObject 对重复键
     * 取后值、对尾随内容不闻不问，保存格式化会静默丢掉先写
     * 的那份/尾巴——保存、格式化、粘贴自动格式化前都先过这
     * 道，拦截明示，不静默改写用户文本。只判语法与重复键，
     * 顶层是不是对象由调用方另判。
     */
    fun strictJsonError(text: String): String? =
        StrictJsonChecker(text).check()

    /** 递归下降严格 JSON 校验器（见 [strictJsonError]）。 */
    private class StrictJsonChecker(private val text: String) {
        private var pos = 0

        fun check(): String? {
            if (text.isBlank()) return "内容为空"
            return try {
                skipWhitespace()
                value(0)
                skipWhitespace()
                if (pos != text.length) fail("JSON 后面有多余内容")
                null
            } catch (e: StrictJsonException) {
                e.message
            }
        }

        private class StrictJsonException(message: String) : Exception(message)

        private fun fail(reason: String): Nothing =
            throw StrictJsonException("$reason（第 ${pos + 1} 个字符附近）")

        private fun skipWhitespace() {
            while (pos < text.length && text[pos] in " \t\r\n") pos++
        }

        private fun peek(): Char =
            if (pos < text.length) text[pos] else fail("JSON 不完整")

        private fun value(depth: Int) {
            if (depth > 512) fail("JSON 嵌套太深")
            when (peek()) {
                '{' -> obj(depth)
                '[' -> array(depth)
                '"' -> string()
                't' -> literal("true")
                'f' -> literal("false")
                'n' -> literal("null")
                '-', in '0'..'9' -> number()
                else -> fail("JSON 语法错误")
            }
        }

        private fun obj(depth: Int) {
            pos++ // {
            skipWhitespace()
            val keys = HashSet<String>()
            if (peek() == '}') {
                pos++
                return
            }
            while (true) {
                skipWhitespace()
                if (peek() != '"') fail("对象键必须是字符串")
                val key = string()
                if (!keys.add(key)) fail("重复的键「$key」")
                skipWhitespace()
                if (peek() != ':') fail("对象键后缺少冒号")
                pos++
                skipWhitespace()
                value(depth + 1)
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return
                    }
                    else -> fail("对象里缺少逗号")
                }
            }
        }

        private fun array(depth: Int) {
            pos++ // [
            skipWhitespace()
            if (peek() == ']') {
                pos++
                return
            }
            while (true) {
                skipWhitespace()
                value(depth + 1)
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return
                    }
                    else -> fail("数组里缺少逗号")
                }
            }
        }

        /** 解析字符串并返回解码值（重复键按解码后比对，\u 转义同键也算重复）。 */
        private fun string(): String {
            pos++ // opening quote
            val out = StringBuilder()
            while (true) {
                if (pos >= text.length) fail("字符串没有闭合")
                val ch = text[pos++]
                when {
                    ch == '"' -> return out.toString()
                    ch == '\\' -> {
                        if (pos >= text.length) fail("字符串转义不完整")
                        when (val esc = text[pos++]) {
                            '"', '\\', '/' -> out.append(esc)
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                if (pos + 4 > text.length) fail("字符串转义不完整")
                                val hex = text.substring(pos, pos + 4)
                                val code = hex.toIntOrNull(16)
                                    ?: fail("字符串转义不合法")
                                out.append(code.toChar())
                                pos += 4
                            }
                            else -> fail("字符串转义不合法")
                        }
                    }
                    ch < ' ' -> fail("字符串里有控制字符")
                    else -> out.append(ch)
                }
            }
        }

        private fun literal(word: String) {
            if (!text.startsWith(word, pos)) fail("JSON 语法错误")
            pos += word.length
        }

        private fun number() {
            if (peek() == '-') pos++
            if (pos >= text.length) fail("数字不完整")
            when {
                text[pos] == '0' -> pos++
                text[pos] in '1'..'9' -> {
                    while (pos < text.length && text[pos].isDigit()) pos++
                }
                else -> fail("数字不合法")
            }
            if (pos < text.length && text[pos] == '.') {
                pos++
                if (pos >= text.length || !text[pos].isDigit()) fail("数字不合法")
                while (pos < text.length && text[pos].isDigit()) pos++
            }
            if (pos < text.length && (text[pos] == 'e' || text[pos] == 'E')) {
                pos++
                if (pos < text.length && (text[pos] == '+' || text[pos] == '-')) pos++
                if (pos >= text.length || !text[pos].isDigit()) fail("数字不合法")
                while (pos < text.length && text[pos].isDigit()) pos++
            }
        }
    }

    // ---- 格式校验（填空当场拦，不写进 JSON） ----

    fun isValidIp(value: String): Boolean {
        val v = value.trim()
        return isValidIpv4(v) || isValidIpv6(v)
    }

    fun isValidIpv4(value: String): Boolean {
        val parts = value.split('.')
        if (parts.size != 4) return false
        return parts.all { part ->
            part.isNotEmpty() && part.length <= 3 && part.all { it.isDigit() } &&
                (part.length == 1 || part[0] != '0') && part.toInt() in 0..255
        }
    }

    fun isValidIpv6(value: String): Boolean {
        if (!value.contains(':')) return false
        // 先卡字符集，防 InetAddress 把主机名拿去做 DNS 查询。
        if (!value.all { it in "0123456789abcdefABCDEF:." }) return false
        return try {
            InetAddress.getByName(value) is Inet6Address
        } catch (_: Exception) {
            false
        }
    }

    /** CIDR（须带 /前缀）；[allowBareIp] 时裸 IP 也算（ECS 用）。 */
    fun isValidCidr(value: String, allowBareIp: Boolean = false): Boolean =
        parseCidr(value, allowBareIp) != null

    /**
     * 解析 CIDR 为 (网络地址整数, 前缀长, 是否 IPv6)，地址位
     * 已按前缀掩掉主机位。非法返回 null。
     */
    fun parseCidr(value: String, allowBareIp: Boolean = false): Triple<BigInteger, Int, Boolean>? {
        val v = value.trim()
        val slash = v.lastIndexOf('/')
        val ipPart: String
        val prefix: Int
        if (slash < 0) {
            if (!allowBareIp || !isValidIp(v)) return null
            ipPart = v
            prefix = if (v.contains(':')) 128 else 32
        } else {
            ipPart = v.substring(0, slash)
            prefix = v.substring(slash + 1).toIntOrNull() ?: return null
            if (!isValidIp(ipPart)) return null
        }
        val isV6 = ipPart.contains(':')
        val bits = if (isV6) 128 else 32
        if (prefix !in 0..bits) return null
        val addr = try {
            BigInteger(1, InetAddress.getByName(ipPart).address)
        } catch (_: Exception) {
            return null
        }
        val hostBits = bits - prefix
        val network = if (hostBits == 0) addr else addr.shiftRight(hostBits).shiftLeft(hostBits)
        return Triple(network, prefix, isV6)
    }

    fun isValidDomain(value: String): Boolean {
        val v = value.trim().removeSuffix(".")
        if (v.isEmpty() || v.length > 253 || isValidIp(v)) return false
        return v.split('.').all { label ->
            label.isNotEmpty() && label.length <= 63 &&
                label.all { it.isLetterOrDigit() || it == '-' || it == '_' } &&
                !label.startsWith('-') && !label.endsWith('-')
        }
    }
}

/**
 * 一份可变的自定义配置文档。读方法返回 [CustomConfigItems.ItemState]，
 * 写方法假定调用方已确认该项不是 Customized（界面置灰保证），
 * 只动自己那棵子树，未知字段原样保留；删空的中间容器顺手剪掉
 * （语义不变，源码页不留空壳）。
 */
class CustomConfigDocument(val root: JSONObject) {

    private fun <T> value(v: T): CustomConfigItems.ItemState<T> = CustomConfigItems.ItemState.Value(v)
    private val customized: CustomConfigItems.ItemState<Nothing> = CustomConfigItems.ItemState.Customized

    fun isEmpty(): Boolean = root.length() == 0

    /** 落盘文本：空文档写空串（与未设置同义），否则 2 空格缩进。 */
    fun toJsonText(): String = if (isEmpty()) "" else root.toString(2)

    // ---- 通用子树导航 ----

    /** 取子对象：不存在返回 null；存在但不是对象返回 [NOT_OBJECT]。 */
    private fun childObject(parent: JSONObject, key: String): JSONObject? {
        if (!parent.has(key) || parent.isNull(key)) return null
        return parent.optJSONObject(key) ?: NOT_OBJECT
    }

    /** 取或建子对象（写路径）；已有非对象时返回 null 表示不可写。 */
    private fun ensureObject(parent: JSONObject, key: String): JSONObject? {
        val existing = childObject(parent, key)
        if (existing === NOT_OBJECT) return null
        if (existing != null) return existing
        val created = JSONObject()
        parent.put(key, created)
        return created
    }

    /** 子对象删空后剪掉，避免源码页留 `"dns": {}` 空壳。 */
    private fun prune(parent: JSONObject, key: String) {
        val child = parent.optJSONObject(key)
        if (child != null && child.length() == 0) parent.remove(key)
    }

    private fun boolField(obj: JSONObject, key: String): CustomConfigItems.ItemState<Boolean?> {
        if (!obj.has(key) || obj.isNull(key)) return value(null)
        val v = obj.opt(key)
        return if (v is Boolean) value(v) else customized
    }

    // ---- hosts 本地域名映射 ----

    /**
     * hosts 形状：`dns.+servers` 里一条保留 tag 的 hosts 服务器
     * （predefined 域名→IP 列表）+ `dns.+rules` 里一条只含
     * domain/server 的规则指向它。保留 tag 出现在别处（手写的
     * dns.servers 整表替换等）、规则与 predefined 对不上、任一
     * 列表形状怪，都算 Customized。
     */
    fun hosts(): CustomConfigItems.ItemState<List<CustomConfigItems.HostEntry>> {
        val dns = childObject(root, "dns")
        if (dns === NOT_OBJECT) return customized
        if (dns == null) return value(emptyList())

        // 整表替换 servers/rules 在场：合并时整表与 +servers/
        // +rules 谁生效取决于键序，hosts 条目可能被整表盖掉
        // 根本不进最终配置——显示已设是骗人，整项置灰已自定义，
        // 让用户去源码里二选一（同 TUN 整表 inbounds 口径）。
        if ((dns.has("servers") && !dns.isNull("servers")) ||
            (dns.has("rules") && !dns.isNull("rules"))
        ) {
            return customized
        }

        // 保留 tag 出现在整表替换的 servers 里：我们再前插会撞 tag。
        val plainServers = dns.opt("servers")
        if (plainServers is JSONArray) {
            for (i in 0 until plainServers.length()) {
                val entry = plainServers.optJSONObject(i)
                if (entry?.optString("tag") == CustomConfigItems.HOSTS_TAG) return customized
            }
        }

        val servers = dns.opt("+servers")
        val rules = dns.opt("+rules")
        if (servers != null && servers !is JSONArray) return customized
        if (rules != null && rules !is JSONArray) return customized

        var serverEntry: JSONObject? = null
        if (servers is JSONArray) {
            for (i in 0 until servers.length()) {
                val entry = servers.optJSONObject(i) ?: return customized
                if (entry.optString("tag") == CustomConfigItems.HOSTS_TAG) {
                    if (serverEntry != null) return customized
                    serverEntry = entry
                }
            }
        }
        var ruleEntry: JSONObject? = null
        if (rules is JSONArray) {
            for (i in 0 until rules.length()) {
                val entry = rules.optJSONObject(i) ?: return customized
                if (entry.optString("server") == CustomConfigItems.HOSTS_TAG) {
                    if (ruleEntry != null) return customized
                    ruleEntry = entry
                }
            }
        }
        if (serverEntry == null && ruleEntry == null) return value(emptyList())
        if (serverEntry == null || ruleEntry == null) return customized
        if (serverEntry.optString("type") != "hosts") return customized
        // 服务器条目只认 type/tag/predefined 三键，多键是手写扩展。
        if (serverEntry.keys().asSequence().any { it !in setOf("type", "tag", "predefined") }) {
            return customized
        }
        val predefined = serverEntry.optJSONObject("predefined") ?: return customized
        val entries = mutableListOf<CustomConfigItems.HostEntry>()
        for (domain in predefined.keys()) {
            if (!CustomConfigItems.isValidDomain(domain)) return customized
            val ips = when (val raw = predefined.opt(domain)) {
                is String -> listOf(raw)
                is JSONArray -> (0 until raw.length()).map {
                    raw.opt(it) as? String ?: return customized
                }
                else -> return customized
            }
            if (ips.isEmpty() || ips.any { !CustomConfigItems.isValidIp(it) }) return customized
            entries.add(CustomConfigItems.HostEntry(domain, ips))
        }
        // 规则只认 domain/server 两键，域名集须与 predefined 一致。
        if (ruleEntry.keys().asSequence().any { it !in setOf("domain", "server") }) {
            return customized
        }
        val ruleDomains = when (val raw = ruleEntry.opt("domain")) {
            is String -> listOf(raw)
            is JSONArray -> (0 until raw.length()).map {
                raw.opt(it) as? String ?: return customized
            }
            else -> return customized
        }
        if (ruleDomains.toSet() != entries.map { it.domain }.toSet()) return customized
        return value(entries.sortedBy { it.domain })
    }

    fun setHosts(entries: List<CustomConfigItems.HostEntry>) {
        // 整表 servers/rules 在场时 hosts() 已置灰，写路径再守
        // 一道：不往会被整表盖掉的位置写假设置。
        if (hosts() is CustomConfigItems.ItemState.Customized) return
        val dns = ensureObject(root, "dns") ?: return
        // 先摘掉旧的保留条目（其它手写条目原样保留）。
        removeTaggedEntry(dns, "+servers", "tag", CustomConfigItems.HOSTS_TAG)
        removeTaggedEntry(dns, "+rules", "server", CustomConfigItems.HOSTS_TAG)
        if (entries.isNotEmpty()) {
            val predefined = JSONObject()
            entries.forEach { entry ->
                predefined.put(entry.domain, JSONArray(entry.ips))
            }
            val server = JSONObject()
                .put("type", "hosts")
                .put("tag", CustomConfigItems.HOSTS_TAG)
                .put("predefined", predefined)
            prependEntry(dns, "+servers", server)
            val rule = JSONObject()
                .put("domain", JSONArray(entries.map { it.domain }))
                .put("server", CustomConfigItems.HOSTS_TAG)
            prependEntry(dns, "+rules", rule)
        }
        prune(dns, "+servers")
        prune(dns, "+rules")
        prune(root, "dns")
    }

    private fun removeTaggedEntry(parent: JSONObject, listKey: String, field: String, tag: String) {
        val list = parent.optJSONArray(listKey) ?: return
        for (i in list.length() - 1 downTo 0) {
            if (list.optJSONObject(i)?.optString(field) == tag) list.remove(i)
        }
        if (list.length() == 0) parent.remove(listKey)
    }

    private fun prependEntry(parent: JSONObject, listKey: String, entry: JSONObject) {
        val existing = parent.optJSONArray(listKey)
        val list = JSONArray()
        list.put(entry)
        if (existing != null) {
            for (i in 0 until existing.length()) list.put(existing.opt(i))
        }
        parent.put(listKey, list)
    }

    // ---- DNS 缓存模式 / 容量 / ECS ----

    /**
     * 生成配置恒写 independent_cache=true（1.14 起独立缓存已是
     * 核心默认行为、该字段已弃用待 1.16 移除），所以「默认」=
     * 两键都不写；「关闭」显式 disable_cache=true 并把
     * independent_cache 压回 false，免得两键打架靠核心猜；
     * 「独立缓存」显式写 true。两键同 true 是手写矛盾形状，
     * 置灰不猜。
     */
    fun dnsCacheMode(): CustomConfigItems.ItemState<CustomConfigItems.DnsCacheMode> {
        val dns = childObject(root, "dns")
        if (dns === NOT_OBJECT) return customized
        if (dns == null) return value(CustomConfigItems.DnsCacheMode.DEFAULT)
        val disable = when (val s = boolField(dns, "disable_cache")) {
            is CustomConfigItems.ItemState.Value -> s.value
            else -> return customized
        }
        val independent = when (val s = boolField(dns, "independent_cache")) {
            is CustomConfigItems.ItemState.Value -> s.value
            else -> return customized
        }
        return when {
            disable == true && independent == true -> customized
            disable == true -> value(CustomConfigItems.DnsCacheMode.OFF)
            independent == true -> value(CustomConfigItems.DnsCacheMode.INDEPENDENT)
            else -> value(CustomConfigItems.DnsCacheMode.DEFAULT)
        }
    }

    fun setDnsCacheMode(mode: CustomConfigItems.DnsCacheMode) {
        val dns = ensureObject(root, "dns") ?: return
        when (mode) {
            CustomConfigItems.DnsCacheMode.DEFAULT -> {
                dns.remove("disable_cache")
                dns.remove("independent_cache")
            }
            CustomConfigItems.DnsCacheMode.OFF -> {
                dns.put("disable_cache", true)
                dns.put("independent_cache", false)
            }
            CustomConfigItems.DnsCacheMode.INDEPENDENT -> {
                dns.remove("disable_cache")
                dns.put("independent_cache", true)
            }
        }
        prune(root, "dns")
    }

    /** DNS 缓存容量（条）：null = 未设走核心默认（<1024 核心忽略）。 */
    fun dnsCacheCapacity(): CustomConfigItems.ItemState<Int?> {
        val dns = childObject(root, "dns")
        if (dns === NOT_OBJECT) return customized
        if (dns == null || !dns.has("cache_capacity") || dns.isNull("cache_capacity")) {
            return value(null)
        }
        val raw = dns.opt("cache_capacity")
        val number = (raw as? Number)?.toLong() ?: return customized
        if (number <= 0 || number > Int.MAX_VALUE || (raw is Double && raw % 1 != 0.0)) {
            return customized
        }
        return value(number.toInt())
    }

    fun setDnsCacheCapacity(capacity: Int?) {
        val dns = ensureObject(root, "dns") ?: return
        if (capacity == null) dns.remove("cache_capacity") else dns.put("cache_capacity", capacity)
        prune(root, "dns")
    }

    /** ECS 客户端子网：null = 未设。 */
    fun dnsClientSubnet(): CustomConfigItems.ItemState<String?> {
        val dns = childObject(root, "dns")
        if (dns === NOT_OBJECT) return customized
        if (dns == null || !dns.has("client_subnet") || dns.isNull("client_subnet")) {
            return value(null)
        }
        val raw = dns.opt("client_subnet") as? String ?: return customized
        if (!CustomConfigItems.isValidCidr(raw, allowBareIp = true)) return customized
        return value(raw)
    }

    fun setDnsClientSubnet(subnet: String?) {
        val dns = ensureObject(root, "dns") ?: return
        if (subnet.isNullOrBlank()) dns.remove("client_subnet") else dns.put("client_subnet", subnet)
        prune(root, "dns")
    }

    // ---- TUN 三项（+inbounds 补丁段） ----

    /**
     * 定位 +inbounds 里的 tun-in 补丁条目。返回 Pair(条目, 是否怪形状)：
     * 条目可为 null（未设）。`inbounds` 整表替换在场、+inbounds 非
     * 列表、条目非对象、tun-in 重复、type 不是 tun，都算怪形状——
     * 整表替换时补丁可能并不到任何入站上，显示已设是骗人。
     * 条目带三项之外的键（如手写 mtu）不算怪：写时只动自己那键。
     */
    private fun tunPatchEntry(): Pair<JSONObject?, Boolean> {
        if (root.has("inbounds") && !root.isNull("inbounds")) return null to true
        val list = root.opt("+inbounds") ?: return null to false
        if (list !is JSONArray) return null to true
        var found: JSONObject? = null
        for (i in 0 until list.length()) {
            val entry = list.optJSONObject(i) ?: return null to true
            if (entry.optString("tag") == CustomConfigItems.TUN_TAG) {
                if (found != null) return null to true
                if (entry.has("type") && entry.optString("type") != "tun") return null to true
                found = entry
            }
        }
        return found to false
    }

    private fun ensureTunPatchEntry(): JSONObject? {
        val (existing, weird) = tunPatchEntry()
        if (weird) return null
        if (existing != null) return existing
        val entry = JSONObject()
            .put("type", "tun")
            .put("tag", CustomConfigItems.TUN_TAG)
        prependEntry(root, "+inbounds", entry)
        return entry
    }

    /** 补丁条目只剩 type/tag 时整条摘掉，+inbounds 空了剪掉。 */
    private fun pruneTunPatch() {
        val (entry, _) = tunPatchEntry()
        if (entry != null && entry.keys().asSequence().all { it == "type" || it == "tag" }) {
            removeTaggedEntry(root, "+inbounds", "tag", CustomConfigItems.TUN_TAG)
        }
        val list = root.optJSONArray("+inbounds")
        if (list != null && list.length() == 0) root.remove("+inbounds")
    }

    fun tunExcludeAddress(): CustomConfigItems.ItemState<List<String>> {
        val (entry, weird) = tunPatchEntry()
        if (weird) return customized
        if (entry == null || !entry.has("route_exclude_address")) return value(emptyList())
        val cidrs = when (val raw = entry.opt("route_exclude_address")) {
            is String -> listOf(raw)
            is JSONArray -> (0 until raw.length()).map {
                raw.opt(it) as? String ?: return customized
            }
            else -> return customized
        }
        if (cidrs.any { !CustomConfigItems.isValidCidr(it) }) return customized
        return value(cidrs)
    }

    fun setTunExcludeAddress(cidrs: List<String>) {
        val entry = ensureTunPatchEntry() ?: return
        // 主机位规范化到网络地址（270 审核）：平台相减本就掩码，
        // 但写进核心的 route_exclude_address 带主机位可能被
        // sing-tun 拒，校验构建又看不到 TUN 补丁段，写入时先掩。
        val normalized = cidrs.mapNotNull { TunExcludeRoutes.parse(it)?.toText() }
            .distinct()
        if (normalized.isEmpty()) entry.remove("route_exclude_address")
        else entry.put("route_exclude_address", JSONArray(normalized))
        pruneTunPatch()
    }

    /**
     * 平台层落实排除网段时读的生效值：优先 +inbounds 补丁，
     * 其次源码手写的 inbounds 整表里 tun-in 的
     * route_exclude_address。怪形状/解析失败一律返回空——
     * 核心那边会先拒掉坏配置，平台层不猜、不崩 VPN 启动。
     */
    fun effectiveTunExcludeAddress(): List<String> {
        (tunExcludeAddress() as? CustomConfigItems.ItemState.Value)?.value
            ?.takeIf { it.isNotEmpty() }?.let { return it }
        val inbounds = root.optJSONArray("inbounds") ?: return emptyList()
        for (i in 0 until inbounds.length()) {
            val entry = inbounds.optJSONObject(i) ?: continue
            if (entry.optString("tag") != CustomConfigItems.TUN_TAG) continue
            val cidrs = when (val raw = entry.opt("route_exclude_address")) {
                is String -> listOf(raw)
                is JSONArray -> (0 until raw.length()).mapNotNull { raw.opt(it) as? String }
                else -> emptyList()
            }
            return cidrs.filter { CustomConfigItems.isValidCidr(it) }
        }
        return emptyList()
    }

    /** UDP 超时（秒）：null = 未设走核心默认。 */
    fun tunUdpTimeoutSeconds(): CustomConfigItems.ItemState<Int?> {
        val (entry, weird) = tunPatchEntry()
        if (weird) return customized
        if (entry == null || !entry.has("udp_timeout") || entry.isNull("udp_timeout")) {
            return value(null)
        }
        val seconds = when (val raw = entry.opt("udp_timeout")) {
            is String -> parseDurationSeconds(raw)
            // 数字形是核心 duration 的纳秒整数，手写才有。
            is Number -> raw.toLong().takeIf { it > 0 && it % 1_000_000_000L == 0L }
                ?.div(1_000_000_000L)?.toInt()
            else -> null
        } ?: return customized
        if (seconds <= 0) return customized
        return value(seconds)
    }

    fun setTunUdpTimeoutSeconds(seconds: Int?) {
        val entry = ensureTunPatchEntry() ?: return
        if (seconds == null) entry.remove("udp_timeout")
        else entry.put("udp_timeout", "${seconds}s")
        pruneTunPatch()
    }

    /** 解析 "300s" / "5m" / "1m30s" / "1h" 形 duration 为秒。 */
    private fun parseDurationSeconds(raw: String): Int? {
        val v = raw.trim()
        if (v.isEmpty()) return null
        var rest = v
        var total = 0L
        val pattern = Regex("^(\\d+)(h|m|s)")
        while (rest.isNotEmpty()) {
            val match = pattern.find(rest) ?: return null
            val amount = match.groupValues[1].toLongOrNull() ?: return null
            total += amount * when (match.groupValues[2]) {
                "h" -> 3600
                "m" -> 60
                else -> 1
            }
            rest = rest.substring(match.value.length)
        }
        return total.takeIf { it in 1..Int.MAX_VALUE }?.toInt()
    }

    fun tunStrictRoute(): CustomConfigItems.ItemState<Boolean> {
        val (entry, weird) = tunPatchEntry()
        if (weird) return customized
        if (entry == null) return value(false)
        return when (val s = boolField(entry, "strict_route")) {
            is CustomConfigItems.ItemState.Value -> value(s.value ?: false)
            else -> customized
        }
    }

    fun setTunStrictRoute(enabled: Boolean) {
        val entry = ensureTunPatchEntry() ?: return
        if (enabled) entry.put("strict_route", true) else entry.remove("strict_route")
        pruneTunPatch()
    }

    // ---- 保存 FakeIP / DNS 缓存 ----

    /**
     * 生成配置恒写 store_fakeip=true / store_dns=true，所以
     * 开关默认开、拨关才写 false、拨回开删键恢复生成值。
     * 字段名用 store_dns（1.14 起 store_rdrc 已弃用、1.16 移除，
     * 生成配置同口径）；手写 store_rdrc 在场时保存 DNS 一项
     * 置灰，不与旧字段打架。cache_file 被手写 enabled=false
     * 时两项都置灰（开关拨了也不生效）。
     */
    private fun cacheFileObject(): Pair<JSONObject?, Boolean> {
        val experimental = childObject(root, "experimental")
        if (experimental === NOT_OBJECT) return null to true
        if (experimental == null) return null to false
        val cacheFile = childObject(experimental, "cache_file")
        if (cacheFile === NOT_OBJECT) return null to true
        if (cacheFile != null && cacheFile.opt("enabled") == false) return null to true
        return cacheFile to false
    }

    private fun storeToggle(key: String, legacyKey: String? = null): CustomConfigItems.ItemState<Boolean> {
        val (cacheFile, weird) = cacheFileObject()
        if (weird) return customized
        if (cacheFile == null) return value(true)
        if (legacyKey != null && cacheFile.has(legacyKey) && !cacheFile.isNull(legacyKey)) {
            return customized
        }
        return when (val s = boolField(cacheFile, key)) {
            is CustomConfigItems.ItemState.Value -> value(s.value ?: true)
            else -> customized
        }
    }

    private fun setStoreToggle(key: String, enabled: Boolean) {
        val experimental = ensureObject(root, "experimental") ?: return
        val cacheFile = ensureObject(experimental, "cache_file") ?: return
        if (enabled) cacheFile.remove(key) else cacheFile.put(key, false)
        prune(experimental, "cache_file")
        prune(root, "experimental")
    }

    fun storeFakeIp(): CustomConfigItems.ItemState<Boolean> = storeToggle("store_fakeip")
    fun setStoreFakeIp(enabled: Boolean) = setStoreToggle("store_fakeip", enabled)

    fun storeDns(): CustomConfigItems.ItemState<Boolean> = storeToggle("store_dns", legacyKey = "store_rdrc")
    fun setStoreDns(enabled: Boolean) = setStoreToggle("store_dns", enabled)

    // ---- NTP ----

    /**
     * NTP 段：null = 未设。只认 enabled/server/server_port/
     * interval 四键的形状可读写（写时保留其它键）；server 缺失
     * 或类型怪、端口/间隔认不出，置灰。
     */
    fun ntp(): CustomConfigItems.ItemState<CustomConfigItems.NtpConfig?> {
        val ntp = childObject(root, "ntp")
        if (ntp === NOT_OBJECT) return customized
        if (ntp == null) return value(null)
        val server = ntp.opt("server") as? String ?: return customized
        if (server.isBlank()) return customized
        val enabled = when (val s = boolField(ntp, "enabled")) {
            is CustomConfigItems.ItemState.Value -> s.value ?: true
            else -> return customized
        }
        val port = if (!ntp.has("server_port") || ntp.isNull("server_port")) null else {
            val raw = (ntp.opt("server_port") as? Number)?.toLong() ?: return customized
            if (raw !in 1..65535) return customized
            raw.toInt()
        }
        val intervalMinutes = if (!ntp.has("interval") || ntp.isNull("interval")) null else {
            val raw = ntp.opt("interval") as? String ?: return customized
            val seconds = parseDurationSeconds(raw) ?: return customized
            if (seconds % 60 != 0) return customized
            seconds / 60
        }
        return value(CustomConfigItems.NtpConfig(server, port, intervalMinutes, enabled))
    }

    fun setNtp(config: CustomConfigItems.NtpConfig?) {
        if (config == null) {
            // 清空只删本项认得的四键：ntp 段里手写的未知字段
            // （detour 等）不是常用项写的，不能顺手整段删掉。
            // 删完段空了才剪掉空壳；剩未知字段时 ntp() 因缺
            // server 置灰已自定义，明示不假装已清空。
            val ntp = childObject(root, "ntp")
            if (ntp != null && ntp !== NOT_OBJECT) {
                ntp.remove("enabled")
                ntp.remove("server")
                ntp.remove("server_port")
                ntp.remove("interval")
                prune(root, "ntp")
            }
            return
        }
        val ntp = ensureObject(root, "ntp") ?: return
        ntp.put("enabled", config.enabled)
        ntp.put("server", config.server)
        config.port?.let { ntp.put("server_port", it) } ?: ntp.remove("server_port")
        config.intervalMinutes?.let { ntp.put("interval", "${it}m") }
            ?: ntp.remove("interval")
    }

    // ---- 日志时间戳 ----

    fun logTimestamp(): CustomConfigItems.ItemState<Boolean> {
        val log = childObject(root, "log")
        if (log === NOT_OBJECT) return customized
        if (log == null) return value(false)
        return when (val s = boolField(log, "timestamp")) {
            is CustomConfigItems.ItemState.Value -> value(s.value ?: false)
            else -> customized
        }
    }

    fun setLogTimestamp(enabled: Boolean) {
        val log = ensureObject(root, "log") ?: return
        if (enabled) log.put("timestamp", true) else log.remove("timestamp")
        prune(root, "log")
    }

    private companion object {
        /** childObject 的「存在但不是对象」哨兵。 */
        val NOT_OBJECT: JSONObject = JSONObject()
    }
}
