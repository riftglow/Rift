package light.rift.core.utils

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 263 复核 M4：WireGuard pre_shared_key 导出脱敏（JSON 与
 * conf 两种形式）。339：Sudoku key/server_key 同脱敏。
 */
class SendLogRedactTest {

    @Test
    fun preSharedKeyRedactedJsonAndPlain() {
        val secret = "c2VjcmV0c2VjcmV0c2VjcmV0c2VjcmV0c2VjcmV0c2U="
        val json = SendLog.redactLog("""{"pre_shared_key":"$secret","mtu":1280}""")
        assertFalse(json.contains(secret))
        assertTrue(json.contains("\"pre_shared_key\":\"***\""))
        val plain = SendLog.redactLog("PresharedKey = $secret")
        assertFalse(plain.contains(secret))
    }

    @Test
    fun sudokuKeyAndServerKeyRedactedJsonAndPlain() {
        val key = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
        val serverKey = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
        // JSON 配置转储形：key 与 server_key 都掩盖。
        val json = SendLog.redactLog(
            """{"type":"sudoku","key":"$key",""" +
                """"server_key":"$serverKey","conns":2}"""
        )
        assertFalse(json.contains(key))
        assertFalse(json.contains(serverKey))
        assertTrue(json.contains("\"key\":\"***\""))
        assertTrue(json.contains("\"server_key\":\"***\""))
        // 平铺形：server-key/server_key/裸 key 都掩盖。
        for (line in listOf(
            "server-key: $serverKey",
            "server_key=$serverKey",
            "key: $key",
            "key=$key",
        )) {
            val redacted = SendLog.redactLog(line)
            assertFalse(line, redacted.contains(key))
            assertFalse(line, redacted.contains(serverKey))
            assertTrue(line, redacted.contains("***"))
        }
    }
}
