package android.util

/**
 * JVM 单测影子：android.jar 里的 Base64 是 stub，
 * 一调就抛 "Stub!"，SN Link（toUniversalLink /
 * parseUniversal 经 Util.b64EncodeUrlSafe/b64Decode）
 * 路径在单测里测不了。测试源集放同名实现遮住
 * stub，语义对齐 Android 标志位（数值同官方）：
 * URL_SAFE 换字母表、NO_PADDING 去填充、NO_WRAP
 * 不折行（缺省 76 列折行，CRLF 用 \r\n）。
 * 只进测试源集，不进 APK；生产仍用系统 Base64
 * （minSdk 21 无 java.util.Base64，不能换）。
 */
object Base64 {
    const val DEFAULT = 0
    const val NO_PADDING = 1
    const val NO_WRAP = 2
    const val CRLF = 4
    const val URL_SAFE = 8
    const val NO_CLOSE = 16

    @JvmStatic
    fun encode(input: ByteArray, flags: Int): ByteArray {
        var encoder = if (flags and URL_SAFE != 0) {
            java.util.Base64.getUrlEncoder()
        } else {
            java.util.Base64.getEncoder()
        }
        if (flags and NO_PADDING != 0) {
            encoder = encoder.withoutPadding()
        }
        val encoded = encoder.encodeToString(input)
        if (flags and NO_WRAP != 0 || encoded.length <= 76) {
            return encoded.toByteArray(Charsets.US_ASCII)
        }
        val separator = if (flags and CRLF != 0) "\r\n" else "\n"
        return encoded.chunked(76)
            .joinToString(separator, postfix = separator)
            .toByteArray(Charsets.US_ASCII)
    }

    @JvmStatic
    fun encodeToString(input: ByteArray, flags: Int): String =
        String(encode(input, flags), Charsets.US_ASCII)

    @JvmStatic
    fun decode(input: String, flags: Int): ByteArray {
        // 同 Android 宽容口径：忽略空白、两种字母表
        // 都认、缺填充自动补；坏输入抛
        // IllegalArgumentException（Util.b64Decode
        // 靠它逐 flag 重试）。
        var text = input.filterNot { it.isWhitespace() }
            .replace('-', '+').replace('_', '/')
        val remainder = text.length % 4
        if (remainder != 0) {
            text += "=".repeat(4 - remainder)
        }
        return java.util.Base64.getDecoder().decode(text)
    }

    @JvmStatic
    fun decode(input: ByteArray, flags: Int): ByteArray =
        decode(String(input, Charsets.US_ASCII), flags)
}
