package light.rift.fmt.v2ray

import com.google.gson.Gson
import light.rift.database.DataStore
import light.rift.fmt.ProxyLink
import light.rift.fmt.encodeQueryValue
import light.rift.fmt.encodeUserinfo
import light.rift.fmt.hostForLink
import light.rift.fmt.normalizeHostForExport
import light.rift.fmt.requireLinkPort
import light.rift.fmt.http.HttpBean
import light.rift.fmt.hysteria.certificateSha256ToBase64
import light.rift.fmt.hysteria.normalizeCertificateSha256List
import light.rift.fmt.percentDecode
import light.rift.fmt.trojan.TrojanBean
import light.rift.ktx.*
import light.rift.core.SingBoxOptions.*
import light.rift.core.utils.NGUtil
import light.rift.core.utils.listByLineOrComma
import org.json.JSONObject

/**
 * VLESS/VMess 分享链接的解析与导出（Rift 自有实现，去 NekoBox 化
 * 阶段 2 最后一批；此前借道 okhttp HttpUrl 拆链接、拼导出）。
 *
 * 入口 parseV2Ray 按旧顺序试三种形：无 "?" 先试 v2rayN
 * （base64 JSON / CSV），再试 Kitsunebi（base64 user:uuid@host:port
 * + 查询参数），最后 std 形（parseV2RayStd：userinfo 带密码的
 * protocol:uuid-aid 形，或 ducksoft 查询参数形）。端口缺省 443，
 * 导出恒显式写端口并带根路径斜杠。VMess 非 VLESS 导出走 v2rayN
 * base64 JSON 形。xhttp 只给 VLESS，VMess 链接带 xhttp 直接拒绝。
 * 出站构建（buildSingBoxOutbound*）不在本批范围，保持原样。
 */

fun normalizeXhttpMode(mode: String?): String {
    val normalized = mode?.trim()?.lowercase()
    return when (normalized) {
        "packet-up", "stream-up", "stream-one" -> normalized
        else -> "auto"
    }
}

data class VmessQRCode(
    var v: String = "",
    var ps: String = "",
    var add: String = "",
    var port: String = "",
    var id: String = "",
    var aid: String = "0",
    var scy: String = "",
    var net: String = "",
    var type: String = "",
    var host: String = "",
    var path: String = "",
    var tls: String = "",
    var sni: String = "",
    var alpn: String = "",
    var fp: String = "",
    // 跳过证书验证：脚本/其它客户端在 base64 JSON 里写
    // allowInsecure（布尔或字符串），也有 insecure /
    // allow_insecure 拼写。Any 承接布尔/数字/字符串三形，
    // 解析时统一归一；导出恒写 allowInsecure 布尔形。
    var allowInsecure: Any? = null,
    var insecure: Any? = null,
    var allow_insecure: Any? = null,
    // 377：证书 pin 与 ECH config（通用 TLS 链接 pcs/ech）。
    var pcs: String? = null,
    var ech: String? = null,
)

/**
 * allowInsecure 多拼写多类型归一：true/1/"1"/"true" 为开。
 * 多拼写并存时主拼写优先、首个非空值定案——显式关不被
 * 别名盖掉（安全开关不 fail-open）。
 */
internal fun vmessInsecureFlag(vararg values: Any?): Boolean {
    val first = values.firstOrNull {
        it != null && !(it is String && it.isBlank())
    } ?: return false
    return when (first) {
        is Boolean -> first
        is Number -> first.toDouble() == 1.0
        is String -> first.trim().let { s ->
            s == "1" || s.equals("true", ignoreCase = true)
        }
        else -> false
    }
}

/** pcs 多拼写（pcs/pinnedPeerCertSha256）归一落 Bean，非法原样存待校验点名。 */
internal fun StandardV2RayBean.applyPinnedCert(raw: String?) {
    val value = raw?.trim().orEmpty()
    if (value.isEmpty()) return
    pinnedCertSha256 = normalizeCertificateSha256List(value) ?: value
}

/**
 * ECH config 归一（377 审计 H1）：链接/clash 的 ech 是 base64
 * ECHConfigList，库内/核心要 PEM（ECH CONFIGS 块）。两形都认，
 * 统一存 PEM；非法返回 null，调用方原样存待 validate 点名。
 */
