package light.rift.ktx

import com.google.gson.JsonParser
import light.rift.fmt.AbstractBean
import light.rift.fmt.Serializable
import light.rift.fmt.http.parseHttp
import light.rift.fmt.hysteria.HysteriaBean
import light.rift.fmt.hysteria.normalizeCertificateSha256
import light.rift.fmt.hysteria.normalizeCertificateSha256List
import light.rift.fmt.hysteria.parseHysteria2
import light.rift.fmt.internal.InternalBean
import light.rift.fmt.normalizeHostForExport
import light.rift.fmt.parseUniversal
import light.rift.fmt.shadowsocks.ShadowsocksBean
import light.rift.fmt.shadowsocks.parseShadowsocks
import light.rift.fmt.socks.parseSOCKS
import light.rift.fmt.snell.SnellBean
import light.rift.fmt.snell.parseSnell
import light.rift.fmt.ssh.SSHBean
import light.rift.fmt.masque.MasqueBean
import light.rift.fmt.masque.parseMasque
import light.rift.fmt.naive.NaiveBean
import light.rift.fmt.naive.parseNaive
import light.rift.fmt.sudoku.SUDOKU_AEAD_METHODS
import light.rift.fmt.sudoku.SUDOKU_HTTPMASK_MODES
import light.rift.fmt.sudoku.SUDOKU_MULTIPLEX_MODES
import light.rift.fmt.sudoku.SUDOKU_TABLE_TYPES
import light.rift.fmt.sudoku.SUDOKU_TABLE_TYPES_V2
import light.rift.fmt.sudoku.SUDOKU_UDP_MODES
import light.rift.fmt.sudoku.SudokuBean
import light.rift.fmt.sudoku.isValidSudokuCustomTable
import light.rift.fmt.sudoku.isValidSudokuMaskAuthority
import light.rift.fmt.sudoku.isValidSudokuV2KeyFormat
import light.rift.fmt.sudoku.parseSudoku
import light.rift.fmt.sudoku.sudokuHttpMaskSpellingConflict
import light.rift.fmt.trojan.TrojanBean
import light.rift.fmt.trojan.parseTrojan
import light.rift.fmt.tuic.TuicBean
import light.rift.fmt.tuic.parseTuic
import light.rift.fmt.wireguard.WireGuardBean
import light.rift.fmt.wireguard.normalizeWireGuardKey
import light.rift.fmt.wireguard.parseWireGuardReserved
import light.rift.fmt.wireguard.wireGuardLocalAddressesValid
import light.rift.fmt.v2ray.StandardV2RayBean
import light.rift.fmt.v2ray.VMessBean
import light.rift.fmt.v2ray.parseV2Ray
import light.rift.core.proxy.anytls.AnyTLSBean
import light.rift.core.proxy.anytls.parseAnytls
import light.rift.core.proxy.config.ConfigBean
import light.rift.core.proxy.shadowtls.ShadowTLSBean
import light.rift.core.utils.JavaUtil.gson
import light.rift.core.utils.Util
import okhttp3.HttpUrl
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

// JSON & Base64

fun JSONObject.toStringPretty(): String {
    return gson.toJson(JsonParser.parseString(this.toString()))
}

inline fun <reified T : Any> JSONArray.filterIsInstance(): List<T> {
    val list = mutableListOf<T>()
    for (i in 0 until this.length()) {
        if (this[i] is T) list.add(this[i] as T)
    }
    return list
}

inline fun JSONArray.forEach(action: (Int, Any) -> Unit) {
    for (i in 0 until this.length()) {
        action(i, this[i])
    }
}

inline fun JSONObject.forEach(action: (String, Any) -> Unit) {
    for (k in this.keys()) {
        action(k, this.get(k))
    }
}

/** Accepts a JSON object, a JSON array, or a string that parses as either. */
fun isJsonObjectValid(j: Any): Boolean {
    if (j is JSONObject) return true
    if (j is JSONArray) return true
    // 非 String 标量（Int / Boolean / Double / JSONObject.NULL）：
    // 旧代码 j as String 抛 ClassCastException，未被只抓 JSONException
    // 的 catch 接住，直接穿出，整个订阅导入中断。
    if (j !is String) return false
    try {
        JSONObject(j)
    } catch (ex: JSONException) {
        try {
            JSONArray(j)
        } catch (ex1: JSONException) {
            return false
        }
    }
    return true
}

/** Returns the string value, or null when missing, blank, or not a string. */
fun JSONObject.getStr(name: String): String? {
    val obj = this.opt(name) ?: return null
    if (obj is String) {
        if (obj.isBlank()) {
            return null
        }
        return obj
    } else {
        return null
    }
}

fun JSONObject.getBool(name: String): Boolean? {
    return try {
        getBoolean(name)
    } catch (ignored: Exception) {
        null
    }
}

fun JSONObject.getIntNya(name: String): Int? {
    return try {
        getInt(name)
    } catch (ignored: Exception) {
        null
    }
}

fun String.decodeBase64UrlSafe(): String {
    return String(Util.b64Decode(this))
}

// Sub

class SubscriptionFoundException(val link: String) : RuntimeException()

/** Result of parsing a share-link batch: usable profiles plus one line per skipped entry (max 20). */
data class ParseResult(val profiles: List<AbstractBean>, val skipped: List<String>, val links: List<FrontLink> = emptyList())

/**
 * A node-level front proxy (ShadowTLS Tier 2): the node [FrontLink.bean]
 * dials through another node. [Sibling] is a front node created in the
 * same import batch; [ByName] is a front named by a subscription
 * (Clash dialer-proxy / sing-box detour), resolved to an id after
 * insert. (327 起 ss shadow-tls plugin 合成单节点，不再产生
 * Sibling 前置；旧双节点数据走 frontProxyId 照常。）
 */
sealed class FrontTarget {
    data class Sibling(val bean: AbstractBean) : FrontTarget()
    data class ByName(val name: String) : FrontTarget()
}

data class FrontLink(val bean: AbstractBean, val target: FrontTarget)

/**
 * 去重键用的前置标识（审核 #9）：未入库批次里前置只能按名标识
 * （ByName 是订阅里写的名字，Sibling 是同批兄弟节点的名字）。
 * 已入库节点用 "id:<frontProxyId>"，两体系不互通、判不重复，
 * 方向安全。按 bean 身份（identity）建表，bean 的 equals 是
 * 全字段比对，不能拿来当 map 键区分同批的两个相同节点。
 */
fun frontKeyByBean(links: List<FrontLink>): java.util.IdentityHashMap<AbstractBean, String> {
    val map = java.util.IdentityHashMap<AbstractBean, String>()
    for (link in links) {
        map[link.bean] = when (val target = link.target) {
            is FrontTarget.ByName -> "name:${target.name}"
            is FrontTarget.Sibling -> "name:${target.bean.displayName()}"
        }
    }
    return map
}

private val VALID_TRANSPORTS = setOf("tcp", "ws", "http", "quic", "grpc", "httpupgrade", "xhttp", "h2")
private val VALID_SECURITY = setOf("", "tls", "reality", "none")
private val VALID_XHTTP_MODES = setOf("auto", "packet-up", "stream-up", "stream-one")

// TUIC 枚举白名单（与编辑页数组 tuic_*_value 同集，空串 = 未设
// 走核心默认）：非法值发给核心会让整个出站初始化失败，导入期
// 点名进 skipped，不入库拖垮整组。
private val VALID_TUIC_CONGESTION = setOf("", "cubic", "new_reno", "bbr")
private val VALID_TUIC_UDP_RELAY = setOf("", "native", "quic")

// Snell 枚举白名单（与编辑页数组 snell_*_value 及 Bean 注释同集，
// 空串 = 未设）：network 另认 tcp,udp 组合形（sing-box network
// 列表写法，链接/Clash 导入可能带）。
private val VALID_SNELL_NETWORK = setOf("", "tcp", "udp", "tcp,udp", "udp,tcp")
private val VALID_SNELL_OBFS = setOf("", "http", "tls")
private val VALID_SNELL_MODE = setOf("", "default", "unshaped", "unsafe-raw")

/**
 * Hy2 端口段表（mport / 旧形 serverPorts 范围）校验：逗号分隔，
 * 每段是单端口或起-止（亦认起:止，hopPortsToSingboxList 同
 * 口径），端口须在 1..65535 且起 ≤ 止。合法返回归一形（去空
 * 格、段以逗号连），非法返回 null 由调用方点名进 skipped——
 * 以前只验首端口，mport=99999-1 这类段入库后核心整组起不来。
 */
private fun normalizePortSegments(raw: String): String? {
    val segments = raw.split(',')
    val normalized = ArrayList<String>(segments.size)
    for (segment in segments) {
        val parts = segment.trim().split('-', ':').map { it.trim() }
        if (parts.size !in 1..2) return null
        val ports = parts.map { part ->
            if (part.isEmpty() || !part.all { it in '0'..'9' }) return null
            part.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        }
        if (ports.size == 2 && ports[0] > ports[1]) return null
        normalized.add(ports.joinToString("-"))
    }
    return normalized.joinToString(",")
}

