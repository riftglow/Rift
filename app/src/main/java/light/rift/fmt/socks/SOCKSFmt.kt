package light.rift.fmt.socks

import light.rift.core.SingBoxOptions
import light.rift.core.utils.NGUtil
import light.rift.fmt.ProxyLink
import light.rift.fmt.encodeUserinfo
import light.rift.fmt.hostForLink
import light.rift.ktx.decodeBase64UrlSafe
import light.rift.ktx.urlSafe

/**
 * SOCKS 分享链接的解析与导出（Rift 自有实现，去 NekoBox 化阶段 2）。
 *
 * 认四种 scheme：socks / socks5 → SOCKS5，socks4 → SOCKS4，
 * socks4a → SOCKS4A。端口缺省按 80（与旧版借道 http 解析的口径一致）。
 * v2rayN 形链接把「用户名:密码」整体 base64 塞在用户名位、密码位留空，
 * 解析时识别并拆开。
 */
fun parseSOCKS(link: String): SOCKSBean {
    val parsed = ProxyLink.parse(link, defaultPort = 80)
        ?: error("Not supported: $link")

    val bean = SOCKSBean()
    bean.protocol = when (parsed.scheme) {
        "socks4" -> SOCKSBean.PROTOCOL_SOCKS4
        "socks4a" -> SOCKSBean.PROTOCOL_SOCKS4A
        else -> SOCKSBean.PROTOCOL_SOCKS5
    }
    bean.name = parsed.fragment ?: ""
    bean.serverAddress = parsed.host
    bean.serverPort = parsed.port
    bean.username = parsed.username
    bean.password = parsed.password
    unpackV2rayNAuth(bean)
    return bean
}

/**
 * v2rayN 形：密码为空、用户名非空时，用户名可能是 base64 的
 * 「用户名:密码」。解得开就拆；解不开或解出无冒号的单值，
 * 前者保持原样，后者整串当用户名（不让用户名与密码变成同一值）。
 */
private fun unpackV2rayNAuth(bean: SOCKSBean) {
    if (bean.password.isNotBlank() || bean.username.isBlank()) return
    val decoded = runCatching { bean.username.decodeBase64UrlSafe() }
        .getOrNull() ?: return
    val colon = decoded.indexOf(':')
    if (colon >= 0) {
        bean.username = decoded.substring(0, colon)
        bean.password = decoded.substring(colon + 1)
    } else {
        bean.username = decoded
        bean.password = ""
    }
}

fun SOCKSBean.toUri(): String {
    val out = StringBuilder("socks").append(protocolVersion()).append("://")
    appendAuth(out)
    out.append(hostForLink(serverAddress)).append(':').append(serverPort).append('/')
    if (name.isNotBlank()) out.append('#').append(name.urlSafe())
    return out.toString()
}

private fun SOCKSBean.appendAuth(out: StringBuilder) {
    if (username.isBlank() && password.isBlank()) return
    out.append(encodeUserinfo(username))
    if (password.isNotBlank()) out.append(':').append(encodeUserinfo(password))
    out.append('@')
}

/** v2rayN 导出形：整段「用户名:密码@host:port」base64 后挂在 socks:// 后。 */
fun SOCKSBean.toV2rayN(): String {
    val auth = if (username.isNotBlank()) {
        username.urlSafe() + ":" + password.urlSafe() + "@"
    } else {
        ""
    }
    val link = "socks://" + NGUtil.encode(auth + "$serverAddress:$serverPort")
    return if (name.isNotBlank()) link + "#" + name.urlSafe() else link
}

fun buildSingBoxOutboundSocksBean(bean: SOCKSBean): SingBoxOptions.Outbound_SocksOptions {
    return SingBoxOptions.Outbound_SocksOptions().apply {
        type = "socks"
        server = bean.serverAddress
        server_port = bean.serverPort
        username = bean.username
        password = bean.password
        version = bean.protocolVersionName()
    }
}