fun normalizeEchConfig(raw: String): String? {
    val value = raw.trim()
    if (value.isEmpty()) return null
    val body = if (value.contains("ECH CONFIGS")) {
        val lines = value.lineSequence().map { it.trim() }
            .filter { it.isNotEmpty() }.toList()
        if (lines.firstOrNull() != "-----BEGIN ECH CONFIGS-----" ||
            lines.lastOrNull() != "-----END ECH CONFIGS-----" ||
            lines.count { it.startsWith("-----") } != 2
        ) return null
        lines.drop(1).dropLast(1).joinToString("")
    } else {
        value.filter { !it.isWhitespace() }
    }
    // 严格字母表/填充（MIME 解码器会吞杂质，不能用）。
    val normalized = body.replace('-', '+').replace('_', '/')
    if (normalized.length % 4 != 0 ||
        !normalized.matches(Regex("[A-Za-z0-9+/]+={0,2}"))
    ) return null
    val bytes = try {
        java.util.Base64.getDecoder().decode(normalized)
    } catch (_: IllegalArgumentException) {
        return null
    }
    // ECHConfigList 结构：u16 总长 + 条目(version fe0d + u16 长 + 内容)。
    if (bytes.size < 8) return null
    fun u16(i: Int) = ((bytes[i].toInt() and 0xFF) shl 8) or
        (bytes[i + 1].toInt() and 0xFF)
    if (u16(0) != bytes.size - 2) return null
    var pos = 2
    while (pos < bytes.size) {
        if (pos + 4 > bytes.size || u16(pos) != 0xFE0D) return null
        val len = u16(pos + 2)
        pos += 4 + len
        if (pos > bytes.size) return null
    }
    if (pos != bytes.size) return null
    val b64 = java.util.Base64.getEncoder().encodeToString(bytes)
    return buildString {
        append("-----BEGIN ECH CONFIGS-----\n")
        b64.chunked(64).forEach { append(it).append('\n') }
        append("-----END ECH CONFIGS-----")
    }
}

/** 库内 PEM → 链接 ech 的 base64 形。 */
fun echConfigToLink(pem: String): String =
    pem.lineSequence().map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("-----") }
        .joinToString("")

/** ech 参数即 ECH config，非空才开（空值不误开）。 */
internal fun StandardV2RayBean.applyEch(raw: String?) {
    val value = raw?.trim().orEmpty()
    if (value.isEmpty()) return
    enableECH = true
    echConfig = normalizeEchConfig(value) ?: value
}

fun StandardV2RayBean.isTLS(): Boolean {
    // 大小写不敏感：存量/外部导入的 security=TLS 不能被当
    // 无 TLS 明文连出去（M4 防降级）。reality 同理是 TLS 层
    // 开着（库内规范形是 tls+realityPubKey，存量 reality 未
    // 归一前也不能降级成明文/丢 pbk）。
    val normalized = security.trim().lowercase()
    return normalized == "tls" || normalized == "reality"
}

fun StandardV2RayBean.setTLS(boolean: Boolean) {
    security = if (boolean) "tls" else ""
}

fun parseV2Ray(link: String): StandardV2RayBean {
    // Try parse stupid formats first

    if (!link.contains("?")) {
        try {
            return parseV2RayN(link)
        } catch (e: Exception) {
            Logs.i("try v2rayN: " + e.readableMessage)
        }
    }

    try {
        return tryResolveVmess4Kitsunebi(link)
    } catch (e: Exception) {
        Logs.i("try Kitsunebi: " + e.readableMessage)
    }

    // "std" format
    return parseV2RayStd(link)
}

/**
 * std 形解析本体（userinfo 带密码形 + ducksoft 形）。
 * 单独抽出是因为 parseV2Ray 的前两试走 Base64/Logs（android 与
 * libcore），JVM 单测跑不了；本函数纯字段解析，可直接测。
 * 失败回落语义在 parseV2Ray，不在此处。
 */
