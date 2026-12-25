package light.rift.fmt.sudoku

import light.rift.fmt.ProxyLink
import light.rift.fmt.encodeQueryValue
import light.rift.fmt.encodeUserinfo
import light.rift.fmt.hostForLink
import light.rift.fmt.percentDecode
import light.rift.fmt.requireLinkPort
import light.rift.ktx.urlSafe
import org.json.JSONArray
import org.json.JSONObject

// Sudoku v1（337）链接/Clash/JSON 导入与链接导出。
// 非法值口径照 333 Naive：枚举/数值原样或哨兵留给
// validateBean 点名跳过，不静默改写成默认值把坏节点当
// 好节点导入；布尔等无哨兵可用的字段记 importError，
// 同样由 validateBean 点名。带 server-key 的 v2 节点
// 明确跳过并点名不支持，不静默当 v1 导入。

private fun boolValue(raw: Any?): Boolean? = when (raw) {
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
// （key: 123456），allowNumber 的字段才收。
private fun stringValue(raw: Any?, allowNumber: Boolean = false): String =
    when (raw) {
        is String -> raw
        is Number -> if (allowNumber) raw.toString() else ""
        else -> ""
    }

/** 整数形：浮点/非法字符串不截断，置 -1 让 validateBean 点名。 */
private fun intValue(raw: Any?): Int? = when (raw) {
    null -> null
    is Number -> if (raw.toDouble() % 1.0 == 0.0) raw.toInt() else -1
    is String -> raw.trim().takeIf { it.isNotEmpty() }
        ?.let { it.toIntOrNull() ?: -1 }
    else -> -1
}

/** 枚举形：空串视同没写走默认；非字符串置哨兵点名。 */
private fun enumValue(raw: Any?, default: String): String = when (raw) {
    null -> default
    is String -> raw.trim().lowercase().takeIf { it.isNotEmpty() } ?: default
    else -> "invalid"
}

/**
 * 各导入路先归一成同一份字段表（键为内部名），再统一
 * 建 Bean，类型/哨兵口径只有一处。值保持原始类型，
 * 合法性判定在 buildSudokuBean 里做。
 */
private fun buildSudokuBean(f: Map<String, Any?>): SudokuBean {
    val bean = SudokuBean()
    fun markError(reason: String) {
        if (bean.importError.isEmpty()) bean.importError = reason
    }
    if (f["serverKey"] != null &&
        stringValue(f["serverKey"], allowNumber = true).isNotBlank()
    ) {
        markError("sudoku v2 (server-key) not supported")
    }
    bean.name = stringValue(f["name"], allowNumber = true)
    // server 非字符串置哨兵让 validateBean 点名（333 口径），
    // 缺失置空报 empty server，不默认 127.0.0.1。
    bean.serverAddress = when {
        f["server"] == null -> ""
        f["server"] !is String -> "invalid host"
        else -> f["server"] as String
    }
    bean.serverPort = intValue(f["port"]) ?: 0
    bean.key = stringValue(f["key"], allowNumber = true)
    bean.aeadMethod = enumValue(f["aeadMethod"], "chacha20-poly1305")
    bean.tableType = enumValue(f["tableType"], "prefer_entropy")
    bean.customTable = when (val raw = f["customTable"]) {
        null -> ""
        is String -> raw.trim().lowercase()
        else -> "invalid"
    }
    bean.customTables = when (val raw = f["customTables"]) {
        null -> ""
        is String -> raw.split('\n', ',', ';')
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
        is List<*> -> {
            if (raw.any { it !is String }) {
                markError("invalid sudoku custom-tables")
            }
            raw.filterIsInstance<String>()
                .map { it.trim().lowercase() }
                .filter { it.isNotEmpty() }
                .joinToString("\n")
        }
        else -> {
            markError("invalid sudoku custom-tables")
            ""
        }
    }
    // padding 只写一侧时按 mihomo ResolvePadding 补齐另一侧：
    // 只写 min=40 不该因默认 max=30 被判 max<min 跳过，
    // 只写 max=5 同理。两侧都写则原样，validateBean 把关。
    val paddingMin = intValue(f["paddingMin"])
    val paddingMax = intValue(f["paddingMax"])
    bean.paddingMin = paddingMin ?: 10
    bean.paddingMax = paddingMax ?: 30
    if (paddingMin != null && paddingMax == null &&
        bean.paddingMin in 0..100 && bean.paddingMax < bean.paddingMin
    ) {
        bean.paddingMax = bean.paddingMin
    }
    if (paddingMax != null && paddingMin == null &&
        bean.paddingMax in 0..100 && bean.paddingMin > bean.paddingMax
    ) {
        bean.paddingMin = bean.paddingMax
    }
    when (val raw = f["enablePureDownlink"]) {
        null -> Unit
        else -> boolValue(raw)?.let { bean.enablePureDownlink = it }
            ?: markError("invalid sudoku enable-pure-downlink")
    }
    bean.multiplex = when (val raw = f["multiplex"]) {
        // 个别面板写布尔：true=on、false=off。
        is Boolean -> if (raw) "on" else "off"
        else -> enumValue(raw, "off")
    }
    when (val raw = f["httpmaskDisable"]) {
        null -> Unit
        else -> boolValue(raw)?.let { bean.httpmaskDisable = it }
            ?: markError("invalid sudoku httpmask.disable")
    }
    bean.httpmaskMode = enumValue(f["httpmaskMode"], "legacy")
    bean.httpmaskTls = when (val raw = f["httpmaskTls"]) {
        null -> ""
        is Boolean -> raw.toString()
        is String -> when (raw.trim().lowercase()) {
            "" -> ""
            "true", "1" -> "true"
            "false", "0" -> "false"
            else -> "invalid"
        }
        else -> "invalid"
    }
    bean.httpmaskHost = when (val raw = f["httpmaskHost"]) {
        null -> ""
        is String -> raw.trim()
        is Number -> raw.toString()
        else -> {
            markError("invalid sudoku httpmask.host")
            ""
        }
    }
    bean.httpmaskPathRoot = when (val raw = f["httpmaskPathRoot"]) {
        null -> ""
        is String -> raw.trim()
        is Number -> raw.toString()
        else -> {
            markError("invalid sudoku httpmask.path-root")
            ""
        }
    }
    return bean
}

/**
 * Clash/mihomo sudoku 节点 → SudokuBean。字段口径对
 * mihomo SudokuOption：httpmask 对象（disable/mode/tls/
 * host/path-root，multiplex 写在里面时优先于顶层），
 * 兼容旧式 http-mask（布尔，true=启用）/disable-http-mask/
 * http-mask-mode/http-mask-tls/http-mask-host/path-root。
 * 不调 initializeDefaultValues：缺 server/port 要让
 * validateBean 点名，不能先默认成 127.0.0.1:443。
 */
fun parseClashSudoku(proxy: Map<String, Any?>): SudokuBean {
    val f = mutableMapOf<String, Any?>()
    f["name"] = proxy["name"]
    f["server"] = proxy["server"]
    f["port"] = proxy["port"]
    f["key"] = proxy["key"]
    f["serverKey"] = proxy["server-key"] ?: proxy["server_key"]
    f["aeadMethod"] = proxy["aead-method"] ?: proxy["aead"]
    f["tableType"] = proxy["table-type"] ?: proxy["ascii"]
    f["customTable"] = proxy["custom-table"]
    f["customTables"] = proxy["custom-tables"]
    f["paddingMin"] = proxy["padding-min"]
    f["paddingMax"] = proxy["padding-max"]
    f["enablePureDownlink"] = proxy["enable-pure-downlink"]
    f["multiplex"] = proxy["multiplex"]
    // 旧式平铺字段先垫底，httpmask 对象再覆盖。
    when (val raw = proxy["http-mask"]) {
        is Boolean -> f["httpmaskDisable"] = !raw
        is String -> boolValue(raw)?.let { f["httpmaskDisable"] = !it }
            ?: run { f["httpmaskDisable"] = raw }
        null -> Unit
        else -> f["httpmaskDisable"] = raw
    }
    proxy["disable-http-mask"]?.let { f["httpmaskDisable"] = it }
    f["httpmaskMode"] = proxy["http-mask-mode"]
    f["httpmaskTls"] = proxy["http-mask-tls"]
    f["httpmaskHost"] = proxy["http-mask-host"]
    f["httpmaskPathRoot"] = proxy["path-root"] ?: proxy["http-mask-path-root"]
    when (val mask = proxy["httpmask"]) {
        is Map<*, *> -> {
            @Suppress("UNCHECKED_CAST")
            val m = mask as Map<String, Any?>
            m["disable"]?.let { f["httpmaskDisable"] = it }
            m["mode"]?.let { f["httpmaskMode"] = it }
            m["tls"]?.let { f["httpmaskTls"] = it }
            m["host"]?.let { f["httpmaskHost"] = it }
            (m["path-root"] ?: m["path_root"])?.let {
                f["httpmaskPathRoot"] = it
            }
            // mihomo：httpmask.multiplex 优先于顶层 multiplex。
            m["multiplex"]?.let { f["multiplex"] = it }
        }
        is Boolean -> f["httpmaskDisable"] = !mask
        null -> Unit
        else -> f["httpmaskDisable"] = mask
    }
    return buildSudokuBean(f)
}

private fun jsonToAny(value: Any?): Any? = when (value) {
    null, JSONObject.NULL -> null
    is JSONArray -> (0 until value.length()).map { jsonToAny(value.opt(it)) }
    is JSONObject -> value.keys().asSequence()
        .associateWith { jsonToAny(value.opt(it)) }
    else -> value
}

/** host:port 拆分（IPv6 方括号形），端口缺失返回 null。 */
private fun splitHostPort(address: String): Pair<String, Int?> {
    val text = address.trim()
    if (text.startsWith("[")) {
        val close = text.indexOf(']')
        if (close > 0) {
            val host = text.substring(1, close)
            val port = text.substring(close + 1)
                .removePrefix(":").toIntOrNull()
            return host to port
        }
    }
    val colon = text.lastIndexOf(':')
    if (colon > 0) {
        val port = text.substring(colon + 1).toIntOrNull()
        if (port != null) return text.substring(0, colon) to port
    }
    return text to null
}

/**
 * sing-box JSON sudoku 出站条目 → SudokuBean（337）：
 * snake_case 字段，httpmask 对象；容忍 http_mask 形
 * （enabled 语义：对象在场且 enabled 没写 = 关，与
 * extended 文档一致）、官方配置的 aead/ascii 别名与
 * server_address（host:port）形，短链 JSON 也走这里。
 * detour 由调用方记 FrontLink，不在此处理。
 */
fun parseSingBoxSudoku(entry: JSONObject): SudokuBean {
    val f = mutableMapOf<String, Any?>()
    f["name"] = entry.opt("name")?.takeIf { it != JSONObject.NULL }
        ?: entry.opt("n")?.takeIf { it != JSONObject.NULL }
        ?: entry.opt("tag")?.takeIf { it != JSONObject.NULL }
    val serverAddress = entry.opt("server_address")
        ?.takeIf { it != JSONObject.NULL }
    if (serverAddress is String && serverAddress.isNotBlank()) {
        val (host, port) = splitHostPort(serverAddress)
        f["server"] = host
        f["port"] = port ?: entry.opt("server_port")
            ?.takeIf { it != JSONObject.NULL }
    } else {
        f["server"] = entry.opt("server")?.takeIf { it != JSONObject.NULL }
            ?: serverAddress
        f["port"] = entry.opt("server_port")?.takeIf { it != JSONObject.NULL }
    }
    f["key"] = entry.opt("key")?.takeIf { it != JSONObject.NULL }
    f["serverKey"] = entry.opt("server_key")?.takeIf { it != JSONObject.NULL }
        ?: entry.opt("server-key")?.takeIf { it != JSONObject.NULL }
    f["aeadMethod"] = entry.opt("aead_method")?.takeIf { it != JSONObject.NULL }
        ?: entry.opt("aead")?.takeIf { it != JSONObject.NULL }
    f["tableType"] = entry.opt("table_type")?.takeIf { it != JSONObject.NULL }
        ?: entry.opt("ascii")?.takeIf { it != JSONObject.NULL }
    f["customTable"] = entry.opt("custom_table")?.takeIf { it != JSONObject.NULL }
    f["customTables"] = jsonToAny(entry.opt("custom_tables"))
    f["paddingMin"] = entry.opt("padding_min")?.takeIf { it != JSONObject.NULL }
    f["paddingMax"] = entry.opt("padding_max")?.takeIf { it != JSONObject.NULL }
    f["enablePureDownlink"] = entry.opt("enable_pure_downlink")
        ?.takeIf { it != JSONObject.NULL }
    f["multiplex"] = entry.opt("multiplex")?.takeIf { it != JSONObject.NULL }
    val maskRaw = entry.opt("httpmask")?.takeIf { it != JSONObject.NULL }
    val maskAltRaw = entry.opt("http_mask")?.takeIf { it != JSONObject.NULL }
    val mask = (maskRaw as? JSONObject) ?: (maskAltRaw as? JSONObject)
    if (mask != null) {
        val disable = mask.opt("disable")?.takeIf { it != JSONObject.NULL }
        val enabled = mask.opt("enabled")?.takeIf { it != JSONObject.NULL }
        f["httpmaskDisable"] = when {
            disable != null -> disable
            enabled != null -> boolValue(enabled)?.let { !it } ?: enabled
            // http_mask 形对象在场没写 enabled = 关（extended
            // 文档）；httpmask 形没写 disable = 开（默认）。
            maskRaw == null -> true
            else -> null
        }
        f["httpmaskMode"] = mask.opt("mode")?.takeIf { it != JSONObject.NULL }
        f["httpmaskTls"] = mask.opt("tls")?.takeIf { it != JSONObject.NULL }
        f["httpmaskHost"] = mask.opt("host")?.takeIf { it != JSONObject.NULL }
        f["httpmaskPathRoot"] = mask.opt("path_root")
            ?.takeIf { it != JSONObject.NULL }
            ?: mask.opt("path-root")?.takeIf { it != JSONObject.NULL }
        mask.opt("multiplex")?.takeIf { it != JSONObject.NULL }
            ?.let { f["multiplex"] = it }
    } else if (maskRaw != null || maskAltRaw != null) {
        // httpmask 写了非对象（布尔除外由 buildSudokuBean
        // 的布尔判定兜）：原样进 disable 判定点名。
        val raw = maskRaw ?: maskAltRaw
        f["httpmaskDisable"] = if (raw is Boolean) !raw else raw
    }
    val bean = buildSudokuBean(f)
    // 官方服务端配置（mode=server）的 key 是主公钥，
    // 不是客户端私钥，导进来也连不上，点名跳过。
    if (entry.optString("mode").trim().lowercase() == "server" &&
        bean.importError.isEmpty()
    ) {
        bean.importError = "sudoku server config not importable"
    }
    return bean
}

// Base64 解码自带实现：minSdk 21 用不了 java.util.Base64，
// android.util.Base64 在 JVM 单测里是 stub。容忍标准与
// URL-safe 两种字母表、缺 padding、换行空白。
private fun decodeBase64(text: String): ByteArray? {
    val clean = text.filter { !it.isWhitespace() }
    if (clean.isEmpty()) return null
    fun value(c: Char): Int = when (c) {
        in 'A'..'Z' -> c - 'A'
        in 'a'..'z' -> c - 'a' + 26
        in '0'..'9' -> c - '0' + 52
        '+', '-' -> 62
        '/', '_' -> 63
        else -> -1
    }
    val out = java.io.ByteArrayOutputStream(clean.length * 3 / 4 + 3)
    var buffer = 0
    var bits = 0
    for (c in clean) {
        if (c == '=') break
        val v = value(c)
        if (v < 0) return null
        buffer = (buffer shl 6) or v
        bits += 6
        if (bits >= 8) {
            bits -= 8
            out.write((buffer shr bits) and 0xFF)
        }
    }
    return out.toByteArray()
}

/**
 * sudoku:// 链接两种形：
 * ① 官方短链 sudoku://<base64(JSON 配置)>，字段
 *    server_address/key/aead/ascii/padding_min/max/
 *    enable_pure_downlink/httpmask 等容忍读（parseSingBoxSudoku）；
 * ② query 形 sudoku://key@host:port?table_type=...#name，
 *    导出即此形。query 参数认 snake 与 hyphen 两种写法。
 */
fun parseSudoku(url: String): SudokuBean {
    val trimmed = url.trim()
    val schemeEnd = trimmed.indexOf("://")
    if (schemeEnd <= 0 ||
        trimmed.substring(0, schemeEnd).lowercase() != "sudoku"
    ) {
        error("Invalid sudoku URL: $url")
    }
    val rest = trimmed.substring(schemeEnd + 3)
    // 短链形：无 @、无 ?、无冒号（base64 字母表不含这些），
    // 解出来是 JSON 对象。# 后是节点名，覆盖 JSON 里的 n。
    val hash = rest.indexOf('#')
    val body = if (hash >= 0) rest.substring(0, hash) else rest
    if ('@' !in body && '?' !in body && ':' !in body) {
        val decoded = decodeBase64(body)
            ?.let { String(it, Charsets.UTF_8) }
        val json = decoded?.let {
            runCatching { JSONObject(it) }.getOrNull()
        }
        if (json != null) {
            val bean = parseSingBoxSudoku(json)
            if (hash >= 0) {
                val fragment = rest.substring(hash + 1)
                if (fragment.isNotBlank()) {
                    bean.name = percentDecode(fragment)
                }
            }
            // 不调 initializeDefaultValues：缺 server 要让
            // validateBean 点名，不能默认成 127.0.0.1。
            if (bean.serverPort == 0) bean.serverPort = 443
            return bean
        }
        error("Invalid sudoku URL: $url")
    }
    val link = ProxyLink.parse(trimmed, defaultPort = 443)
        ?.takeIf { it.scheme == "sudoku" }
        ?: error("Invalid sudoku URL: $url")
    fun param(vararg names: String): String? =
        names.firstNotNullOfOrNull { link.queryParameter(it) }
    val f = mutableMapOf<String, Any?>()
    f["name"] = link.fragment ?: ""
    f["server"] = link.host
    f["port"] = link.port
    // key 在 userinfo；含冒号的共享密钥被别的客户端原样
    // 写成 user:pass 形时拼回完整 key。
    f["key"] = when {
        link.username.isNotEmpty() && link.password.isNotEmpty() ->
            "${link.username}:${link.password}"
        link.username.isNotEmpty() -> link.username
        else -> param("key") ?: ""
    }
    f["aeadMethod"] = param("aead_method", "aead-method", "aead")
    f["tableType"] = param("table_type", "table-type", "ascii")
    f["customTable"] = param("custom_table", "custom-table")
    f["customTables"] = param("custom_tables", "custom-tables")
    f["paddingMin"] = param("padding_min", "padding-min")
    f["paddingMax"] = param("padding_max", "padding-max")
    f["enablePureDownlink"] = param(
        "enable_pure_downlink", "enable-pure-downlink",
    )
    f["multiplex"] = param("multiplex")
    f["httpmaskDisable"] = param(
        "httpmask_disable", "httpmask-disable", "disable_httpmask",
        "disable-http-mask",
    ) ?: param("httpmask", "http-mask")?.let { raw ->
        boolValue(raw)?.let { !it } ?: raw
    }
    f["httpmaskMode"] = param("httpmask_mode", "httpmask-mode", "http-mask-mode")
    f["httpmaskTls"] = param("httpmask_tls", "httpmask-tls", "http-mask-tls")
    f["httpmaskHost"] = param("httpmask_host", "httpmask-host", "http-mask-host")
    f["httpmaskPathRoot"] = param(
        "httpmask_path_root", "httpmask-path-root", "path_root", "path-root",
    )
    return buildSudokuBean(f)
}

fun SudokuBean.toUri(): String {
    // 只写非默认值，导入端默认值与 Bean 一致，可往返。
    val params = mutableListOf<Pair<String, String>>()
    if (aeadMethod?.trim()?.lowercase() != "chacha20-poly1305" &&
        !aeadMethod.isNullOrBlank()
    ) {
        params.add("aead_method" to aeadMethod.trim().lowercase())
    }
    if (tableType?.trim()?.lowercase() != "prefer_entropy" &&
        !tableType.isNullOrBlank()
    ) {
        params.add("table_type" to tableType.trim().lowercase())
    }
    if (!customTable.isNullOrBlank()) {
        params.add("custom_table" to customTable.trim().lowercase())
    }
    val tables = customTables?.lineSequence()
        ?.map { it.trim().lowercase() }
        ?.filter { it.isNotEmpty() }
        ?.toList()
    if (!tables.isNullOrEmpty()) {
        params.add("custom_tables" to tables.joinToString(","))
    }
    if ((paddingMin ?: 10) != 10) {
        params.add("padding_min" to paddingMin.toString())
    }
    if ((paddingMax ?: 30) != 30) {
        params.add("padding_max" to paddingMax.toString())
    }
    if (enablePureDownlink == false) {
        params.add("enable_pure_downlink" to "false")
    }
    if (multiplex?.trim()?.lowercase() != "off" &&
        !multiplex.isNullOrBlank()
    ) {
        params.add("multiplex" to multiplex.trim().lowercase())
    }
    if (httpmaskDisable == true) {
        params.add("httpmask_disable" to "true")
    }
    if (httpmaskMode?.trim()?.lowercase() != "legacy" &&
        !httpmaskMode.isNullOrBlank()
    ) {
        params.add("httpmask_mode" to httpmaskMode.trim().lowercase())
    }
    if (!httpmaskTls.isNullOrBlank()) {
        params.add("httpmask_tls" to httpmaskTls.trim().lowercase())
    }
    if (!httpmaskHost.isNullOrBlank()) {
        params.add("httpmask_host" to httpmaskHost.trim())
    }
    if (!httpmaskPathRoot.isNullOrBlank()) {
        params.add("httpmask_path_root" to httpmaskPathRoot.trim())
    }
    val out = StringBuilder("sudoku://")
    if (!key.isNullOrBlank()) {
        out.append(encodeUserinfo(key)).append('@')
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
