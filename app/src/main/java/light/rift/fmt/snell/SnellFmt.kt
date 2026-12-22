package light.rift.fmt.snell

import light.rift.fmt.ProxyLink
import light.rift.fmt.encodeQueryValue
import light.rift.fmt.encodeUserinfo
import light.rift.fmt.hostForLink
import light.rift.fmt.requireLinkPort
import light.rift.ktx.urlSafe

// URI 格式: snell://psk@server:port?version=6&userkey=...&mode=default&reuse=true&network=tcp#name
// 解析与导出为 Rift 自有实现（去 NekoBox 化阶段 2），走 ProxyLink
// 拆解器；端口缺省 443，导出恒显式写端口。
// 旧版借道 HttpUrl 后又 unUrlSafe 二次解码，psk 里的字面 + 会被
// 读成空格、%2520 会被读成空格；现单次解码，字面值完整保留。
fun parseSnell(url: String): SnellBean {
    val link = ProxyLink.parse(url, defaultPort = 443)
        ?.takeIf { it.scheme == "snell" }
        ?: error("Invalid snell URL: $url")
    return SnellBean().apply {
        serverAddress = link.host
        serverPort = link.port
        // psk 在 userinfo 位；个别订阅把 psk 放 query，userinfo 为空时取它。
        // 未编码冒号后段（link.password）旧版丢弃，照实保留。
        psk = link.username.takeIf { it.isNotBlank() }
            ?: link.queryParameter("psk") ?: ""
        name = link.fragment ?: ""

        (link.queryParameter("version") ?: link.queryParameter("v"))
            ?.toIntOrNull()?.let { version = it.coerceIn(1, 6) }
        link.queryParameter("userkey")?.let { userKey = it }
        (link.queryParameter("obfs-mode") ?: link.queryParameter("obfs"))
            ?.let { obfsMode = it.trim().lowercase() }
        (link.queryParameter("obfs-host") ?: link.queryParameter("host"))
            ?.let { obfsHost = it }
        link.queryParameter("reuse")?.let {
            reuse = it == "1" || it.equals("true", ignoreCase = true)
        }
        link.queryParameter("network")?.let { network = it.trim().lowercase() }
        link.queryParameter("mode")?.let { mode = it.trim().lowercase() }
    }
}

fun SnellBean.toUri(): String {
    // 参数顺序与旧版导出一致：version 恒写，v6 写 mode、
    // 其余版本写 obfs 一对，reuse 只在开时写。
    val params = mutableListOf<Pair<String, String>>()
    params.add("version" to (version ?: 4).toString())
    if (!userKey.isNullOrBlank()) params.add("userkey" to userKey)
    if (version == 6) {
        if (!mode.isNullOrBlank() && mode.trim().lowercase() != "default") {
            params.add("mode" to mode.trim().lowercase())
        }
    } else {
        if (!obfsMode.isNullOrBlank()) {
            params.add("obfs-mode" to obfsMode.trim().lowercase())
        }
        if (!obfsHost.isNullOrBlank()) params.add("obfs-host" to obfsHost)
    }
    if (reuse == true) params.add("reuse" to "true")
    if (!network.isNullOrBlank()) {
        params.add("network" to network.trim().lowercase())
    }

    val out = StringBuilder("snell://")
    out.append(encodeUserinfo(psk ?: "")).append('@')
    out.append(hostForLink(serverAddress)).append(':')
        .append(requireLinkPort(serverPort))
    out.append(
        params.joinToString("&", prefix = "?") {
            "${it.first}=${encodeQueryValue(it.second)}"
        }
    )
    if (!name.isNullOrBlank()) out.append('#').append(name.urlSafe())
    return out.toString()
}

fun parseClashSnell(proxy: Map<String, Any?>): SnellBean {
    return SnellBean().apply {
        name = proxy["name"] as? String ?: ""
        serverAddress = proxy["server"] as? String ?: ""
        serverPort = (proxy["port"] as? Number)?.toInt() ?: 443
        psk = proxy["psk"] as? String ?: ""

        val clashVersion = ((proxy["version"] as? Number)?.toInt() ?: 4).coerceIn(1, 5)
        version = if (clashVersion == 5) 4 else clashVersion

        reuse = proxy["reuse"] as? Boolean ?: false

        val udpEnabled = proxy["udp"] as? Boolean ?: false
        network = if (udpEnabled) {
            ""
        } else {
            "tcp"
        }

        // obfs-opts
        (proxy["obfs-opts"] as? Map<*, *>)?.let { obfsOpts ->
            obfsMode = obfsOpts["mode"] as? String ?: ""
            obfsHost = obfsOpts["host"] as? String ?: ""
        }
    }
}