internal fun parseV2RayStd(link: String): VMessBean {
    val url = ProxyLink.parse(link, defaultPort = 443)
        ?.takeIf { it.scheme == "vmess" || it.scheme == "vless" }
        ?: error("invalid v2ray link $link")
    val bean = VMessBean().apply { if (url.scheme == "vless") alterId = -1 }

    if (url.password.isNotBlank()) {
        // https://github.com/v2fly/v2fly-github-io/issues/26 (rarely use)
        bean.serverAddress = url.host
        bean.serverPort = url.port
        bean.name = url.fragment ?: ""

        var protocol = url.username.trim().lowercase()
        bean.alterId = url.password.substringAfterLast('-').toIntOrNull() ?: bean.alterId
        bean.uuid = url.password.substringBeforeLast('-')

        if (protocol.endsWith("+tls")) {
            bean.security = "tls"
            protocol = protocol.substring(0, protocol.length - 4)

            url.queryParameter("tlsServerName")?.let {
                if (it.isNotBlank()) {
                    bean.sni = it
                }
            }
        }

        listOf("allowInsecure", "insecure", "allow_insecure")
            .firstNotNullOfOrNull { url.queryParameter(it)?.takeIf { v -> v.isNotBlank() } }
            ?.let { bean.allowInsecure = vmessInsecureFlag(it) }
        bean.applyPinnedCert(
            listOf("pcs", "pinnedPeerCertSha256", "pinSHA256")
                .firstNotNullOfOrNull {
                    url.queryParameter(it)?.takeIf { v -> v.isNotBlank() }
                }
        )
        bean.applyEch(url.queryParameter("ech"))

        // type 存归一后的传输名（ws 而非 ws+tls）：旧口径存原样
        // 会被 validateBean 的传输白名单整条拒掉，序列化也对不上
        // 分支丢 host/path。splithttp 支下面再改写成 xhttp。
        bean.type = if (protocol == "h2") "http" else protocol
        when (protocol) {
//            "tcp" -> {
//                url.queryParameter("type")?.let { type ->
//                    if (type == "http") {
//                        bean.headerType = "http"
//                        url.queryParameter("host")?.let {
//                            bean.host = it
//                        }
//                    }
//                }
//            }
            "http" -> {
                url.queryParameter("path")?.let {
                    bean.path = it
                }
                url.queryParameter("host")?.let {
                    bean.host = it.split("|").joinToString(",")
                }
            }

            "ws" -> {
                url.queryParameter("path")?.let {
                    bean.path = it
                }
                url.queryParameter("host")?.let {
                    bean.host = it
                }
            }

            "grpc" -> {
                url.queryParameter("serviceName")?.let {
                    bean.path = it
                }
            }

            "httpupgrade" -> {
                url.queryParameter("path")?.let {
                    bean.path = it
                }
                url.queryParameter("host")?.let {
                    bean.host = it
                }
            }

            "splithttp", "xhttp" -> {
                // H1: xhttp is only wired for VLESS outbounds. A
                // VMess link carrying xhttp must not be imported as
                // an xhttp node — that breaks the whole config at
                // parse time. Reject the link; the caller drops only
                // this link (Formats.kt wraps each link in runCatching).
                if (!bean.isVLESS) error("xhttp transport is only supported for VLESS")
                bean.type = "xhttp"
                url.queryParameter("host")?.let {
                    bean.host = it
                }
                url.queryParameter("path")?.let {
                    bean.path = it
                }
                url.queryParameter("mode")?.let {
                    bean.xhttpMode = normalizeXhttpMode(it)
                }
                url.queryParameter("extra")?.let {
                    bean.xhttpExtra = runCatching { XhttpExtraConverter.xrayToSingBox(it) }.getOrDefault(it)
                }
            }
        }
    } else {
        // also vless format
        bean.parseDuckSoft(url)
    }

    return bean
}

