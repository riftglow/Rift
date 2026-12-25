package light.rift.fmt.naive

import light.rift.fmt.ProxyLink
import light.rift.fmt.encodeQueryValue
import light.rift.fmt.encodeUserinfo
import light.rift.fmt.hostForLink
import light.rift.fmt.requireLinkPort
import light.rift.ktx.urlSafe

// URI 格式: naive+https://user:pass@server:port?sni=...#name
//           naive+quic://...（HTTP/3）；naive:// 等同 naive+https。
// 解析与导出为 Rift 自有实现，走 ProxyLink 拆解器；端口缺省 443，
// 导出恒显式写端口。query 参数名与同行（NekoBox/OwnBox）导出一致：
// sni / cert / extra-headers / insecure-concurrency；udp-over-tcp
// 为 Rift 扩展（同行链接无此项，缺省关）。
fun parseNaive(url: String): NaiveBean {
    val link = ProxyLink.parse(url, defaultPort = 443)
        ?.takeIf { it.scheme in setOf("naive", "naive+https", "naive+quic") }
        ?: error("Invalid naive URL: $url")
    return NaiveBean().apply {
        proto = if (link.scheme == "naive+quic") "quic" else "https"
        serverAddress = link.host
        serverPort = link.port
        username = link.username
        password = link.password
        name = link.fragment ?: ""

        link.queryParameter("sni")?.let { sni = it }
        link.queryParameter("cert")?.let { certificates = it }
        // 同行导出把换行写成字面 \r\n 序列，读回时还原成真换行。
        link.queryParameter("extra-headers")?.let {
            extraHeaders = it.replace("\\r\\n", "\n").replace("\r\n", "\n")
        }
        link.queryParameter("insecure-concurrency")?.toIntOrNull()
            ?.let { insecureConcurrency = it.coerceAtLeast(0) }
        link.queryParameter("udp-over-tcp")?.let {
            udpOverTcp = it == "1" || it.equals("true", ignoreCase = true)
        }
        initializeDefaultValues()
    }
}

fun NaiveBean.toUri(): String {
    val params = mutableListOf<Pair<String, String>>()
    if (!sni.isNullOrBlank()) params.add("sni" to sni)
    if (!certificates.isNullOrBlank()) params.add("cert" to certificates)
    if (!extraHeaders.isNullOrBlank()) {
        params.add("extra-headers" to extraHeaders.replace("\n", "\\r\\n"))
    }
    if ((insecureConcurrency ?: 0) > 0) {
        params.add("insecure-concurrency" to insecureConcurrency.toString())
    }
    if (udpOverTcp == true) params.add("udp-over-tcp" to "true")

    val scheme = if (proto?.trim()?.lowercase() == "quic") "naive+quic" else "naive+https"
    val out = StringBuilder("$scheme://")
    if (!username.isNullOrBlank() || !password.isNullOrBlank()) {
        out.append(encodeUserinfo(username ?: ""))
        if (!password.isNullOrBlank()) {
            out.append(':').append(encodeUserinfo(password))
        }
        out.append('@')
    }
    out.append(hostForLink(serverAddress)).append(':')
        .append(requireLinkPort(serverPort))
    if (params.isNotEmpty()) {
        out.append(
            params.joinToString("&", prefix = "?") {
                "${it.first}=${encodeQueryValue(it.second)}"
            }
        )
    }
    if (!name.isNullOrBlank()) out.append('#').append(name.urlSafe())
    return out.toString()
}

/**
 * Clash/mihomo naive 节点 → NaiveBean。字段口径对 mihomo
 * NaiveOption：protocol（https/quic）、insecure-concurrency、
 * extra-headers（mihomo 是 CRLF 分隔的字符串，个别面板写
 * Map，两种都读）、ca（PEM 文本 → certificates）。
 * udp 是 mihomo 通用开关，naive 出站不实现 UDP、写了也不
 * 生效，不能映射成 UDP over TCP——那会把 UDP 流量塞给
 * 不支持 UoT 的 naive 服务端黑洞掉；只有显式
 * udp-over-tcp: true（sing-box 语义，个别 Clash 客户端
 * 同款）才开 UoT。非法 protocol / insecure-concurrency
 * （含字符串形非法值）原样留给 validateBean 点名跳过，
 * 不静默改写。字符串字段只认字符串（凭据/名称容忍 YAML
 * 未加引号的数字标量）：Map/List/Boolean 这类非字符串
 * 不 toString 成垃圾串进库，置空后由 validateBean 点名
 * （server 空、protocol 非法等）。
 * mihomo 的 ech-opts / idle-timeout / tunnel-timeout
 * 核心 naive 出站没有对应字段，Bean 存不下：非空时记
 * [skipped] 明示丢弃（同 MASQUE dropped 口径），节点
 * 照常导入，不静默当没写过。
 */
