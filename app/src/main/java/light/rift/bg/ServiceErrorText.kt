package light.rift.bg

/**
 * 235：核心拒绝/启动失败明示文案。以前失败只弹一条 Snackbar，
 * 划走就只剩「未连接」，用户不知道核心为什么拒绝（LxBox 模式：
 * 主屏写明核心回复）。文案 = 友好句 + 核心原文（截断、脱敏），
 * 持久化到 DataStore，状态卡常驻显示到下次连接尝试。
 */
object ServiceErrorText {

    const val MAX_LENGTH = 220

    /**
     * 脱敏：核心错误可能带节点服务器 IP、订阅链接（token 在
     * query/path）。状态卡常驻显示、用户会截图求助，源头剥掉：
     * URL 只留 scheme://host，IPv4 换 •••（端口保留，判读够用）。
     */
    fun scrub(text: String): String {
        // 任意 scheme://（含 ss://vless:// 分享链接）只留
        // scheme://host，userinfo（user:pass@）一并剥掉。
        val noUrl = text.replace(Regex("""[a-zA-Z][a-zA-Z0-9+.-]*://[^\s"'）)]+""")) { match ->
            val url = match.value
            val authority = url.substringAfter("://")
                .substringBefore("/").substringBefore("?").substringBefore("#")
            val host = authority.substringAfterLast("@")
            val scheme = url.substringBefore("://")
            if (host.isBlank()) "<redacted>" else "$scheme://$host"
        }
        val noUuid = noUrl.replace(
            Regex(
                """\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-""" +
                    """[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\b"""
            ), "•••"
        )
        // IPv6 字面量（带或不带 [] 与端口）：含 :: 的整串掩掉。
        val noIpv6 = noUuid.replace(
            Regex("""\[?[0-9a-fA-F]{0,4}(?::[0-9a-fA-F]{0,4}){2,7}\]?""")
        ) { match ->
            if (match.value.contains("::") ||
                match.value.count { it == ':' } >= 4
            ) "•••" else match.value
        }
        return noIpv6.replace(
            Regex("""\b\d{1,3}(?:\.\d{1,3}){3}\b"""), "•••"
        )
    }

    fun truncate(text: String): String {
        val oneLine = text.replace(Regex("\\s+"), " ").trim()
        return if (oneLine.length <= MAX_LENGTH) oneLine
        else oneLine.take(MAX_LENGTH - 1) + "…"
    }

    /**
     * 失败文案：友好句与核心原文不同时两者都留——友好句帮用户
     * 理解，原文是核心的真实回复（截断可读）；相同时只留一句。
     */
    fun format(failedPrefix: String, friendly: String, raw: String): String {
        val cleanRaw = truncate(scrub(raw))
        val cleanFriendly = truncate(scrub(friendly))
        return when {
            cleanRaw.isBlank() -> "$failedPrefix$cleanFriendly"
            cleanFriendly.isBlank() || cleanFriendly == cleanRaw ->
                "$failedPrefix$cleanRaw"
            else -> truncate("$failedPrefix$cleanFriendly（$cleanRaw）")
        }
    }

    /** 已拼好的整句（stopRunner 的 msg）落盘前统一脱敏截断。 */
    fun forDisplay(message: String): String = truncate(scrub(message))
}
