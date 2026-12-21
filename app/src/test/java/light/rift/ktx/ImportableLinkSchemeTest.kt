package light.rift.ktx

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ImportableLinkSchemeTest {

    @Test
    fun `deep link schemes stay importable`() {
        // 订阅深链与协议节点链接（manifest VIEW filter 同集），
        // 白名单不能把正常导入打坏。
        for (scheme in listOf(
            "clash", "sn", "ss", "ssr", "socks", "socks4", "socks4a",
            "socksa", "socks5", "vmess", "vless", "trojan",
            "hysteria2", "hy2", "tuic", "anytls", "snell", "masque",
        )) {
            assertTrue(scheme, isImportableLinkScheme(scheme))
        }
        assertTrue(isImportableLinkScheme("CLASH"))
    }

    @Test
    fun `internal intent data is not parsed as node link`() {
        // 2026-12-21 小部件点主体报错：rift://widget/<id>/open
        // 被 onNewIntent 当节点链接解析。内部 scheme 一律挡下。
        assertFalse(isImportableLinkScheme("rift"))
        assertFalse(isImportableLinkScheme("content"))
        assertFalse(isImportableLinkScheme("file"))
        assertFalse(isImportableLinkScheme("http"))
        assertFalse(isImportableLinkScheme("https"))
        assertFalse(isImportableLinkScheme(null))
        assertFalse(isImportableLinkScheme(""))
    }
}
