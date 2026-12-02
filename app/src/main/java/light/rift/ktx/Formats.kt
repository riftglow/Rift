package light.rift.ktx

import com.google.gson.JsonParser
import light.rift.fmt.AbstractBean
import light.rift.fmt.Serializable
import light.rift.fmt.http.parseHttp
import light.rift.fmt.hysteria.HysteriaBean
import light.rift.fmt.hysteria.parseHysteria2
import light.rift.fmt.internal.InternalBean
import light.rift.fmt.parseUniversal
import light.rift.fmt.shadowsocks.parseShadowsocks
import light.rift.fmt.socks.parseSOCKS
import light.rift.fmt.snell.parseSnell
import light.rift.fmt.trojan.parseTrojan
import light.rift.fmt.tuic.parseTuic
import light.rift.fmt.v2ray.StandardV2RayBean
import light.rift.fmt.v2ray.parseV2Ray
import light.rift.core.proxy.anytls.parseAnytls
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
data class ParseResult(val profiles: List<AbstractBean>, val skipped: List<String>)

private val VALID_TRANSPORTS = setOf("tcp", "ws", "http", "quic", "grpc", "httpupgrade", "xhttp", "h2")
private val VALID_SECURITY = setOf("", "tls", "reality", "none")
private val VALID_XHTTP_MODES = setOf("auto", "packet-up", "stream-up", "stream-one")

/**
 * Post-parse check, run before initializeDefaultValues() so a missing
 * value is reported instead of silently defaulted (port 0 -> 1080,
 * blank server -> 127.0.0.1). Returns null when the bean is usable,
 * or a short reason when it must be skipped instead of imported.
 * Whitelists are the values buildSingBoxOutboundStreamSettings and
 * the parsers actually emit; normalizeXhttpMode defines the xhttp modes.
 */
fun validateBean(bean: AbstractBean): String? {
    // Raw sing-box JSON (ConfigBean) and chain nodes carry no server/port.
    if (bean is InternalBean) return null
    if (bean.serverAddress.isBlank()) return "empty server"
    if (bean is HysteriaBean) {
        // Hysteria2 uses serverPorts (single port, range or list), not serverPort.
        val firstPort = bean.serverPorts.substringBefore('-').substringBefore(',').trim().toIntOrNull()
        if (firstPort == null || firstPort !in 1..65535) return "invalid port"
        return null
    }
    if (bean.serverPort !in 1..65535) return "invalid port"
    if (bean is StandardV2RayBean) {
        val type = bean.type.lowercase()
        if (type.isNotBlank() && type !in VALID_TRANSPORTS) return "unsupported transport: ${bean.type}"
        val security = bean.security.lowercase()
        if (security !in VALID_SECURITY) return "unsupported security: ${bean.security}"
        if (security == "reality" && bean.realityPubKey.isNullOrBlank()) return "reality public key required"
        if (type == "xhttp") {
            val mode = bean.xhttpMode.trim().lowercase()
            if (mode.isNotBlank() && mode !in VALID_XHTTP_MODES) return "unsupported xhttp mode: ${bean.xhttpMode}"
        }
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

suspend fun parseProxies(text: String): ParseResult {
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
    return ParseResult(valid, allSkipped.distinct().take(20))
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
