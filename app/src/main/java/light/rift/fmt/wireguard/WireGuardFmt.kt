package light.rift.fmt.wireguard

import light.rift.core.SingBoxOptions

// WARP 批：WireGuard 以 endpoint 形态复活——核心里 WireGuard 是
// endpoint（"wireguard"），配置走顶层 endpoints 数组（同 MASQUE
// 口径）；outbound 侧仍是报错 stub，JSON 导入的 wireguard
// outbound/endpoints 由 RawUpdater 转成 WireGuardBean 再走
// 这里。buildChain 里 WG 节点不进 outbounds，
// 进 endpoints；tag 由 buildChain 经 _hack_config_map 注入。
fun buildWireGuardEndpoint(bean: WireGuardBean): SingBoxOptions.Endpoint_WireGuardOptions {
    return SingBoxOptions.Endpoint_WireGuardOptions().apply {
        type = "wireguard"
        address = splitWireGuardLocalAddresses(bean.localAddress).toMutableList()
        // 密钥归一标准 base64 再发核心（url-safe/缺 padding 的
        // 存量写法核心不认）；归一不了原样发、核心报错明示。
        private_key = normalizeWireGuardKey(bean.privateKey)
            ?: bean.privateKey.trim()
        mtu = if (bean.mtu > 0) bean.mtu else 1280
        peers = mutableListOf(
            SingBoxOptions.Endpoint_WireGuardPeer().apply {
                address = bean.serverAddress.trim().removeSurrounding("[", "]")
                port = bean.serverPort
                public_key = normalizeWireGuardKey(bean.peerPublicKey)
                    ?: bean.peerPublicKey.trim()
                if (bean.peerPreSharedKey.isNotBlank()) {
                    pre_shared_key = normalizeWireGuardKey(bean.peerPreSharedKey)
                        ?: bean.peerPreSharedKey.trim()
                }
                // allowed_ips 不发：beta.5 起废弃（1.17 移除），单 peer
                // 不写即默认全隧道 0.0.0.0/0+::/0，与旧写法等价；
                // 发了反而走 legacy 路由并报废弃警告。
                parseWireGuardReserved(bean.reserved)?.let {
                    reserved = it.toMutableList()
                }
                persistent_keepalive_interval = WIREGUARD_KEEPALIVE_SECONDS
            }
        )
    }
}

/**
 * 本地地址拆分：按行/逗号拆，trim、去空、去 []；无 / 前缀的
 * v4 补 /32、v6 补 /128（核心 address 要 CIDR 形）。纯函数，
 * 单测覆盖。
 */
fun splitWireGuardLocalAddresses(raw: String): List<String> =
    raw.split('\n', ',', ';')
        .map { it.trim().removeSurrounding("[", "]") }
        .filter { it.isNotEmpty() }
        .map { addr ->
            when {
                '/' in addr -> addr
                ':' in addr -> "$addr/128"
                else -> "$addr/32"
            }
        }

/**
 * reserved 解析：两种写法——"a,b,c" 三个 0–255 整数，或 base64
 * 三字节（WARP client_id 即此形）。非法/空返回 null（不发该
 * 字段，核心按无 reserved 处理），不抛错。纯函数，单测覆盖。
 */
fun parseWireGuardReserved(raw: String): List<Int>? {
    val text = raw.trim()
    if (text.isEmpty()) return null
    if (',' in text) {
        val parts = text.split(',').map { it.trim() }
        if (parts.size != 3) return null
        val values = parts.map { it.toIntOrNull() ?: return null }
        if (values.any { it !in 0..255 }) return null
        return values
    }
    val bytes = base64DecodeOrNull(text) ?: return null
    if (bytes.size != 3) return null
    return bytes.map { it.toInt() and 0xFF }
}

/**
 * 纯 Kotlin base64 解码（标准字母表，容忍 url-safe 的 -_ 与缺
 * padding）：android.util.Base64 在 JVM 单测里是 stub 用不了，
 * validateBean 的密钥校验与 reserved 解析都要能在单测里跑。
 * 非法字符/长度返回 null。
 */
