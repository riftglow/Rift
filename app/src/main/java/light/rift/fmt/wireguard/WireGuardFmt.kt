package light.rift.fmt.wireguard

import light.rift.core.SingBoxOptions

// WARP 批：WireGuard 以 endpoint 形态复活——核心里 WireGuard 是
// endpoint（"wireguard"），配置走顶层 endpoints 数组（同 MASQUE
// 口径）；outbound 侧仍是报错 stub，JSON 导入的 wireguard outbound
// 仍被 validateBean 拦下。buildChain 里 WG 节点不进 outbounds，
// 进 endpoints；tag 由 buildChain 经 _hack_config_map 注入。
fun buildWireGuardEndpoint(bean: WireGuardBean): SingBoxOptions.Endpoint_WireGuardOptions {
    return SingBoxOptions.Endpoint_WireGuardOptions().apply {
        type = "wireguard"
        address = splitWireGuardLocalAddresses(bean.localAddress).toMutableList()
        private_key = bean.privateKey.trim()
        mtu = if (bean.mtu > 0) bean.mtu else 1280
        peers = mutableListOf(
            SingBoxOptions.Endpoint_WireGuardPeer().apply {
                address = bean.serverAddress.trim().removeSurrounding("[", "]")
                port = bean.serverPort
                public_key = bean.peerPublicKey.trim()
                if (bean.peerPreSharedKey.isNotBlank()) {
                    pre_shared_key = bean.peerPreSharedKey.trim()
                }
                allowed_ips = mutableListOf("0.0.0.0/0", "::/0")
                parseWireGuardReserved(bean.reserved)?.let {
                    reserved = it.toMutableList()
                }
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
