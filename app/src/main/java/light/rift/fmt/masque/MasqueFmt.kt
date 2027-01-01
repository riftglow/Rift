package light.rift.fmt.masque

import light.rift.core.SingBoxOptions
import light.rift.database.DataStore
import light.rift.fmt.ProxyLink
import light.rift.fmt.encodeQueryValue
import light.rift.fmt.encodeUserinfo
import light.rift.fmt.hostForLink
import light.rift.fmt.requireLinkPort
import light.rift.fmt.hysteria.certificateSha256ToBase64
import light.rift.ktx.urlSafe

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
            // 368 Issue #1：证书认证三件套。证书/私钥 PEM
            // 原样发；公钥 pin 一行一个，hex 形转 Base64、
            // Base64 形原样（核心 Listable[[]byte] 口径）。
            if (bean.clientCertificate.isNotBlank()) {
                client_certificate = bean.clientCertificate
            }
            if (bean.clientKey.isNotBlank()) {
                client_key = bean.clientKey
            }
            val pins = bean.certificatePublicKeySha256.lineSequence()
                .map { it.trim() }.filter { it.isNotEmpty() }
                .map { pin ->
                    certificateSha256ToBase64(
                        pin.filter { c -> c != ':' && c != ' ' }
                            .lowercase()
                    ) ?: pin
                }
                .toMutableList()
            if (pins.isNotEmpty()) {
                certificate_public_key_sha256 = pins
            }
            // 369 Issue #1：tls.engine/alpn 透传；engine
            // 归一小写（核心 enum 精确小写），alpn 一行一个。
            if (bean.tlsEngine.isNotBlank()) {
                engine = bean.tlsEngine.trim().lowercase()
            }
            val alpns = bean.tlsAlpn.lineSequence()
                .map { it.trim() }.filter { it.isNotEmpty() }
                .toMutableList()
            if (alpns.isNotEmpty()) alpn = alpns
        }
        // protocol 归一小写（核心 enum 精确小写，同
        // http2_connect_mode/tls.engine 口径）；白名单
        // 由 validateBean 把关。
        if (bean.protocol.isNotBlank()) {
            protocol = bean.protocol.trim().lowercase()
        }
        if (bean.path.isNotBlank()) path = bean.path
        // headers 一行一个 "Key: Value"；同名头逗号合并
        // （HTTP 语义），无冒号的行丢弃（同 Naive 口径）。
        val headerMap = linkedMapOf<String, String>()
        bean.headers.lineSequence().forEach { line ->
            val idx = line.indexOf(':')
            if (idx <= 0) return@forEach
            val key = line.substring(0, idx).trim()
            val value = line.substring(idx + 1).trim()
            if (key.isEmpty()) return@forEach
            headerMap[key] = headerMap[key]?.let { "$it, $value" }
                ?: value
        }
        if (headerMap.isNotEmpty()) headers = headerMap
        version = bean.version
        val addresses = bean.address.lineSequence()
            .map { it.trim() }.filter { it.isNotEmpty() }
            .toMutableList()
        if (addresses.isNotEmpty()) address = addresses
        if (bean.mtu > 0) mtu = bean.mtu
        // 369 Issue #1：H2 连接模式与两个 disable 开关，
        // 只发非默认（mode 归一小写、开关 true 才发）。
        if (bean.http2ConnectMode.isNotBlank()) {
            http2_connect_mode =
                bean.http2ConnectMode.trim().lowercase()
        }
        if (bean.disableVersionFallback) {
            disable_version_fallback = true
        }
        if (bean.disableCapsuleContextId) {
            disable_capsule_context_id = true
        }
        // 370 Issue #1：on_demand 恒 true（导入值忽略，
        // 不落 Bean）。好节点建隧道实测 6–11 秒，false
        // 时测速探针在就绪前立刻失败误判不可用；true
        // 时核心等就绪再拨，测速等待窗在 libcore 侧
        // 独立给够（见 box.go endpointWaitWindowMs）。
        on_demand = true
    }
}