fun base64DecodeOrNull(text: String): ByteArray? {
    val clean = text.trim().replace("-", "+").replace("_", "/")
        .trimEnd('=')
    if (clean.isEmpty() || clean.length % 4 == 1) return null
    val alphabet =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    val out = ArrayList<Byte>(clean.length * 3 / 4 + 3)
    var buffer = 0
    var bits = 0
    for (c in clean) {
        val value = alphabet.indexOf(c)
        if (value < 0) return null
        buffer = (buffer shl 6) or value
        bits += 6
        if (bits >= 8) {
            bits -= 8
            out.add((buffer shr bits).toByte())
        }
    }
    return ByteArray(out.size) { out[it] }
}

/** WG peer persistent keepalive（秒）：移动网 NAT 保活，wgcf 默认档。 */
const val WIREGUARD_KEEPALIVE_SECONDS = 25

/**
 * 密钥归一为标准 base64（带 padding）：导入的 url-safe/缺
 * padding 写法核心不认，validateBean 通过后统一归一再落库。
 * 不是 32 字节返回 null。纯函数，单测覆盖。
 */
fun normalizeWireGuardKey(raw: String): String? {
    val bytes = base64DecodeOrNull(raw.trim()) ?: return null
    if (bytes.size != 32) return null
    val alphabet =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    val out = StringBuilder(44)
    var i = 0
    while (i < bytes.size) {
        val b0 = bytes[i].toInt() and 0xFF
        val b1 = if (i + 1 < bytes.size) bytes[i + 1].toInt() and 0xFF else 0
        val b2 = if (i + 2 < bytes.size) bytes[i + 2].toInt() and 0xFF else 0
        out.append(alphabet[b0 shr 2])
        out.append(alphabet[((b0 and 3) shl 4) or (b1 shr 4)])
        out.append(if (i + 1 < bytes.size) alphabet[((b1 and 15) shl 2) or (b2 shr 6)] else '=')
        out.append(if (i + 2 < bytes.size) alphabet[b2 and 63] else '=')
        i += 3
    }
    return out.toString()
}

/**
 * 本地地址逐条验 CIDR/IP：拆分后每条须是合法 IPv4/IPv6，可带
 * /前缀（v4 0–32、v6 0–128）。纯函数，单测覆盖。
 */
fun wireGuardLocalAddressesValid(raw: String): Boolean {
    val parts = raw.split('\n', ',', ';')
        .map { it.trim().removeSurrounding("[", "]") }
        .filter { it.isNotEmpty() }
    if (parts.isEmpty()) return false
    return parts.all { part ->
        val addr = part.substringBefore('/')
        val prefix = part.substringAfter('/', "")
        val isV6 = ':' in addr
        val prefixOk = if ('/' in part) {
            val n = prefix.toIntOrNull() ?: return@all false
            n in 0..(if (isV6) 128 else 32)
        } else {
            true
        }
        prefixOk && (if (isV6) isValidIpv6(addr) else isValidIpv4(addr))
    }
}

private fun isValidIpv4(addr: String): Boolean {
    val octets = addr.split('.')
    if (octets.size != 4) return false
    return octets.all { octet ->
        octet.isNotEmpty() && octet.all { it.isDigit() } &&
            (octet.length == 1 || octet[0] != '0') &&
            octet.toIntOrNull()?.let { it in 0..255 } == true
    }
}

private fun isValidIpv6(addr: String): Boolean {
    if (addr.isEmpty() || addr.count { it == ':' } < 2) return false
    // 内嵌 v4 尾段（如 ::ffff:1.2.3.4）先验 v4 部分。
    var rest = addr
    if ('.' in addr) {
        val v4 = addr.substringAfterLast(':')
        if (!isValidIpv4(v4)) return false
        rest = addr.dropLast(v4.length) + "0"
    }
    val halves = rest.split("::")
    if (halves.size > 2) return false
    fun groups(part: String): List<String> =
        if (part.isEmpty()) emptyList() else part.split(':')
    val all = halves.flatMap { groups(it) }
    if (halves.size == 1 && all.size != 8) return false
    if (halves.size == 2 && all.size > 7) return false
    return all.all { group ->
        group.length in 1..4 && group.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
    }
}