/**
 * sing-box 上游 common/tls/utls_client.go:405 (uTLSClientHelloID) 接受
 * 的指纹全集（大小写敏感；空串 = 不指定指纹）。其它值会在出站初始化
 * 时让核心 FATAL（"unknown uTLS fingerprint"），整个服务起不来，
 * 所以导入期非法值直接进 skipped，不入库。
 */
val VALID_UTLS_FINGERPRINTS = setOf(
    "", "chrome", "chrome_psk", "chrome_psk_shuffle", "chrome_padding_psk_shuffle",
    "chrome_pq", "chrome_pq_psk", "firefox", "edge", "safari", "360", "qq",
    "ios", "android", "random", "randomized"
)

/**
 * Post-parse check, run before initializeDefaultValues() so a missing
 * value is reported instead of silently defaulted (port 0 -> 1080,
 * blank server -> 127.0.0.1). Returns null when the bean is usable,
 * or a short reason when it must be skipped instead of imported.
 * Whitelists are the values buildSingBoxOutboundStreamSettings and
 * the parsers actually emit; normalizeXhttpMode defines the xhttp modes.
 */
/**
 * sing-box JSON 出站（ConfigBean type=1）的 type 白名单（审核 #15）：
 * 与 libcore/box_include.go 的 outbound registry 对齐，剔除
 * direct/block/dns/selector/urltest（非节点出站，parseJSON 已单独
 * 跳过）与 wireguard（outbound 侧仍只有报错 stub，进组整组起不来；
 * WARP 批复活的是 endpoint 形态，JSON outbound 不在此列）。
 * 升核心时 registry 增删类型，这里同步。
 */
private val VALID_CONFIG_OUTBOUND_TYPES = setOf(
    "socks", "http", "shadowsocks", "vmess", "trojan", "tor", "ssh",
    "shadowtls", "vless", "anytls", "hysteria", "tuic", "hysteria2",
    "snell", "naive", "sudoku"
)

/** JSON 字段原值：缺失与显式 null 都返回 null（视同没写）。 */
private fun JSONObject.rawField(name: String): Any? =
    opt(name)?.takeIf { it != JSONObject.NULL }

/** 整数形数字：浮点（443.5）/NaN/Infinity 都不是。 */
private fun isIntegralNumber(raw: Any?): Boolean =
    raw is Number && raw.toDouble().isFinite() &&
        raw.toDouble() % 1.0 == 0.0

/**
 * PEM 证书形校验（NaiveBean.certificates）：至少一对
 * BEGIN/END CERTIFICATE 且严格交替（可多张拼接），
 * 每段体内非空且只含 base64 字符与空白；标记外的
 * 文本容忍（Go AppendCertsFromPEM 同口径）。
 */
private fun isValidCertificatePem(text: String): Boolean {
    val begin = "-----BEGIN CERTIFICATE-----"
    val end = "-----END CERTIFICATE-----"
    var index = 0
    var count = 0
    while (true) {
        val beginAt = text.indexOf(begin, index)
        val endAt = text.indexOf(end, index)
        if (beginAt < 0) {
            // 没有下一张：也不许留着没配对的 END。
            return count > 0 && endAt < 0
        }
        if (endAt in 0 until beginAt) return false
        val bodyStart = beginAt + begin.length
        val bodyEnd = text.indexOf(end, bodyStart)
        if (bodyEnd < 0) return false
        val body = text.substring(bodyStart, bodyEnd)
        if (body.isBlank() || !body.all {
                it.isWhitespace() || it in 'A'..'Z' ||
                    it in 'a'..'z' || it in '0'..'9' ||
                    it == '+' || it == '/' || it == '='
            }
        ) {
            return false
        }
        count++
        index = bodyEnd + end.length
    }
}

/**
 * HTTP 头名 token 字符集（RFC 9110 tchar）：Naive
 * extraHeaders 与 MASQUE headers 共用一把尺子。
 * 空名、含空格/冒号/CR/LF 等一律非法——落进
 * "Key: Value" 行文本后会改义或冲出行注入。
 */
internal fun isValidHeaderName(key: String): Boolean =
    key.isNotEmpty() && key.all {
        it in 'a'..'z' || it in 'A'..'Z' ||
            it in '0'..'9' || it in "!#\$%&'*+-.^_`|~"
    }

/**
 * PEM 私钥形校验（MasqueBean.clientKey）：至少一对
 * BEGIN/END … PRIVATE KEY 且标签配对（RSA/EC/
 * OPENSSH/ENCRYPTED 等前缀都认），体内非空、逐行
 * 只含 base64 字符（旧式 PEM 头行 "Key: value"
 * 容忍在 base64 之前）；标记外文本容忍，同
 * isValidCertificatePem 口径。
 */
private fun isValidPrivateKeyPem(text: String): Boolean {
    val beginRegex =
        Regex("-----BEGIN ((?:[A-Z0-9]+ )*PRIVATE KEY)-----")
    var index = 0
    var count = 0
    while (true) {
        val begin = beginRegex.find(text, index)
        val strayEnd = text.indexOf("PRIVATE KEY-----", index)
        if (begin == null) {
            return count > 0 && strayEnd < 0
        }
        // BEGIN 之前留着没配对的 END 标记：非法。
        if (strayEnd in 0 until begin.range.first) return false
        val label = begin.groupValues[1]
        val endMarker = "-----END $label-----"
        val bodyStart = begin.range.last + 1
        val bodyEnd = text.indexOf(endMarker, bodyStart)
        if (bodyEnd < 0) return false
        val body = text.substring(bodyStart, bodyEnd)
        var seenBase64 = false
        for (rawLine in body.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val isBase64 = line.all {
                it in 'A'..'Z' || it in 'a'..'z' ||
                    it in '0'..'9' || it == '+' || it == '/' ||
                    it == '='
            }
            if (isBase64) {
                seenBase64 = true
                continue
            }
            // 旧式 PEM 头（Proc-Type:/DEK-Info:）只许
            // 出现在 base64 之前。
            val isPemHeader = !seenBase64 &&
                Regex("[A-Za-z][A-Za-z0-9-]*:.*").matches(line)
            if (!isPemHeader) return false
        }
        if (!seenBase64) return false
        count++
        index = bodyEnd + endMarker.length
    }
}

