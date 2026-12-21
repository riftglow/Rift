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
            packet.copyOf(32).toHex(),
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
    fun clientHelloIsQuicCompliant() {
        // H7：legacy_session_id 零长 + quic_transport_parameters 最小集
        // （含 initial_source_connection_id = SCID）。
        val scid = hex("1112131415161718")
        val hello = QuicInitial.buildClientHello(
            "cloudflare-dns.com", scid, ByteArray(32) { it.toByte() },
        )
        assertEquals(0x01, hello[0].toInt() and 0xFF)
        var off = 4 // type + 3 字节长度
        off += 2 // legacy_version
        off += 32 // random
        assertEquals(0, hello[off].toInt() and 0xFF) // legacy_session_id 零长
        off += 1
        val cipherSuitesLen = u16(hello, off)
        off += 2 + cipherSuitesLen
        val compressionLen = hello[off].toInt() and 0xFF
        off += 1 + compressionLen
        val extensionsLen = u16(hello, off)
        off += 2
        val extensionsEnd = off + extensionsLen
        assertEquals(hello.size, extensionsEnd)
        var transportParams: ByteArray? = null
        while (off < extensionsEnd) {
            val type = u16(hello, off)
            val len = u16(hello, off + 2)
            if (type == 57) transportParams = hello.copyOfRange(off + 4, off + 4 + len)
            off += 4 + len
        }
        val params = transportParams ?: error("missing quic_transport_parameters")
        // 逐个解析 (id, len, value) varint 三元组。
        val seen = mutableMapOf<Int, ByteArray>()
        var p = 0
        while (p < params.size) {
            val (id, afterId) = readVarint(params, p)
            val (len, afterLen) = readVarint(params, afterId)
            seen[id.toInt()] = params.copyOfRange(afterLen, afterLen + len.toInt())
            p = afterLen + len.toInt()
        }
        assertEquals(params.size, p)
        // initial_source_connection_id (0x0f) 必须等于 SCID。
        assertEquals(scid.toHex(), seen[0x0F]?.toHex())
        // 流控最小集都在。
        for (id in listOf(0x01, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0E)) {
            assertTrue("missing transport param $id", seen.containsKey(id))
        }
    }

    private fun u16(data: ByteArray, off: Int): Int =
        ((data[off].toInt() and 0xFF) shl 8) or (data[off + 1].toInt() and 0xFF)

    private fun readVarint(data: ByteArray, off: Int): Pair<Long, Int> {
        val size = 1 shl ((data[off].toInt() and 0xFF) shr 6)
        var value = (data[off].toInt() and 0x3F).toLong()
        for (i in 1 until size) {
            value = (value shl 8) or (data[off + i].toInt() and 0xFF).toLong()
        }
        return value to off + size
    }

    @Test
    fun serverResponseRecognition() {
        val ourDcid = hex("0102030405060708")
        val ourScid = hex("1112131415161718")
        // 服务器 Initial：DCID = 我们的 SCID，token 长 0、Length=32。
        val initial = hex("c00000000108") + ourScid + hex("08") + hex("2122232425262728") +
            hex("0020") + ByteArray(32)
        assertTrue(QuicInitial.isServerResponse(initial, initial.size, ourDcid, ourScid))
        // Retry（type 3）：SCID 后 token + 16 字节完整性标签，同样认。
        val retry = hex("f00000000108") + ourScid + hex("08") + hex("2122232425262728") +
            ByteArray(40)
        assertTrue(QuicInitial.isServerResponse(retry, retry.size, ourDcid, ourScid))
        // Version Negotiation：版本 0，DCID=我们的 SCID、SCID=我们的 DCID，
        // 版本列表不含 v1。
        val vn = hex("800000000008") + ourScid + hex("08") + ourDcid + hex("6b3343cf")
        assertTrue(QuicInitial.isServerResponse(vn, vn.size, ourDcid, ourScid))
        // DCID 对不上（杂包/伪造）不计数。
        val stray = hex("c00000000108") + hex("9999999999999999") + hex("00") + ByteArray(40)
        assertFalse(QuicInitial.isServerResponse(stray, stray.size, ourDcid, ourScid))
        // M24：截断 Initial（声明 Length 超出实际包长）不认。
        val truncated = hex("c00000000108") + ourScid + hex("08") + hex("2122232425262728") +
            hex("0020") + ByteArray(8)
        assertFalse(QuicInitial.isServerResponse(truncated, truncated.size, ourDcid, ourScid))
        // M24：太短的 Retry（容不下 token + 完整性标签）不认。
        val shortRetry = hex("f00000000108") + ourScid + hex("08") + hex("2122232425262728") +
            ByteArray(8)
        assertFalse(QuicInitial.isServerResponse(shortRetry, shortRetry.size, ourDcid, ourScid))
        // M24：VN 版本列表含 v1 是伪造/损坏，不认。
        val vnWithV1 = hex("800000000008") + ourScid + hex("08") + ourDcid + hex("00000001")
        assertFalse(QuicInitial.isServerResponse(vnWithV1, vnWithV1.size, ourDcid, ourScid))
        // M24：CID 长度超 v1 上限 20 不认。
        val longCid = hex("c00000000115") + ByteArray(21) + hex("00") + ByteArray(40)
        assertFalse(QuicInitial.isServerResponse(longCid, longCid.size, ourDcid, ourScid))
        // 短头、截断、空包都不认。
        assertFalse(QuicInitial.isServerResponse(ByteArray(40), 40, ourDcid, ourScid))
        assertFalse(QuicInitial.isServerResponse(initial, 6, ourDcid, ourScid))
        assertFalse(QuicInitial.isServerResponse(ByteArray(0), 0, ourDcid, ourScid))
    }
}
