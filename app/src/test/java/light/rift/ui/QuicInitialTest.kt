package light.rift.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * QUIC Initial 构造对 RFC 9001 Appendix A 向量：密钥派生错一字节，
 * 服务器就静默丢包、探测永远报不通，必须钉死。
 */
class QuicInitialTest {

    private fun hex(text: String): ByteArray =
        ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    @Test
    fun deriveClientKeysMatchesRfc9001AppendixA() {
        val keys = QuicInitial.deriveClientKeys(hex("8394c8f03e515708"))
        assertEquals("1f369613dd76d5467730efcbe3b1a22d", keys.key.toHex())
        assertEquals("fa044b2f42a3fd3b46fb255c", keys.iv.toHex())
        assertEquals("9f50449e04a0e810283a1e9933adedd2", keys.hp.toHex())
    }

    @Test
    fun protectInitialMatchesRfc9001AppendixA2() {
        // RFC A.2 客户端 Initial：DCID 8394c8f03e515708、无 SCID、PN=2，
        // CRYPTO 载荷补 PADDING 到明文 1162 字节，整包 1200。
        val crypto = hex(
            "060040f1010000ed0303ebf8fa56f12939b9584a3896472ec40bb863cfd3e868" +
                "04fe3a47f06a2b69484c00000413011302010000c000000010000e00000b6578" +
                "616d706c652e636f6dff01000100000a00080006001d00170018001000070005" +
                "04616c706e000500050100000000003300260024001d00209370b2c9caa47fba" +
                "baf4559fedba753de171fa71f50f1ce15d43e994ec74d748002b000302030400" +
                "0d0010000e0403050306030203080408050806002d00020101001c0002400100" +
                "3900320408ffffffffffffffff05048000ffff07048000ffff08011001048000" +
                "75300901100f088394c8f03e51570806048000ffff",
        )
        val plaintext = crypto + ByteArray(1162 - crypto.size)
        val packet = QuicInitial.protectInitial(
            hex("8394c8f03e515708"), ByteArray(0), packetNumber = 2, plaintext,
        )
        assertEquals(1200, packet.size)
        // 头部保护后首字节 c3→c0、PN 被掩，整段前缀与 RFC 一致。
        assertEquals(
            "c000000001088394c8f03e5157080000449e7b9aec34d1b1c98dd7689fb8ec11",
            packet.copyOf(30).toHex(),
        )
    }

    @Test
    fun buildInitialIs1200BytesWithLongHeader() {
        val packet = QuicInitial.buildInitial(
            dcid = hex("0102030405060708"),
            scid = hex("1112131415161718"),
            serverName = "cloudflare-dns.com",
            random = ByteArray(64) { it.toByte() },
        )
        assertEquals(QuicInitial.DATAGRAM_SIZE, packet.size)
        // 长头 + fixed bit；版本 1；DCID 原样在明文头里。
        assertEquals(0xC0, packet[0].toInt() and 0xC0)
        assertEquals("00000001", packet.copyOfRange(1, 5).toHex())
        assertEquals(8, packet[5].toInt())
        assertEquals("0102030405060708", packet.copyOfRange(6, 14).toHex())
        assertEquals(8, packet[14].toInt())
        assertEquals("1112131415161718", packet.copyOfRange(15, 23).toHex())
    }

    @Test
    fun serverResponseRecognition() {
        val ourDcid = hex("0102030405060708")
        val ourScid = hex("1112131415161718")
        // 服务器 Initial：DCID = 我们的 SCID。
        val initial = hex("c00000000108") + ourScid + hex("08") + hex("2122232425262728") +
            ByteArray(40)
        assertTrue(QuicInitial.isServerResponse(initial, initial.size, ourDcid, ourScid))
        // Retry（type 3）：同样认。
        val retry = hex("f00000000108") + ourScid + hex("08") + hex("2122232425262728") +
            ByteArray(40)
        assertTrue(QuicInitial.isServerResponse(retry, retry.size, ourDcid, ourScid))
        // Version Negotiation：版本 0，DCID=我们的 SCID、SCID=我们的 DCID。
        val vn = hex("800000000008") + ourScid + hex("08") + ourDcid + hex("00000001")
        assertTrue(QuicInitial.isServerResponse(vn, vn.size, ourDcid, ourScid))
        // DCID 对不上（杂包/伪造）不计数。
        val stray = hex("c00000000108") + hex("9999999999999999") + hex("00") + ByteArray(40)
        assertFalse(QuicInitial.isServerResponse(stray, stray.size, ourDcid, ourScid))
        // 短头、截断、空包都不认。
        assertFalse(QuicInitial.isServerResponse(ByteArray(40), 40, ourDcid, ourScid))
        assertFalse(QuicInitial.isServerResponse(initial, 6, ourDcid, ourScid))
        assertFalse(QuicInitial.isServerResponse(ByteArray(0), 0, ourDcid, ourScid))
    }
}
