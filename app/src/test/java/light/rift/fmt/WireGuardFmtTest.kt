package light.rift.fmt

import light.rift.fmt.wireguard.base64DecodeOrNull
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
    fun base64DecodeToleratesUrlSafeAndMissingPadding() {
        assertEquals(3, base64DecodeOrNull("AQID")?.size)
        assertEquals(32, base64DecodeOrNull("A".repeat(43))?.size)
        assertNull(base64DecodeOrNull("A"))
        assertNull(base64DecodeOrNull("a b"))
    }
}
