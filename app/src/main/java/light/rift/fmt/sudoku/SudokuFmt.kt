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

// Sudoku v1+v2（337/339）链接/Clash/JSON 导入与链接导出。
// 非法值口径照 333 Naive：枚举/数值原样或哨兵留给
// validateBean 点名跳过，不静默改写成默认值把坏节点当
// 好节点导入；布尔等无哨兵可用的字段记 importError，
// 同样由 validateBean 点名。有 server_key 即 v2：table
// 缺省 prefer_ascii、httpmask 缺席即关（写出才开）；
// v1 专属字段非默认值出现在 v2 节点、udp/conns 非默认
// 出现在无 server-key 节点，导入期 importError 点名，
// 不静默丢弃或降级。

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

/**
 * 小数形（padding_rate）：空串视同没写；非法字符串/非
 * 数值置 -1.0 哨兵让 validateBean 点名；"NaN" 解析成
 * NaN 原样留给 validateBean 挡（区间判定含 NaN 检查）。
 */
private fun doubleValue(raw: Any?): Double? = when (raw) {
    null -> null
    is Number -> raw.toDouble()
    is String -> raw.trim().takeIf { it.isNotEmpty() }
        ?.let { it.toDoubleOrNull() ?: -1.0 }
    else -> -1.0
}

/** padding_rate 导出形：Locale 无关、去尾零、防科学计数。 */
private fun formatPaddingRate(rate: Double): String =
    if (rate.isFinite()) {
        java.math.BigDecimal.valueOf(rate)
            .stripTrailingZeros().toPlainString()
    } else {
        // NaN/Infinity 原样写出，导入端 validateBean 点名，
        // 不在导出期抛异常把分享动作打崩。
        rate.toString()
    }

// 导入明示丢弃（同 MASQUE dropped 口径）：Bean 存不下的
// 未知/拨号字段（Clash 的 interface-name/routing-mark、
// sing-box JSON 的 domain_resolver/bind_interface/
// routing_mark 等 DialerOptions）非空出现时记 skipped
// 明示，节点照常导入，不静默丢弃改拨号语义。已知集 =
// 本文件实际消费的键 + 调用方处理键（type/dialer-proxy/
// detour，分别由 RawUpdater 分发/记 FrontLink）。
private val CLASH_SUDOKU_KNOWN_KEYS = setOf(
    "name", "type", "server", "port", "key",
    "server-key", "server_key", "aead-method", "aead",
    "table-type", "ascii", "custom-table", "custom-tables",
    "padding-min", "padding-max", "enable-pure-downlink",
    "multiplex", "padding-rate", "padding_rate",
    "udp-mode", "udp_mode", "conns",
    "httpmask", "http-mask", "disable-http-mask",
    "http-mask-mode", "http-mask-tls", "http-mask-host",
    "path-root", "http-mask-path-root",
    "dialer-proxy",
    // mihomo 通用节点键（每个 Clash 节点都可能带）：
    // sudoku 出站不消费，写了也不改语义，不记账噪声。
    // interface-name/routing-mark 这类拨号键不在此列，
    // 丢了会改拨号语义，照常明示。
    "udp", "tfo", "mptcp", "ip-version",
)
private val CLASH_HTTPMASK_KNOWN_KEYS = setOf(
    "disable", "mode", "tls", "host",
    "path-root", "path_root", "multiplex",
)
private val JSON_SUDOKU_KNOWN_KEYS = setOf(
    "name", "n", "tag", "type", "mode", "detour",
    "server_address", "server", "server_port", "key",
    "server_key", "server-key", "aead_method", "aead",
    "table_type", "ascii", "custom_table", "custom_tables",
    "padding_min", "padding_max", "enable_pure_downlink",
    "multiplex", "padding_rate", "udp_mode", "conns",
    "httpmask", "http_mask",
)
private val JSON_HTTPMASK_KNOWN_KEYS = setOf(
    "disable", "enabled", "mode", "tls", "host",
    "path_root", "path-root", "multiplex",
)

