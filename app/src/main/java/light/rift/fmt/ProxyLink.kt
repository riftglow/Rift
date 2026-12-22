package light.rift.fmt

import java.io.ByteArrayOutputStream
import java.net.IDN

/**
 * Rift 自有的代理分享链接拆解器（去 NekoBox 化阶段 2）。
 *
 * 只处理 `scheme://[userinfo@]host[:port][/path][?query][#fragment]`
 * 这一类链接的公共骨架，供各协议解析器共用；
 * 各协议的字段语义（默认端口、插件、TLS 标记等）仍由各自的 Fmt 决定。
 *
 * 行为口径与此前借道 okhttp HttpUrl 时保持一致：
 * - userinfo / fragment 按百分号解码，`+` 不当空格；
 * - query 值按表单口径解码，`+` 当空格；
 * - host 小写化、国际化域名转 punycode、IPv6 去方括号；
 * - 端口缺省或冒号后为空时用调用方给的默认端口，越界视为坏链接。
 */
internal class ProxyLink private constructor(
    val scheme: String,
    val username: String,
    val password: String,
    val host: String,
    val port: Int,
    val path: String,
    private val query: Map<String, String?>,
    val fragment: String?,
) {
    fun queryParameter(name: String): String? = query[name]

    /** 同一链接只换 fragment（外层名称覆盖内层时用）。 */
    fun withFragment(newFragment: String?): ProxyLink =
        ProxyLink(scheme, username, password, host, port, path, query, newFragment)

    companion object {
        /** 解析失败返回 null，由调用方决定报错文案。 */
        fun parse(link: String, defaultPort: Int): ProxyLink? {
            val trimmed = link.trim { it <= ' ' }
            val schemeEnd = trimmed.indexOf("://")
            if (schemeEnd <= 0) return null
            val scheme = trimmed.substring(0, schemeEnd).lowercase()
            var rest = trimmed.substring(schemeEnd + 3)

            var fragment: String? = null
            val hash = rest.indexOf('#')
            if (hash >= 0) {
                fragment = percentDecode(rest.substring(hash + 1))
                rest = rest.substring(0, hash)
            }

            var query = emptyMap<String, String?>()
            val question = rest.indexOf('?')
            if (question >= 0) {
                query = parseQuery(rest.substring(question + 1))
                rest = rest.substring(0, question)
            }

            var path = "/"
            val slash = rest.indexOf('/')
            if (slash >= 0) {
                path = rest.substring(slash)
                rest = rest.substring(0, slash)
            }

            var username = ""
            var password = ""
            val at = rest.lastIndexOf('@')
            if (at >= 0) {
                val userinfo = rest.substring(0, at)
                rest = rest.substring(at + 1)
                val colon = userinfo.indexOf(':')
                if (colon >= 0) {
                    username = percentDecode(userinfo.substring(0, colon))
                    password = percentDecode(userinfo.substring(colon + 1))
                } else {
                    username = percentDecode(userinfo)
                }
            }

            val hostPort = splitHostPort(rest) ?: return null
            val host = normalizeHost(hostPort.first) ?: return null
            val port = when {
                hostPort.second == null -> defaultPort
                hostPort.second!!.isEmpty() -> defaultPort
                else -> hostPort.second!!.toIntOrNull()
                    ?.takeIf { it in 0..65535 } ?: return null
            }

            return ProxyLink(scheme, username, password, host, port, path, query, fragment)
        }

        private fun splitHostPort(authority: String): Pair<String, String?>? {
            if (authority.startsWith("[")) {
                val close = authority.indexOf(']')
                if (close < 0) return null
                val host = authority.substring(1, close)
                val tail = authority.substring(close + 1)
                return when {
                    tail.isEmpty() -> host to null
                    tail.startsWith(":") -> host to tail.substring(1)
                    else -> null
                }
            }
            val colon = authority.lastIndexOf(':')
            if (colon < 0) return authority to null
            // 未加方括号的裸 IPv6（多个冒号）不是合法 host:port。
            if (authority.indexOf(':') != colon) return null
            return authority.substring(0, colon) to authority.substring(colon + 1)
        }

        private fun normalizeHost(raw: String): String? {
            if (raw.isEmpty()) return null
            val decoded = percentDecode(raw)
            if (decoded.any { it <= ' ' || it in "#/:<>?@[\\]^`{|}" }) {
                // IPv6 字面量含冒号是合法的，其余特殊字符一律拒。
                if (!decoded.contains(':') ||
                    decoded.any { it <= ' ' || it in "#/<>?@[\\]^`{|}" }
                ) return null
            }
            val lower = decoded.lowercase()
            if (lower.all { it.code < 128 }) return lower
            return runCatching { IDN.toASCII(lower) }.getOrNull()
                ?.takeIf { it.isNotEmpty() }
        }

        private fun parseQuery(raw: String): Map<String, String?> {
            if (raw.isEmpty()) return emptyMap()
            val result = LinkedHashMap<String, String?>()
            for (pair in raw.split('&')) {
                if (pair.isEmpty()) continue
                val eq = pair.indexOf('=')
                val key = if (eq >= 0) pair.substring(0, eq) else pair
                // 无等号的裸参数值为 null，与 HttpUrl.queryParameter 一致
                // （调用方按「没这个参数」处理，不拿空串覆盖已有值）。
                val value = if (eq >= 0) {
                    percentDecode(pair.substring(eq + 1).replace('+', ' '))
                } else {
                    null
                }
                // 同名参数取第一个，与 HttpUrl.queryParameter 一致。
                val decodedKey = percentDecode(key.replace('+', ' '))
                if (decodedKey !in result) result[decodedKey] = value
            }
            return result
        }
    }
}

