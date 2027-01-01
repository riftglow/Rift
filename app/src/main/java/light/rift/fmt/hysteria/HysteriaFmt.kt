package light.rift.fmt.hysteria

import android.util.Base64
import light.rift.database.DataStore
import light.rift.fmt.ProxyLink
import light.rift.fmt.encodeQueryValue
import light.rift.fmt.encodeUserinfo
import light.rift.fmt.hostForLink
import light.rift.ktx.urlSafe
import light.rift.core.SingBoxOptions

// -114 A2：证书 SHA-256 指纹归一化。接受三种写法，统一存 64 位小写 hex：
// ① 64 位 hex（可带 : / 空格 / - 分隔，如 openssl -fingerprint 输出）；
// ② 32 字节的 Base64（3x-ui 订阅的 pinSHA256 有这个 bug 写法，见 #4818）；
// ③ 已是规范形。其他一律返回 null（非法，调用方必须明说、不得静默吞掉）。
// 注意 sing-box 侧 JSON 里 []byte 按 Base64 解（实测：64 位 hex 原样发会
// 被当 Base64 解成 48 字节、校验永远对不上），所以下发时 hex→32 字节→Base64。
fun normalizeCertificateSha256(raw: String): String? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    val deSep = trimmed.filter { it != ':' && it != ' ' && it != '-' }
    if (deSep.length == 64 && deSep.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
        return deSep.lowercase()
    }
    // Base64 形：标准 Base64 只含 A-Za-z0-9+/=，且解出来恰好 32 字节。
    if (trimmed.length == 44 && trimmed.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '+' || it == '/' || it == '=' }) {
        try {
            val bytes = Base64.decode(trimmed, Base64.NO_WRAP)
            if (bytes.size == 32) {
                // Byte 是有符号的，%x 前先 & 0xFF，否则 0x80 以上会
                // 符号扩展成 8 位 ffffff80。
                return bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
            }
        } catch (_: IllegalArgumentException) {
            // 不是合法 Base64，落到底下返回 null。
        }
    }
    return null
}

// 236：Clash/mihomo YAML 的 hysteria2 fingerprint 字段（整证书
// SHA-256 hex，可带冒号）→ certificateSha256。与 hy2:// pinSHA256
// 同口径：合法值归一化存规范形；非法值原样（trim 后）存，让
// validateBean 跳过该节点并明示，不静默丢掉指纹降级成不校验。
// 空/缺失返回 ""（没设指纹）。
fun certificateSha256FromClashFingerprint(raw: String?): String {
    val value = raw?.trim().orEmpty()
    if (value.isEmpty()) return ""
    return normalizeCertificateSha256(value) ?: value
}

// 377：通用 TLS 链接 pcs（pinned peer cert SHA-256）可逗号分隔
// 多个指纹（Xray 口径），逐个归一后逗号拼回规范形；任一非法
// 返回 null，调用方原样存让 validateBean 点名，不静默丢 pin。
fun normalizeCertificateSha256List(raw: String): String? {
    val parts = raw.split(',', ';', '\n').map { it.trim() }
        .filter { it.isNotEmpty() }
    if (parts.isEmpty()) return null
    val out = parts.map { normalizeCertificateSha256(it) ?: return null }
    return out.distinct().sorted().joinToString(",")
}

// 规范形 hex（64 位）→ sing-box JSON 要的 Base64（32 字节）。
fun certificateSha256ToBase64(canonicalHex: String): String? {
    if (canonicalHex.length != 64) return null
    val bytes = ByteArray(32)
    for (i in 0 until 32) {
        val hi = canonicalHex[i * 2].digitToIntOrNull(16) ?: return null
        val lo = canonicalHex[i * 2 + 1].digitToIntOrNull(16) ?: return null
        bytes[i] = ((hi shl 4) or lo).toByte()
    }
    return Base64.encodeToString(bytes, Base64.NO_WRAP)
}


