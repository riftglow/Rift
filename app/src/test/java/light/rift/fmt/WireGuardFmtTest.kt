package light.rift.fmt

import light.rift.fmt.wireguard.WIREGUARD_KEEPALIVE_SECONDS
import light.rift.fmt.wireguard.WireGuardBean
import light.rift.fmt.wireguard.base64DecodeOrNull
import light.rift.fmt.wireguard.buildWireGuardEndpoint
import light.rift.fmt.wireguard.normalizeWireGuardKey
import light.rift.fmt.wireguard.wireGuardLocalAddressesValid
import light.rift.ktx.validateBean
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import light.rift.fmt.wireguard.parseWireGuardReserved
import light.rift.fmt.wireguard.splitWireGuardLocalAddresses
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** WARP 批：WG endpoint 构建的纯函数单测。 */
class WireGuardFmtTest {

    @Test
    fun localAddressesSplitAndSuffix() {
        assertEquals(
            listOf("172.16.0.2/32", "2606:4700::1/128"),
            splitWireGuardLocalAddresses("172.16.0.2\n2606:4700::1"),
        )
        assertEquals(
            listOf("10.0.0.2/24"),
            splitWireGuardLocalAddresses(" 10.0.0.2/24 , "),
        )
        assertEquals(emptyList<String>(), splitWireGuardLocalAddresses(""))
    }

    @Test
    fun reservedCommaAndBase64() {
        assertEquals(listOf(1, 2, 3), parseWireGuardReserved("1,2,3"))
        assertEquals(listOf(1, 2, 3), parseWireGuardReserved("AQID"))
        assertNull(parseWireGuardReserved(""))
        assertNull(parseWireGuardReserved("1,2"))
        assertNull(parseWireGuardReserved("1,2,300"))
        assertNull(parseWireGuardReserved("!!!"))
    }

    @Test
    fun normalizeKeyToStandardBase64() {
        // 缺 padding 归一补齐；url-safe 字符换回标准字母表。
        assertEquals(
            "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
            normalizeWireGuardKey("A".repeat(43)),
        )
        val urlSafe = normalizeWireGuardKey("-".repeat(43))
        assertNotNull(urlSafe)
        assertTrue(urlSafe!!.contains("+"))
        assertNull(normalizeWireGuardKey("AQID")) // 3 字节不是密钥
        assertNull(normalizeWireGuardKey(""))
    }

    @Test
    fun localAddressCidrValidation() {
        assertTrue(wireGuardLocalAddressesValid("172.16.0.2/32"))
        assertTrue(wireGuardLocalAddressesValid("172.16.0.2\n2606:4700::1/128"))
        assertTrue(wireGuardLocalAddressesValid("10.0.0.2"))
        assertFalse(wireGuardLocalAddressesValid(""))
        assertFalse(wireGuardLocalAddressesValid("999.1.1.1/32"))
        assertFalse(wireGuardLocalAddressesValid("172.16.0.2/33"))
        assertFalse(wireGuardLocalAddressesValid("2606:4700::1/129"))
        assertFalse(wireGuardLocalAddressesValid("not-an-address"))
    }

    private fun validBean() = WireGuardBean().apply {
        serverAddress = "162.159.192.1"
        serverPort = 2408
        localAddress = "172.16.0.2/32"
        privateKey = "A".repeat(43) // 缺 padding，验后归一
        peerPublicKey = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
        mtu = 1280
    }

    @Test
    fun validateBeanWireGuard() {
        val bean = validBean()
        assertNull(validateBean(bean))
        // 验过即归一标准 base64 落库。
        assertEquals(
            "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
            bean.privateKey,
        )
        assertNotNull(validateBean(validBean().apply { mtu = 100 }))
        assertNotNull(validateBean(validBean().apply { mtu = 99999 }))
        assertNull(validateBean(validBean().apply { mtu = 0 }))
        assertNotNull(validateBean(validBean().apply { reserved = "1,2" }))
        assertNull(validateBean(validBean().apply { reserved = "1,2,3" }))
        assertNotNull(validateBean(validBean().apply { localAddress = "bad" }))
        assertNotNull(validateBean(validBean().apply { privateKey = "AQID" }))
    }

    @Test
    fun endpointKeepaliveAndNormalizedKeys() {
        val endpoint = buildWireGuardEndpoint(validBean())
        val peer = endpoint.peers!!.single()
        assertEquals(WIREGUARD_KEEPALIVE_SECONDS, peer.persistent_keepalive_interval)
        assertEquals(25, peer.persistent_keepalive_interval)
        // beta.7：allowed_ips 不再发出，核心默认全隧道。
        assertEquals(null, peer.allowed_ips)
        assertEquals(
            "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
            endpoint.private_key,
        )
    }

    @Test
    fun base64DecodeToleratesUrlSafeAndMissingPadding() {
        assertEquals(3, base64DecodeOrNull("AQID")?.size)
        assertEquals(32, base64DecodeOrNull("A".repeat(43))?.size)
        assertNull(base64DecodeOrNull("A"))
        assertNull(base64DecodeOrNull("a b"))
    }
}
