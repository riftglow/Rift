package light.rift.fmt

/**
 * 源码 JSON 粘贴校验（287）：用户常整段粘贴局部覆盖片段，
 * 粘贴后先判三件事——是不是大段插入、带不带中文全角符号、
 * 整份文本还是不是合法 JSON 对象。只判不改：格式化与提示
 * 由页面做，粘贴内容本身永不被吞或改写（不合法也留着待修，
 * 保存时还有 JSON 解析 + 核心校验两道拦截）。
 */
object JsonPasteCheck {

    enum class Verdict {
        /** 小段输入（打字），不触发校验。 */
        NOT_PASTE,

        /** 大段插入且整份是合法 JSON 对象，可自动格式化。 */
        VALID,

        /** 大段插入但整份不是合法 JSON 对象，提示待修。 */
        INVALID,

        /** 带中文全角引号/标点，几乎必然是输入法带进来的。 */
        FULL_WIDTH,
    }

    /** 全角符号：引号、逗号、冒号、括号。JSON 里一律非法。 */
    private val fullWidth = charArrayOf(
        '“', '”', '‘', '’', '，', '：', '｛', '｝', '［', '］',
    )

    /**
     * [inserted] 本次插入文本，[fullText] 插入后的整份文本。
     * 大段 = 长度 ≥20 或含换行（打字一次一个字符、回车一个
     * 换行但长度 1，不误判；粘贴片段通常两者都占）。
     */
    fun check(inserted: String, fullText: String): Verdict {
        if (inserted.length <= 1 ||
            (inserted.length < 20 && '\n' !in inserted)
        ) return Verdict.NOT_PASTE
        if (hasFullWidthOutsideString(inserted)) return Verdict.FULL_WIDTH
        return if (isJsonObject(fullText)) Verdict.VALID else Verdict.INVALID
    }

    /** 全角符号只查字符串外：字符串值里的中文标点是合法内容。 */
    private fun hasFullWidthOutsideString(text: String): Boolean {
        var inString = false
        var escaped = false
        for (ch in text) {
            if (inString) {
                when {
                    escaped -> escaped = false
                    ch == '\\' -> escaped = true
                    ch == '"' -> inString = false
                }
                continue
            }
            if (ch == '"') inString = true
            else if (ch in fullWidth) return true
        }
        return false
    }

    /**
     * JSONObject 英文报错里的 character N（0 起）译成给用户
     * 看的 1 起字符位置（288 中文报错定位）；无位置返回 null。
     */
    fun errorPosition(message: String?): Int? =
        Regex("character (\\d+)").find(message.orEmpty())
            ?.groupValues?.get(1)?.toIntOrNull()?.plus(1)

    /**
     * 轻量 JSON 对象合法性判定（括号配平 + 字符串闭合 +
     * 顶层是对象），不引 org.json（单测 JVM 里是 stub）。
     * 只作粘贴后的即时提示，保存时的正式判定仍走
     * JSONObject 解析 + 核心校验，这里判错一档不放行坏配置。
     */
    fun isJsonObject(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return true
        if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return false
        val stack = ArrayDeque<Char>()
        var inString = false
        var escaped = false
        for (ch in trimmed) {
            if (inString) {
                when {
                    escaped -> escaped = false
                    ch == '\\' -> escaped = true
                    ch == '"' -> inString = false
                }
                continue
            }
            when (ch) {
                '"' -> inString = true
                '{', '[' -> stack.addLast(ch)
                '}', ']' -> {
                    val open = stack.removeLastOrNull() ?: return false
                    if ((ch == '}') != (open == '{')) return false
                }
            }
        }
        return !inString && stack.isEmpty()
    }
}
