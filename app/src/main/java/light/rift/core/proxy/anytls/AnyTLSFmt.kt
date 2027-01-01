package light.rift.core.proxy.anytls

import light.rift.database.DataStore
import light.rift.fmt.ProxyLink
import light.rift.fmt.encodeQueryValue
import light.rift.fmt.encodeUserinfo
import light.rift.fmt.hostForLink
import light.rift.fmt.requireLinkPort
import light.rift.fmt.hysteria.certificateSha256ToBase64
import light.rift.fmt.hysteria.normalizeCertificateSha256List
import light.rift.ktx.blankAsNull
import light.rift.ktx.urlSafe
import light.rift.core.SingBoxOptions
import light.rift.core.utils.listByLineOrComma

fun buildSingBoxOutboundAnyTLSBean(bean: AnyTLSBean): SingBoxOptions.Outbound_AnyTLSOptions {
    return SingBoxOptions.Outbound_AnyTLSOptions().apply {
        type = "anytls"
        server = bean.serverAddress
        server_port = bean.serverPort
        password = bean.password

        // AnyTLS 会话复用（2026-11-10，规划第 14 项）：节点字段优先，未设则用
        // 全局设置；全未设则不发字段（走核心默认）。
        val checkInterval = (bean.idleSessionCheckInterval ?: 0).takeIf { it > 0 }
            ?: DataStore.anytlsIdleCheckInterval.toIntOrNull()?.takeIf { it > 0 }
        if (checkInterval != null) idle_session_check_interval = "${checkInterval}s"
        val idleTimeout = (bean.idleSessionTimeout ?: 0).takeIf { it > 0 }
            ?: DataStore.anytlsIdleTimeout.toIntOrNull()?.takeIf { it > 0 }
        if (idleTimeout != null) idle_session_timeout = "${idleTimeout}s"
        val minIdle = (bean.minIdleSession ?: 0).takeIf { it > 0 }
            ?: DataStore.anytlsMinIdleSession.toIntOrNull()?.takeIf { it > 0 }
        if (minIdle != null) min_idle_session = minIdle

        tls = SingBoxOptions.OutboundTLSOptions().apply {
            enabled = true
            server_name = bean.sni.blankAsNull()
            if (bean.allowInsecure) insecure = true
            alpn = bean.alpn.blankAsNull()?.listByLineOrComma()?.toMutableList()
            bean.certificates.blankAsNull()?.let {
                certificate = it
            }
            if (bean.pinnedCertSha256.isNotBlank()) {
                certificate_sha256 = bean.pinnedCertSha256.split(',')
                    .map {
                        certificateSha256ToBase64(it.trim()) ?: it.trim()
                    }.toMutableList()
            }
            // mTLS（B3）：核心要求证书与私钥成对出现，只给一个会拒绝启动，
            // 所以两个都填了才下发，缺一个当没配。
            val clientCertificate = bean.clientCertificate.blankAsNull()
            val clientKey = bean.clientKey.blankAsNull()
            if (clientCertificate != null && clientKey != null) {
                client_certificate = clientCertificate
                client_key = clientKey
            }
            bean.utlsFingerprint.blankAsNull()?.let {
                utls = SingBoxOptions.OutboundUTLSOptions().apply {
                    enabled = true
                    fingerprint = it
                }
            }
            bean.echConfig.blankAsNull()?.let {
                // In new version, some complex options will be deprecated, so we just do this.
                ech = SingBoxOptions.OutboundECHOptions().apply {
                    enabled = true
                    config = mutableListOf(
                        light.rift.fmt.v2ray.normalizeEchConfig(it) ?: it
                    )
                }
            }
        }
    }
}

// anytls://[密码@]host[:port]/?[insecure=1&sni=..&alpn=..&fp=..][#名称]
// 解析与导出为 Rift 自有实现（去 NekoBox 化阶段 2），走 ProxyLink
// 拆解器；端口缺省 443，导出恒显式写端口。
fun AnyTLSBean.toUri(): String {
    // 参数顺序：insecure、sni、alpn、fp，有才加（alpn 376 补，
    // 与 Trojan 链接同名同形，逗号分隔）。
    val params = mutableListOf<Pair<String, String>>()
    if (allowInsecure) {
        params.add("insecure" to "1")
    }
    if (!sni.isNullOrBlank()) {
        params.add("sni" to sni)
    }
    alpn.blankAsNull()?.let {
        params.add("alpn" to it.replace("\n", ","))
    }
    if (!utlsFingerprint.isNullOrBlank()) {
        params.add("fp" to utlsFingerprint.trim().lowercase())
    }
    // hpkp 是 anytls URI 的证书 pin 参数名（377 补）。
    if (pinnedCertSha256.isNotBlank()) {
        params.add("hpkp" to pinnedCertSha256)
    }
    if (echConfig.isNotBlank()) {
        params.add("ech" to light.rift.fmt.v2ray.echConfigToLink(echConfig))
    }

    val out = StringBuilder("anytls://")
    if (password.isNotEmpty()) out.append(encodeUserinfo(password)).append('@')
    out.append(hostForLink(serverAddress)).append(':')
        .append(requireLinkPort(serverPort)).append('/')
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

fun parseAnytls(url: String): AnyTLSBean {
    // https://github.com/anytls/anytls-go/blob/main/docs/uri_scheme.md
    val link = ProxyLink.parse(url, defaultPort = 443)
        ?.takeIf { it.scheme == "anytls" }
        ?: error("invalid anytls link $url")
    return AnyTLSBean().apply {
        serverAddress = link.host
        serverPort = link.port
        name = link.fragment ?: ""
        // 密码在 userinfo 位；未编码的冒号后段旧版丢弃，照实保留
        // （%3A 编码的冒号完整保留在密码里）。
        password = link.username
        sni = link.queryParameter("sni") ?: ""
        link.queryParameter("alpn")?.let { alpn = it }
        link.queryParameter("insecure")?.also {
            allowInsecure = it == "1" || it.equals("true", ignoreCase = true)
        }
        link.queryParameter("fp")?.let {
            // uTLS 指纹名规范形全小写，Chrome 这类写法归一后入库。
            utlsFingerprint = it.trim().lowercase()
        }
        listOf("hpkp", "pcs", "pinnedPeerCertSha256", "pinSHA256")
            .firstNotNullOfOrNull {
                link.queryParameter(it)?.takeIf { v -> v.isNotBlank() }
            }?.let {
            val value = it.trim()
            if (value.isNotEmpty()) {
                pinnedCertSha256 =
                    normalizeCertificateSha256List(value) ?: value
            }
        }
        link.queryParameter("ech")?.trim()?.takeIf { it.isNotEmpty() }
            ?.let {
                echConfig = light.rift.fmt.v2ray.normalizeEchConfig(it) ?: it
            }
    }
}
