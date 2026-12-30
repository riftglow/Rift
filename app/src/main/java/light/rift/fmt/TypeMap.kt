package light.rift.fmt

import light.rift.database.ProxyEntity

object TypeMap : HashMap<String, Int>() {
    init {
        arrayOf(
            "socks" to ProxyEntity.TYPE_SOCKS,
            "http" to ProxyEntity.TYPE_HTTP,
            "ss" to ProxyEntity.TYPE_SS,
            "vmess" to ProxyEntity.TYPE_VMESS,
            "trojan" to ProxyEntity.TYPE_TROJAN,
            "hysteria" to ProxyEntity.TYPE_HYSTERIA,
            "ssh" to ProxyEntity.TYPE_SSH,
            "wg" to ProxyEntity.TYPE_WG,
            "tuic" to ProxyEntity.TYPE_TUIC,
            "anytls" to ProxyEntity.TYPE_ANYTLS,
            "snell" to ProxyEntity.TYPE_SNELL,
            "masque" to ProxyEntity.TYPE_MASQUE,
            "naive" to ProxyEntity.TYPE_NAIVE,
            "sudoku" to ProxyEntity.TYPE_SUDOKU,
            // 361 审核：此前缺 shadowtls，SN 链接拼成 sn://null
            // 导出报成功、导入必失败。chain 不补：成员 id 跨设备
            // 无意义，toUniversalLink 对链式明确报错、分组导出
            // 按 skipped 计数明示。
            "shadowtls" to ProxyEntity.TYPE_SHADOWTLS,
            "config" to ProxyEntity.TYPE_CONFIG
        ).forEach { (scheme, code) -> put(scheme, code) }
    }

    val reversed = HashMap<Int, String>()

    init {
        for ((scheme, code) in this) {
            reversed[code] = scheme
        }
    }

}