// hysteria2://[auth@]hostname[:port]/?[key=value]&[key=value]...
// 解析与导出为 Rift 自有实现（去 NekoBox 化阶段 2），走 ProxyLink
// 拆解器；端口缺省 443，auth 可含冒号（用户名:密码形）。
fun parseHysteria2(url: String): HysteriaBean {
    // 2026-11-23 -68：端口跳跃还有另一种链接写法——范围直接写在 URL
    // 的端口位上（如 host:24000-32000，没有 mport）。通用链接拆解不
    // 接受“24000-32000”这种端口，所以先手动把范围抠出来，用首端口
    // 做占位，再走正常解析。
    var hopPortsFromUrl = ""
    var normalizedUrl = url
    val authorityStart = url.indexOf("://").let { if (it >= 0) it + 3 else 0 }
    val authorityEnd = url.indexOfAny(charArrayOf('/', '?', '#'), authorityStart)
        .let { if (it >= 0) it else url.length }
    val authority = url.substring(authorityStart, authorityEnd)
    // host:port 部分在最后一个 "@" 之后（跳过 userinfo 里的冒号）
    val hostPortStart = authority.lastIndexOf('@').let { if (it >= 0) it + 1 else 0 }
    val hostPort = authority.substring(hostPortStart)
    val lastColon = hostPort.lastIndexOf(':')
    if (lastColon >= 0) {
        val portPart = hostPort.substring(lastColon + 1)
        if (portPart.contains("-") || portPart.contains(",")) {
            hopPortsFromUrl = portPart
            val firstPort = portPart.substringBefore("-").substringBefore(",").trim()
            val replaceStart = authorityStart + hostPortStart + lastColon + 1
            normalizedUrl = url.substring(0, replaceStart) + firstPort + url.substring(authorityEnd)
        }
    }
    val link = ProxyLink.parse(normalizedUrl, defaultPort = 443)
        ?.takeIf { it.scheme == "hysteria2" || it.scheme == "hy2" }
        ?: error("invalid hysteria link $url")
    return HysteriaBean().apply {
        protocolVersion = 2
        serverAddress = link.host
        serverPorts = link.port.toString()
        authPayload = if (link.password.isNotBlank()) {
            link.username + ":" + link.password
        } else {
            link.username
        }
        name = link.fragment ?: ""

        // mport 显式参数优先，没有 mport 时用 URL 端口位上的范围；
        // mport 写了空值（mport=）不覆盖 URL 范围，空值等于没写。
        hopPorts = link.queryParameter("mport")?.trim()
            ?.takeIf { it.isNotEmpty() } ?: hopPortsFromUrl
        link.queryParameter("sni")?.also {
            sni = it
        }
        link.queryParameter("insecure")?.also {
            allowInsecure = it == "1" || it.equals("true", ignoreCase = true)
        }
        link.queryParameter("obfs-password")?.also {
            obfuscation = it
        }
        // -114 A2：hy2 链接的 pinSHA256（官方 URI 方案：64 位小写 hex）。
        // 有效写法归一化成规范形存；非法写法原样存，由 validateBean 在
        // parseProxies 里按“invalid certificate sha256 fingerprint”跳过
        // 整条（见 Formats.kt）——直接丢掉会让用户以为 pinning 生效了。
        // 3x-ui 发 Base64 形 pinSHA256 的 bug 写法也在归一化里兼容。
        link.queryParameter("pinSHA256")?.also {
            certificateSha256 = normalizeCertificateSha256(it) ?: it.trim()
        }
    }
}

