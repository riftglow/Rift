package light.rift.core.proxy.shadowtls

import light.rift.core.SingBoxOptions
import light.rift.core.utils.listByLineOrComma
import light.rift.database.DataStore
import light.rift.fmt.shadowsocks.ShadowsocksBean

/**
 * ShadowTLS 出站构建（Rift 自有实现，去 NekoBox 化阶段 2）。
 *
 * 生态里没有 shadowtls:// 标准分享链接（haveStandardLink=false），
 * 节点只经 Clash / sing-box JSON / SS shadow-tls 插件串导入，
 * 那几条路径在 ktx/Formats.kt 与 RawUpdater，本就是 Rift 自有。
 * 这里只负责把 bean 翻成 sing-box 出站选项，字段逐项照抄；
 * TLS 部分原先借 fmt/v2ray 的共享构建，现收回本文件自有实现，
 * 语义与原共享版逐项一致，不再耦合 v2ray 包。
 */
fun buildSingBoxOutboundShadowTLSBean(bean: ShadowTLSBean): SingBoxOptions.Outbound_ShadowTLSOptions {
    val options = SingBoxOptions.Outbound_ShadowTLSOptions()
    options.type = "shadowtls"
    options.server = bean.serverAddress
    options.server_port = bean.serverPort
    options.version = bean.version
    options.password = bean.password
    options.tls = buildShadowTlsOutboundTLS(bean)
    return options
}

/**
 * SS 合成单节点的 ShadowTLS 层出站（327）：server/port 与 SS
 * 节点同址，host 作 SNI、fingerprint 空时默认 chrome（与旧
 * 兄弟节点构建同口径）。ConfigBuilder 把它挂在 SS 出站的
 * detour 后面，列表里仍只一个节点。
 */
fun buildSingBoxOutboundShadowTlsLayer(
    bean: ShadowsocksBean,
): SingBoxOptions.Outbound_ShadowTLSOptions {
    val layer = ShadowTLSBean().apply {
        initializeDefaultValues()
        serverAddress = bean.serverAddress
        serverPort = bean.serverPort
        password = bean.shadowTlsPassword
        version = bean.shadowTlsVersion
        sni = bean.shadowTlsHost
        utlsFingerprint = bean.shadowTlsFingerprint
            .takeIf { it.isNotBlank() } ?: "chrome"
    }
    return buildSingBoxOutboundShadowTLSBean(layer)
}

private fun buildShadowTlsOutboundTLS(bean: ShadowTLSBean): SingBoxOptions.OutboundTLSOptions? {
    if (!bean.security.trim().equals("tls", ignoreCase = true)) return null
    return SingBoxOptions.OutboundTLSOptions().apply {
        enabled = true
        insecure = bean.allowInsecure || DataStore.globalAllowInsecure
        if (bean.sni.isNotBlank()) server_name = bean.sni
        if (bean.alpn.isNotBlank()) alpn = bean.alpn.listByLineOrComma().toMutableList()
        else if (bean.type.trim().lowercase() == "xhttp") {
            alpn = mutableListOf("h2", "http/1.1")
        }
        if (bean.certificates.isNotBlank()) certificate = bean.certificates
        if (bean.realityPubKey.isBlank() &&
            bean.pinnedCertSha256.isNotBlank()
        ) {
            certificate_sha256 = bean.pinnedCertSha256.split(',')
                .map {
                    light.rift.fmt.hysteria
                        .certificateSha256ToBase64(it.trim()) ?: it.trim()
                }.toMutableList()
        }
        var fp = bean.utlsFingerprint
        if (bean.realityPubKey.isNotBlank()) {
            reality = SingBoxOptions.OutboundRealityOptions().apply {
                enabled = true
                public_key = bean.realityPubKey
                short_id = bean.realityShortId
            }
            if (fp.isNullOrBlank()) fp = "chrome"
        }
        if (fp.isNotBlank()) {
            utls = SingBoxOptions.OutboundUTLSOptions().apply {
                enabled = true
                fingerprint = fp
            }
        }
        if (bean.enableECH) {
            // ECH 与 REALITY 冲突，核心直接拒配置；节点开了
            // REALITY 时不发 ECH，REALITY 优先（与 v2ray 系
            // 出站同一口径）。
            if (bean.realityPubKey.isBlank()) {
                ech = SingBoxOptions.OutboundECHOptions().apply {
                    enabled = true
                    if (bean.echConfig.isNotBlank()) {
                        config = (light.rift.fmt.v2ray
                            .normalizeEchConfig(bean.echConfig)
                            ?: bean.echConfig).lines().toMutableList()
                    }
                }
            }
        }
    }
}