fun validateBean(bean: AbstractBean): String? {
    // 审核 #15：ConfigBean 以前零校验，坏条目（未知 type、缺
    // server/port）进组后整组连不上且不点名。导入期按白名单验，
    // 坏条目进 skipped 点名拒绝，其余节点照常导入。
    if (bean is ConfigBean) {
        val json = try {
            JSONObject(bean.config)
        } catch (e: Exception) {
            return "invalid sing-box JSON"
        }
        // type=0 是整份 sing-box 配置（手动编辑入口），只验 JSON
        // 本身可解析；字段级校验交给核心启动报错，不在此误杀。
        if (bean.type == 0) return null
        val rawType = json.optString("type")
        val type = rawType.trim().lowercase()
        if (type !in VALID_CONFIG_OUTBOUND_TYPES) {
            return "unsupported sing-box outbound type: ${rawType.ifBlank { "(missing)" }}"
        }
        if (type != rawType) {
            // type 大小写归一写回（核心按小写精确匹配），
            // 只在需要改时才重序列化，不动其余字段语义。
            json.put("type", type)
            bean.config = json.toString()
        }
        // tor 出站没有 server/server_port，其余节点型出站都必须有。
        if (type != "tor") {
            val server = json.optString("server")
            if (server.isBlank()) return "empty server"
            val normalizedServer = normalizeHostForExport(server)
                ?: return "invalid server"
            if (normalizedServer != server) {
                json.put("server", normalizedServer)
                bean.config = json.toString()
            }
            val port = json.optInt("server_port", 0)
            if (port !in 1..65535) return "invalid port"
        }
        // 必填凭据（M5）：缺了核心要么起不来要么连上即被拒，
        // 导入期点名跳过。socks/http/hysteria(2)/tor 凭据可空，
        // 不在此误杀。
        fun blank(field: String) = json.optString(field).isBlank()
        when (type) {
            "vmess", "vless", "tuic" ->
                if (blank("uuid")) return "uuid required"
            "trojan", "anytls" ->
                if (blank("password")) return "password required"
            "shadowsocks" -> {
                if (blank("method")) return "shadowsocks method required"
                if (blank("password") &&
                    json.optString("method").trim().lowercase() != "none"
                ) return "password required"
            }
            "snell" -> if (blank("psk")) return "snell psk required"
            "shadowtls" -> {
                val version = json.optInt("version", 3)
                if (version !in 1..3) {
                    return "unsupported shadowtls version: $version"
                }
                if (version in 2..3 && blank("password")) {
                    return "shadowtls password required"
                }
            }
            "ssh" -> if (blank("password") && blank("private_key")) {
                return "ssh password or private key required"
            }
            "naive" -> {
                // 类型校验（审核 B M7）：数字须整数、布尔须
                // 布尔、tls 须对象、字符串字段须字符串。
                // optString/optInt/optBoolean 的强转会把
                // server_port 浮点截断、password 数字转串、
                // tls 写字符串静默吞掉，核心拿到整份配置
                // 起不来或连错端口，导入期逐个点名。
                if (json.rawField("server") !is String) {
                    return "invalid naive server"
                }
                if (!isIntegralNumber(json.rawField("server_port"))) {
                    return "invalid naive server_port"
                }
                for (field in listOf("username", "password")) {
                    val raw = json.rawField(field)
                    if (raw != null && raw !is String) {
                        return "invalid naive $field"
                    }
                }
                val concurrencyRaw =
                    json.rawField("insecure_concurrency")
                if (concurrencyRaw != null &&
                    (!isIntegralNumber(concurrencyRaw) ||
                        (concurrencyRaw as Number).toInt() < 0)
                ) {
                    return "invalid naive insecure_concurrency"
                }
                val quicRaw = json.rawField("quic")
                if (quicRaw != null && quicRaw !is Boolean) {
                    return "invalid naive quic"
                }
                when (val uotRaw = json.rawField("udp_over_tcp")) {
                    null, is Boolean -> Unit
                    is JSONObject -> {
                        val enabledRaw = uotRaw.rawField("enabled")
                        if (enabledRaw != null &&
                            enabledRaw !is Boolean
                        ) {
                            return "invalid naive udp_over_tcp.enabled"
                        }
                        val versionRaw = uotRaw.rawField("version")
                        if (versionRaw != null &&
                            !isIntegralNumber(versionRaw)
                        ) {
                            return "invalid naive udp_over_tcp.version"
                        }
                    }
                    else -> return "invalid naive udp_over_tcp"
                }
                val tlsRaw = json.rawField("tls")
                if (tlsRaw != null && tlsRaw !is JSONObject) {
                    return "invalid naive tls: expected object"
                }
                val tls = tlsRaw as? JSONObject
                if (tls != null) {
                    for (field in listOf(
                        "enabled", "insecure", "disable_sni",
                    )) {
                        val raw = tls.rawField(field)
                        if (raw != null && raw !is Boolean) {
                            return "invalid naive tls.$field"
                        }
                    }
                    val serverNameRaw = tls.rawField("server_name")
                    if (serverNameRaw != null &&
                        serverNameRaw !is String
                    ) {
                        return "invalid naive tls.server_name"
                    }
                    // certificate/alpn 都是核心 Listable 字段：
                    // 字符串或字符串数组都认（同 alpn 口径），
                    // 数组元素非字符串才点名。
                    for (field in listOf("certificate", "alpn")) {
                        when (val raw = tls.rawField(field)) {
                            null, is String -> Unit
                            is JSONArray -> {
                                for (i in 0 until raw.length()) {
                                    if (raw.opt(i) !is String) {
                                        return "invalid naive tls.$field"
                                    }
                                }
                            }
                            else -> return "invalid naive tls.$field"
                        }
                    }
                }
                // 核心 naive 出站（Cronet）拒绝这四个 TLS 字段：
                // insecure/disable_sni 为 true、alpn 非空、utls
                // 对象存在（哪怕 enabled=false，核心按非空判）
                // 都整份配置起不来。导入期点名跳过该节点，
                // 不让它进组拖垮整组连接；false/空值照常导入。
                if (tls != null) {
                    fun truthy(field: String): Boolean {
                        val raw = tls.opt(field)
                        return raw == true ||
                            (raw is String &&
                                raw.trim().equals("true", ignoreCase = true))
                    }
                    val rejected = mutableListOf<String>()
                    if (truthy("insecure")) rejected.add("tls.insecure")
                    if (truthy("disable_sni")) {
                        rejected.add("tls.disable_sni")
                    }
                    val alpn = tls.opt("alpn")
                    if ((alpn is JSONArray && alpn.length() > 0) ||
                        (alpn is String && alpn.isNotBlank())
                    ) {
                        rejected.add("tls.alpn")
                    }
                    if (tls.has("utls") &&
                        tls.opt("utls") != JSONObject.NULL
                    ) {
                        rejected.add("tls.utls")
                    }
                    if (rejected.isNotEmpty()) {
                        return "naive ${rejected.joinToString("/")} " +
                            "not supported by core"
                    }
                }
            }
            "sudoku" -> {
                // 自定义 JSON 形 sudoku 出站（337/339）：有
                // server_key 即 v2，与 SudokuBean 分支镜像
                // 校验——table 版本分集、rate/udp/conns 同
                // 一把尺子，v1 专属字段（aead/custom/
                // multiplex/padding_min/max）v2 跳过拦截。
                // server_key 须先查类型：optString 会把数字
                // 123 转成 "123" 误判 v2，非字符串直接点名。
                val serverKeyRaw = json.opt("server_key")
                    ?.takeIf { it != JSONObject.NULL }
                if (serverKeyRaw != null && serverKeyRaw !is String) {
                    return "invalid sudoku server_key: " +
                        "expected 43-char base64url (32 bytes)"
                }
                val serverKey = (serverKeyRaw as? String)?.trim() ?: ""
                val isV2 = serverKey.isNotEmpty()
                // 类型校验（审核 B M7，同 naive 口径）：key
                // 数字会被 optString 转成 "123" 当 v1 共享
                // 密钥导入、padding 浮点被 optInt 截断、
                // httpmask 写字符串被 optJSONObject 吞掉，
                // 逐个查类型点名，不静默强转。
                if (json.rawField("server") !is String) {
                    return "invalid sudoku server"
                }
                if (!isIntegralNumber(json.rawField("server_port"))) {
                    return "invalid sudoku server_port"
                }
                val keyRawField = json.rawField("key")
                if (keyRawField != null && keyRawField !is String) {
                    return "invalid sudoku key: expected string"
                }
                for (field in listOf(
                    "aead_method", "table_type", "multiplex",
                    "custom_table", "udp_mode",
                )) {
                    val raw = json.rawField(field)
                    if (raw != null && raw !is String) {
                        return "invalid sudoku $field"
                    }
                }
                for (field in listOf("padding_min", "padding_max")) {
                    val raw = json.rawField(field)
                    if (raw != null && !isIntegralNumber(raw)) {
                        return "invalid sudoku $field"
                    }
                }
                val pureRaw = json.rawField("enable_pure_downlink")
                if (pureRaw != null && pureRaw !is Boolean) {
                    return "invalid sudoku enable_pure_downlink"
                }
                // 348 M2：http_mask 别名与 enabled/multiplex
                // 一并查，与核心 parseV2Options/NewOutbound
                // 同口径。类型两边都查；双写冲突（378）
                // 与核心同口径导入期点名，不等连接时整组
                // 失败，无冲突时语义取生效那份。tls 认
                // 布尔与 {enabled} 对象两形（核心 tlsFlag）。
                val maskRawField = json.rawField("httpmask")
                val maskAliasRawField = json.rawField("http_mask")
                for ((maskKey, rawField) in listOf(
                    "httpmask" to maskRawField,
                    "http_mask" to maskAliasRawField,
                )) {
                    if (rawField == null) continue
                    if (rawField !is JSONObject) {
                        return "invalid sudoku $maskKey: expected object"
                    }
                    for (field in listOf("disable", "enabled")) {
                        val raw = rawField.rawField(field)
                        if (raw != null && raw !is Boolean) {
                            return "invalid sudoku $maskKey.$field"
                        }
                    }
                    for (field in listOf(
                        "mode", "host", "path_root", "multiplex",
                    )) {
                        val raw = rawField.rawField(field)
                        if (raw != null && raw !is String) {
                            return "invalid sudoku $maskKey.$field"
                        }
                    }
                    when (val tlsRaw = rawField.rawField("tls")) {
                        null, is Boolean -> Unit
                        is JSONObject -> {
                            val tlsEnabledRaw =
                                tlsRaw.rawField("enabled")
                            if (tlsEnabledRaw != null &&
                                tlsEnabledRaw !is Boolean
                            ) {
                                return "invalid sudoku $maskKey.tls"
                            }
                        }
                        else -> return "invalid sudoku $maskKey.tls"
                    }
                }
                sudokuHttpMaskSpellingConflict(
                    maskRawField as? JSONObject,
                    maskAliasRawField as? JSONObject,
                )?.let { return it }
                val maskObject = (maskRawField as? JSONObject)
                    ?: (maskAliasRawField as? JSONObject)
                val maskIsAlias = maskRawField == null &&
                    maskAliasRawField != null
                val maskDisableRaw =
                    maskObject?.rawField("disable") as? Boolean ?: false
                val maskEnabledRaw =
                    maskObject?.rawField("enabled") as? Boolean
                // 生效启用态（核心口径）：v2 对象缺席即关、
                // httpmask 拼写在场即开、http_mask 须
                // enabled=true，disable 恒关；v1 缺席默认
                // 开 legacy，enabled 在场以它为准，别名
                // 缺 enabled 即关。
                val maskEnabled = if (isV2) {
                    maskObject != null && !maskDisableRaw &&
                        (maskEnabledRaw ?: !maskIsAlias)
                } else if (maskObject == null) {
                    true
                } else if (maskIsAlias) {
                    !(maskDisableRaw ||
                        (maskEnabledRaw?.let { !it } ?: true))
                } else {
                    !(maskEnabledRaw?.let { !it } ?: maskDisableRaw)
                }
                val maskTlsEnabled = when (
                    val tlsRaw = maskObject?.rawField("tls")
                ) {
                    is Boolean -> tlsRaw
                    is JSONObject ->
                        tlsRaw.rawField("enabled") as? Boolean ?: false
                    else -> false
                }
                fun maskString(field: String): String =
                    (maskObject?.rawField(field) as? String) ?: ""
                if (blank("key")) return "sudoku key required"
                if (isV2) {
                    val keyRaw = json.opt("key")
                    if (keyRaw !is String ||
                        !isValidSudokuV2KeyFormat(keyRaw)
                    ) {
                        return "invalid sudoku v2 key: " +
                            "expected 43-char base64url (32 bytes)"
                    }
                    if (!isValidSudokuV2KeyFormat(serverKey)) {
                        return "invalid sudoku server_key: " +
                            "expected 43-char base64url (32 bytes)"
                    }
                    if (serverKeyRaw != serverKey) {
                        // 两端空白归一写回（同 server 归一口径），
                        // 不让带空格的公钥原样进核心被拒。
                        json.put("server_key", serverKey)
                        bean.config = json.toString()
                    }
                }
                if (!isV2) {
                    val aead = json.optString("aead_method")
                        .trim().lowercase()
                    if (aead.isNotEmpty() && aead !in SUDOKU_AEAD_METHODS) {
                        return "unsupported sudoku aead_method: $aead"
                    }
                }
                val table = json.optString("table_type")
                    .trim().lowercase()
                val tableTypes =
                    if (isV2) SUDOKU_TABLE_TYPES_V2 else SUDOKU_TABLE_TYPES
                if (table.isNotEmpty() && table !in tableTypes) {
                    return "unsupported sudoku table_type: $table"
                }
                if (!isV2) {
                    // multiplex 生效值：httpmask 内的非空值
                    // 覆盖顶层（核心口径，348 M2 补查）；
                    // v1 无论伪装开关核心都查这一项。
                    val mux = maskString("multiplex")
                        .trim().lowercase()
                        .takeIf { it.isNotEmpty() }
                        ?: json.optString("multiplex")
                            .trim().lowercase()
                    if (mux.isNotEmpty() && mux !in SUDOKU_MULTIPLEX_MODES) {
                        return "unsupported sudoku multiplex: $mux"
                    }
                    val customTable = json.optString("custom_table").trim()
                    if (customTable.isNotEmpty() &&
                        !isValidSudokuCustomTable(customTable)
                    ) {
                        return "invalid sudoku custom_table"
                    }
                    val customTables = json.opt("custom_tables")
                        ?.takeIf { it != JSONObject.NULL }
                    if (customTables != null &&
                        (customTables !is JSONArray ||
                            (0 until customTables.length()).any { i ->
                                val entry = customTables.opt(i)
                                entry !is String ||
                                    !isValidSudokuCustomTable(entry)
                            })
                    ) {
                        return "invalid sudoku custom_tables"
                    }
                    if (customTables is JSONArray) {
                        // 同 Go buildClientTables 口径：按归一
                        // （trim/小写/去空格）后的 distinct
                        // pattern 计，上限 16，超了核心整份
                        // 配置起不来，导入期点名。
                        val distinct = (0 until customTables.length())
                            .map {
                                (customTables.opt(it) as String)
                                    .trim().lowercase()
                                    .replace(" ", "")
                            }
                            .distinct().size
                        if (distinct > 16) {
                            return "invalid sudoku custom_tables: " +
                                "at most 16 tables, got $distinct"
                        }
                    }
                    // mode/host/tls 只在伪装开时查（348 M2，
                    // 核心口径）：关时是存量值不下发。host
                    // 查空白/控制字符（Host 头注入，同核心
                    // validateMaskHost）；tls=true 核心明确
                    // 拒绝（legacy 包装不了 TLS）。
                    if (maskEnabled) {
                        val maskMode = maskString("mode")
                            .trim().lowercase()
                        if (maskMode.isNotEmpty() &&
                            maskMode !in SUDOKU_HTTPMASK_MODES
                        ) {
                            return "unsupported sudoku httpmask mode: $maskMode"
                        }
                        if (maskString("host").trim()
                                .any { it <= ' ' || it == '\u007f' }
                        ) {
                            return "invalid sudoku httpmask host"
                        }
                        if (maskTlsEnabled) {
                            return "sudoku httpmask tls is not " +
                                "supported yet: set httpmask tls " +
                                "to false or disable httpmask"
                        }
                    }
                    val paddingMin = json.optInt("padding_min", 10)
                    val paddingMax = json.optInt("padding_max", 30)
                    if (paddingMin !in 0..100 || paddingMax !in 0..100 ||
                        paddingMax < paddingMin
                    ) {
                        return "invalid sudoku padding"
                    }
                }
                val rateRaw = json.opt("padding_rate")
                    ?.takeIf { it != JSONObject.NULL }
                if (rateRaw != null) {
                    val rate = (rateRaw as? Number)?.toDouble()
                    if (rate == null || rate.isNaN() ||
                        rate !in 0.0..1.0
                    ) {
                        return "invalid sudoku padding_rate: $rateRaw"
                    }
                }
                // udp_mode/conns 是 v2 字段：自定义 JSON 原样
                // 进核心，核心按字段在场拒绝无 server_key 的
                // 节点（udp_mode 非空串、conns 非 null，默认
                // 值 on/2 也不例外），导入期同口径点名，不
                // 等连接时整组起不来。Bean 导入路容忍默认值
                // 是因出站构建会省略默认，与此不矛盾。
                val udpRaw = json.opt("udp_mode")
                    ?.takeIf { it != JSONObject.NULL }
                if (!isV2 && udpRaw != null &&
                    !(udpRaw is String && udpRaw.isEmpty())
                ) {
                    return "sudoku udp_mode requires server_key (v2)"
                }
                val connsRaw = json.opt("conns")
                    ?.takeIf { it != JSONObject.NULL }
                if (!isV2 && connsRaw != null) {
                    return "sudoku conns requires server_key (v2)"
                }
                if (udpRaw != null) {
                    val udp = (udpRaw as? String)?.trim()?.lowercase()
                    if (udp == null ||
                        (udp.isNotEmpty() && udp !in SUDOKU_UDP_MODES)
                    ) {
                        return "unsupported sudoku udp_mode: $udpRaw"
                    }
                }
                if (connsRaw != null) {
                    val connsValue = (connsRaw as? Number)?.toDouble()
                    if (connsValue == null ||
                        connsValue % 1.0 != 0.0 ||
                        connsValue.toInt() !in 1..64
                    ) {
                        return "invalid sudoku conns: $connsRaw"
                    }
                }
                // v2 httpmask 只认 disable/tls/host：伪装开时
                // mode/path_root/multiplex 与非法 host 核心
                // 明确拒绝，自定义 JSON 原样进核心，导入期
                // 同口径点名。启用态按别名/enabled 解析
                // （348 M2）：http_mask 没写 enabled 是关，
                // 不查存量字段。
                if (isV2 && maskEnabled) {
                    for (field in listOf(
                        "mode", "path_root", "multiplex",
                    )) {
                        if (maskString(field).isNotBlank()) {
                            return "sudoku httpmask $field is " +
                                "for v1; v2 takes disable, tls and host"
                        }
                    }
                    if (!isValidSudokuMaskAuthority(maskString("host"))) {
                        return "invalid sudoku httpmask host: " +
                            "expected domain or domain:port"
                    }
                }
            }
        }
        return null
    }
    // Chain nodes carry no server/port.
    if (bean is InternalBean) return null
    if (bean.serverAddress.isBlank()) return "empty server"
    // host 与 ProxyLink 同一把尺子：链接导入已规范化，Clash/
    // JSON/通用链接导入在这里兜住，非法 host 点名跳过，合法的
    // 归一（小写/去尾点/punycode/IPv6 去方括号）后落库。
    bean.serverAddress = normalizeHostForExport(bean.serverAddress)
        ?: return "invalid server"
    // Hysteria2 auth 可空（服务端可不设认证），不在此要求。
    if (bean is HysteriaBean) {
        // Hysteria2 uses serverPorts (single port, range or list), not serverPort.
        // serverPorts 与 hopPorts（mport）同为端口段表：逐段验
        // 1..65535、起 ≤ 止，非法整条进 skipped 并点名段表，
        // 合法归一后落库（去空格、起:止统一成起-止）。
        bean.serverPorts = normalizePortSegments(bean.serverPorts)
            ?: return "invalid port: ${bean.serverPorts}"
        if (bean.hopPorts.isNotBlank()) {
            bean.hopPorts = normalizePortSegments(bean.hopPorts)
                ?: return "invalid hysteria2 mport: ${bean.hopPorts}"
        }
        // -114 A2：证书 SHA-256 指纹非空时必须是可归一化的写法（64 位 hex，
        // 可带分隔符，或 32 字节 Base64）；非法值整条跳过、不静默丢指纹。
        if (bean.certificateSha256.isNotBlank() &&
            normalizeCertificateSha256(bean.certificateSha256) == null
        ) return "invalid certificate sha256 fingerprint"
        return null
    }
    if (bean.serverPort !in 1..65535) return "invalid port"
    if (bean is StandardV2RayBean) {
        // type/security/fp 大小写归一并落库（M4）：Clash/JSON
        // 导入不走链接解析器，WS/TLS/Chrome 在这里收口，免得
        // 序列化分支对不上丢字段、security=TLS 降级成明文。
        var type = bean.type.trim().lowercase()
        if (type.endsWith("+tls")) {
            type = type.removeSuffix("+tls")
            if (bean.security.isBlank() ||
                bean.security.trim().equals("none", ignoreCase = true)
            ) {
                bean.security = "tls"
            }
        }
        type = when (type) {
            "h2" -> "http"
            "splithttp" -> "xhttp"
            else -> type
        }
        if (type.isNotBlank() && type !in VALID_TRANSPORTS) {
            return "unsupported transport: ${bean.type}"
        }
        bean.type = type
        var security = bean.security.trim().lowercase()
        if (security !in VALID_SECURITY) {
            return "unsupported security: ${bean.security}"
        }
        if (security == "reality") {
            if (bean.realityPubKey.isNullOrBlank()) {
                return "reality public key required"
            }
            // 库里 reality 存 security=tls + realityPubKey（与链接
            // 解析口径一致）；原样存 reality 出站 isTLS 对不上，
            // REALITY 会被当明文连。
            security = "tls"
        }
        bean.security = security
        bean.utlsFingerprint = bean.utlsFingerprint.trim().lowercase()
        if (bean.utlsFingerprint !in VALID_UTLS_FINGERPRINTS) {
            return "unsupported utls fingerprint: ${bean.utlsFingerprint}"
        }
        // 377 pcs：非法 pin 整条点名，不静默丢降级成不校验。
        if (bean.pinnedCertSha256.isNotBlank()) {
            bean.pinnedCertSha256 =
                normalizeCertificateSha256List(bean.pinnedCertSha256)
                    ?: return "invalid certificate sha256 fingerprint"
        }
        if (bean.echConfig.isNotBlank()) {
            bean.echConfig =
                light.rift.fmt.v2ray.normalizeEchConfig(bean.echConfig)
                    ?: return "invalid ech config"
        }
        if (type == "xhttp") {
            val mode = bean.xhttpMode.trim().lowercase()
            if (mode.isNotBlank() && mode !in VALID_XHTTP_MODES) {
                return "unsupported xhttp mode: ${bean.xhttpMode}"
            }
            bean.xhttpMode = mode
        }
        // 必填凭据（M5）：VMess/VLESS 的 uuid、Trojan 的密码。
        // HttpBean 用户名/密码可空（无认证 HTTP 代理合法），
        // ShadowTLS 密码按版本在下面单独判。
        if (bean is VMessBean && bean.uuid.isBlank()) {
            return "uuid required"
        }
        if (bean is TrojanBean && bean.password.isBlank()) {
            return "password required"
        }
    }
    // AnyTLS 与 StandardV2RayBean 同字段、同核心入口（utls 指纹），同白名单。
    if (bean is AnyTLSBean) {
        bean.utlsFingerprint = bean.utlsFingerprint.trim().lowercase()
        if (bean.utlsFingerprint !in VALID_UTLS_FINGERPRINTS) return "unsupported utls fingerprint: ${bean.utlsFingerprint}"
        if (bean.pinnedCertSha256.isNotBlank()) {
            bean.pinnedCertSha256 =
                normalizeCertificateSha256List(bean.pinnedCertSha256)
                    ?: return "invalid certificate sha256 fingerprint"
        }
        if (bean.echConfig.isNotBlank()) {
            bean.echConfig =
                light.rift.fmt.v2ray.normalizeEchConfig(bean.echConfig)
                    ?: return "invalid ech config"
        }
        if (bean.password.isBlank()) return "password required"
    }
    if (bean is ShadowsocksBean) {
        bean.method = bean.method.trim().lowercase()
        if (bean.method.isBlank()) return "shadowsocks method required"
        // method=none 是无加密形，密码可空；其余方法密码必填。
        if (bean.method != "none" && bean.password.isBlank()) {
            return "password required"
        }
        // ShadowTLS 合成层（327）：启用时 host 必填（无伪装
        // 域名层建不出来）、version 1–3、v2/v3 密码必填、
        // fingerprint 同 uTLS 白名单。编辑页手填与导入合并
        // 同一把尺子，坏值点名进 skipped 不入库。
        if (bean.shadowTlsEnabled) {
            if (bean.shadowTlsHost.isBlank()) {
                return "shadowtls host required"
            }
            // host 含 ';' 不是合法伪装域名，在此点名。
            // password 含 ';'/首尾空格是合法凭据、核心
            // 能连，保存期不硬拦（存量误杀收窄）：只有
            // 拼 plugin 串的两处才拒绝——Clash 导入拼接
            // （RawUpdater）与链接导出（ShadowsocksFmt
            // toUri），那两处 ';' 会被当分隔符截断、
            // 首尾空格会被对方解析 trim 掉。
            if (';' in bean.shadowTlsHost) {
                return "shadowtls host must not contain ';'"
            }
            if (bean.shadowTlsVersion !in 1..3) {
                return "unsupported shadowtls version: ${bean.shadowTlsVersion}"
            }
            if (bean.shadowTlsVersion in 2..3 &&
                bean.shadowTlsPassword.isBlank()
            ) {
                return "shadowtls password required"
            }
            bean.shadowTlsFingerprint =
                bean.shadowTlsFingerprint.trim().lowercase()
            if (bean.shadowTlsFingerprint !in VALID_UTLS_FINGERPRINTS) {
                return "unsupported utls fingerprint: ${bean.shadowTlsFingerprint}"
            }
        }
    }
    if (bean is TuicBean) {
        if (bean.uuid.isBlank()) return "uuid required"
        // token 可空（服务端可不设密码）；枚举值归一小写落库，
        // 白名单外点名进 skipped（核心不认会整组起不来）。
        bean.congestionController =
            bean.congestionController.trim().lowercase()
        if (bean.congestionController !in VALID_TUIC_CONGESTION) {
            return "unsupported tuic congestion_control: ${bean.congestionController}"
        }
        bean.udpRelayMode = bean.udpRelayMode.trim().lowercase()
        if (bean.udpRelayMode !in VALID_TUIC_UDP_RELAY) {
            return "unsupported tuic udp_relay_mode: ${bean.udpRelayMode}"
        }
    }
    if (bean is SnellBean) {
        if (bean.psk.isNullOrBlank()) return "snell psk required"
        bean.obfsMode = bean.obfsMode?.trim()?.lowercase() ?: ""
        if (bean.obfsMode !in VALID_SNELL_OBFS) {
            return "unsupported snell obfs-mode: ${bean.obfsMode}"
        }
        // network 组合形去空格归一（tcp, udp -> tcp,udp）。
        bean.network = bean.network?.trim()?.lowercase()
            ?.replace(" ", "") ?: ""
        if (bean.network !in VALID_SNELL_NETWORK) {
            return "unsupported snell network: ${bean.network}"
        }
        bean.mode = bean.mode?.trim()?.lowercase() ?: ""
        if (bean.mode !in VALID_SNELL_MODE) {
            return "unsupported snell mode: ${bean.mode}"
        }
    }
    if (bean is NaiveBean) {
        bean.proto = bean.proto?.trim()?.lowercase() ?: "https"
        if (bean.proto !in setOf("https", "quic")) {
            return "unsupported naive proto: ${bean.proto}"
        }
        if ((bean.insecureConcurrency ?: 0) < 0) {
            return "invalid naive insecure-concurrency"
        }
        // sni host 归一（同 server 一把尺子）：大小写/尾点/
        // punycode 归一落库，带端口/空格/通配符这类非法
        // host 点名，不原样发给核心握手失败。
        if (!bean.sni.isNullOrBlank()) {
            bean.sni = normalizeHostForExport(bean.sni)
                ?: return "invalid naive sni"
        }
        // extraHeaders 每行须是 "Key: Value" 形：无冒号/
        // 头名含非法字符的行构建期会被静默丢弃，编辑
        // 保存与导入在此点名，不让坏行进库。空行容忍
        // （多行输入常见）。重复头名是合法多值头，不
        // 拒绝（存量误杀收窄）；构建期 Map 取舍保持
        // 现状（后写覆盖，见 NaiveBuildConfig）。
        for (line in bean.extraHeaders.orEmpty().lineSequence()) {
            if (line.isBlank()) continue
            val colon = line.indexOf(':')
            val key = if (colon > 0) {
                line.substring(0, colon).trim()
            } else {
                ""
            }
            if (!isValidHeaderName(key) ||
                line.any {
                    (it < ' ' && it != '\t') || it == '\u007f'
                }
            ) {
                return "invalid naive extra-headers line: " +
                    line.trim().take(32)
            }
        }
        // certificates 非空须是完整 PEM：BEGIN/END 成对
        // 交替、体内只含 base64 与空白。截断/粘错的证书
        // 原样发给核心整份配置起不来，导入/保存期点名。
        if (!bean.certificates.isNullOrBlank()) {
            if (!isValidCertificatePem(bean.certificates)) {
                return "invalid naive certificates: " +
                    "expected PEM certificate"
            }
        }
    }
    if (bean is SudokuBean) {
        // 导入期记下的非法输入（v2 带非默认 v1 字段、布尔
        // 字段写了非法值等）先点名，不让它被后面的默认值
        // 盖掉。版本感知（339）：有 server_key 即 v2，table
        // 只认 prefer_ascii/prefer_entropy（up_* 仍拒），
        // aead/custom/multiplex/httpmaskMode/padding_min/max
        // 是 v1 专属，v2 跳过拦截（存量值保留、切回 v1 还在，
        // 出站/导出不带）；rate/udp/conns 两版同尺子。
        if (bean.importError.isNotEmpty()) return bean.importError
        if (bean.key.isNullOrBlank()) return "sudoku key required"
        bean.serverKey = bean.serverKey?.trim() ?: ""
        val isV2 = bean.isV2
        if (isV2) {
            if (!isValidSudokuV2KeyFormat(bean.key)) {
                return "invalid sudoku v2 key: " +
                    "expected 43-char base64url (32 bytes)"
            }
            if (!isValidSudokuV2KeyFormat(bean.serverKey)) {
                return "invalid sudoku server_key: " +
                    "expected 43-char base64url (32 bytes)"
            }
        }
        bean.aeadMethod = bean.aeadMethod?.trim()?.lowercase()
            ?.takeIf { it.isNotEmpty() } ?: "chacha20-poly1305"
        if (!isV2 && bean.aeadMethod !in SUDOKU_AEAD_METHODS) {
            return "unsupported sudoku aead_method: ${bean.aeadMethod}"
        }
        bean.tableType = bean.tableType?.trim()?.lowercase()
            ?.takeIf { it.isNotEmpty() }
            ?: if (isV2) "prefer_ascii" else "prefer_entropy"
        val tableTypes =
            if (isV2) SUDOKU_TABLE_TYPES_V2 else SUDOKU_TABLE_TYPES
        if (bean.tableType !in tableTypes) {
            return "unsupported sudoku table_type: ${bean.tableType}"
        }
        bean.customTable = bean.customTable?.trim()?.lowercase() ?: ""
        if (!isV2 && bean.customTable.isNotEmpty() &&
            !isValidSudokuCustomTable(bean.customTable)
        ) {
            return "invalid sudoku custom_table"
        }
        val tables = bean.customTables?.split('\n', ',', ';')
            ?.map { it.trim().lowercase() }
            ?.filter { it.isNotEmpty() }
            .orEmpty()
        if (!isV2 && tables.any { !isValidSudokuCustomTable(it) }) {
            return "invalid sudoku custom_tables"
        }
        if (!isV2) {
            // 同 Go buildClientTables 口径：distinct
            // pattern（已 trim/小写）上限 16，超了核心
            // 整份配置起不来，保存/导入期点名。
            val distinct = tables.distinct().size
            if (distinct > 16) {
                return "invalid sudoku custom_tables: " +
                    "at most 16 tables, got $distinct"
            }
        }
        // 归一回一行一个，与编辑页/出站构建同口径。
        bean.customTables = tables.joinToString("\n")
        if (!isV2) {
            if ((bean.paddingMin ?: -1) !in 0..100 ||
                (bean.paddingMax ?: -1) !in 0..100
            ) {
                return "invalid sudoku padding"
            }
            if ((bean.paddingMax ?: 0) < (bean.paddingMin ?: 0)) {
                return "invalid sudoku padding: max < min"
            }
        }
        // padding_rate 两版通用：0..1 且非 NaN（哨兵 -1.0
        // 与编辑页非法输入同落这里点名）。
        bean.paddingRate = bean.paddingRate ?: 0.0
        if (bean.paddingRate.isNaN() ||
            bean.paddingRate !in 0.0..1.0
        ) {
            return "invalid sudoku padding_rate: ${bean.paddingRate}"
        }
        bean.multiplex = bean.multiplex?.trim()?.lowercase()
            ?.takeIf { it.isNotEmpty() } ?: "off"
        if (!isV2 && bean.multiplex !in SUDOKU_MULTIPLEX_MODES) {
            return "unsupported sudoku multiplex: ${bean.multiplex}"
        }
        // udp/conns 只 v2 写出，但枚举/区间两版都验：v1 存量
        // 非默认值（编辑切回）不拦，非法值不进库。
        // force（原生 QUIC）核心未实现会明确报错，应用层
        // 不拦截（保存/写出照常，报错留给核心明示）。
        bean.udpMode = bean.udpMode?.trim()?.lowercase()
            ?.takeIf { it.isNotEmpty() } ?: "on"
        if (bean.udpMode !in SUDOKU_UDP_MODES) {
            return "unsupported sudoku udp_mode: ${bean.udpMode}"
        }
        bean.conns = bean.conns ?: 2
        if (bean.conns !in 1..64) {
            return "invalid sudoku conns: ${bean.conns}"
        }
        bean.httpmaskMode = bean.httpmaskMode?.trim()?.lowercase()
            ?.takeIf { it.isNotEmpty() }
            ?: if (isV2) "" else "legacy"
        if (!isV2 && bean.httpmaskMode !in SUDOKU_HTTPMASK_MODES) {
            return "unsupported sudoku httpmask mode: ${bean.httpmaskMode}"
        }
        bean.httpmaskTls = bean.httpmaskTls?.trim()?.lowercase() ?: ""
        if (bean.httpmaskTls !in setOf("", "true", "false")) {
            return "invalid sudoku httpmask tls"
        }
        // v1 + mask 启用 + tls=true：核心明确拒绝（343），存量
        // 节点会让整份配置起不来。导入/保存期点名拒绝并给出路，
        // 不等连接时整组报错才发现是哪台。mask 关时 tls 不下发、
        // 存量值保留不拦（同核心口径）；v2 的 httpmask 由核心
        // 按启用与否统一报错，应用层不另拦。
        if (!isV2 && bean.httpmaskDisable != true &&
            bean.httpmaskTls == "true"
        ) {
            return "sudoku httpmask tls is not supported yet: " +
                "set httpmask tls to false or disable httpmask"
        }
        bean.httpmaskHost = bean.httpmaskHost?.trim() ?: ""
        // 同 Go validateMaskHost 口径：内部空格/控制字符
        // 能冲出 Host 头行（CRLF 注入），核心连接期才
        // 报错，保存/导入期点名。mask 关时 host 不下发、
        // 存量值保留不拦（同 Go 只在启用时验）。
        if (bean.httpmaskDisable != true &&
            bean.httpmaskHost.any { it <= ' ' || it == '\u007f' }
        ) {
            return "invalid sudoku httpmask host: " +
                "contains whitespace or control character"
        }
        // v2 host 只作 Host/SNI（domain 或 domain:port），
        // 非法形核心明确拒绝，保存/导入期同口径点名。
        if (isV2 && bean.httpmaskDisable != true &&
            !isValidSudokuMaskAuthority(bean.httpmaskHost)
        ) {
            return "invalid sudoku httpmask host: " +
                "expected domain or domain:port"
        }
        bean.httpmaskPathRoot = bean.httpmaskPathRoot?.trim() ?: ""
    }
    if (bean is SSHBean) {
        if (bean.username.isBlank()) return "ssh username required"
        when (bean.authType) {
            SSHBean.AUTH_TYPE_NONE -> Unit
            SSHBean.AUTH_TYPE_PASSWORD ->
                if (bean.password.isBlank()) return "password required"
            SSHBean.AUTH_TYPE_PRIVATE_KEY ->
                if (bean.privateKey.isBlank()) {
                    return "ssh private key required"
                }
            else -> return "unsupported ssh auth type: ${bean.authType}"
        }
    }
    // SOCKS / HTTP / MASQUE 用户名密码可空（无认证合法），不要求。
    if (bean is MasqueBean) {
        // version 只认 1–3（0 已在导入期归一为默认 3）；
        // 非法值发给核心整组起不来，导入期点名跳过。
        if (bean.version !in 1..3) {
            return "unsupported masque version: ${bean.version}"
        }
        // 368 Issue #1：证书型字段坏值同样点名跳过，
        // 不带进库让核心启动整组报错、也不静默丢弃
        // 降级成无认证连接。mtu 0 = 核心默认。
        if (bean.mtu != 0 && bean.mtu !in 576..16000) {
            return "invalid masque mtu"
        }
        for (line in bean.address.lineSequence()) {
            val cidr = line.trim()
            if (cidr.isEmpty()) continue
            if (!light.rift.fmt.CustomConfigItems.isValidCidr(cidr)) {
                return "invalid masque address"
            }
        }
        for (line in bean.certificatePublicKeySha256
            .lineSequence()) {
            val pin = line.trim()
            if (pin.isEmpty()) continue
            val deSep = pin.filter { it != ':' && it != ' ' }
            val hexForm = deSep.length == 64 && deSep.all {
                it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F'
            }
            // Base64 形钉死 32 字节规范形：43 个 base64
            // 字符 + 尾单个 '='（旧尺子只数总长 44，
            // '=' 出现在中间也放行，核心解码才报错）。
            val base64Form = pin.length == 44 &&
                pin.endsWith("=") &&
                pin.dropLast(1).all {
                    it in 'A'..'Z' || it in 'a'..'z' ||
                        it in '0'..'9' || it == '+' || it == '/'
                }
            if (!hexForm && !base64Form) {
                return "invalid masque certificate public key pin"
            }
        }
        // protocol 是核心 enum：归一 trim/小写落库，
        // 白名单外点名（坏值发过去整组起不来）。
        bean.protocol = bean.protocol.trim().lowercase()
        if (bean.protocol !in
            setOf("", "connect-ip", "cf-connect-ip")
        ) {
            return "unsupported masque protocol: " +
                bean.protocol.take(32)
        }
        // headers 每行须是 "Key: Value" 形，头名 token
        // 字符集同 Naive extraHeaders 一把尺子；坏行
        // 构建期会被静默丢弃，保存/导入在此点名。
        // 不回显行内容（可能含认证头）。
        for (line in bean.headers.lineSequence()) {
            if (line.isBlank()) continue
            val colon = line.indexOf(':')
            val key = if (colon > 0) {
                line.substring(0, colon).trim()
            } else {
                ""
            }
            if (!isValidHeaderName(key) ||
                line.any {
                    (it < ' ' && it != '\t') || it == '\u007f'
                }
            ) {
                return "invalid masque headers: " +
                    "expected 'Key: Value' per line"
            }
        }
        // 证书与私钥须成对：只给一半核心握手必失败，
        // 点名跳过好过导进来连不上查不出原因。
        if (bean.clientCertificate.isBlank() !=
            bean.clientKey.isBlank()
        ) {
            return "masque client certificate and key must pair"
        }
        // 证书/私钥非空须是完整 PEM（同 Naive
        // certificates 尺子）：截断/粘错原样发给核心
        // 整份配置起不来，导入/保存期点名。
        if (bean.clientCertificate.isNotBlank() &&
            !isValidCertificatePem(bean.clientCertificate)
        ) {
            return "invalid masque client certificate: " +
                "expected PEM certificate"
        }
        if (bean.clientKey.isNotBlank() &&
            !isValidPrivateKeyPem(bean.clientKey)
        ) {
            return "invalid masque client key: " +
                "expected PEM private key"
        }
        // 369 Issue #1：http2_connect_mode 是核心 enum，
        // 坏值发过去整组起不来，点名跳过；大小写不
        // 敏感（构建期归一小写）。tls.engine 只认空/go：
        // apple 是 Apple 平台 Network.framework、
        // windows 是 Windows Schannel（beta.7 源码
        // apple_client.go 限 darwin、windows_client.go
        // 限 windows，其余平台 stub 直接报错），安卓
        // 上写了必连不上，点名拒不静默改 go。alpn
        // 一行一个协议名，行内不许带空白或逗号
        // （逗号形是别家写法，整行发过去核心不认）。
        if (bean.http2ConnectMode.trim().lowercase() !in
            setOf("", "extended", "plain")
        ) {
            return "invalid masque http2 connect mode"
        }
        if (bean.tlsEngine.trim().lowercase() !in
            setOf("", "go")
        ) {
            return "unsupported masque tls engine: " +
                bean.tlsEngine.trim().lowercase().take(32) +
                " (only go on Android)"
        }
        for (line in bean.tlsAlpn.lineSequence()) {
            val alpn = line.trim()
            if (alpn.isEmpty()) continue
            if (alpn.any { it.isWhitespace() || it == ',' }) {
                return "invalid masque tls alpn"
            }
        }
    }
    if (bean is WireGuardBean) {
        // WARP 批：WG endpoint 的密钥必须是 base64 32 字节、
        // localAddress 非空；坏条目进 skipped 点名，不进库让
        // 核心启动时整组报错。preSharedKey 非空时同验。
        // 263 审核补：localAddress 逐条验 CIDR/IP、mtu 区间、
        // reserved 可解析；密钥验过即归一标准 base64 落库
        // （构建期再归一一次兜存量）。
        if (bean.localAddress.isBlank()) return "empty wireguard local address"
        if (!wireGuardLocalAddressesValid(bean.localAddress)) {
            return "invalid wireguard local address"
        }
        val privateKey = normalizeWireGuardKey(bean.privateKey)
            ?: return "invalid wireguard private key"
        val peerPublicKey = normalizeWireGuardKey(bean.peerPublicKey)
            ?: return "invalid wireguard peer public key"
        if (bean.peerPreSharedKey.isNotBlank() &&
            normalizeWireGuardKey(bean.peerPreSharedKey) == null
        ) return "invalid wireguard pre-shared key"
        if (bean.mtu != 0 && bean.mtu !in 576..9000) {
            return "invalid wireguard mtu"
        }
        if (bean.reserved.isNotBlank() &&
            parseWireGuardReserved(bean.reserved) == null
        ) return "invalid wireguard reserved"
        bean.privateKey = privateKey
        bean.peerPublicKey = peerPublicKey
        if (bean.peerPreSharedKey.isNotBlank()) {
            bean.peerPreSharedKey =
                normalizeWireGuardKey(bean.peerPreSharedKey)!!
        }
    }
    if (bean is ShadowTLSBean) {
        // sing-box 1.15 shadowtls 客户端：v1 只做一次普通 TLS 握手，密码不进
        // 握手（protocol/shadowtls/outbound.go 只在 v2/v3 调
        // DefaultTLSHandshakeFunc(password)）；服务端同理，password 是 v2
        // 专属、users 是 v3 专属。所以 v1 密码可空，v2/v3 必须有密码。
        if (bean.version !in 1..3) return "unsupported shadowtls version: ${bean.version}"
        if (bean.version in 2..3 && bean.password.isBlank()) return "shadowtls password required"
    }
    return null
}

