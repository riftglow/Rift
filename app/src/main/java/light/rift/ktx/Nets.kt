@file:Suppress("SpellCheckingInspection")

package light.rift.ktx

import light.rift.BuildConfig
import light.rift.fmt.AbstractBean
import light.rift.core.utils.NGUtil
import okhttp3.HttpUrl
import java.net.InetSocketAddress
import java.net.Socket

fun linkBuilder() = HttpUrl.Builder().scheme("https")

fun HttpUrl.Builder.toLink(scheme: String, appendDefaultPort: Boolean = true): String {
    var url = build()
    val defaultPort = HttpUrl.defaultPort(url.scheme)
    var replace = false
    if (appendDefaultPort && url.port == defaultPort) {
        url = url.newBuilder().port(14514).build()
        replace = true
    }
    return url.toString().replace("${url.scheme}://", "$scheme://").let {
        if (replace) it.replace(":14514", ":$defaultPort") else it
    }
}

fun String.isIpAddress(): Boolean {
    return NGUtil.isIpv4Address(this) || NGUtil.isIpv6Address(this)
}

fun String.isIpAddressV6(): Boolean {
    return NGUtil.isIpv6Address(this)
}

// 按节点设 DNS（2026-12-02）：校验用户在“设置 DNS”里填的服务器地址。
// 接受的与 ConfigBuilder.buildDnsServer 能下发的同一语言：裸 IP
// （v4/v6，可带 :port；v6 带端口用 [::1]:port）、或带 scheme 的地址
// （udp/tcp/tls/quic/https/http/h3，host 为 IP 或带点域名，可带端口与
// path）。裸主机名只接受带点的（dns.google 行，hello 不行）；
// "local"/"hosts" 与空串不在此列（空串由调用方当“清除”处理）。
// buildDnsServer 本身对非法 host 几乎不拦（只拦空 host 与坏端口），
// 所以对话框必须用这一关先拦住，否则坏值进库后下次连接时才暴露。
fun isValidDnsServerAddress(value: String): Boolean {
    val v = value.trim()
    if (v.isEmpty() || v.any { it.isWhitespace() }) return false
    if (v.isIpAddress()) return true
    // scheme://authority[/path]
    if ("://" in v) {
        val scheme = v.substringBefore("://").lowercase()
        if (scheme !in setOf("udp", "tcp", "tls", "quic", "https", "http", "h3")) return false
        val uri = runCatching { java.net.URI(v) }.getOrNull() ?: return false
        val host = uri.host ?: return false
        if (uri.port != -1 && uri.port !in 1..65535) return false
        // I10：udp/tcp 后端不认 path（"8.8.8.8:53/x" 的端口串 "53/x"
        // 解析失败抛错，节点 DNS 静默回落全局），对话框先拦掉，任何
        // 非空 path（含单独 "/"）都不放行。
        if (scheme in setOf("udp", "tcp") && !uri.rawPath.isNullOrEmpty()) return false
        return isValidDnsHost(host)
    }
    // [v6] 或 [v6]:port
    if (v.startsWith("[")) {
        val host = v.substringAfter("[").substringBefore("]", "")
        if (host.isEmpty() || !NGUtil.isIpv6Address(host)) return false
        val rest = v.substringAfter("]", "")
        if (rest.isEmpty()) return true
        if (!rest.startsWith(":")) return false
        val port = rest.removePrefix(":").toIntOrNull() ?: return false
        return port in 1..65535
    }
    // host:port（单冒号，host 为 IPv4）或带点裸主机名
    if (v.count { it == ':' } == 1) {
        val host = v.substringBefore(":")
        val port = v.substringAfter(":").toIntOrNull() ?: return false
        return NGUtil.isIpv4Address(host) && port in 1..65535
    }
    if (v.contains(':')) return false // 多冒号又不是合法 IP（上面已筛过）
    return isValidDnsHost(v)
}

private fun isValidDnsHost(host: String): Boolean {
    if (host.isEmpty() || host.startsWith(".") || host.endsWith(".") ||
        host.startsWith("-") || host.endsWith("-")
    ) return false
    if (host.isIpAddress()) return true
    // I10：纯数字标签（如 1.2.3.4.5）不是合法 IPv4、也不是主机名：
    // 后端会把它当域名交给 dns-local 解析，失败后只记日志、静默回落全局。
    if (host.split('.').all { label -> label.isNotEmpty() && label.all { it.isDigit() } }) return false
    if (!host.contains('.')) return false
    return host.split('.').all { label ->
        label.isNotEmpty() && label.all { it.isLetterOrDigit() || it == '-' } &&
            !label.startsWith('-') && !label.endsWith('-')
    }
}

// [2001:4860:4860::8888] -> 2001:4860:4860::8888
fun String.unwrapIPV6Host(): String {
    if (startsWith("[") && endsWith("]")) {
        return substring(1, length - 1).unwrapIPV6Host()
    }
    return this
}

// [2001:4860:4860::8888] or 2001:4860:4860::8888 -> [2001:4860:4860::8888]
fun String.wrapIPV6Host(): String {
    val unwrapped = this.unwrapIPV6Host()
    if (unwrapped.isIpAddressV6()) {
        return "[$unwrapped]"
    } else {
        return this
    }
}

fun AbstractBean.wrapUri(): String {
    return "${finalAddress.wrapIPV6Host()}:$finalPort"
}

fun mkPort(): Int {
    val socket = Socket()
    socket.reuseAddress = true
    socket.bind(InetSocketAddress(0))
    val port = socket.localPort
    socket.close()
    return port
}

const val USER_AGENT = "Rift/Android/" + BuildConfig.VERSION_NAME + " (Prefer ClashMeta Format)"

// 订阅拉取被 403/429 拒时的回退 UA：与 libcore 规则下载用的浏览器 UA 同款。
const val SUBSCRIPTION_FALLBACK_USER_AGENT =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