// https://github.com/XTLS/Xray-core/issues/91
// Trojan 已走 TrojanFmt 自有实现，不再进这里，故无 TrojanBean 分支
// （security 缺省 none、uuid 在 userinfo 位，都是 VMess/VLESS 口径）。
internal fun VMessBean.parseDuckSoft(url: ProxyLink) {
    serverAddress = url.host
    serverPort = url.port
    name = url.fragment ?: ""
    uuid = url.username

    // not ducksoft fmt path；ProxyLink.path 是原始未解码串，
    // 逐段 percentDecode 与旧版 HttpUrl.pathSegments 口径一致。
    val segments = url.path.removePrefix("/").split('/')
    if (segments.size > 1 || segments[0].isNotBlank()) {
        path = segments.joinToString("/") { percentDecode(it) }
    }

    // type/security/headerType 大小写归一（M4）：WS/TLS/HTTP
    // 原样入库会让传输与 TLS 分支全对不上，security=TLS 更会
    // 被当无 TLS 明文连出去（降级），sni/pbk 也读不进来。
    type = (url.queryParameter("type") ?: "tcp").trim().lowercase()
    val typeTls = type.endsWith("+tls")
    if (typeTls) type = type.removeSuffix("+tls")
    if (type == "splithttp" || type == "xhttp") {
        // H1: same VLESS-only rule as parseV2Ray above.
        if (!isVLESS) error("xhttp transport is only supported for VLESS")
        type = "xhttp"
    } else if (type == "h2" ||
        url.queryParameter("headerType")?.trim()?.lowercase() == "http"
    ) {
        type = "http"
    }

    security = (url.queryParameter("security") ?: "").trim().lowercase()
    if (security.isBlank()) {
        security = if (typeTls) "tls" else "none"
    } else if (typeTls && security == "none") {
        security = "tls"
    }

    when (security) {
        "tls", "reality" -> {
            security = "tls"
            url.queryParameter("sni")?.let {
                sni = it
            }
            url.queryParameter("host")?.let {
                if (sni.isBlank()) sni = it
            }
            url.queryParameter("alpn")?.let {
                alpn = it
            }
            url.queryParameter("cert")?.let {
                certificates = it
            }
            url.queryParameter("pbk")?.let {
                realityPubKey = it
            }
            url.queryParameter("sid")?.let {
                realityShortId = it
            }
            applyPinnedCert(
                listOf("pcs", "pinnedPeerCertSha256", "pinSHA256")
                    .firstNotNullOfOrNull {
                        url.queryParameter(it)
                            ?.takeIf { v -> v.isNotBlank() }
                    }
            )
            applyEch(url.queryParameter("ech"))
        }
    }

    // 跳过验证认 allowInsecure/insecure/allow_insecure 三拼写
    // （通用口径）；无 TLS 也落 Bean，编辑页开 TLS 后仍生效。
    listOf("allowInsecure", "insecure", "allow_insecure")
        .firstNotNullOfOrNull { url.queryParameter(it)?.takeIf { v -> v.isNotBlank() } }
        ?.let { allowInsecure = vmessInsecureFlag(it) }

    when (type) {
        "http" -> {
            url.queryParameter("host")?.let {
                host = it
            }
            url.queryParameter("path")?.let {
                path = it
            }
        }

        "ws" -> {
            url.queryParameter("host")?.let {
                host = it
            }
            url.queryParameter("path")?.let {
                path = it
            }
            url.queryParameter("ed")?.let { ed ->
                ed.toIntOrNull()?.let { wsMaxEarlyData = it }

                url.queryParameter("eh")?.let {
                    earlyDataHeaderName = it
                }
            }
        }

        "grpc" -> {
            url.queryParameter("serviceName")?.let {
                path = it
            }
        }

        "httpupgrade" -> {
            url.queryParameter("host")?.let {
                host = it
            }
            url.queryParameter("path")?.let {
                path = it
            }
        }

        "xhttp" -> {
            url.queryParameter("host")?.let {
                host = it
            }
            url.queryParameter("path")?.let {
                path = it
            }
            url.queryParameter("mode")?.let {
                xhttpMode = normalizeXhttpMode(it)
            }
            url.queryParameter("extra")?.let {
                xhttpExtra = runCatching { XhttpExtraConverter.xrayToSingBox(it) }.getOrDefault(it)
            }
        }
    }

    // Some other clients put the VMess encryption method in the link.
    if (!isVLESS) {
        url.queryParameter("encryption")?.let {
            encryption = it.trim().lowercase()
        }
    }

    url.queryParameter("packetEncoding")?.let {
        when (it.trim().lowercase()) {
            // packetaddr 是导出/核心写法，packet 是旧客户端别名，
            // 两者同为 1；只认 packet 时自家导出再导入会丢。
            "packet", "packetaddr" -> packetEncoding = 1
            "xudp" -> packetEncoding = 2
        }
    }

    url.queryParameter("flow")?.let {
        if (isVLESS) {
            encryption = it.trim().lowercase().removeSuffix("-udp443")
        }
    }

    url.queryParameter("fp")?.let {
        utlsFingerprint = it.trim().lowercase()
    }
}

// 不确定是谁的格式
private fun tryResolveVmess4Kitsunebi(server: String): VMessBean {
    // 例：vmess://<base64("user:<uuid>@<host>:<port>?remarks=<备注>")>（占位示例，无真实值）

    var result = server.replace("vmess://", "")
    val indexSplit = result.indexOf("?")
    if (indexSplit > 0) {
        result = result.substring(0, indexSplit)
    }
    result = NGUtil.decode(result)

    val arr1 = result.split('@')
    if (arr1.count() != 2) {
        throw IllegalStateException("invalid kitsunebi format")
    }
    val arr21 = arr1[0].split(':')
    val arr22 = arr1[1].split(':')
    if (arr21.count() != 2) {
        throw IllegalStateException("invalid kitsunebi format")
    }

    return VMessBean().apply {
        serverAddress = arr22[0]
        serverPort = NGUtil.parseInt(arr22[1])
        uuid = arr21[1]
        encryption = arr21[0]
        if (indexSplit < 0) return@apply

        // 查询段借 ProxyLink 拆（旧版借 HttpUrl 拼 localhost 假链接，
        // 口径相同：query 值 + 当空格、无等号裸参数值为 null）。
        val url = ProxyLink.parse(
            "https://localhost/path?" + server.substringAfter("?"),
            defaultPort = 443,
        ) ?: throw IllegalStateException("invalid kitsunebi format")
        url.queryParameter("remarks")?.apply { name = this }
        url.queryParameter("alterId")?.apply { toIntOrNull()?.let { alterId = it } }
        url.queryParameter("path")?.apply { path = this }
        url.queryParameter("tls")?.apply { security = "tls" }
        listOf("allowInsecure", "insecure", "allow_insecure")
            .firstNotNullOfOrNull { url.queryParameter(it)?.takeIf { v -> v.isNotBlank() } }
            ?.let { if (vmessInsecureFlag(it)) allowInsecure = true }
        applyPinnedCert(
            listOf("pcs", "pinnedPeerCertSha256", "pinSHA256")
                .firstNotNullOfOrNull {
                    url.queryParameter(it)?.takeIf { v -> v.isNotBlank() }
                }
        )
        applyEch(url.queryParameter("ech"))
        url.queryParameter("obfs")?.apply {
            type = trim().lowercase()
                .replace("websocket", "ws").replace("none", "tcp")
            if (type == "ws") {
                url.queryParameter("obfsParam")?.apply {
                    if (this.startsWith("{")) {
                        host = JSONObject(this).getStr("Host") ?: ""
                    } else if (security == "tls") {
                        sni = this
                    }
                }
            }
        }
    }
}

