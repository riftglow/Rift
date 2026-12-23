package light.rift.fmt.wireguard

import java.security.MessageDigest

/**
 * WARP 注册元数据与节点的身份绑定（263 审核 H-B2）：meta 里存
 * privateKey 的 SHA-256 哈希（key_hash），恢复保留/绑定/优选前
 * 核身份——备份恢复后同 id 换了别的节点时，旧 token 不能挂到
 * 新节点头上。纯函数（不碰 Android/org.json），单测覆盖。
 */
object WarpMetaIdentity {

    private fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /**
     * 身份哈希按归一后的密钥算：同一把钥匙的 url-safe/缺
     * padding/带空白写法是同一身份，不能因为编辑时换了
     * 写法就把 meta 判成别人的清掉。归一不了（不是 32
     * 字节 base64）退回 trim 原文哈希，与旧口径一致。
     */
    fun keyHash(privateKey: String): String =
        sha256Hex(normalizeWireGuardKey(privateKey) ?: privateKey.trim())

    private val KEY_HASH_REGEX = Regex(""""key_hash"\s*:\s*"([0-9a-fA-F]+)"""")
    private val LICENSE_BOUND_REGEX = Regex(""""license_bound"\s*:\s*true""")

    /** meta JSON 里的 key_hash；旧版 meta 没有此字段返回 null。 */
    fun storedKeyHash(metaJson: String?): String? =
        metaJson?.let { KEY_HASH_REGEX.find(it)?.groupValues?.get(1)?.lowercase() }

    fun licenseBound(metaJson: String?): Boolean =
        metaJson?.let { LICENSE_BOUND_REGEX.containsMatchIn(it) } == true

    private fun stringField(metaJson: String, field: String): String? =
        Regex(""""$field"\s*:\s*"([^"]*)"""")
            .find(metaJson)?.groupValues?.get(1)

    /**
     * meta 是否带可用的注册凭据（device_id + token 均非空，
     * 且整体是 {...} 形）：损坏/截断/缺字段的 meta 以前在
     * Warp.hasMeta 里因无 key_hash 走回填路、回填失败也
     * 判有 meta，优选/license 入口挂着却用不了。纯判定，
     * 调用方再用 JSONObject 解析兜语法损坏。
     */
    fun hasDeviceCredentials(metaJson: String?): Boolean {
        val text = metaJson?.trim() ?: return false
        if (!text.startsWith("{") || !text.endsWith("}")) return false
        return !stringField(text, "device_id").isNullOrBlank() &&
            !stringField(text, "token").isNullOrBlank()
    }

    /**
     * meta 是否属于这个 privateKey：有 key_hash 必须相等；
     * 没有 key_hash 的旧 meta 判不匹配（恢复保留时丢弃、正常
     * 使用路径由 Warp.hasMeta 回填后才算数，见 Warp.kt）。
     */
    fun matches(metaJson: String?, privateKey: String): Boolean {
        val stored = storedKeyHash(metaJson) ?: return false
        // 存量兼容双算：旧 meta 的哈希是 trim 原文口径，
        // 当前密钥是变体写法时旧哈希对的是变体原文、新
        // 哈希对的是归一形，任一命中都算同一身份。
        return stored == keyHash(privateKey) ||
            stored == sha256Hex(privateKey.trim())
    }
}
