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

fun parseClashNaive(proxy: Map<String, Any?>): NaiveBean {
    return NaiveBean().apply {
        name = proxy["name"] as? String ?: ""
        serverAddress = proxy["server"] as? String ?: ""
        serverPort = (proxy["port"] as? Number)?.toInt() ?: 443
        username = proxy["username"] as? String ?: ""
        password = proxy["password"] as? String ?: ""
        sni = proxy["sni"] as? String ?: ""
        // mihomo naive：udp=true 表示 UDP over TCP。
        udpOverTcp = proxy["udp"] as? Boolean ?: false
        (proxy["extra-headers"] as? Map<*, *>)?.let { headers ->
            extraHeaders = headers.entries.joinToString("\n") { (k, v) -> "$k: $v" }
        }
        initializeDefaultValues()
    }
}