// RiftApp's
// Do not support some format and then throw exception
fun parseV2RayN(link: String): VMessBean {
    val result = link.substringAfter("vmess://").decodeBase64UrlSafe()
    if (result.contains("= vmess")) {
        return parseCsvVMess(result)
    }
    return parseVmessQRCodeJson(result)
}

/** v2rayN base64 JSON 本体（纯字段解析，JVM 单测可跑）。 */
internal fun parseVmessQRCodeJson(result: String): VMessBean {
    val bean = VMessBean()
    val vmessQRCode = Gson().fromJson(result, VmessQRCode::class.java)
        ?: throw Exception("invalid VmessQRCode")

    // Although VmessQRCode fields are non null, looks like Gson may still create null fields
    if (vmessQRCode.add.isNullOrEmpty()
        || vmessQRCode.port.isNullOrEmpty()
        || vmessQRCode.id.isNullOrEmpty()
        || vmessQRCode.net.isNullOrEmpty()
    ) {
        throw Exception("invalid VmessQRCode")
    }

    bean.name = vmessQRCode.ps ?: ""
    bean.serverAddress = vmessQRCode.add
    bean.serverPort = vmessQRCode.port.toIntOrNull() ?: 0
    bean.encryption = vmessQRCode.scy?.trim()?.lowercase() ?: ""
    bean.uuid = vmessQRCode.id
    bean.alterId = vmessQRCode.aid.toIntOrNull() ?: 0
    // net/type/tls 大小写归一（M4），tls=TLS 不能降级成明文。
    bean.type = vmessQRCode.net.trim().lowercase()
    if (bean.type == "h2") bean.type = "http"
    if (bean.type == "splithttp") bean.type = "xhttp"
    // H1 同 ducksoft 口径：VMess 带 xhttp 拒绝，不整组拖垮。
    if (bean.type == "xhttp") error("xhttp transport is only supported for VLESS")
    bean.host = vmessQRCode.host
    bean.path = vmessQRCode.path
    val headerType = vmessQRCode.type?.trim()?.lowercase() ?: ""

    when (bean.type) {
        "tcp" -> {
            if (headerType == "http") {
                bean.type = "http"
            }
        }
    }
    when (vmessQRCode.tls?.trim()?.lowercase()) {
        "tls", "reality" -> {
            bean.security = "tls"
            bean.sni = vmessQRCode.sni
            if (bean.sni.isNullOrBlank()) bean.sni = bean.host
            bean.alpn = vmessQRCode.alpn
            bean.utlsFingerprint = vmessQRCode.fp?.trim()?.lowercase() ?: ""
        }
    }
    // 跳过验证三拼写任一为真即开（无 TLS 时也落 Bean，
    // 编辑页开 TLS 后仍生效；链式/前置同走 Bean 构建）。
    bean.allowInsecure = vmessInsecureFlag(
        vmessQRCode.allowInsecure,
        vmessQRCode.insecure,
        vmessQRCode.allow_insecure,
    )
    bean.applyPinnedCert(vmessQRCode.pcs)
    bean.applyEch(vmessQRCode.ech)

    return bean
}

private fun parseCsvVMess(csv: String): VMessBean {

    val args = csv.split(",")
    // 短 CSV 时 args[1..4] 抛 IndexOutOfBoundsException，非法端口抛
    // NumberFormatException（外层 try/catch 会回落丢弃，但应明确拒绝）。
    if (args.size < 5) error("invalid csv vmess link: $csv")

    val bean = VMessBean()

    bean.serverAddress = args[1]
    bean.serverPort = args[2].toIntOrNull() ?: error("invalid csv vmess port: ${args[2]}")
    bean.encryption = args[3].trim().lowercase()
    bean.uuid = args[4].replace("\"", "")

    args.subList(5, args.size).forEach {

        when {
            it.equals("over-tls=true", ignoreCase = true) ->
                bean.security = "tls"
            it.substringBefore("=").trim().lowercase() in
                listOf("allowinsecure", "insecure", "allow_insecure") &&
                vmessInsecureFlag(it.substringAfter("=", "")) ->
                bean.allowInsecure = true
            it.startsWith("pcs=") ->
                bean.applyPinnedCert(it.substringAfter("="))
            it.startsWith("ech=") ->
                bean.applyEch(it.substringAfter("="))
            it.startsWith("tls-host=") -> bean.host = it.substringAfter("=")
            it.startsWith("obfs=") ->
                bean.type = it.substringAfter("=").trim().lowercase()
            it.startsWith("obfs-path=") || it.contains("Host:") -> {
                runCatching {
                    bean.path = it.substringAfter("obfs-path=\"").substringBefore("\"obfs")
                }
                runCatching {
                    bean.host = it.substringAfter("Host:").substringBefore("[")
                }

            }

        }

    }

    return bean

}