/** 百分号解码（UTF-8）；写坏的 % 序列原样保留，不整条判废。 */
internal fun percentDecode(value: String): String {
    if ('%' !in value) return value
    val bytes = ByteArrayOutputStream(value.length)
    var i = 0
    while (i < value.length) {
        val c = value[i]
        if (c == '%' && i + 2 < value.length) {
            val hi = Character.digit(value[i + 1], 16)
            val lo = Character.digit(value[i + 2], 16)
            if (hi >= 0 && lo >= 0) {
                bytes.write(hi shl 4 or lo)
                i += 3
                continue
            }
        }
        bytes.write(c.toString().toByteArray(Charsets.UTF_8))
        i++
    }
    return String(bytes.toByteArray(), Charsets.UTF_8)
}

// ? 必须编码：userinfo 里的字面 ? 会被解析端当 query 起点，
// 导出再导入静默串位（阶段 2 第四批审查抓的，全协议共用此集）。
private const val USERINFO_ENCODE = " \"#%/:;<=>?@[\\]^`{|}"
private const val QUERY_ENCODE = " \"#%&'()+,/:;<=>?@[\\]^`{|}~"

/** userinfo 段编码：只转义会破坏链接结构的字符，其余原样。 */
internal fun encodeUserinfo(value: String): String = percentEncode(value, USERINFO_ENCODE)

/** query 值编码。 */
internal fun encodeQueryValue(value: String): String = percentEncode(value, QUERY_ENCODE)

private fun percentEncode(value: String, encodeSet: String): String {
    val out = StringBuilder(value.length)
    for (byte in value.toByteArray(Charsets.UTF_8)) {
        val c = byte.toInt().toChar()
        if (byte.toInt() in 0x21..0x7E && c !in encodeSet) {
            out.append(c)
        } else {
            out.append('%')
            out.append("0123456789ABCDEF"[byte.toInt() shr 4 and 0xF])
            out.append("0123456789ABCDEF"[byte.toInt() and 0xF])
        }
    }
    return out.toString()
}

/** host 写回链接：IPv6 加方括号，域名/IPv4 原样。 */
internal fun hostForLink(host: String): String =
    if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