// URI 格式: masque://username:password@server:port?path=/xxx&version=3&sni=example.com&allowInsecure=1&mtu=1280#name
// 无统一标准链接格式（订阅一般不下发 MASQUE），此格式只用于 Rift 自身导出/剪贴板导入。
// 368：证书/私钥/headers/隧道地址不进链接（私钥绝不塞
// URL 参数）；证书型节点完整迁移走 SN Link（整 Bean
// 序列化，同 AnyTLS/SSH 口径）或整份 JSON 导入。
// 解析与导出为 Rift 自有实现（去 NekoBox 化阶段 2），走 ProxyLink
// 拆解器；端口缺省 443，导出恒显式写端口。旧版借道 HttpUrl 后
// 又 unUrlSafe 二次解码，字面 + 会被读成空格；现单次解码。
/**
 * 是否带 masque:// 链接装不下的字段（368/369 的
 * protocol/headers/address/证书三件套与 http2
 * 五字段；mtu 是标量、链接带 mtu 参数，不在此列）。
 * 带任一非默认值的节点复制链接必须走
 * SN Link（整 Bean），走标准链接会把这些字段静默
 * 丢掉、导回来连不上；纯账号密码型（链接字段齐全）
 * 返回 false 照常走标准链接。
 */
fun MasqueBean.hasFieldsOutsideStandardLink(): Boolean =
    protocol.isNotBlank() || headers.isNotBlank() ||
        address.isNotBlank() ||
        clientCertificate.isNotBlank() ||
        clientKey.isNotBlank() ||
        certificatePublicKeySha256.isNotBlank() ||
        http2ConnectMode.isNotBlank() ||
        disableVersionFallback ||
        disableCapsuleContextId ||
        tlsEngine.isNotBlank() || tlsAlpn.isNotBlank()

fun parseMasque(url: String): MasqueBean {
    val link = ProxyLink.parse(url, defaultPort = 443)
        ?.takeIf { it.scheme == "masque" }
        ?: error("Invalid masque URL: $url")
    return MasqueBean().apply {
        serverAddress = link.host
        serverPort = link.port
        username = link.username
        password = link.password
        name = link.fragment ?: ""
        link.queryParameter("path")?.let { path = it }
        // version 写了就须是 1–3（0 = 核心默认 3，同 JSON
        // 导入 parseMasqueVersion 口径）；非法值点名报错，
        // 不 coerceIn 静默改写成另一个协议版本导入。
        link.queryParameter("version")?.trim()
            ?.takeIf { it.isNotEmpty() }?.let { raw ->
                val parsed = raw.toIntOrNull()
                version = when {
                    parsed == 0 -> 3
                    parsed != null && parsed in 1..3 -> parsed
                    else -> error("Invalid masque version: $raw")
                }
            }
        link.queryParameter("sni")?.let { serverName = it }
        link.queryParameter("allowInsecure")?.let {
            allowInsecure = it == "1" || it.equals("true", ignoreCase = true)
        }
        // mtu 写了就须落 Bean（脚本生成链接带 mtu=1280，
        // 此前解析不认、导入后编辑页显 0）；0 = 核心默认
        // 保持 0，区间同 validateBean（576..16000），
        // 非法值点名报错，不静默丢弃或改写。
        link.queryParameter("mtu")?.trim()
            ?.takeIf { it.isNotEmpty() }?.let { raw ->
                val parsed = raw.toIntOrNull()
                mtu = when {
                    parsed == 0 -> 0
                    parsed != null && parsed in 576..16000 -> parsed
                    else -> error("Invalid masque mtu: $raw")
                }
            }
    }
}

fun MasqueBean.toUri(): String {
    // 参数顺序与旧版导出一致；version=3 是缺省，不写。
    val params = mutableListOf<Pair<String, String>>()
    if (path.isNotBlank()) params.add("path" to path)
    if (version != 3) params.add("version" to version.toString())
    if (serverName.isNotBlank()) params.add("sni" to serverName)
    if (allowInsecure) params.add("allowInsecure" to "1")
    if (mtu != 0) params.add("mtu" to mtu.toString())

    val out = StringBuilder("masque://")
    if (username.isNotBlank() || password.isNotBlank()) {
        out.append(encodeUserinfo(username)).append(':')
            .append(encodeUserinfo(password)).append('@')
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
    if (name.isNotBlank()) out.append('#').append(name.urlSafe())
    return out.toString()
}
