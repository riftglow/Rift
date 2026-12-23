package light.rift.bg

import light.rift.IPv6Mode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** 301：TCP 测速解析与核心同源——选服、策略、wire 编解码。 */
class CoreDnsResolverTest {

    @Test
    fun chooseServer_nodeWinsThenDirectFirstLine() {
        assertEquals(
            "7.7.7.7",
            CoreDnsResolver.chooseServer("7.7.7.7", "https://223.5.5.5/dns-query")
        )
        assertEquals(
            "https://223.5.5.5/dns-query",
            CoreDnsResolver.chooseServer("", "https://223.5.5.5/dns-query\nhttps://dns.alidns.com/dns-query")
        )
        assertEquals(
            "https://223.5.5.5/dns-query",
            CoreDnsResolver.chooseServer(" ", "")
        )
    }

    @Test
    fun queryTypes_alignCoreStrategy() {
        assertEquals(listOf(1), CoreDnsResolver.queryTypes(IPv6Mode.DISABLE))
        assertEquals(listOf(1, 28), CoreDnsResolver.queryTypes(IPv6Mode.ENABLE))
        assertEquals(listOf(28, 1), CoreDnsResolver.queryTypes(IPv6Mode.PREFER))
        assertEquals(listOf(28), CoreDnsResolver.queryTypes(IPv6Mode.ONLY))
    }

    @Test
    fun wire_encodeQuery() {
        val q = DnsWire.encodeQuery("example.com", 1, id = 0x1234)
        assertEquals(0x12, q[0].toInt() and 0xFF)
        assertEquals(0x34, q[1].toInt() and 0xFF)
        // QDCOUNT=1
        assertEquals(1, q[5].toInt() and 0xFF)
        // labels
        assertEquals(7, q[12].toInt())
        assertEquals("example", String(q, 13, 7, Charsets.UTF_8))
        assertEquals(3, q[20].toInt())
        assertEquals("com", String(q, 21, 3, Charsets.UTF_8))
        assertEquals(0, q[24].toInt())
        assertEquals(1, q[26].toInt()) // QTYPE A
        assertEquals(1, q[28].toInt()) // QCLASS IN
    }

    @Test
    fun wire_decodeAnswersWithCompression() {
        // 构造响应：1 问 2 答（A + CNAME），答案名用压缩指针。
        val query = DnsWire.encodeQuery("example.com", 1, id = 0x1234)
        val resp = mutableListOf<Byte>()
        fun addShort(v: Int) {
            resp += (v shr 8 and 0xFF).toByte()
            resp += (v and 0xFF).toByte()
        }
        addShort(0x1234); addShort(0x8180)
        addShort(1); addShort(2); addShort(0); addShort(0)
        resp += query.drop(12).dropLast(11) // question（去 EDNS OPT）
        // answer 1: CNAME
        addShort(0xC00C); addShort(5); addShort(1)
        addShort(0); addShort(60); addShort(2)
        resp += byteArrayOf(0xC0.toByte(), 0x0C).toList()
        // answer 2: A 93.184.216.34
        addShort(0xC00C); addShort(1); addShort(1)
        addShort(0); addShort(60); addShort(4)
        resp += byteArrayOf(93, 184.toByte(), 216.toByte(), 34).toList()
        assertEquals(
            listOf("93.184.216.34"),
            DnsWire.decodeAnswers(resp.toByteArray(), 1)
        )
        assertEquals(
            emptyList<String>(),
            DnsWire.decodeAnswers(resp.toByteArray(), 28)
        )
    }

    @Test
    fun wire_decodeNxdomainThrows() {
        val query = DnsWire.encodeQuery("nope.example", 1)
        val resp = query.copyOf()
        resp[2] = 0x81.toByte()
        resp[3] = 0x83.toByte() // NXDOMAIN
        assertThrows(Exception::class.java) {
            DnsWire.decodeAnswers(resp, 1)
        }
    }
}