private fun noteDroppedSudokuFields(
    label: String,
    fields: List<String>,
    skipped: MutableList<String>?,
) {
    if (skipped != null && fields.isNotEmpty()) {
        skipped.add(
            "$label ${fields.joinToString("/")} (not imported)"
        )
    }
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
    // server_key 非空即 v2（339），先定版本再按版本落默认。
    // 非字符串/数字的 server_key（布尔/列表等）不能静默
    // 当 v1，记 importError 点名；数字形收下走格式校验。
    when (val raw = f["serverKey"]) {
        null -> bean.serverKey = ""
        is String -> bean.serverKey = raw.trim()
        is Number -> bean.serverKey = raw.toString().trim()
        else -> {
            bean.serverKey = ""
            markError("invalid sudoku server_key")
        }
    }
    val isV2 = bean.isV2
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
    // table 缺省按版本：v1 prefer_entropy、v2 prefer_ascii。
    // 核心两版都认 ascii/entropy 别名，导入三路在此一处
    // 归一为规范值，不让别名进库被 validateBean 跳过；
    // validateBean 本身只认规范值（编辑页/自定义 JSON
    // 不走这里，别名照样点名）。
    bean.tableType = when (
        val table = enumValue(
            f["tableType"],
            if (isV2) "prefer_ascii" else "prefer_entropy",
        )
    ) {
        "ascii" -> "prefer_ascii"
        "entropy" -> "prefer_entropy"
        else -> table
    }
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
    // v2 httpmask 写出才开：三路导入都带 httpmaskPresent
    // 标志，缺席即关且 mode 置空（v2 只认 disable/tls/
    // host，mode 是 v1 子字段）；在场没写 mode 同样置空，
    // 不落 v1 的 legacy。v1 缺席默认启用 legacy 不变。
    val httpmaskPresent = f["httpmaskPresent"] == true
    if (isV2 && !httpmaskPresent) {
        bean.httpmaskDisable = true
    }
    bean.httpmaskMode = if (isV2) {
        enumValue(f["httpmaskMode"], "")
    } else {
        enumValue(f["httpmaskMode"], "legacy")
    }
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
    // padding_rate 两版通用；非法置 -1.0 哨兵（doubleValue），
    // 区间/NaN 由 validateBean 点名。
    bean.paddingRate = doubleValue(f["paddingRate"]) ?: 0.0
    // udp_mode 布尔形个别面板会写：true=on、false=off。
    bean.udpMode = when (val raw = f["udpMode"]) {
        is Boolean -> if (raw) "on" else "off"
        else -> enumValue(raw, "on")
    }
    // conns 非法置 -1 哨兵（intValue），区间由 validateBean 点名。
    bean.conns = intValue(f["conns"]) ?: 2
    if (isV2) {
        // v1 专属字段非默认值出现在 v2 节点：出站写不出、
        // 导出也带不走，静默丢弃等于改节点语义，点名跳过。
        // 默认值容忍（面板常整表下发）；custom 表无默认值
        // 概念，非空出现即拒。httpmask mode/path-root 是
        // v1 子字段，同口径（legacy/空容忍）。
        // 348 M3：伪装关时 mode/path_root/multiplex 是存量
        // 值、不下发核心（核心也只在伪装开时拒），不点名
        // 跳过整台节点；伪装开才查，与核心口径一致。
        when {
            bean.aeadMethod != "chacha20-poly1305" ->
                markError("sudoku v2 does not support aead_method")
            bean.customTable.isNotEmpty() ->
                markError("sudoku v2 does not support custom_table")
            bean.customTables.isNotEmpty() ->
                markError("sudoku v2 does not support custom_tables")
            !bean.httpmaskDisable && bean.multiplex != "off" ->
                markError("sudoku v2 does not support multiplex")
            !bean.enablePureDownlink ->
                markError(
                    "sudoku v2 does not support enable_pure_downlink"
                )
            bean.paddingMin != 10 || bean.paddingMax != 30 ->
                markError("sudoku v2 does not support padding_min/max")
            !bean.httpmaskDisable && bean.httpmaskMode.isNotEmpty() &&
                bean.httpmaskMode != "legacy" ->
                markError("sudoku v2 does not support httpmask mode")
            !bean.httpmaskDisable && bean.httpmaskPathRoot.isNotEmpty() ->
                markError("sudoku v2 does not support httpmask path_root")
        }
        // legacy 是容忍的默认值，归一置空与 v2 形态一致，
        // 不让存量 mode 误导后续显隐/导出判断。
        if (bean.httpmaskMode == "legacy") bean.httpmaskMode = ""
    } else {
        // udp/conns 是 v2 字段：合法但非默认出现在无
        // server-key 节点多半是漏了 server_key，点名跳过
        // 不静默降级 v1；非法值（枚举外/区间外/哨兵）留给
        // validateBean 用同一把尺子点名。
        when {
            bean.udpMode in SUDOKU_UDP_MODES && bean.udpMode != "on" ->
                markError("sudoku udp_mode requires server_key (v2)")
            bean.conns in 1..64 && bean.conns != 2 ->
                markError("sudoku conns requires server_key (v2)")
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
 * v2（339）：server-key/server_key、padding-rate/
 * padding_rate、udp-mode/udp_mode、conns；httpmask 对象
 * 或任一旧平铺键在场即 httpmaskPresent（v2 缺席即关）。
 * 不调 initializeDefaultValues：缺 server/port 要让
 * validateBean 点名，不能先默认成 127.0.0.1:443。
 * 未知/拨号字段非空记 [skipped] 明示丢弃（见文件头
 * CLASH_SUDOKU_KNOWN_KEYS 口径）。
 */
fun parseClashSudoku(
    proxy: Map<String, Any?>,
    skipped: MutableList<String>? = null,
): SudokuBean {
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
    f["paddingRate"] = proxy["padding-rate"] ?: proxy["padding_rate"]
    f["udpMode"] = proxy["udp-mode"] ?: proxy["udp_mode"]
    f["conns"] = proxy["conns"]
    f["httpmaskPresent"] = listOf(
        "httpmask", "http-mask", "disable-http-mask",
        "http-mask-mode", "http-mask-tls", "http-mask-host",
        "path-root", "http-mask-path-root",
    ).any { proxy[it] != null }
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
    if (skipped != null) {
        val dropped = proxy.keys
            .filter { it !in CLASH_SUDOKU_KNOWN_KEYS && proxy[it] != null }
            .toMutableList()
        (proxy["httpmask"] as? Map<*, *>)?.keys
            ?.filterIsInstance<String>()
            ?.filter { it !in CLASH_HTTPMASK_KNOWN_KEYS }
            ?.forEach { dropped.add("httpmask.$it") }
        noteDroppedSudokuFields(
            stringValue(proxy["name"], allowNumber = true)
                .ifBlank { "sudoku" },
            dropped,
            skipped,
        )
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
 * httpmask/http_mask 双写冲突判定（378，与核心
 * checkHTTPMaskSpellings 同口径）：显式启用标志互斥、或
 * 两边都开且内容归一（trim、mode 空=legacy、multiplex
 * 空=off）后不同才算冲突；其余保持主拼写生效的旧行为，
 * 生成器双写副本与禁用侧存量值不误伤。冲突返回点名
 * 文案，无冲突 null。
 */
fun sudokuHttpMaskSpellingConflict(
    primary: JSONObject?,
    alias: JSONObject?,
): String? {
    if (primary == null || alias == null) return null
    fun boolField(obj: JSONObject, field: String): Boolean? =
        obj.opt(field)?.takeIf { it != JSONObject.NULL } as? Boolean
    fun stringField(obj: JSONObject, field: String): String =
        (obj.opt(field)?.takeIf { it != JSONObject.NULL }
            as? String)?.trim() ?: ""
    fun tlsField(obj: JSONObject): Boolean =
        when (val raw = obj.opt("tls")?.takeIf {
            it != JSONObject.NULL
        }) {
            is Boolean -> raw
            is JSONObject -> boolField(raw, "enabled") ?: false
            else -> false
        }
    val aDisable = boolField(primary, "disable") ?: false
    val aEnabled = boolField(primary, "enabled")
    val bDisable = boolField(alias, "disable") ?: false
    val bEnabled = boolField(alias, "enabled")
    // 主拼写 disable+enabled 自相矛盾时两边都算显式，
    // 与别名任一显式标志都冲突点名（同核心口径）。
    val primaryExplicitOn = aEnabled == true
    val primaryExplicitOff = aEnabled == false || aDisable
    val aliasExplicitOn = bEnabled == true && !bDisable
    val aliasExplicitOff = bEnabled == false || bDisable
    if ((primaryExplicitOff && aliasExplicitOn) ||
        (aliasExplicitOff && primaryExplicitOn)
    ) {
        return "sudoku: httpmask and http_mask have " +
            "conflicting enable flags, keep one spelling"
    }
    val primaryOn = !aDisable && aEnabled != false
    if (!primaryOn || !aliasExplicitOn) return null
    fun normMode(obj: JSONObject): String =
        stringField(obj, "mode").lowercase()
            .ifEmpty { "legacy" }
    fun normMux(obj: JSONObject): String =
        stringField(obj, "multiplex").lowercase()
            .ifEmpty { "off" }
    val same = normMode(primary) == normMode(alias) &&
        tlsField(primary) == tlsField(alias) &&
        stringField(primary, "host") ==
        stringField(alias, "host") &&
        stringField(primary, "path_root") ==
        stringField(alias, "path_root") &&
        normMux(primary) == normMux(alias)
    return if (same) {
        null
    } else {
        "sudoku: httpmask and http_mask are both set with " +
            "different contents, keep one spelling"
    }
}

/**
 * sing-box JSON sudoku 出站条目 → SudokuBean（337/339）：
 * snake_case 字段（server_key/padding_rate/udp_mode/
 * conns 同），httpmask 对象在场即 httpmaskPresent（v2
 * 缺席即关）；容忍 http_mask 形（enabled 语义：对象在场
 * 且 enabled 没写 = 关，与 extended 文档一致）、官方
 * 配置的 aead/ascii 别名与 server_address（host:port）
 * 形，短链 JSON 也走这里。detour 由调用方记 FrontLink，
 * 不在此处理。未知/拨号字段（domain_resolver/
 * bind_interface/routing_mark 等 DialerOptions）非空记
 * [skipped] 明示丢弃（同 MASQUE dropped 口径）；短链
 * 导入无记账通道，不传 skipped。
 */
fun parseSingBoxSudoku(
    entry: JSONObject,
    skipped: MutableList<String>? = null,
): SudokuBean {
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
    f["paddingRate"] = entry.opt("padding_rate")
        ?.takeIf { it != JSONObject.NULL }
    f["udpMode"] = entry.opt("udp_mode")?.takeIf { it != JSONObject.NULL }
    f["conns"] = entry.opt("conns")?.takeIf { it != JSONObject.NULL }
    val maskRaw = entry.opt("httpmask")?.takeIf { it != JSONObject.NULL }
    val maskAltRaw = entry.opt("http_mask")?.takeIf { it != JSONObject.NULL }
    f["httpmaskPresent"] = maskRaw != null || maskAltRaw != null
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
    // 双拼写冲突与核心同口径点名，不静默丢别名（378）。
    if (bean.importError.isEmpty()) {
        sudokuHttpMaskSpellingConflict(
            maskRaw as? JSONObject,
            maskAltRaw as? JSONObject,
        )?.let { bean.importError = it }
    }
    // 官方服务端配置（mode=server）的 key 是主公钥，
    // 不是客户端私钥，导进来也连不上，点名跳过。
    if (entry.optString("mode").trim().lowercase() == "server" &&
        bean.importError.isEmpty()
    ) {
        bean.importError = "sudoku server config not importable"
    }
    if (skipped != null) {
        val dropped = entry.keys().asSequence()
            .filter {
                it !in JSON_SUDOKU_KNOWN_KEYS &&
                    entry.opt(it) != JSONObject.NULL
            }
            .toMutableList()
        listOf("httpmask", "http_mask").forEach { maskKey ->
            entry.optJSONObject(maskKey)?.keys()?.asSequence()
                ?.filter {
                    it !in JSON_HTTPMASK_KNOWN_KEYS &&
                        entry.optJSONObject(maskKey)?.opt(it) !=
                        JSONObject.NULL
                }
                ?.forEach { dropped.add("$maskKey.$it") }
        }
        noteDroppedSudokuFields(
            bean.name.ifBlank { "sudoku" },
            dropped,
            skipped,
        )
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
 *    导出即此形。query 参数认 snake 与 hyphen 两种写法；
 *    server_key/padding_rate/udp_mode/conns 同（339，旧版
 *    漏读 server_key 会把 v2 链接静默降级 v1）；任一
 *    httpmask 参数在场即 httpmaskPresent（v2 缺席即关）。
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
    f["serverKey"] = param("server_key", "server-key")
    f["paddingRate"] = param("padding_rate", "padding-rate")
    f["udpMode"] = param("udp_mode", "udp-mode")
    f["conns"] = param("conns")
    f["httpmaskPresent"] = listOf(
        "httpmask", "http-mask",
        "httpmask_disable", "httpmask-disable",
        "disable_httpmask", "disable-http-mask",
        "httpmask_mode", "httpmask-mode", "http-mask-mode",
        "httpmask_tls", "httpmask-tls", "http-mask-tls",
        "httpmask_host", "httpmask-host", "http-mask-host",
        "httpmask_path_root", "httpmask-path-root",
        "path_root", "path-root",
    ).any { link.queryParameter(it) != null }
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

private fun SudokuBean.sudokuUriWithParams(
    params: List<Pair<String, String>>,
): String {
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

/**
 * v2 链接导出（339）：恒写 server_key（版本标识，漏写
 * 导入端就降级 v1）；table 抑制默认 prefer_ascii、写
 * prefer_entropy（非法值原样写出让导入端点名）；不写
 * v1 专属字段与 padding_min/max；udp/conns/rate 非默认
 * 才写。伪装关写 httpmask_disable=true；伪装开写
 * httpmask_disable=false（与脚本链接同口径）加
 * host/tls，导入端原样复原启用态。
 */
private fun SudokuBean.sudokuV2Uri(): String {
    val params = mutableListOf<Pair<String, String>>()
    params.add("server_key" to serverKey.trim())
    if (tableType?.trim()?.lowercase() != "prefer_ascii" &&
        !tableType.isNullOrBlank()
    ) {
        params.add("table_type" to tableType.trim().lowercase())
    }
    val rate = paddingRate ?: 0.0
    if (rate != 0.0) {
        params.add("padding_rate" to formatPaddingRate(rate))
    }
    if (udpMode?.trim()?.lowercase() != "on" &&
        !udpMode.isNullOrBlank()
    ) {
        params.add("udp_mode" to udpMode.trim().lowercase())
    }
    if ((conns ?: 2) != 2) {
        params.add("conns" to conns.toString())
    }
    params.add(
        "httpmask_disable" to
            if (httpmaskDisable == true) "true" else "false"
    )
    // 关时也带 tls/host 存量，分享后重开伪装不丢（同 v1）。
    if (!httpmaskTls.isNullOrBlank()) {
        params.add("httpmask_tls" to httpmaskTls.trim().lowercase())
    }
    if (!httpmaskHost.isNullOrBlank()) {
        params.add("httpmask_host" to httpmaskHost.trim())
    }
    return sudokuUriWithParams(params)
}

fun SudokuBean.toUri(): String {
    if (isV2) return sudokuV2Uri()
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
    // padding_rate 两版通用（339），非 0 才写；v1 逻辑
    // 其余不变，rate=0 时导出与 338 逐字节一致。
    val rate = paddingRate ?: 0.0
    if (rate != 0.0) {
        params.add("padding_rate" to formatPaddingRate(rate))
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
    return sudokuUriWithParams(params)
}
