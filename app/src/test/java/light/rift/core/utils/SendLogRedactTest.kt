package light.rift.core.utils

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 263 复核 M4：WireGuard pre_shared_key 导出脱敏（JSON 与
 * conf 两种形式）。339：Sudoku key/server_key 同脱敏。
 * 审核 B H1：naive+https / naive+quic 两种导出链接形与
 * extra_headers（对象/字符串/平铺头）凭据掩盖。
 * 373 审核：全协议扫出站/端点字段补漏——Snell
 * psk/userkey、REALITY/WG public_key 与 short_id、
 * pin/host_key 数组形、username/user、reserved、obfs
 * 整词、snell:// 链接与 http userinfo。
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

    @Test
    fun snellPskUserkeyRedactedJsonPlainAndLink() {
        // 373 致命项：Snell psk/userkey 原不在词干表，
        // NodeJsonView 遮盖后仍明文。JSON/平铺/链接三形。
        val json = SendLog.redactLog(
            """{"type":"snell","server":"snell.example.com",""" +
                """"psk":"fake-psk","userkey":"fake-userkey","version":4}"""
        )
        assertFalse(json.contains("fake-psk"))
        assertFalse(json.contains("fake-userkey"))
        assertTrue(json.contains("\"psk\":\"***\""))
        assertTrue(json.contains("\"userkey\":\"***\""))
        assertTrue(json.contains("snell.example.com"))
        for (line in listOf(
            "psk: fake-psk",
            "psk=fake-psk",
            "userkey: fake-userkey",
            "userkey=fake-userkey",
        )) {
            val redacted = SendLog.redactLog(line)
            assertFalse(line, redacted.contains("fake-psk"))
            assertFalse(line, redacted.contains("fake-userkey"))
            assertTrue(line, redacted.contains("***"))
        }
        val link = SendLog.redactLog(
            "import snell://fake-psk@snell.example.com:443" +
                "?version=6&userkey=fake-userkey#n1"
        )
        assertFalse(link.contains("fake-psk"))
        assertFalse(link.contains("fake-userkey"))
        assertFalse(link.contains("snell.example.com"))
        assertTrue(link.contains("snell://***"))
    }

    @Test
    fun realityAndWireGuardPublicKeyShortIdRedacted() {
        // public_key/short_id 与 server_key 同口径掩盖；
        // peer_public_key 词干不在首位也进掩盖。
        val json = SendLog.redactLog(
            """{"reality":{"public_key":"fake-pubkey",""" +
                """"short_id":"fake-shortid"},"peers":[{"public_key":""" +
                """"fake-wgpub","peer_public_key":"fake-peerpub"}]}"""
        )
        for (secret in listOf(
            "fake-pubkey", "fake-shortid", "fake-wgpub", "fake-peerpub",
        )) {
            assertFalse(secret, json.contains(secret))
        }
        assertTrue(json.contains("\"public_key\":\"***\""))
        assertTrue(json.contains("\"short_id\":\"***\""))
        for (line in listOf(
            "public_key: fake-pubkey",
            "short_id=fake-shortid",
        )) {
            val redacted = SendLog.redactLog(line)
            assertFalse(line, redacted.contains("fake-pubkey"))
            assertFalse(line, redacted.contains("fake-shortid"))
        }
    }

    @Test
    fun pinsHostKeyAndCertificateRedactedArrayAndString() {
        // pin/host_key 是 Listable 数组形，字符串形也要掩；
        // host_key_algorithms 是算法名，保留。
        val json = SendLog.redactLog(
            """{"certificate_sha256":["fake-hy2pin"],""" +
                """"certificate_public_key_sha256":["fake-masquepin"],""" +
                """"host_key":["ssh-ed25519 fake-hostkey"],""" +
                """"host_key_algorithms":["ssh-ed25519"],""" +
                """"certificate":"-----BEGIN CERTIFICATE----- fake-ca"}"""
        )
        for (secret in listOf(
            "fake-hy2pin", "fake-masquepin", "fake-hostkey", "fake-ca",
        )) {
            assertFalse(secret, json.contains(secret))
        }
        assertTrue(json.contains("\"certificate_sha256\":***"))
        assertTrue(json.contains("\"certificate_public_key_sha256\":***"))
        assertTrue(json.contains("\"host_key\":***"))
        assertTrue(json.contains("\"host_key_algorithms\":[\"ssh-ed25519\"]"))
        val stringForm = SendLog.redactLog(
            """{"certificate_public_key_sha256":"fake-masquepin",""" +
                """"host_key":"ssh-ed25519 fake-hostkey"}"""
        )
        assertFalse(stringForm.contains("fake-masquepin"))
        assertFalse(stringForm.contains("fake-hostkey"))
    }

    @Test
    fun usernameAndSshUserRedactedUserIdKept() {
        // username 是凭据另一半掩盖；SSH user 整词掩盖，
        // user_id 这类 uid 排障字段不误伤。
        val json = SendLog.redactLog(
            """{"type":"socks","username":"fake-account",""" +
                """"password":"fake-pass"}"""
        )
        assertFalse(json.contains("fake-account"))
        assertTrue(json.contains("\"username\":\"***\""))
        val ssh = SendLog.redactLog(
            """{"type":"ssh","user":"fake-sshuser","server":"ssh.example.com"}"""
        )
        assertFalse(ssh.contains("fake-sshuser"))
        assertTrue(ssh.contains("ssh.example.com"))
        for (line in listOf(
            "username: fake-account",
            "username=fake-account",
            "user: fake-sshuser",
        )) {
            val redacted = SendLog.redactLog(line)
            assertFalse(line, redacted.contains("fake-account"))
            assertFalse(line, redacted.contains("fake-sshuser"))
        }
        assertTrue(SendLog.redactLog("user_id=10127").contains("10127"))
    }

    @Test
    fun uuidStemSubstringCredentialsReservedAndObfs() {
        // 非标准形 uuid 靠词干掩；access_token /
        // shadow_tls_password 词干不在首位也掩。
        val json = SendLog.redactLog(
            """{"uuid":"fake-nonstandard-uuid",""" +
                """"access_token":"fake-accesstoken",""" +
                """"shadow_tls_password":"fake-shadowpass"}"""
        )
        for (secret in listOf(
            "fake-nonstandard-uuid", "fake-accesstoken", "fake-shadowpass",
        )) {
            assertFalse(secret, json.contains(secret))
        }
        // reserved：整数数组形与字符串形都掩（WARP client_id）。
        val reserved = SendLog.redactLog(
            """{"reserved":[11,22,33],"mtu":1280}"""
        )
        assertFalse(reserved.contains("11"))
        assertTrue(reserved.contains("\"reserved\":***"))
        assertTrue(reserved.contains("\"mtu\":1280"))
        val reservedText = SendLog.redactLog(
            """{"reserved":"fake-reserved"}"""
        )
        assertFalse(reservedText.contains("fake-reserved"))
        // obfs 整词掩（Hy1 混淆口令），Snell 模式/域名保留；
        // XHTTP 参数名不是密钥，保留。
        val obfs = SendLog.redactLog(
            """{"obfs":"fake-obfspass","obfs_mode":"tls",""" +
                """"obfs_host":"obfs.example.com",""" +
                """"x_padding_key":"x_padding","session_key":"x_session"}"""
        )
        assertFalse(obfs.contains("fake-obfspass"))
        assertTrue(obfs.contains("\"obfs_mode\":\"tls\""))
        assertTrue(obfs.contains("obfs.example.com"))
        assertTrue(obfs.contains("\"x_padding_key\":\"x_padding\""))
        assertTrue(obfs.contains("\"session_key\":\"x_session\""))
        // plugin_opts 整体保留排障，内嵌 password= 掩盖。
        val plugin = SendLog.redactLog(
            """{"plugin_opts":"shadow-tls;host=plugin.example.com;""" +
                """password=fake-pluginpass;version=3"}"""
        )
        assertFalse(plugin.contains("fake-pluginpass"))
        assertTrue(plugin.contains("plugin.example.com"))
    }

    @Test
    fun escapedQuoteAndBackslashInCredentialRedacted() {
        // 373 H1：密码/用户名含引号时 JSON 里是转义形 \"，
        // 旧值匹配 [^"]* 在转义引号处停、尾段明文漏出。
        // 转义引号与反斜杠混排、值尾反斜杠都要整段掩盖，
        // 相邻字段保留（收尾引号不能被值尾 \\ 误吞）。
        val json = SendLog.redactLog(
            """{"type":"socks","server":"socks.example.com",""" +
                """"username":"user\"nameTAIL\\acctTAIL",""" +
                """"password":"ab\"cdTAIL\\efTAIL"}"""
        )
        for (secret in listOf(
            "nameTAIL", "acctTAIL", "cdTAIL", "efTAIL",
        )) {
            assertFalse(secret, json.contains(secret))
        }
        assertTrue(json.contains("\"username\":\"***\""))
        assertTrue(json.contains("\"password\":\"***\""))
        assertTrue(json.contains("socks.example.com"))
        val trailingBackslash = SendLog.redactLog(
            """{"password":"ab\\","server":"socks.example.com"}"""
        )
        assertFalse(trailingBackslash.contains("ab"))
        assertTrue(trailingBackslash.contains("\"password\":\"***\""))
        assertTrue(trailingBackslash.contains("socks.example.com"))
        // 平铺形同坑：转义引号/裸引号后的尾段一并掩盖，
        // 带引号的 cookie 值整段掩盖、后一对不漏。
        for (line in listOf(
            """password=ab\"cdTAIL""",
            """username=ab"cdTAIL""",
            """Cookie: session="ab\"cdTAIL"; theme=fake-theme""",
        )) {
            val redacted = SendLog.redactLog(line)
            assertFalse(line, redacted.contains("cdTAIL"))
            assertFalse(line, redacted.contains("fake-theme"))
            assertTrue(line, redacted.contains("***"))
        }
    }

    @Test
    fun nonStringAndNestedCredentialValuesRedacted() {
        // 373 终轮：凭据的数组/数字/对象/嵌套值形旧正则
        // 只认字符串，整段明文；结构化扫描整段掩盖，
        // 相邻排障字段保留。
        val json = SendLog.redactLog(
            """{"password":["fake-arrpass"],"uuid":123456789,""" +
                """"token":{"value":"fake-nestedtoken"},""" +
                """"psk":["fake-arrpsk"],"username":["fake-arruser"],""" +
                """"private_key":[{"pem":"fake-nestedkey"}],""" +
                """"secret":987654321,"server":"node.example.com",""" +
                """"server_port":443}"""
        )
        for (secret in listOf(
            "fake-arrpass", "123456789", "fake-nestedtoken",
            "fake-arrpsk", "fake-arruser", "fake-nestedkey",
            "987654321",
        )) {
            assertFalse(secret, json.contains(secret))
        }
        assertTrue(json.contains("\"password\":***"))
        assertTrue(json.contains("node.example.com"))
        assertTrue(json.contains("\"server_port\":443"))
        // pretty 多行数组值（NodeJsonView 形）整段掩盖。
        val pretty = SendLog.redactLog(
            "{\n  \"password\": [\n    \"fake-prettypass\"\n  ],\n" +
                "  \"mtu\": 1280\n}"
        )
        assertFalse(pretty.contains("fake-prettypass"))
        assertTrue(pretty.contains("\"mtu\": 1280"))
        // 值内含括号/转义引号的嵌套对象不截断漏尾段。
        val braced = SendLog.redactLog(
            """{"password":{"a":"}fake-brace","b":"\"}fake-quote"},""" +
                """"mtu":1280}"""
        )
        assertFalse(braced.contains("fake-brace"))
        assertFalse(braced.contains("fake-quote"))
        assertTrue(braced.contains("\"mtu\":1280"))
    }

    @Test
    fun hyphenCamelAndUnicodeKeyVariantsRedacted() {
        // 连字符/下划线/驼峰/大小写变体与 \u 转义 key 名
        // 归一化后同掩；排障字段不误伤。
        val json = SendLog.redactLog(
            """{"private-key":"fake-pk1","public-key":"fake-pk2",""" +
                """"short-id":"fake-sid","user-key":"fake-uk",""" +
                """"user_name":"fake-un1","user-name":"fake-un2",""" +
                """"client-key":"fake-ck","pre-shared-key":"fake-psk2",""" +
                """"pass\u0077ord":"fake-upass",""" +
                """"host_key_algorithms":["ssh-ed25519"],""" +
                """"user_id":10127,"license_bound":true,""" +
                """"obfs_mode":"tls","x_padding_key":"x_padding"}"""
        )
        for (secret in listOf(
            "fake-pk1", "fake-pk2", "fake-sid", "fake-uk",
            "fake-un1", "fake-un2", "fake-ck", "fake-psk2",
            "fake-upass",
        )) {
            assertFalse(secret, json.contains(secret))
        }
        assertTrue(json.contains("\"host_key_algorithms\":[\"ssh-ed25519\"]"))
        assertTrue(json.contains("\"user_id\":10127"))
        assertTrue(json.contains("\"license_bound\":true"))
        assertTrue(json.contains("\"obfs_mode\":\"tls\""))
        assertTrue(json.contains("\"x_padding_key\":\"x_padding\""))
        for (line in listOf(
            "user-key: fake-uk",
            "user-name=fake-un2",
            "client-key: fake-ck",
        )) {
            val redacted = SendLog.redactLog(line)
            assertFalse(line, redacted.contains("fake-"))
            assertTrue(line, redacted.contains("***"))
        }
    }

    @Test
    fun licenseCredentialBearerCertFieldsRedacted() {
        val json = SendLog.redactLog(
            """{"license":"fake-license","license_key":"fake-lk",""" +
                """"credential":"fake-cred","bearer":"fake-bearer",""" +
                """"certificates":["fake-ca1"],"ca_certificate":"fake-ca2",""" +
                """"cert":"fake-ca3","ca":"fake-ca4",""" +
                """"ech_config":["fake-ech"],"license_bound":true}"""
        )
        for (secret in listOf(
            "fake-license", "fake-lk", "fake-cred", "fake-bearer",
            "fake-ca1", "fake-ca2", "fake-ca3", "fake-ca4", "fake-ech",
        )) {
            assertFalse(secret, json.contains(secret))
        }
        assertTrue(json.contains("\"license_bound\":true"))
        val plain = SendLog.redactLog("license: fake-license")
        assertFalse(plain.contains("fake-license"))
        val bound = SendLog.redactLog("license_bound=true")
        assertTrue(bound.contains("true"))
    }

    @Test
    fun headersArrayNumericNestedFormsRedacted() {
        // headers 的数组形/数字值/嵌套对象值/自定义头容器
        // 名，旧正则只认字符串与字符串数组值，整段明文。
        for (json in listOf(
            """{"headers":[{"name":"X-Custom","value":"fake-h1"}],"mtu":1280}""",
            """{"headers":{"X-Custom":123456},"mtu":1280}""",
            """{"headers":{"X-Custom":{"v":"fake-h2"}},"mtu":1280}""",
            """{"extra_headers":[["X-Custom","fake-h3"]],"mtu":1280}""",
            """{"custom_headers":{"X-Custom":"fake-h4"},"mtu":1280}""",
        )) {
            val redacted = SendLog.redactLog(json)
            assertFalse(json, redacted.contains("fake-h"))
            assertFalse(json, redacted.contains("123456"))
            assertTrue(json, redacted.contains("\"mtu\":1280"))
        }
    }

    @Test
    fun flatQuotedKeyValueAndAuthHeaderRedacted() {
        for (line in listOf(
            "\"password\" = \"fake-q1\"",
            "'password': 'fake-q2'",
            "password = \"fake-q3 tail\"",
            "Authorization: Token fake-q4",
            "Authorization: Digest username=\"u\", response=\"fake-q5\"",
        )) {
            val redacted = SendLog.redactLog(line)
            assertFalse(line, redacted.contains("fake-q"))
            assertFalse(line, redacted.contains("tail"))
            assertTrue(line, redacted.contains("***"))
        }
        // JSON 形 authorization 不吞同行相邻字段。
        val json = SendLog.redactLog(
            """{"authorization":"Bearer fake-q6","mtu":1280}"""
        )
        assertFalse(json.contains("fake-q6"))
        assertTrue(json.contains("\"mtu\":1280"))
    }

    @Test
    fun uppercaseSchemeWireGuardAndGenericUserinfoRedacted() {
        for (line in listOf(
            "import VLESS://fake-u1@node.example.com:443#n",
            "import SS://fake-u2@node.example.com:8388#n",
            "import wireguard://fake-u3@node.example.com:51820#n",
            "import wg://fake-u4@node.example.com:51820#n",
        )) {
            val redacted = SendLog.redactLog(line)
            assertFalse(line, redacted.contains("fake-u"))
            assertFalse(line, redacted.contains("node.example.com"))
            assertTrue(line, redacted.contains("://***"))
        }
        // 通用 scheme / 协议相对形 userinfo 掩盖、host 保留。
        for (line in listOf(
            "ftp://fake-user:fake-pass@ftp.example.com/x",
            "grpc://fake-user:fake-pass@grpc.example.com",
            "//fake-user:fake-pass@rel.example.com/path",
        )) {
            val redacted = SendLog.redactLog(line)
            assertFalse(line, redacted.contains("fake-user"))
            assertFalse(line, redacted.contains("fake-pass"))
            assertTrue(line, redacted.contains("example.com"))
        }
    }

    @Test
    fun compactUuidRedactedLongHashKept() {
        val redacted = SendLog.redactLog(
            "id 123e4567e89b12d3a456426614174000 end"
        )
        assertFalse(redacted.contains("123e4567e89b12d3a456426614174000"))
        // 64 位哈希串不误伤。
        val hash = "a".repeat(64)
        assertTrue(SendLog.redactLog("sha256 $hash").contains(hash))
    }

    @Test
    fun httpUrlUserinfoRedactedHostKept() {
        val redacted = SendLog.redactLog(
            "proxy http://fake-user:fake-pass@proxy.example.com:8080/path"
        )
        assertFalse(redacted.contains("fake-user"))
        assertFalse(redacted.contains("fake-pass"))
        assertTrue(redacted.contains("proxy.example.com"))
        // 无 userinfo 的普通链接 host 照常保留。
        val plain = SendLog.redactLog("see https://example.com/a/b")
        assertTrue(plain.contains("example.com"))
    }
}
