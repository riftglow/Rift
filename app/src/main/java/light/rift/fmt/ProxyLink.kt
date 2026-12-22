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
 * - host 小写化、国际化域名转 punycode、IPv6 去方括号；方括号里
 *   必须是合法 IPv6 字面量，非方括号 host 解码后含冒号一律拒，
 *   域名只认 LDH + 下划线（可带一个尾点，入库剥掉）；
 * - 端口缺省或冒号后为空时用调用方给的默认端口；显式端口只认
 *   ASCII 数字 1..65535，越界/带符号/全角数字视为坏链接。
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
            val host = normalizeHost(hostPort.host, hostPort.bracketed)
                ?: return null
            val port = when {
                hostPort.port == null -> defaultPort
                hostPort.port.isEmpty() -> defaultPort
                // 只认 ASCII 数字：toIntOrNull 会吃 +443 与阿拉伯-
                // 印度数字等 Unicode 数字，链接里出现即坏链接；
                // 0 不是可用端口，一并拒（旧口径放行到 validateBean）。
                hostPort.port.all { it in '0'..'9' } ->
                    hostPort.port.toIntOrNull()
                        ?.takeIf { it in 1..65535 } ?: return null
                else -> return null
            }

            return ProxyLink(scheme, username, password, host, port, path, query, fragment)
        }

        private class HostPort(
            val host: String,
            val port: String?,
            val bracketed: Boolean,
        )

        private fun splitHostPort(authority: String): HostPort? {
            if (authority.startsWith("[")) {
                val close = authority.indexOf(']')
                if (close < 0) return null
                val host = authority.substring(1, close)
                val tail = authority.substring(close + 1)
                return when {
                    tail.isEmpty() -> HostPort(host, null, bracketed = true)
                    tail.startsWith(":") ->
                        HostPort(host, tail.substring(1), bracketed = true)
                    else -> null
                }
            }
            val colon = authority.lastIndexOf(':')
            if (colon < 0) return HostPort(authority, null, bracketed = false)
            // 未加方括号的裸 IPv6（多个冒号）不是合法 host:port。
            if (authority.indexOf(':') != colon) return null
            return HostPort(
                authority.substring(0, colon),
                authority.substring(colon + 1),
                bracketed = false,
            )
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

/**
 * host 校验 + 规范化，解析与导出共用同一把尺子（M1/M3）：
 * - [bracketed] 为 true 时必须是合法 IPv6 字面量（不认 IPvFuture、
 *   不认 zone id），规范化为小写去方括号形；
 * - 非方括号时解码后含冒号一律拒（%3A 偷渡的冒号同理），其余按
 *   域名验：标签只认 LDH（字母/数字/连字符）+ 下划线，连字符不
 *   打头结尾，标签 1..63、全长 ≤253，允许一个尾点（剥掉入库）；
 *   国际化标签转 punycode；纯数字多标签按 IPv4 严验（四段、
 *   0..255、无前导零），1.2.3 / 999.1.1.1 这类 inet_aton 形拒。
 * 非法返回 null。
 */
internal fun normalizeHost(raw: String, bracketed: Boolean): String? {
    if (raw.isEmpty()) return null
    val decoded = percentDecode(raw)
    if (bracketed) {
        val lower = decoded.lowercase()
        return lower.takeIf { isValidIpv6Literal(it) }
    }
    if (':' in decoded) return null
    // IDNA 的标签分隔符变体（。．｡）与浏览器口径一致，先归一成点。
    var host = decoded.replace('。', '.').replace('．', '.')
        .replace('｡', '.').lowercase()
    if (host.endsWith('.')) host = host.dropLast(1)
    if (host.isEmpty() || host.length > 253) return null
    val labels = host.split('.')
    if (labels.any { it.isEmpty() || it.length > 63 }) return null
    fun isNumericLabel(label: String): Boolean =
        label.all { it in '0'..'9' } ||
            (label.startsWith("0x") && label.length > 2 &&
                label.drop(2).all { it in '0'..'9' || it in 'a'..'f' })
    if (labels.all { isNumericLabel(it) } &&
        (labels.size >= 2 || labels[0].startsWith("0x"))
    ) {
        // 纯数字/十六进制标签只可能是 IPv4（0x7f.1、1.2.3 都是
        // inet_aton 形），写坏了不许当域名放行，否则核心/系统
        // 解析器可能把它读成别的地址。
        return host.takeIf { isValidIpv4Literal(it) }
    }
    val normalized = ArrayList<String>(labels.size)
    for (label in labels) {
        val ascii = if (label.all { it.code < 128 }) {
            label
        } else {
            runCatching { IDN.toASCII(label) }.getOrNull()?.lowercase()
                ?: return null
        }
        if (ascii.isEmpty() || ascii.length > 63) return null
        if (ascii.first() == '-' || ascii.last() == '-') return null
        if (!ascii.all { it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' }) {
            return null
        }
        // 纯下划线/连字符标签不是主机名。
        if (ascii.none { it in 'a'..'z' || it in '0'..'9' }) return null
        normalized.add(ascii)
    }
    return normalized.joinToString(".")
}

/**
 * 导出侧 host 规范化：接受库里可能存的裸 IPv6 / [IPv6] / 大写
 * 域名 / 带尾点 / 国际化域名，返回去方括号的规范形；非法 null。
 */
internal fun normalizeHostForExport(host: String): String? {
    val trimmed = host.trim()
    return when {
        trimmed.startsWith("[") && trimmed.endsWith("]") && trimmed.length >= 2 ->
            normalizeHost(trimmed.substring(1, trimmed.length - 1), bracketed = true)
        ':' in trimmed -> normalizeHost(trimmed, bracketed = true)
        else -> normalizeHost(trimmed, bracketed = false)
    }
}

private fun isValidIpv4Literal(addr: String): Boolean {
    val octets = addr.split('.')
    if (octets.size != 4) return false
    return octets.all { octet ->
        octet.isNotEmpty() && octet.length <= 3 &&
            octet.all { it in '0'..'9' } &&
            (octet.length == 1 || octet[0] != '0') &&
            octet.toInt() in 0..255
    }
}

private fun isValidIpv6Literal(addr: String): Boolean {
    if (addr.isEmpty() || ':' !in addr) return false
    if (!addr.all {
            it in '0'..'9' || it in 'a'..'f' || it == ':' || it == '.'
        }
    ) return false
    val halves = addr.split("::")
    if (halves.size > 2) return false
    fun groups(part: String): List<String> =
        if (part.isEmpty()) emptyList() else part.split(':')
    val all = groups(halves[0]) +
        if (halves.size == 2) groups(halves[1]) else emptyList()
    // 空组 = 单个冒号打头/结尾或 :::，都不是合法字面量。
    if (all.any { it.isEmpty() }) return false
    var count = all.size
    for ((index, group) in all.withIndex()) {
        if ('.' in group) {
            // 内嵌 IPv4 只能在末尾，占两组。
            if (index != all.lastIndex || !isValidIpv4Literal(group)) {
                return false
            }
            count++
        } else if (group.length !in 1..4) {
            return false
        }
    }
    // 无 :: 须恰好八组；有 :: 表示至少压缩了一组，总数 ≤7。
    return if (halves.size == 1) count == 8 else count <= 7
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
// + & = 一并编码：+ 在表单口径解析端会被读成空格，& = 是
// query 分隔符，别的客户端把 userinfo 按 query 口径拆时会串位。
private const val USERINFO_ENCODE = " \"#%&+/:;<=>?@[\\]^`{|}"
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

/**
 * host 写回链接：先规范化（小写/去尾点/punycode/IPv6 去方括号
 * 再加回），非法 host 直接抛错——宁可导出失败明说，也不生成
 * 一条再导入会被拒或被别的客户端读成别的主机的链接（M3）。
 */
internal fun hostForLink(host: String): String {
    val normalized = normalizeHostForExport(host)
        ?: throw IllegalArgumentException("invalid server host")
    return if (':' in normalized) "[$normalized]" else normalized
}

/** 导出端口校验：越界抛错，不静默省略/改写成默认端口（M3）。 */
internal fun requireLinkPort(port: Int): Int {
    if (port !in 1..65535) {
        throw IllegalArgumentException("invalid server port: $port")
    }
    return port
}
