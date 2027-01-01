package light.rift.fmt.trojan

import light.rift.fmt.ProxyLink
import light.rift.fmt.encodeQueryValue
import light.rift.fmt.encodeUserinfo
import light.rift.fmt.hostForLink
import light.rift.fmt.requireLinkPort
import light.rift.fmt.percentDecode
import light.rift.fmt.v2ray.XhttpExtraConverter
import light.rift.fmt.v2ray.applyEch
import light.rift.fmt.v2ray.applyPinnedCert
import light.rift.ktx.urlSafe

/**
 * Trojan 分享链接的解析与导出（Rift 自有实现，去 NekoBox 化阶段 2）。
 *
 * 链接形：`trojan://密码@host[:port][?参数][#名称]`，端口缺省 443，
 * security 缺省 tls。传输层参数与 V2Ray 系共用一套名字（type=ws/grpc/
 * http/httpupgrade、host、path、serviceName、ed/eh），TLS 参数
 * sni/alpn/cert/fp/allowInsecure，另认 peer（旧客户端的 sni 别名，
 * 优先级高于 sni）与 packetEncoding。xhttp 只给 VLESS，trojan 链接
 * 带 xhttp 直接拒绝（与旧版一致，免得整份配置被核心拒）。
 */
fun parseTrojan(server: String): TrojanBean {
    val link = ProxyLink.parse(server, defaultPort = 443)
        ?.takeIf { it.scheme == "trojan" }
        ?: error("invalid trojan link $server")

    val bean = TrojanBean()
    bean.serverAddress = link.host
    bean.serverPort = link.port
    bean.name = link.fragment ?: ""
    // 密码在 userinfo 位；未编码的冒号后段旧版丢弃，照实保留
    // （%3A 编码的冒号完整保留在密码里）。
    bean.password = link.username

    // 非 ducksoft 形的路径段当 path（查询参数里的 path 会再覆盖）。
    val segments = link.path.removePrefix("/").split('/')
    if (segments.size > 1 || segments[0].isNotBlank()) {
        bean.path = segments.joinToString("/") { percentDecode(it) }
    }

    // type/security/headerType 大小写归一（M4）：WS/TLS/HTTP
    // 这类写法若原样入库，传输与 TLS 分支全对不上，security=TLS
    // 会被当无 TLS 明文连出去（降级）。
    bean.type = (link.queryParameter("type") ?: "tcp").trim().lowercase()
    val typeTls = bean.type.endsWith("+tls")
    if (typeTls) bean.type = bean.type.removeSuffix("+tls")
    if (bean.type == "splithttp" || bean.type == "xhttp") {
        error("xhttp transport is only supported for VLESS")
    } else if (bean.type == "h2" ||
        link.queryParameter("headerType")?.trim()?.lowercase() == "http"
    ) {
        bean.type = "http"
    }

    bean.security = (link.queryParameter("security") ?: "").trim().lowercase()
    if (bean.security.isBlank() || (typeTls && bean.security == "none")) {
        bean.security = "tls"
    }

    if (bean.security == "tls" || bean.security == "reality") {
        bean.security = "tls"
        link.queryParameter("allowInsecure")?.let {
            bean.allowInsecure = it == "1" ||
                it.equals("true", ignoreCase = true)
        }
        link.queryParameter("sni")?.let { bean.sni = it }
        link.queryParameter("host")?.let {
            if (bean.sni.isBlank()) bean.sni = it
        }
        link.queryParameter("alpn")?.let { bean.alpn = it }
        link.queryParameter("cert")?.let { bean.certificates = it }
        link.queryParameter("pbk")?.let { bean.realityPubKey = it }
        link.queryParameter("sid")?.let { bean.realityShortId = it }
        bean.applyPinnedCert(
            listOf("pcs", "pinnedPeerCertSha256", "pinSHA256")
                .firstNotNullOfOrNull {
                    link.queryParameter(it)?.takeIf { v -> v.isNotBlank() }
                }
        )
        bean.applyEch(link.queryParameter("ech"))
    }

    when (bean.type) {
        "http", "httpupgrade" -> {
            link.queryParameter("host")?.let { bean.host = it }
            link.queryParameter("path")?.let { bean.path = it }
        }

        "ws" -> {
            link.queryParameter("host")?.let { bean.host = it }
            link.queryParameter("path")?.let { bean.path = it }
            link.queryParameter("ed")?.let { ed ->
                ed.toIntOrNull()?.let { bean.wsMaxEarlyData = it }
                link.queryParameter("eh")?.let {
                    bean.earlyDataHeaderName = it
                }
            }
        }

        "grpc" -> {
            link.queryParameter("serviceName")?.let { bean.path = it }
        }
    }

    link.queryParameter("packetEncoding")?.let {
        when (it.trim().lowercase()) {
            // packetaddr 是导出/核心写法，packet 是旧别名，同为 1。
            "packet", "packetaddr" -> bean.packetEncoding = 1
            "xudp" -> bean.packetEncoding = 2
        }
    }
    link.queryParameter("fp")?.let {
        bean.utlsFingerprint = it.trim().lowercase()
    }

    // trojan 专属别名：allowInsecure 即使 security 非 tls 也认，
    // peer 覆盖 sni（旧版口径）。
    link.queryParameter("allowInsecure")?.let { flag ->
        if (flag == "1" || flag.equals("true", ignoreCase = true)) {
            bean.allowInsecure = true
        }
    }
    link.queryParameter("peer")?.let { peer ->
        if (peer.isNotBlank()) bean.sni = peer
    }
    return bean
}