fun VMessBean.toV2rayN(): String =
    "vmess://" + NGUtil.encode(Gson().toJson(vmessQRCodeOf()))

/** 导出 JSON 本体（纯字段组装，JVM 单测可跑）。 */
internal fun VMessBean.vmessQRCodeOf(): VmessQRCode {
    val bean = this
    return VmessQRCode().apply {
        v = "2"
        ps = bean.name
        add = normalizeHostForExport(bean.serverAddress)
            ?: throw IllegalArgumentException("invalid server host")
        port = requireLinkPort(bean.serverPort).toString()
        id = bean.uuid
        aid = bean.alterId.toString()
        net = bean.type.trim().lowercase().removeSuffix("+tls")
        host = bean.host
        path = bean.path

        when (net) {
            "http" -> {
                if (!isTLS()) {
                    type = "http"
                    net = "tcp"
                }
            }
        }

        if (isTLS()) {
            tls = "tls"
            if (bean.realityPubKey.isNotBlank()) {
                tls = "reality"
            }
        }

        scy = bean.encryption.trim().lowercase()
        sni = bean.sni
        alpn = bean.alpn.replace("\n", ",")
        fp = bean.utlsFingerprint.trim().lowercase()
        // 跳过验证恒写明布尔形，换壳/导出不丢默认值。
        allowInsecure = bean.allowInsecure
        if (isTLS() && bean.realityPubKey.isBlank()) {
            pcs = bean.pinnedCertSha256.blankAsNull()
            if (bean.enableECH) ech = bean.echConfig.blankAsNull()
                ?.let { echConfigToLink(it) }
        }
    }
}

/**
 * 分享链接导出：VMess 非 VLESS 走 v2rayN base64 JSON 形，
 * VLESS 走 ducksoft 查询参数形。Trojan 已有自有 toUri
 * （TrojanFmt），故旧 toUriVMessVLESSTrojan 的 isTrojan 参数
 * 一并去掉，签名收成 VMessBean.toUri()。
 */
fun VMessBean.toUri(): String {
    // VMess
    if (!isVLESS) {
        return toV2rayN()
    }

    // VLESS (ducksoft fmt)；参数顺序与 set 语义（同名先删后加、
    // 落到队尾）与旧版借 HttpUrl.Builder 导出一致。
    val params = mutableListOf<Pair<String, String>>()
    fun add(name: String, value: String) {
        params.add(name to value)
    }
    fun set(name: String, value: String) {
        params.removeAll { it.first == name }
        params.add(name to value)
    }

    // 存量大写 type/security 按归一值导出，免得分支对不上丢字段。
    // 存量 security=reality（库内规范形是 tls+pbk）同 tls 分支
    // 导出 sni/fp/pbk/sid，不再只写 security=reality 把 pbk 丢
    // 掉；reality 却无 pbk 时归一成 tls，免得导出一条再导入
    // 必被拒的链接。http 传输的降级判断走 isTLS（reality 计
    // TLS），不把 reality+http 降成 tcp+headerType。
    val exportType = type.trim().lowercase().removeSuffix("+tls")
    val exportSecurity = security.trim().lowercase().let {
        if (it == "reality" && realityPubKey.isBlank()) "tls" else it
    }
    add("type", exportType)
    add("encryption", "none")
    // encryption 字段存 flow；为空也写 flow=（旧版口径，照实保留）。
    if (encryption.trim().lowercase() != "auto") {
        add("flow", encryption.trim().lowercase())
    }

    when (exportType) {
        "tcp" -> {}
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
            } else if (exportType == "http" && !isTLS()) {
                set("type", "tcp")
                add("headerType", "http")
            }
        }

        "grpc" -> {
            if (path.isNotBlank()) set("serviceName", path)
        }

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
                    add("ech", echConfigToLink(echConfig))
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

    val out = StringBuilder("vless://")
    if (uuid.isNotBlank()) out.append(encodeUserinfo(uuid)).append('@')
    // 端口恒显式写（含 443）并带根路径斜杠，与旧版一致。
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

