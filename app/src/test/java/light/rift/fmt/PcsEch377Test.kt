package light.rift.fmt

import light.rift.core.proxy.anytls.AnyTLSBean
import light.rift.core.proxy.anytls.parseAnytls
import light.rift.core.proxy.anytls.toUri
import light.rift.database.ProxyEntity
import light.rift.fmt.http.HttpBean
import light.rift.fmt.http.parseHttp
import light.rift.fmt.http.toUri
import light.rift.fmt.trojan.TrojanBean
import light.rift.fmt.trojan.parseTrojan
import light.rift.fmt.trojan.toUri
import light.rift.fmt.v2ray.VMessBean
import light.rift.fmt.v2ray.parseV2RayStd
import light.rift.fmt.v2ray.parseVmessQRCodeJson
import light.rift.fmt.v2ray.toUri
import light.rift.fmt.v2ray.vmessQRCodeOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 377：通用 TLS 链接 pcs/ech parse/export + AnyTLS 提示扩围。 */
class PcsEch377Test {

    private val pin = "ab".repeat(32)
    private val pin2 = "cd".repeat(32)

    @Test
    fun vlessPcsEch_roundTrip() {
        val bean = parseV2RayStd(
            "vless://00000000-0000-0000-0000-000000000001@example.com:443" +
                "?type=tcp&security=tls&sni=example.com&pcs=$pin&ech=AAb%2BDQACAAA%3D#n"
        )
        assertEquals(pin, bean.pinnedCertSha256)
        assertTrue(bean.enableECH)
        assertTrue(bean.echConfig.contains("BEGIN ECH CONFIGS"))
        val out = bean.toUri()
        assertTrue(out.contains("pcs=$pin"))
        assertTrue(out.contains("ech=AAb%2BDQACAAA%3D"))
        val again = parseV2RayStd(out)
        assertEquals(pin, again.pinnedCertSha256)
        assertTrue(again.echConfig.contains("AAb+DQACAAA="))
    }

    @Test
    fun pcsColonAndMulti_normalized() {
        val colon = pin.chunked(2).joinToString(":").uppercase()
        val bean = parseV2RayStd(
            "vless://00000000-0000-0000-0000-000000000001@example.com:443" +
                "?security=tls&pcs=$colon,$pin2#n"
        )
        assertEquals("$pin,$pin2", bean.pinnedCertSha256)
    }

    @Test
    fun trojanPcsEch_roundTrip() {
        val bean = parseTrojan(
            "trojan://pw@example.com:443?security=tls&pcs=$pin&ech=AAb%2BDQACAAA%3D#n"
        )
        assertEquals(pin, bean.pinnedCertSha256)
        assertTrue(bean.echConfig.contains("BEGIN ECH CONFIGS"))
        val out = bean.toUri()
        assertTrue(out.contains("pcs=$pin"))
        assertTrue(out.contains("ech=AAb%2BDQACAAA%3D"))
    }

    @Test
    fun vmessJsonPcsEch_roundTrip() {
        val bean = parseVmessQRCodeJson(
            """{"v":"2","ps":"n","add":"example.com","port":"443",""" +
                """"id":"00000000-0000-0000-0000-000000000001","aid":"0",""" +
                """"scy":"auto","net":"tcp","type":"","host":"","path":"/",""" +
                """"tls":"tls","sni":"example.com","alpn":"","fp":"",""" +
                """"pcs":"$pin","ech":"AAb+DQACAAA="}"""
        )
        assertEquals(pin, bean.pinnedCertSha256)
        assertTrue(bean.echConfig.contains("BEGIN ECH CONFIGS"))
        val qr = bean.vmessQRCodeOf()
        assertEquals(pin, qr.pcs)
        assertEquals("AAb+DQACAAA=", qr.ech)
    }

    @Test
    fun httpPcsEch_roundTrip() {
        val bean = parseHttp(
            "https://example.com:8443/?sni=example.com&pcs=$pin&ech=AAb%2BDQACAAA%3D#n"
        )
        assertEquals(pin, bean.pinnedCertSha256)
        assertTrue(bean.echConfig.contains("BEGIN ECH CONFIGS"))
        val out = bean.toUri()
        assertTrue(out.contains("pcs=$pin"))
        assertTrue(out.contains("ech=AAb%2BDQACAAA%3D"))
    }

    @Test
    fun anyTlsHpkpEch_roundTrip() {
        val bean = parseAnytls(
            "anytls://pw@example.com:443/?sni=example.com&hpkp=$pin&ech=AAb%2BDQACAAA%3D#n"
        )
        assertEquals(pin, bean.pinnedCertSha256)
        assertTrue(bean.echConfig.contains("BEGIN ECH CONFIGS"))
        val out = bean.toUri()
        assertTrue(out.contains("hpkp=$pin"))
        assertTrue(out.contains("ech=AAb%2BDQACAAA%3D"))
        // pcs 别名也认
        assertEquals(
            pin,
            parseAnytls("anytls://pw@example.com/?pcs=$pin#n")
                .pinnedCertSha256
        )
    }

    @Test
    fun realityExport_omitsPcsEch() {
        val bean = VMessBean().apply {
            alterId = -1
            uuid = "00000000-0000-0000-0000-000000000001"
            serverAddress = "example.com"
            serverPort = 443
            security = "tls"
            realityPubKey = "pk"
            pinnedCertSha256 = pin
            enableECH = true
            echConfig = "-----BEGIN ECH CONFIGS-----\nAAb+DQACAAA=\n-----END ECH CONFIGS-----"
        }
        val out = bean.toUri()
        assertFalse(out.contains("pcs="))
        assertFalse(out.contains("ech="))
    }

    @Test
    fun droppedFields_anyTlsExpanded_echCarried() {
        val bean = AnyTLSBean().apply {
            echConfig = "-----BEGIN ECH CONFIGS-----\nAAb+DQACAAA=\n-----END ECH CONFIGS-----"
            certificates = "PEM"
            clientCertificate = "C"
            clientKey = "K"
            idleSessionTimeout = 30
        }
        assertEquals(
            listOf("certificates", "mtls", "session"),
            ProxyEntity().putBean(bean).standardLinkDroppedFields()
        )
        // mTLS 单边不生效不报
        val half = AnyTLSBean().apply { clientCertificate = "C" }
        assertEquals(
            emptyList<String>(),
            ProxyEntity().putBean(half).standardLinkDroppedFields()
        )
    }

    @Test
    fun droppedFields_echConfigCarried_enableOnlyReported() {
        val carried = TrojanBean().apply {
            security = "tls"
            enableECH = true
            echConfig = "-----BEGIN ECH CONFIGS-----\nAAb+DQACAAA=\n-----END ECH CONFIGS-----"
        }
        assertEquals(
            emptyList<String>(),
            ProxyEntity().putBean(carried).standardLinkDroppedFields()
        )
        val enableOnly = TrojanBean().apply {
            security = "tls"
            enableECH = true
        }
        assertEquals(
            listOf("ech"),
            ProxyEntity().putBean(enableOnly).standardLinkDroppedFields()
        )
        val httpCert = HttpBean().apply {
            security = "tls"
            certificates = "PEM"
        }
        assertEquals(
            listOf("certificates"),
            ProxyEntity().putBean(httpCert).standardLinkDroppedFields()
        )
    }
}