fun TrojanBean.toUri(): String {
    // 参数顺序与旧版导出一致；set 语义（同名先删后加）也照旧。
    val params = mutableListOf<Pair<String, String>>()
    fun add(name: String, value: String) {
        params.add(name to value)
    }
    fun set(name: String, value: String) {
        params.removeAll { it.first == name }
        params.add(name to value)
    }

    // 存量节点 type/security 可能是大写，导出按归一值走，
    // 免得 host/path/sni 因分支对不上被丢掉。存量 security=
    // reality 同 tls 分支导出 sni/fp/pbk/sid（不再丢 pbk），
    // reality 无 pbk 归一成 tls；http 降级判断把 reality 计
    // TLS，不降成 tcp+headerType。
    val exportType = type.trim().lowercase().removeSuffix("+tls")
    val exportSecurity = security.trim().lowercase().let {
        if (it == "reality" && realityPubKey.isBlank()) "tls" else it
    }
    add("type", exportType)
    when (exportType) {
        "ws", "http", "httpupgrade" -> {
            if (host.isNotBlank()) add("host", host)
            if (path.isNotBlank()) add("path", path)
            if (exportType == "ws") {
                if (wsMaxEarlyData > 0) {
                    add("ed", "$wsMaxEarlyData")
                    if (earlyDataHeaderName.isNotBlank()) {
                        add("eh", earlyDataHeaderName)
                    }
                }
            } else if (exportType == "http" &&
                exportSecurity != "tls" && exportSecurity != "reality"
            ) {
                set("type", "tcp")
                add("headerType", "http")
            }
        }

        "grpc" -> {
            if (path.isNotBlank()) set("serviceName", path)
        }

        // 存量 xhttp 节点（导入已拒绝新链接）导出不丢字段，与旧版一致。
        "xhttp" -> {
            if (host.isNotBlank()) add("host", host)
            if (path.isNotBlank()) add("path", path)
            if (xhttpMode.isNotBlank()) add("mode", xhttpMode)
            if (xhttpExtra.isNotBlank()) {
                add("extra", XhttpExtraConverter.singBoxToXray(xhttpExtra))
            }
        }
    }

    if (exportSecurity.isNotBlank() && exportSecurity != "none") {
        add("security", exportSecurity)
        if (exportSecurity == "tls" || exportSecurity == "reality") {
            if (sni.isNotBlank()) add("sni", sni)
            if (alpn.isNotBlank()) add("alpn", alpn.replace("\n", ","))
            if (certificates.isNotBlank()) add("cert", certificates)
            if (allowInsecure) add("allowInsecure", "1")
            if (utlsFingerprint.isNotBlank()) {
                add("fp", utlsFingerprint.trim().lowercase())
            }
            if (realityPubKey.isBlank()) {
                if (pinnedCertSha256.isNotBlank()) {
                    add("pcs", pinnedCertSha256)
                }
                if (enableECH && echConfig.isNotBlank()) {
                    add("ech", light.rift.fmt.v2ray.echConfigToLink(echConfig))
                }
            }
            if (realityPubKey.isNotBlank()) {
                set("security", "reality")
                add("pbk", realityPubKey)
                add("sid", realityShortId)
            }
        }
    }

    when (packetEncoding) {
        1 -> add("packetEncoding", "packetaddr")
        2 -> add("packetEncoding", "xudp")
    }

    val out = StringBuilder("trojan://")
    if (password.isNotBlank()) out.append(encodeUserinfo(password)).append('@')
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
