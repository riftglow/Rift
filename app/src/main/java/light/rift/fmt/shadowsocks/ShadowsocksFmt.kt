package light.rift.fmt.shadowsocks

import light.rift.core.SingBoxOptions
import light.rift.core.utils.Util
import light.rift.fmt.ProxyLink
import light.rift.fmt.encodeQueryValue
import light.rift.fmt.hostForLink
import light.rift.fmt.requireLinkPort
import light.rift.ktx.decodeBase64UrlSafe
import light.rift.ktx.getIntNya
import light.rift.ktx.getStr
import light.rift.ktx.unUrlSafe
import light.rift.ktx.urlSafe
import org.json.JSONObject

/**
 * Shadowsocks 分享链接的解析与导出（Rift 自有实现，去 NekoBox 化阶段 2）。
 *
 * 在野有三种链接形，靠结构区分：
 * 1. SIP002：ss://base64(方法:密码)@host:port[?plugin=...]#名称，
 *    方法:密码也可能明文写（旧式），两种都认；
 * 2. justmysocks 形：整段 base64 后用户名位为空，解开再按 SIP002 读；
 * 3. v2rayN 形：ss://base64(方法:密码@host:port)#名称，整段编码、无插件位。
 * 端口缺省按 443（与旧版借道 https 解析的口径一致）。
 */
fun ShadowsocksBean.fixPluginName() {
    if (plugin.startsWith("simple-obfs")) {
        plugin = "obfs-local" + plugin.removePrefix("simple-obfs")
    }
}

fun parseShadowsocks(url: String): ShadowsocksBean {
    val beforeFragment = url.substringBefore("#")
    return if ("@" in beforeFragment) {
        parseSip002(url)
    } else {
        parseV2rayN(url)
    }
}

private fun parseSip002(url: String): ShadowsocksBean {
    var parsed = ProxyLink.parse(url, defaultPort = 443)
        ?: error("invalid ss-android link $url")

    if (parsed.username.isBlank()) {
        // justmysocks 形：ss:// 后整段是 base64 的「方法:密码@host:port」，
        // 外层只剩一个空用户名位。解开重组再读，名称沿用外层 fragment。
        val inner = url.substringAfter("ss://").substringBefore("#")
            .decodeBase64UrlSafe()
        val reparsed = ProxyLink.parse("ss://$inner", defaultPort = 443)
            ?: error("invalid jms link $url")
        parsed = reparsed.withFragment(parsed.fragment)
    }

    val (method, password) = if (parsed.password.isNotBlank()) {
        // 明文形：用户名位是方法、密码位是密码。
        parsed.username to parsed.password
    } else {
        // SIP002 形：用户名位是 base64 的「方法:密码」。
        val decoded = parsed.username.decodeBase64UrlSafe()
        val colon = decoded.indexOf(':')
        if (colon < 0) error("invalid ss link $url")
        decoded.substring(0, colon) to decoded.substring(colon + 1)
    }

    return ShadowsocksBean().apply {
        serverAddress = parsed.host
        serverPort = parsed.port
        this.method = method.trim().lowercase()
        this.password = password
        plugin = parsed.queryParameter("plugin") ?: ""
        name = parsed.fragment ?: ""
        fixPluginName()
    }
}

private fun parseV2rayN(url: String): ShadowsocksBean {
    val encoded = url.substringAfter("ss://").substringBefore("#")
    val decoded = encoded.decodeBase64UrlSafe()
    val parsed = ProxyLink.parse("ss://$decoded", defaultPort = 443)
        ?: error("invalid v2rayN link $url")

    return ShadowsocksBean().apply {
        serverAddress = parsed.host
        serverPort = parsed.port
        method = parsed.username.trim().lowercase()
        password = parsed.password
        plugin = ""
        // 无 "#" 时名称留空，不能把整条链接当节点名。
        val remarks = url.substringAfter("#", "").unUrlSafe()
        if (remarks.isNotBlank()) name = remarks
    }
}

