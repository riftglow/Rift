package light.rift.core.utils

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 263 复核 M4：WireGuard pre_shared_key 导出脱敏（JSON 与
 * conf 两种形式）。339：Sudoku key/server_key 同脱敏。
 * 审核 B H1：naive+https / naive+quic 两种导出链接形与
 * extra_headers（对象/字符串/平铺头）凭据掩盖。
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

    @Test
    fun naiveCompoundSchemeLinksRedacted() {
        // NaiveFmt 导出恒写复合 scheme，两种形都整条掩盖，
        // 只留协议名；裸 naive 形照常。
        for (scheme in listOf("naive+https", "naive+quic", "naive")) {
            val line = "import $scheme://fake-user:fake-pass" +
                "@naive.example.com:443?sni=naive.example.com#n1"
            val redacted = SendLog.redactLog(line)
            assertFalse(scheme, redacted.contains("fake-pass"))
            assertFalse(scheme, redacted.contains("naive.example.com"))
            assertTrue(scheme, redacted.contains("$scheme://***"))
        }
    }

    @Test
    fun extraHeadersObjectAndPlainHeadersRedacted() {
        // 配置转储 JSON 对象形：任意头名整体掩盖，相邻字段保留。
        val json = SendLog.redactLog(
            """{"type":"naive","extra_headers":{"Authorization":""" +
                """"Bearer fake-token","X-Api-Key":"fake-api-key",""" +
                """"Cookie":"session=fake-cookie","X-Custom":"fake-sign"},""" +
                """"quic":true}"""
        )
        for (secret in listOf(
            "fake-token", "fake-api-key", "fake-cookie", "fake-sign",
        )) {
            assertFalse(secret, json.contains(secret))
        }
        assertTrue(json.contains("\"extra_headers\":***"))
        assertTrue(json.contains("\"quic\":true"))
        // 值内含花括号/转义引号：按 JSON 字符串结构
        // 匹配整对象，不在第一个 } 截断漏后半截。
        val braced = SendLog.redactLog(
            """{"extra_headers":{"X-Sign":"a}b{fake-sign",""" +
                """"X-Api-Key":"fake-api-key",""" +
                """"X-Quote":"x\"}fake-quote"},"quic":true}"""
        )
        for (secret in listOf(
            "fake-sign", "fake-api-key", "fake-quote",
        )) {
            assertFalse(secret, braced.contains(secret))
        }
        assertTrue(braced.contains("\"extra_headers\":***"))
        assertTrue(braced.contains("\"quic\":true"))
        // 字符串形（extraHeaders 多行文本转储）整段掩盖。
        val text = SendLog.redactLog(
            """{"extraHeaders":"X-Api-Key: fake-api-key\n""" +
                """Cookie: session=fake-cookie"}"""
        )
        assertFalse(text.contains("fake-api-key"))
        assertFalse(text.contains("fake-cookie"))
        // 平铺头行：api-key / cookie 多对 / Bearer token 本体。
        for (line in listOf(
            "X-Api-Key: fake-api-key",
            "api_key=fake-api-key",
            "Cookie: session=fake-cookie; theme=fake-theme",
            "Authorization: Bearer fake-token",
            "\"X-Api-Key\":\"fake-api-key\"",
            "\"session_cookie\":\"fake-cookie\"",
        )) {
            val redacted = SendLog.redactLog(line)
            assertFalse(line, redacted.contains("fake-api-key"))
            assertFalse(line, redacted.contains("fake-cookie"))
            assertFalse(line, redacted.contains("fake-theme"))
            assertFalse(line, redacted.contains("fake-token"))
            assertTrue(line, redacted.contains("***"))
        }
    }

    @Test
    fun masqueHeadersObjectRedacted() {
        // MASQUE 字段名就叫 headers：自定义头名（不带
        // 任何凭据词干）也整体掩盖，相邻字段保留；
        // 数组值形（Listable）与字符串形同掩。
        val json = SendLog.redactLog(
            """{"type":"masque-client","headers":{"X-Custom-Sign":""" +
                """"fake-sign","cf-connect-proto":"cf-connect-ip"},""" +
                """"mtu":1280}"""
        )
        assertFalse(json.contains("fake-sign"))
        assertFalse(json.contains("cf-connect-proto"))
        assertTrue(json.contains("\"headers\":***"))
        assertTrue(json.contains("\"mtu\":1280"))
        val arrayValued = SendLog.redactLog(
            """{"headers":{"X-Custom":["fake-one","fake-two"]},""" +
                """"version":3}"""
        )
        assertFalse(arrayValued.contains("fake-one"))
        assertFalse(arrayValued.contains("fake-two"))
        assertTrue(arrayValued.contains("\"headers\":***"))
        assertTrue(arrayValued.contains("\"version\":3"))
        val text = SendLog.redactLog(
            """{"headers":"X-Custom-Sign: fake-sign"}"""
        )
        assertFalse(text.contains("fake-sign"))
    }

    @Test
    fun masqueClientCertificateAndKeyRedacted() {
        // 368 Issue #1：MASQUE 证书/私钥进配置转储日志时
        // JSON 形掩盖（PEM 的 \\n 转义形同理，值内无裸引号）。
        val cert = "-----BEGIN CERTIFICATE-----\\nFAKECERT"
        val key = "-----BEGIN PRIVATE KEY-----\\nFAKEKEY"
        val json = SendLog.redactLog(
            "{\"client_certificate\":\"$cert\"," +
                "\"client_key\":\"$key\",\"mtu\":1280}"
        )
        assertFalse(json.contains("FAKECERT"))
        assertFalse(json.contains("FAKEKEY"))
        assertTrue(json.contains("\"client_certificate\":\"***\""))
        assertTrue(json.contains("\"client_key\":\"***\""))
        // Listable 数组形：逐行 PEM 整体掩盖，不漏行。
        val array = SendLog.redactLog(
            """{"client_certificate":["-----BEGIN CERTIFICATE-----",""" +
                """"FAKECERT","-----END CERTIFICATE-----"],""" +
                """"client_key":["-----BEGIN PRIVATE KEY-----",""" +
                """"FAKEKEY","-----END PRIVATE KEY-----"],""" +
                """"mtu":1280}"""
        )
        assertFalse(array.contains("FAKECERT"))
        assertFalse(array.contains("FAKEKEY"))
        assertTrue(array.contains("\"client_certificate\":***"))
        assertTrue(array.contains("\"client_key\":***"))
        assertTrue(array.contains("\"mtu\":1280"))
    }
}
