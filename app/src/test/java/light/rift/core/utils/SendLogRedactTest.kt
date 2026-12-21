package light.rift.core.utils

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 263 复核 M4：WireGuard pre_shared_key 导出脱敏（JSON 与 conf 两种形式）。 */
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
}