/**
 * One-line summary of a link that failed to parse, for the skipped list.
 * Only the #fragment (node name) is used, never the link body: the body
 * holds base64 credentials and must not land in the update dialog.
 */
fun linkHint(link: String): String {
    val scheme = link.substringBefore("://", "")
    val name = link.substringAfter('#', "").trim().take(24)
    return if (name.isNotEmpty()) "$name ($scheme)" else "$scheme://…"
}

/**
 * Parse an SS `shadow-tls` plugin string (`shadow-tls;host=..;password=..;
 * version=..[;fingerprint=..]`, SIP002 plugin shape) into its options,
 * or null when the plugin is not shadow-tls. Values keep everything after
 * the first `=` (a base64 password may itself contain `=`) and are NOT
 * trimmed: a password with leading/trailing spaces is a legal
 * credential and must land in the bean intact, not be silently
 * trimmed into a different one (merge trims host/version/
 * fingerprint explicitly). Only re-export to a plugin string
 * rejects such a password (ShadowsocksFmt.toUri).
 */
fun parseShadowTlsPluginOpts(plugin: String): Map<String, String>? {
    val parts = plugin.split(';')
    if (parts.isEmpty() || parts[0].trim() != "shadow-tls") return null
    val opts = HashMap<String, String>()
    for (part in parts.drop(1)) {
        val key = part.substringBefore('=').trim()
        val value = part.substringAfter('=', "")
        if (key.isNotEmpty()) opts[key] = value
    }
    return opts
}