fun HysteriaBean.toUri(): String {
    var un = ""
    var pw = ""
    if (authPayload.contains(":")) {
        un = authPayload.substringBefore(":")
        pw = authPayload.substringAfter(":")
    } else {
        un = authPayload
    }

    // 参数顺序与旧版导出一致。
    val params = mutableListOf<Pair<String, String>>()
    if (hopPorts.isNotBlank()) {
        params.add("mport" to hopPorts)
    } else if (isMultiPort(displayAddress())) {
        // 兼容：端口栏里直接写了范围的旧数据
        params.add("mport" to serverPorts)
    }
    if (allowInsecure) {
        params.add("insecure" to "1")
    }
    if (sni.isNotBlank()) {
        params.add("sni" to sni)
    }
    if (obfuscation.isNotBlank()) {
        params.add("obfs" to "salamander")
        params.add("obfs-password" to obfuscation)
    }
    // -114 A2：指纹随链接一起分享，规范形 64 位小写 hex（官方 URI 方案）。
    // 只发归一化后的值——库里理论上只有规范形，非规范形一律不发，不把
    // 脏值扩散到分享出去的链接里。
    normalizeCertificateSha256(certificateSha256)?.let {
        params.add("pinSHA256" to it)
    }

    val out = StringBuilder("hy2://")
    if (un.isNotBlank() || pw.isNotBlank()) {
        out.append(encodeUserinfo(un))
        if (pw.isNotBlank()) out.append(':').append(encodeUserinfo(pw))
        out.append('@')
    }
    out.append(hostForLink(serverAddress))
        .append(':').append(getFirstPort(serverPorts)).append('/')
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

fun isMultiPort(hyAddr: String): Boolean {
    if (!hyAddr.contains(":")) return false
    val p = hyAddr.substringAfterLast(":")
    if (p.contains("-") || p.contains(",")) return true
    return false
}

/**
 * 导出用的首端口：serverPorts 可能是单端口或跳跃范围，取首段。
 * 非法/越界抛错明说（M3），不再静默回落 443 生成错节点链接。
 */
fun getFirstPort(portStr: String): Int {
    val first = portStr.substringBefore("-").substringBefore(",")
        .substringBefore(":").trim()
    val port = first.takeIf { it.isNotEmpty() && it.all { c -> c in '0'..'9' } }
        ?.toIntOrNull()
    if (port == null || port !in 1..65535) {
        throw IllegalArgumentException("invalid server port: $portStr")
    }
    return port
}

fun buildSingBoxOutboundHysteriaBean(bean: HysteriaBean): SingBoxOptions.SingBoxOption {
    return when (bean.protocolVersion) {
        2 -> SingBoxOptions.Outbound_Hysteria2Options().apply {
            type = "hysteria2"
            server = bean.serverAddress
            // 2026-11-23 -67：端口跳跃范围单独走 server_ports（有 hopPorts
            // 时优先），主端口走 server_port；都没跳跃时跟以前一样，
            // 端口栏是单端口就 server_port、是范围就 server_ports。
            if (bean.hopPorts.isNotBlank()) {
                val hopList = hopPortsToSingboxList(bean.hopPorts)
                if (hopList.isNotEmpty()) {
                    server_ports = hopList.toMutableList()
                } else {
                    // -79 C-H-1：hopPorts 填了但解析后是空——不能发空
                    // server_ports（核心会把它当无端口）。回落到 serverPorts
                    // 的单端口 / 范围，跟没有 hopPorts 时一样。
                    val port = bean.serverPorts.toIntOrNull()
                    if (port != null) {
                        server_port = port
                    } else {
                        server_ports = hopPortsToSingboxList(bean.serverPorts).toMutableList()
                    }
                }
            } else {
                val port = bean.serverPorts.toIntOrNull()
                if (port != null) {
                    server_port = port
                } else {
                    server_ports = hopPortsToSingboxList(bean.serverPorts).toMutableList()
                }
            }
            hop_interval = "${bean.hopInterval}s"
            // Hysteria2 增强（2026-11-10，规划第 13 项）：节点字段优先，未设则用
            // 全局设置；全未设则不发字段（走核心默认）。
            val hopIntervalMax = (bean.hopIntervalMax ?: 0).takeIf { it > 0 }
                ?: DataStore.hy2HopIntervalMax.toIntOrNull()?.takeIf { it > 0 }
            if (hopIntervalMax != null) hop_interval_max = "${hopIntervalMax}s"
            val bbrProfile = bean.bbrProfile?.takeIf { it.isNotBlank() }
                ?: DataStore.hy2BbrProfile.takeIf { it.isNotBlank() }
            if (bbrProfile != null) bbr_profile = bbrProfile
            if (bean.disableChromeParrot == true || DataStore.hy2DisableChromeParrot) {
                disable_chrome_parrot = true
            }
            if (bean.brutalDebug == true || DataStore.hy2BrutalDebug) {
                brutal_debug = true
            }
            up_mbps = bean.uploadMbps
            down_mbps = bean.downloadMbps
            if (bean.obfuscation.isNotBlank()) {
                obfs = SingBoxOptions.Hysteria2Obfs().apply {
                    type = "salamander"
                    password = bean.obfuscation
                }
            }
//            disable_mtu_discovery = bean.disableMtuDiscovery
            password = bean.authPayload
//            if (bean.streamReceiveWindow > 0) {
//                recv_window_conn = bean.streamReceiveWindow.toLong()
//            }
//            if (bean.connectionReceiveWindow > 0) {
//                recv_window = bean.connectionReceiveWindow.toLong()
//            }
            tls = SingBoxOptions.OutboundTLSOptions().apply {
                if (bean.sni.isNotBlank()) {
                    server_name = bean.sni
                }
                alpn = mutableListOf("h3")
                if (bean.caText.isNotBlank()) {
                    certificate = bean.caText
                }
                // -114 A2：证书 SHA-256 固定（sing-box 1.15 原生字段）。
                // JSON 里 []byte 按 Base64 解（实测），先把规范形 hex 解成
                // 32 字节再 Base64；非规范形（理论上到不了这里，validateBean
                // 与编辑页已拦）不发字段，绝不发一段解不出来的脏值。
                normalizeCertificateSha256(bean.certificateSha256)?.let { canonical ->
                    certificateSha256ToBase64(canonical)?.let {
                        certificate_sha256 = mutableListOf(it)
                    }
                }
                insecure = bean.allowInsecure || DataStore.globalAllowInsecure
                enabled = true
            }
        }

        else -> error("error_version $bean.protocolVersion")
    }
}

// -79 C-H-1：单端口段也要保留。原先只有 "a-b" / "a:b" 这种两段式
// 才进列表，单端口（mport=单端口的链接、或跳跃栏手填单端口）被直接
// 丢掉，server_ports 发成空列表、server_port 也不发，核心无端口
// 可拨。非数字段照旧丢掉（不把脏输入发给核心）。
fun hopPortsToSingboxList(s: String): List<String> {
    return s.split(",").mapNotNull {
        val segment = it.trim()
        val pRange = segment.replace("-", ":")
        val parts = pRange.split(":")
        when {
            parts.size == 2 && parts[0].toIntOrNull() != null && parts[1].toIntOrNull() != null -> pRange
            parts.size == 1 && segment.toIntOrNull() != null -> segment
            else -> null
        }
    }
}
