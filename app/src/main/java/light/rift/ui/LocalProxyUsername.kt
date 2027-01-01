package light.rift.ui

/**
 * 本地代理用户名校验（373）：mixed 入站 users 的用户名此前
 * 固定 "rift"，现开放设置里改。SOCKS5/HTTP 认证里用户名
 * 不能含空白与冒号（冒号是 HTTP Basic 的分隔符），控制
 * 字符同拒；trim 后非空、≤64 字符。合法返回 trim 后的
 * 值（存这个），非法返回 null 由调用方明示并拒绝保存。
 */
internal object LocalProxyUsername {

    const val MAX_LENGTH = 64
    const val DEFAULT = "rift"

    fun normalize(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty() || value.length > MAX_LENGTH) return null
        if (value.any { it.isWhitespace() || it == ':' || it.isISOControl() }) {
            return null
        }
        return value
    }

    /**
     * 存值自愈：备份恢复等非设置页路径能带进非法用户名
     * （空/冒号/空白/超长），normalize 判非法回退默认
     * [DEFAULT]，合法则用 trim 后的值。由
     * SecurityHardening.ensureInitialized 在建配置前调用，
     * 与密码自愈同处。
     */
    fun healed(raw: String?): String = normalize(raw) ?: DEFAULT
}