/**
 * Merge an SS bean's `shadow-tls` plugin into the bean itself (327):
 * host/password/version/fingerprint land in the bean's shadowTls*
 * fields and the plugin string is cleared, so the list shows ONE node
 * (the old split into SS + sibling ShadowTLS node made users pick the
 * sibling layer by mistake and fail). Host becomes the camouflage
 * SNI, fingerprint defaults to chrome, version defaults to 2 when
 * absent (mihomo default). Returns false (reason appended to
 * [skipped]) when the opts cannot form a usable layer — no host
 * means no camouflage, so the SS node must be skipped too, never
 * imported with a dangling plugin.
 */
fun mergeShadowTlsPlugin(
    ssBean: ShadowsocksBean,
    skipped: MutableList<String>
): Boolean {
    val opts = parseShadowTlsPluginOpts(ssBean.plugin) ?: return false
    // host/version/fingerprint 容忍分隔符旁的空格（手写
    // plugin 串常见），显式 trim；password 原样保留
    // （首尾空格是合法凭据，见 parse 注释）。
    val host = opts["host"].orEmpty().trim()
    if (host.isBlank()) {
        skipped.add("${ssBean.displayName()} (shadow-tls plugin: missing host)")
        return false
    }
    // I9：version 缺省才默认 2；写了非法值（非数字、1–3 之外）
    // 不静默改写，记 skipped、整节点跳过。
    val versionRaw = opts["version"]?.trim()?.takeIf { it.isNotBlank() }
    val version = when {
        versionRaw == null -> 2
        versionRaw.toIntOrNull()?.takeIf { it in 1..3 } != null ->
            versionRaw.toInt()
        else -> {
            skipped.add(
                "${ssBean.displayName()} " +
                    "(shadow-tls version invalid: $versionRaw)"
            )
            return false
        }
    }
    ssBean.shadowTlsEnabled = true
    ssBean.shadowTlsHost = host
    ssBean.shadowTlsPassword = opts["password"].orEmpty()
    ssBean.shadowTlsVersion = version
    ssBean.shadowTlsFingerprint =
        opts["fingerprint"]?.trim()?.takeIf { it.isNotBlank() }
            ?: "chrome"
    val reason = validateBean(ssBean)
    if (reason != null) {
        skipped.add(
            "${ssBean.displayName()} (shadow-tls layer invalid: $reason)"
        )
        return false
    }
    ssBean.plugin = ""
    return true
}