/**
 * ShadowTLS 层导出回 plugin 串前的截断形检查：host/
 * password 含 ';' 会被对方解析当分隔符截断，password
 * 首尾空格会被对方 trim 掉，静默改凭据——导出时点名
 * 拒绝。保存期不拦（合法凭据、核心能连，validateBean
 * 只拦 host 含 ';'），Clash 导入拼接同口径拒绝
 * （RawUpdater）。返回拒绝原因，null 表示可导出。
 */
fun ShadowsocksBean.shadowTlsPluginExportError(): String? {
    if (!shadowTlsActive) return null
    if (';' in shadowTlsHost) {
        return "shadowtls host must not contain ';' to export"
    }
    if (';' in shadowTlsPassword) {
        return "shadowtls password must not contain ';' to export"
    }
    if (shadowTlsPassword.isNotEmpty() &&
        shadowTlsPassword != shadowTlsPassword.trim()
    ) {
        return "shadowtls password must not have " +
            "leading/trailing spaces to export"
    }
    return null
}

fun ShadowsocksBean.toUri(): String {
    // 截断形密码拒绝导出（见 shadowTlsPluginExportError）：
    // 抛 IllegalArgumentException，分享/二维码调用方已
    // 按非法链接给提示，不产出会被截断的坏链接。
    shadowTlsPluginExportError()?.let {
        throw IllegalArgumentException(it)
    }
    val out = StringBuilder("ss://")
    out.append(Util.b64EncodeUrlSafe("${method.trim().lowercase()}:$password"))
        .append('@')
    out.append(hostForLink(serverAddress)).append(':')
        .append(requireLinkPort(serverPort))
    // ShadowTLS 合成层导出回 shadow-tls plugin 串（327）：
    // 对方客户端/重新导入都能还原单节点。plugin 字段同时
    // 有其它插件时链接形只能带一个，ShadowTLS 优先（丢了
    // 整层连不上，obfs 类丢了只是少伪装）。
    val exportPlugin = if (shadowTlsActive) {
        buildString {
            append("shadow-tls;host=").append(shadowTlsHost)
            if (shadowTlsPassword.isNotBlank()) {
                append(";password=").append(shadowTlsPassword)
            }
            append(";version=").append(shadowTlsVersion)
            if (shadowTlsFingerprint.isNotBlank()) {
                append(";fingerprint=").append(shadowTlsFingerprint)
            }
        }
    } else {
        plugin
    }
    if (exportPlugin.isNotBlank()) {
        out.append("?plugin=").append(encodeQueryValue(exportPlugin))
    }
    if (name.isNotBlank()) out.append('#').append(name.urlSafe())
    return out.toString()
}

/** sing-box / shadowsocks-android 的 JSON 配置形（非链接）。 */
fun JSONObject.parseShadowsocks(): ShadowsocksBean {
    val bean = ShadowsocksBean()
    bean.serverAddress = getStr("server") ?: ""
    bean.serverPort = getIntNya("server_port") ?: 0
    bean.password = getStr("password") ?: ""
    bean.method = (getStr("method") ?: "").trim().lowercase()
    bean.name = optString("remarks", "")

    val pluginId = getStr("plugin")
    if (!pluginId.isNullOrBlank()) {
        bean.plugin = pluginId + ";" + optString("plugin_opts", "")
    }
    return bean
}

fun buildSingBoxOutboundShadowsocksBean(
    bean: ShadowsocksBean,
): SingBoxOptions.Outbound_ShadowsocksOptions {
    return SingBoxOptions.Outbound_ShadowsocksOptions().apply {
        type = "shadowsocks"
        server = bean.serverAddress
        server_port = bean.serverPort
        password = bean.password
        method = bean.method
        if (bean.plugin.isNotBlank()) {
            val pluginName = bean.plugin.substringBefore(";")
            if (pluginName != "none") {
                plugin = pluginName
                plugin_opts = bean.plugin.substringAfter(";")
            }
        }
    }
}