fun buildSingBoxOutboundStreamSettings(bean: StandardV2RayBean): V2RayTransportOptions? {
    when (bean.type.trim().lowercase().removeSuffix("+tls")) {
        "tcp" -> {
            return null
        }

        "ws" -> {
            return V2RayTransportOptions_WebsocketOptions().apply {
                type = "ws"
                headers = mutableMapOf()

                if (bean.host.isNotBlank()) {
                    headers?.put("Host", bean.host)
                }

                if (bean.path.contains("?ed=")) {
                    path = bean.path.substringBefore("?ed=")
                    max_early_data = bean.path.substringAfter("?ed=").toIntOrNull() ?: 2048
                    early_data_header_name = "Sec-WebSocket-Protocol"
                } else {
                    path = bean.path.takeIf { it.isNotBlank() } ?: "/"
                }

                if (bean.wsMaxEarlyData > 0) {
                    max_early_data = bean.wsMaxEarlyData
                }

                if (bean.earlyDataHeaderName.isNotBlank()) {
                    early_data_header_name = bean.earlyDataHeaderName
                }
            }
        }

        "http" -> {
            return V2RayTransportOptions_HTTPOptions().apply {
                type = "http"
                if (!bean.isTLS()) method = "GET" // v2ray tcp header
                if (bean.host.isNotBlank()) {
                    host = bean.host.split(",").toMutableList()
                }
                path = bean.path.takeIf { it.isNotBlank() } ?: "/"
            }
        }

        "quic" -> {
            return V2RayTransportOptions().apply {
                type = "quic"
            }
        }

        "grpc" -> {
            return V2RayTransportOptions_GRPCOptions().apply {
                type = "grpc"
                service_name = bean.path
            }
        }

        "httpupgrade" -> {
            return V2RayTransportOptions_HTTPUpgradeOptions().apply {
                type = "httpupgrade"
                host = bean.host
                path = bean.path
            }
        }

        "xhttp" -> {
            // H1: xhttp transport is only wired for VLESS
            // outbounds. A VMess/Trojan profile carrying type
            // "xhttp" (e.g. from an old import) must not get an
            // xhttp transport emitted — that breaks the whole
            // config at parse time. Emit no transport instead:
            // only this node fails, at connect time.
            if (!bean.isVLESS) return null
            val baseConfig = V2RayTransportOptions_XHTTPOptions().apply {
                type = "xhttp"
                mode = normalizeXhttpMode(bean.xhttpMode)
                host = bean.host.takeIf { it.isNotBlank() }
                path = bean.path.takeIf { it.isNotBlank() } ?: "/"
                no_grpc_header = com.google.gson.JsonPrimitive(true)
            }
            
            // Merge xhttpExtra JSON config if present
            if (bean.xhttpExtra.isNotBlank()) {
                try {
                    val gson = Gson()
                    // Convert base config to JSON
                    val baseJson = JSONObject(gson.toJson(baseConfig))
                    // Parse extra config
                    val extraJson = JSONObject(bean.xhttpExtra)
                    // Merge extra fields into base config
                    val allowedKeys = arrayOf(
                        "download",
                        "xmux",
                        "headers",
                        "x_padding_bytes",
                        "no_grpc_header",
                        "no_sse_header",
                        "sc_max_each_post_bytes",
                        "sc_min_posts_interval_ms",
                        "sc_max_buffered_posts",
                        "sc_stream_up_server_secs",
                        "x_padding_obfs_mode",
                        "x_padding_key",
                        "x_padding_header",
                        "x_padding_placement",
                        "x_padding_method",
                        "uplink_http_method",
                        "session_placement",
                        "session_key",
                        "seq_placement",
                        "seq_key",
                        "uplink_data_placement",
                        "uplink_data_key",
                        "uplink_chunk_size"
                    )
                    val RANGE_KEYS = setOf(
                        "x_padding_bytes",
                        "sc_max_each_post_bytes",
                        "sc_min_posts_interval_ms",
                        "sc_max_buffered_posts",
                        "sc_stream_up_server_secs"
                    )
                    // "encryption" was removed in sing-box 1.12+; drop it silently to avoid unknown field error
                    val BLOCKED_KEYS = setOf("encryption")
                    allowedKeys.forEach { key ->
                        if (key in BLOCKED_KEYS) return@forEach
                        if (!extraJson.has(key)) return@forEach
                        val raw = extraJson.get(key)
                        if (key in RANGE_KEYS) {
                            // If already a JSONObject with "from" key, use as-is
                            if (raw is org.json.JSONObject && raw.has("from")) {
                                baseJson.put(key, raw)
                            } else {
                                // Plain number: wrap to {"from": N, "to": N} for new kernel compatibility
                                val num = try { raw.toString().toDoubleOrNull()?.toInt() } catch (e: Exception) { null }
                                if (num != null) {
                                    baseJson.put(key, org.json.JSONObject().apply {
                                        put("from", num)
                                        put("to", num)
                                    })
                                } else {
                                    baseJson.put(key, raw)
                                }
                            }
                        } else {
                            baseJson.put(key, raw)
                        }
                    }
                    // Convert merged JSON back to object
                    return gson.fromJson(baseJson.toString(), V2RayTransportOptions_XHTTPOptions::class.java)
                } catch (e: Exception) {
                    // If parsing fails, return base config
                    e.printStackTrace()
                    return baseConfig
                }
            }
            return baseConfig
        }
    }

    return null
}