/**
 * Merge every SS bean carrying a `shadow-tls` plugin into a single
 * node (327; previously expanded into SS + sibling ShadowTLS node).
 * Runs after validation in every import path (share links, Clash
 * subscriptions, sing-box JSON). The plugin must never reach config
 * generation: sing-box 1.15 implements SS `plugin` as SIP003 (spawns
 * a plugin binary at dial time) and Android has no shadow-tls
 * binary, so passthrough can never connect — config generation
 * splits the merged node back into ss + shadowtls outbounds joined
 * by detour. A layer that cannot be built drops its SS bean too,
 * with a skipped line. A dialer-proxy / detour link recorded for
 * the SS node stays on the merged node: it becomes the front of
 * the whole node (entry→exit: dialer-proxy, shadowtls, SS).
 * Old dual-node data already in the database is untouched and
 * keeps working through the node-level front.
 */
fun expandShadowTlsFronts(
    beans: MutableList<AbstractBean>,
    links: MutableList<FrontLink>,
    skipped: MutableList<String>
) {
    val ssBeans = beans.filterIsInstance<ShadowsocksBean>()
        .filter { parseShadowTlsPluginOpts(it.plugin) != null }
    for (ssBean in ssBeans) {
        if (!mergeShadowTlsPlugin(ssBean, skipped)) {
            beans.removeAll { it === ssBean }
            links.removeAll { it.bean === ssBean }
        }
    }
}

