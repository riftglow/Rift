package light.rift.fmt.http

import light.rift.fmt.ProxyLink
import light.rift.fmt.encodeQueryValue
import light.rift.fmt.encodeUserinfo
import light.rift.fmt.hostForLink
import light.rift.fmt.requireLinkPort
import light.rift.fmt.v2ray.isTLS
import light.rift.fmt.v2ray.setTLS
import light.rift.ktx.urlSafe

/**
 * HTTP(S) 代理分享链接的解析与导出（Rift 自有实现，去 NekoBox 化阶段 2）。
 *
 * 只认根路径：带实际路径的 http(s) 链接是普通网址（多半是订阅地址），
 * 不是代理节点，直接拒绝，交给上层按订阅处理。https 形即 TLS 出站，
 * 可带 ?sni= 指定 TLS 服务器名。端口缺省 80 / 443。
 */
fun parseHttp(link: String): HttpBean {
    val scheme = link.substringBefore("://", "").lowercase()
    val parsed = ProxyLink.parse(link, defaultPort = if (scheme == "https") 443 else 80)
        ?: error("Invalid http(s) link: $link")
    if (parsed.path != "/") error("Not http proxy")

    val bean = HttpBean()
    bean.serverAddress = parsed.host
    bean.serverPort = parsed.port
    bean.username = parsed.username
    bean.password = parsed.password
    bean.sni = parsed.queryParameter("sni") ?: ""
    bean.name = parsed.fragment ?: ""
    bean.setTLS(parsed.scheme == "https")
    return bean
}

fun HttpBean.toUri(): String {
    val tls = isTLS()
    val out = StringBuilder(if (tls) "https://" else "http://")
    if (username.isNotBlank() || password.isNotBlank()) {
        out.append(encodeUserinfo(username))
        if (password.isNotBlank()) out.append(':').append(encodeUserinfo(password))
        out.append('@')
    }
    out.append(hostForLink(serverAddress))
    // 默认端口不写进链接，与旧版导出一致；非常规端口才显式带上。
    // 越界端口抛错明说（M3）：旧口径静默省略，再导入就变成
    // 默认端口的另一个节点，凭据却照发过去。
    val port = requireLinkPort(serverPort)
    val defaultPort = if (tls) 443 else 80
    if (port != defaultPort) {
        out.append(':').append(port)
    }
    out.append('/')
    if (sni.isNotBlank()) out.append("?sni=").append(encodeQueryValue(sni))
    if (name.isNotBlank()) out.append('#').append(name.urlSafe())
    return out.toString()
}