fun buildSingBoxOutboundTLS(bean: StandardV2RayBean): OutboundTLSOptions? {
    if (!bean.isTLS()) return null
    return OutboundTLSOptions().apply {
        enabled = true
        insecure = bean.allowInsecure || DataStore.globalAllowInsecure
        if (bean.sni.isNotBlank()) server_name = bean.sni
        if (bean.alpn.isNotBlank()) alpn = bean.alpn.listByLineOrComma().toMutableList()
        else if (bean.type.trim().lowercase() == "xhttp") {
            alpn = mutableListOf("h2", "http/1.1")
        }
        if (bean.certificates.isNotBlank()) certificate = bean.certificates
        // 377 pcs：非 Reality 才下发（Reality 靠公钥校验，pin 无义）。
        if (bean.realityPubKey.isBlank() &&
            bean.pinnedCertSha256.isNotBlank()
        ) {
            // 非法条目不静默丢（fail-open）：原样下发让核心
            // 点名拒绝，正常路径 validate 已先拦。
            certificate_sha256 = bean.pinnedCertSha256.split(',')
                .map { certificateSha256ToBase64(it.trim()) ?: it.trim() }
                .toMutableList()
        }
        var fp = bean.utlsFingerprint
        if (bean.realityPubKey.isNotBlank()) {
            reality = OutboundRealityOptions().apply {
                enabled = true
                public_key = bean.realityPubKey
                short_id = bean.realityShortId
            }
            if (fp.isNullOrBlank()) fp = "chrome"
        }
        if (fp.isNotBlank()) {
            utls = OutboundUTLSOptions().apply {
                enabled = true
                fingerprint = fp
            }
        }
        if (bean.enableECH) {
            // 第 6 批 ECH：REALITY 与 ECH 冲突，核心直接拒配置
            // （common/tls/utls_client.go："Reality is conflict
            // with ECH"）。节点开了 REALITY 时不发 ECH，REALITY
            // 优先；否则两个开关同时开会让服务起不来。
            if (bean.realityPubKey.isBlank()) {
                ech = OutboundECHOptions().apply {
                    enabled = true
                    if (bean.echConfig.isNotBlank()) {
                        config = (normalizeEchConfig(bean.echConfig)
                            ?: bean.echConfig).lines().toMutableList()
                    }
                }
            }
        }
    }
}

fun buildSingBoxOutboundStandardV2RayBean(bean: StandardV2RayBean): Outbound {
    when (bean) {
        is HttpBean -> {
            return Outbound_HTTPOptions().apply {
                type = "http"
                server = bean.serverAddress
                server_port = bean.serverPort
                username = bean.username
                password = bean.password
                tls = buildSingBoxOutboundTLS(bean)
            }
        }

        is VMessBean -> {
            if (bean.isVLESS) return Outbound_VLESSOptions().apply {
                type = "vless"
                server = bean.serverAddress
                server_port = bean.serverPort
                uuid = bean.uuid
                if (bean.encryption.isNotBlank() && bean.encryption != "auto") {
                    flow = bean.encryption
                }
                when (bean.packetEncoding) {
                    0 -> packet_encoding = ""
                    1 -> packet_encoding = "packetaddr"
                    2 -> packet_encoding = "xudp"
                }
                tls = buildSingBoxOutboundTLS(bean)
                transport = buildSingBoxOutboundStreamSettings(bean)
            }
            return Outbound_VMessOptions().apply {
                type = "vmess"
                server = bean.serverAddress
                server_port = bean.serverPort
                uuid = bean.uuid
                alter_id = bean.alterId
                security = bean.encryption.takeIf { it.isNotBlank() } ?: "auto"
                when (bean.packetEncoding) {
                    0 -> packet_encoding = ""
                    1 -> packet_encoding = "packetaddr"
                    2 -> packet_encoding = "xudp"
                }
                tls = buildSingBoxOutboundTLS(bean)
                transport = buildSingBoxOutboundStreamSettings(bean)
            }
        }

        is TrojanBean -> {
            return Outbound_TrojanOptions().apply {
                type = "trojan"
                server = bean.serverAddress
                server_port = bean.serverPort
                password = bean.password
                tls = buildSingBoxOutboundTLS(bean)
                transport = buildSingBoxOutboundStreamSettings(bean)
            }
        }

        else -> throw IllegalStateException("can't reach")
    }
}