/**
 * 深链导入的 scheme 白名单（2026-12-21）：与 AndroidManifest
 * 里 MainActivity 的 VIEW intent-filter 一一对应（clash/sn
 * 订阅 + 各协议节点链接）。MainActivity.onNewIntent 只解析
 * 白名单内的 data——应用内部 Intent（小部件打开首页、通知
 * 等）即使带了 data 也不误触发链接导入。新增协议深链时
 * manifest 与这里同步加。
 */
private val IMPORTABLE_LINK_SCHEMES = setOf(
    "clash", "sn",
    "ss", "ssr", "socks", "socks4", "socks4a", "socksa", "socks5",
    "vmess", "vless", "trojan", "hysteria2", "hy2",
    "tuic", "anytls", "snell", "masque", "naive", "naive+https", "naive+quic",
    "sudoku",
)

fun isImportableLinkScheme(scheme: String?): Boolean =
    scheme?.lowercase() in IMPORTABLE_LINK_SCHEMES

/**
 * [inSubscription]：正文已经是订阅内容（订阅更新抓回来的）时为 true。
 * 此时正文里一条带路径的 http(s) 信息链接（官网/续费页）只是跳过记账，
 * 不能抛 SubscriptionFoundException 把整份订阅打失败、弹窗只剩类名
 * （191 审计 B⑦）。剪贴板粘贴订阅链接等非订阅语境保持 false：单条
 * http 链接仍抛异常，由调用方弹「导入订阅」确认。
 */
