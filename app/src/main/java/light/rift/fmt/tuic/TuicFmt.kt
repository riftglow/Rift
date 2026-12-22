package light.rift.fmt.tuic

import light.rift.database.DataStore
import light.rift.fmt.ProxyLink
import light.rift.fmt.encodeQueryValue
import light.rift.fmt.encodeUserinfo
import light.rift.fmt.hostForLink
import light.rift.fmt.requireLinkPort
import light.rift.ktx.urlSafe
import light.rift.core.SingBoxOptions
import light.rift.core.utils.listByLineOrComma

// tuic://uuid[:token]@host[:port]/?[参数][#名称]
// 解析与导出为 Rift 自有实现（去 NekoBox 化阶段 2），走 ProxyLink
// 拆解器；端口缺省 443，导出恒显式写端口。
fun parseTuic(url: String): TuicBean {
    // https://github.com/daeuniverse/dae/discussions/182
    val link = ProxyLink.parse(url, defaultPort = 443)
        ?.takeIf { it.scheme == "tuic" }
        ?: error("invalid tuic link $url")
    val bean = TuicBean()
    bean.protocolVersion = 5
    bean.name = link.fragment ?: ""
    bean.serverAddress = link.host
    bean.serverPort = link.port

    // uuid:token 有两种写法：未编码冒号分隔（username=uuid、
    // password=token），或整段 %3A 编码塞在 username 位。后者
    // 解码后 username 含冒号，在这里拆开。两种写法同时出现时
    // 显式密码段的 token 优先，username 里内嵌的旧 token 不
    // 覆盖它；query 的 token= 只在 userinfo 没给 token 时兜底。
    val rawUser = link.username
    val rawPass = link.password
    if (rawUser.contains(":")) {
        val parts = rawUser.split(":", limit = 2)
        bean.uuid = parts[0]
        bean.token = rawPass.ifEmpty { parts.getOrElse(1) { "" } }
    } else {
        bean.uuid = rawUser
        bean.token = rawPass
    }
    if (bean.token.isEmpty()) {
        link.queryParameter("token")?.takeIf { it.isNotEmpty() }
            ?.let { bean.token = it }
    }

    link.queryParameter("sni")?.let { bean.sni = it }
    // 枚举值大小写归一：BBR/QUIC 这类写法核心不认，入库统一小写。
    link.queryParameter("congestion_control")?.let {
        bean.congestionController = it.trim().lowercase()
    }
    link.queryParameter("udp_relay_mode")?.let {
        bean.udpRelayMode = it.trim().lowercase()
    }
    link.queryParameter("alpn")?.let { bean.alpn = it }
    val allowInsecure = link.queryParameter("allow_insecure")
    if (allowInsecure == "1" || allowInsecure.equals("true", ignoreCase = true)) {
        bean.allowInsecure = true
    }
    val disableSni = link.queryParameter("disable_sni")
    if (disableSni == "1" || disableSni.equals("true", ignoreCase = true)) {
        bean.disableSNI = true
    }
    return bean
}

fun TuicBean.toUri(): String {
    // 参数顺序与旧版导出一致；congestion_control / udp_relay_mode
    // 恒加，哪怕是空值（旧版 addQueryParameter 照样写 key=）。
    val params = mutableListOf<Pair<String, String>>()
    params.add("congestion_control" to congestionController.trim().lowercase())
    params.add("udp_relay_mode" to udpRelayMode.trim().lowercase())
    if (sni.isNotBlank()) params.add("sni" to sni)
    if (alpn.isNotBlank()) params.add("alpn" to alpn)
    if (allowInsecure) params.add("allow_insecure" to "1")
    if (disableSNI) params.add("disable_sni" to "1")

    val out = StringBuilder("tuic://")
    if (uuid.isNotEmpty() || token.isNotEmpty()) {
        out.append(encodeUserinfo(uuid))
        if (token.isNotEmpty()) out.append(':').append(encodeUserinfo(token))
        out.append('@')
    }
    out.append(hostForLink(serverAddress)).append(':')
        .append(requireLinkPort(serverPort)).append('/')
    out.append(
        params.joinToString("&", prefix = "?") {
            "${it.first}=${encodeQueryValue(it.second)}"
        }
    )
    if (name.isNotBlank()) out.append('#').append(name.urlSafe())
    return out.toString()
}

fun buildSingBoxOutboundTuicBean(bean: TuicBean): SingBoxOptions.Outbound_TUICOptions {
    if (bean.protocolVersion == 4) throw Exception("TUIC v4 is no longer supported")
    val outbound = SingBoxOptions.Outbound_TUICOptions()
    outbound.type = "tuic"
    outbound.server = bean.serverAddress
    outbound.server_port = bean.serverPort
    outbound.uuid = bean.uuid
    outbound.password = bean.token
    outbound.congestion_control = bean.congestionController
    if (bean.udpRelayMode == "quic") outbound.udp_relay_mode = "quic"
    outbound.zero_rtt_handshake = bean.reduceRTT
    outbound.tls = SingBoxOptions.OutboundTLSOptions().apply {
        if (bean.sni.isNotBlank()) {
            server_name = bean.sni
        }
        if (bean.alpn.isNotBlank()) {
            alpn = bean.alpn.listByLineOrComma().toMutableList()
        }
        if (bean.caText.isNotBlank()) {
            certificate = bean.caText
        }
        disable_sni = bean.disableSNI
        insecure = bean.allowInsecure || DataStore.globalAllowInsecure
        enabled = true
    }
    return outbound
}