fun parseClashNaive(
    proxy: Map<String, Any?>,
    skipped: MutableList<String>? = null,
): NaiveBean {
    fun boolValue(raw: Any?): Boolean? = when (raw) {
        is Boolean -> raw
        is String -> when (raw.trim().lowercase()) {
            "true", "1" -> true
            "false", "0" -> false
            else -> null
        }
        is Number -> raw.toInt() != 0
        else -> null
    }
    // 只认字符串；数字标量是 YAML 未加引号的合法写法
    // （password: 123456），allowNumber 的字段才收。
    fun stringValue(raw: Any?, allowNumber: Boolean = false): String =
        when (raw) {
            is String -> raw
            is Number -> if (allowNumber) raw.toString() else ""
            else -> ""
        }
    if (skipped != null) {
        // 空值（null/空串/空 Map/空 List）视同没写，不记账；
        // 非空明示丢弃，标签用节点名、没有用 naive。
        val dropped = listOf(
            "ech-opts", "idle-timeout", "tunnel-timeout",
        ).filter { field ->
            when (val raw = proxy[field]) {
                null -> false
                is String -> raw.isNotBlank()
                is Map<*, *> -> raw.isNotEmpty()
                is List<*> -> raw.isNotEmpty()
                else -> true
            }
        }
        if (dropped.isNotEmpty()) {
            val label = stringValue(proxy["name"], allowNumber = true)
                .ifBlank { "naive" }
            skipped.add(
                "$label ${dropped.joinToString("/")} (not imported)"
            )
        }
    }
    return NaiveBean().apply {
        name = stringValue(proxy["name"], allowNumber = true)
        serverAddress = if (proxy["server"] != null && proxy["server"] !is String) "invalid host" else stringValue(proxy["server"])
        serverPort = (proxy["port"] as? Number)?.toInt()
            ?: (proxy["port"] as? String)?.trim()?.toIntOrNull() ?: 443
        username = stringValue(proxy["username"], allowNumber = true)
        password = stringValue(proxy["password"], allowNumber = true)
        sni = stringValue(proxy["sni"])
        // protocol 优先；没写时认 quic: true 的面板写法。
        // 写了但非字符串是非法值：置空让 validateBean 点名，
        // 不静默回退 https 把坏节点当好节点导入。
        val protocolRaw = proxy["protocol"]
        proto = when {
            protocolRaw == null ->
                if (boolValue(proxy["quic"]) == true) "quic" else "https"
            protocolRaw is String -> protocolRaw.trim().lowercase()
                .takeIf { it.isNotEmpty() }
                ?: if (boolValue(proxy["quic"]) == true) {
                    "quic"
                } else {
                    "https"
                }
            else -> "invalid"
        }
        when (val raw = proxy["insecure-concurrency"]) {
            null -> Unit
            // 浮点不截断：置负数让 validateBean 点名跳过。
            is Number -> insecureConcurrency =
                if (raw.toDouble() % 1.0 == 0.0) raw.toInt() else -1
            // 字符串形同口径：合法整数原样（含负数，validate
            // 点名）；"abc"/"2.5" 这类非法串置负数点名，
            // 不静默当 0 导入。空串视同没写。
            is String -> {
                val text = raw.trim()
                if (text.isNotEmpty()) {
                    insecureConcurrency = text.toIntOrNull() ?: -1
                }
            }
            else -> insecureConcurrency = -1
        }
        certificates = when (val raw = proxy["ca"]) {
            is String -> raw
            is List<*> -> raw.filterIsInstance<String>()
                .joinToString("\n")
            else -> ""
        }
        udpOverTcp = when (val raw = proxy["udp-over-tcp"]) {
            is Map<*, *> -> boolValue(raw["enabled"]) ?: false
            else -> boolValue(raw) ?: false
        }
        extraHeaders = when (val raw = proxy["extra-headers"]) {
            // mihomo 形：CRLF 分隔的 "Key: Value" 串；面板也
            // 可能把换行写成字面 \r\n 序列，一并还原。
            is String -> raw.replace("\\r\\n", "\n")
                .replace("\\n", "\n")
                .replace("\r\n", "\n").replace('\r', '\n')
                .trim('\n')
            is Map<*, *> -> raw.entries
                // 键只认字符串、值只认字符串/数字标量（列表
                // 逐项同口径），结构值不 toString 成垃圾头。
                .mapNotNull { (k, v) ->
                    val key = k as? String ?: return@mapNotNull null
                    val value = when (v) {
                        is String -> v
                        is Number -> v.toString()
                        is List<*> -> v.mapNotNull { item ->
                            when (item) {
                                is String -> item
                                is Number -> item.toString()
                                else -> null
                            }
                        }.joinToString(", ")
                        else -> return@mapNotNull null
                    }
                    "$key: $value"
                }
                .joinToString("\n")
            else -> ""
        }
        initializeDefaultValues()
    }
}