suspend fun parseProxies(text: String, inSubscription: Boolean = false): ParseResult {
    val spaceSplitLinks = text.split('\n').flatMap { it.trim().split(' ') }
    val lineSplitLinks = text.split('\n').map { it.trim() }

    val entities = ArrayList<AbstractBean>()
    val entitiesByLine = ArrayList<AbstractBean>()
    val skipped = ArrayList<String>()
    val skippedByLine = ArrayList<String>()

    fun String.parseLink(entities: ArrayList<AbstractBean>, skipped: MutableList<String>) {
        if (startsWith("clash://install-config?") || startsWith("sn://subscription?")) {
            throw SubscriptionFoundException(this)
        }

        val link = this

        /** Tries one parser and logs the attempt; a failed parse only logs. */
        fun tryParse(
            label: String,
            parse: (String) -> AbstractBean,
            onFailure: (Throwable) -> Unit = {
                Logs.w(it)
                skipped.add(linkHint(link))
            }
        ) {
            // 只记协议名与链接长度，不记整条链接：链接里含 base64 用户名密码与
            // 服务器地址，整条打进日志等于把节点凭据写进 rift.log（导出时脱敏
            // 也要靠正则兜，源头不记最稳）。
            Logs.d("Try parse $label link (len=${link.length})")
            runCatching { entities.add(parse(link)) }.onFailure(onFailure)
        }

        // Dispatch order matters: the first matching prefix wins.
        when {
            link.startsWith("sn://") ->
                tryParse("universal", ::parseUniversal)
            link.startsWith("socks://") || link.startsWith("socks4://") ||
                link.startsWith("socks4a://") || link.startsWith("socks5://") ->
                tryParse("socks", ::parseSOCKS)
            link.matches("(http|https)://.*".toRegex()) ->
                tryParse("http", ::parseHttp) { error ->
                    Logs.w(error)
                    if (inSubscription) {
                        skipped.add("${linkHint(link)} (not an http proxy link)")
                        return@tryParse
                    }
                    val clashUrl = HttpUrl.Builder()
                        .scheme("https")
                        .host("install-config")
                        .addQueryParameter("url", link)
                        .build()
                        .toString()
                        .replaceFirst("https://", "clash://")
                    throw (SubscriptionFoundException(clashUrl))
                }
            link.startsWith("vmess://") ->
                tryParse("v2ray", ::parseV2Ray)
            link.startsWith("vless://") ->
                tryParse("v2ray", ::parseV2Ray)
            link.startsWith("trojan://") ->
                tryParse("trojan", ::parseTrojan)
            link.startsWith("ss://") ->
                tryParse("shadowsocks", ::parseShadowsocks)
            link.startsWith("hysteria2://") || link.startsWith("hy2://") ->
                tryParse("hysteria2", ::parseHysteria2)
            link.startsWith("tuic://") ->
                tryParse("TUIC", ::parseTuic)
            link.startsWith("anytls://") ->
                tryParse("anytls", ::parseAnytls)
            link.startsWith("snell://") ->
                tryParse("snell", ::parseSnell)
            link.startsWith("masque://") ->
                tryParse("masque", ::parseMasque)
            link.startsWith("naive://") || link.startsWith("naive+https://") ||
                link.startsWith("naive+quic://") ->
                tryParse("naive", ::parseNaive)
            link.startsWith("sudoku://") ->
                tryParse("sudoku", ::parseSudoku)
        }
    }

    for (link in spaceSplitLinks) {
        link.parseLink(entities, skipped)
    }
    for (link in lineSplitLinks) {
        link.parseLink(entitiesByLine, skippedByLine)
    }

    if (entities.size == entitiesByLine.size) {
        // Same node parsed two ways but with a different display name:
        // noted for diagnosis only, it does not change which list is returned.
        hasDisplayNameDrift(entities, entitiesByLine)
    }
    // The winning split's failures are the ones to report; a line that
    // failed in one split but parsed in the other is not a skip.
    val (parsed, failed) = if (entities.size > entitiesByLine.size) {
        entities to skipped
    } else {
        entitiesByLine to skippedByLine
    }
    val valid = ArrayList<AbstractBean>()
    val allSkipped = ArrayList<String>()
    val links = ArrayList<FrontLink>()
    allSkipped.addAll(failed.distinct())
    for (bean in parsed) {
        val reason = validateBean(bean)
        if (reason == null) {
            valid.add(bean)
        } else {
            allSkipped.add("${bean.displayName()} (invalid: $reason)")
        }
    }
    valid.forEach { it.initializeDefaultValues() }
    expandShadowTlsFronts(valid, links, allSkipped)
    return ParseResult(valid, allSkipped.distinct().take(20), links)
}

/**
 * Compares the two parses entry by entry. True when some entry is the same
 * node in both lists but carries a different display name.
 */
private fun hasDisplayNameDrift(first: List<AbstractBean>, second: List<AbstractBean>): Boolean {
    first.forEachIndexed { index, bean ->
        val lineBean = second[index]
        if (bean == lineBean && bean.displayName() != lineBean.displayName()) return true
    }
    return false
}

fun <T : Serializable> T.applyDefaultValues(): T {
    initializeDefaultValues()
    return this
}
