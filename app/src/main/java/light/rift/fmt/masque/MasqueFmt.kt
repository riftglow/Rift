package light.rift.fmt.masque

import light.rift.core.SingBoxOptions
import light.rift.database.DataStore
import light.rift.ktx.unUrlSafe
import light.rift.ktx.urlSafe
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

// 第 6 批 MASQUE：核心里 MASQUE 是 endpoint（"masque-client"），
// 配置走顶层 endpoints 数组。buildChain 里 MASQUE 节点不进 outbounds，
// 进 endpoints；tag 由 buildChain 经 _hack_config_map 注入（与出站同制）。
fun buildMasqueEndpoint(bean: MasqueBean): SingBoxOptions.Endpoint_MASQUEClientOptions {
    return SingBoxOptions.Endpoint_MASQUEClientOptions().apply {
        type = "masque-client"
        server = bean.serverAddress
        server_port = bean.serverPort
        if (bean.username.isNotBlank()) username = bean.username
        if (bean.password.isNotBlank()) password = bean.password
        // TLS 必开（MASQUE 跑在 HTTP/3 + QUIC 上）。
        tls = SingBoxOptions.OutboundTLSOptions().apply {
            enabled = true
            insecure = bean.allowInsecure || DataStore.globalAllowInsecure
            if (bean.serverName.isNotBlank()) server_name = bean.serverName
        }
        if (bean.path.isNotBlank()) path = bean.path
        version = bean.version
    }
}

// URI 格式: masque://username:password@server:port?path=/xxx&version=3&sni=example.com&allowInsecure=1#name
// 无统一标准链接格式（订阅一般不下发 MASQUE），此格式只用于 Rift 自身导出/剪贴板导入。
fun parseMasque(url: String): MasqueBean {
    val link = url.replace("masque://", "https://").toHttpUrlOrNull()
        ?: error("Invalid masque URL: $url")
    return MasqueBean().apply {
        serverAddress = link.host
        serverPort = link.port
        username = link.username.unUrlSafe()
        password = link.password.unUrlSafe()
        name = (link.fragment ?: "").unUrlSafe()
        link.queryParameter("path")?.let { path = it }
        link.queryParameter("version")?.toIntOrNull()?.let { version = it.coerceIn(1, 3) }
        link.queryParameter("sni")?.let { serverName = it }
        link.queryParameter("allowInsecure")?.let {
            allowInsecure = it == "1" || it.equals("true", ignoreCase = true)
        }
    }
}

fun MasqueBean.toUri(): String {
    val builder = StringBuilder("masque://")
    if (username.isNotBlank() || password.isNotBlank()) {
        builder.append(username.urlSafe()).append(":").append(password.urlSafe()).append("@")
    }
    builder.append(serverAddress).append(":").append(serverPort)

    val params = mutableListOf<String>()
    if (path.isNotBlank()) params.add("path=${path.urlSafe()}")
    if (version != 3) params.add("version=$version")
    if (serverName.isNotBlank()) params.add("sni=${serverName.urlSafe()}")
    if (allowInsecure) params.add("allowInsecure=1")
    if (params.isNotEmpty()) {
        builder.append("?").append(params.joinToString("&"))
    }

    if (name.isNotBlank()) {
        builder.append("#").append(name.urlSafe())
    }

    return builder.toString()
}
