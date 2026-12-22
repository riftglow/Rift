package light.rift.fmt.socks

import light.rift.core.SingBoxOptions
import light.rift.core.utils.NGUtil
import light.rift.fmt.ProxyLink
import light.rift.fmt.encodeUserinfo
import light.rift.fmt.hostForLink
import light.rift.fmt.requireLinkPort
import light.rift.fmt.wireguard.base64DecodeOrNull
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
 * 「用户名:密码」。只有解出含冒号、且全是可打印字符时才拆
 * （M2）：普通无密码用户名恰好是合法 base64（如 YWxpY2U=）时，
 * 旧口径会把它改写成解码值，等于悄悄换了凭据；解出无冒号
 * 单值或含控制字符/乱码时一律保持原用户名不动。
 * 解码走纯 Kotlin 的 base64DecodeOrNull（严格字母表），不用
 * android Base64 的宽容口径，JVM 单测也能覆盖。
 */
private fun unpackV2rayNAuth(bean: SOCKSBean) {
    if (bean.password.isNotBlank() || bean.username.isBlank()) return
    val bytes = base64DecodeOrNull(bean.username) ?: return
    val decoded = String(bytes, Charsets.UTF_8)
    val colon = decoded.indexOf(':')
    if (colon < 0) return
    // 可打印：拒控制字符、DEL 与 UTF-8 解码失败的替换字符；
    // 非 ASCII 的正常文字（如中文口令）放行。
    if (decoded.any { it.code < 0x20 || it.code in 0x7F..0x9F || it == '\uFFFD' }) {
        return
    }
    bean.username = decoded.substring(0, colon)
    bean.password = decoded.substring(colon + 1)
}

fun SOCKSBean.toUri(): String {
    val out = StringBuilder("socks").append(protocolVersion()).append("://")
    appendAuth(out)
    out.append(hostForLink(serverAddress)).append(':')
        .append(requireLinkPort(serverPort)).append('/')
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
    val link = "socks://" + NGUtil.encode(
        auth + "${hostForLink(serverAddress)}:${requireLinkPort(serverPort)}"
    )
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
