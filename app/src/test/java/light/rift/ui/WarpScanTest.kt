package light.rift.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 263 审核：WARP 扫描回包校验与复测中位。 */
class WarpScanTest {

    private fun initiation(): ByteArray = ByteArray(148).also {
        it[0] = 1
        it[1] = 10; it[2] = 20; it[3] = 30 // reserved / client_id
        it[4] = 1; it[5] = 2; it[6] = 3; it[7] = 4 // sender index
    }

    private fun reply(type: Int, size: Int): ByteArray = ByteArray(size).also {
        it[0] = type.toByte()
        it[1] = 10; it[2] = 20; it[3] = 30
        it[8] = 1; it[9] = 2; it[10] = 3; it[11] = 4 // receiver = sender
    }

    @Test
    fun validHandshakeAndCookieReplies() {
        val init = initiation()
        assertTrue(WarpScan.isValidReply(init, reply(2, 92), 92))
        assertTrue(WarpScan.isValidReply(init, reply(3, 64), 64))
    }

    @Test
    fun wrongLengthOrTypeRejected() {
        val init = initiation()
        assertFalse(WarpScan.isValidReply(init, reply(2, 64), 64))
        assertFalse(WarpScan.isValidReply(init, reply(3, 92), 92))
        assertFalse(WarpScan.isValidReply(init, reply(4, 92), 92))
        assertFalse(WarpScan.isValidReply(init, reply(2, 92), 91))
        assertFalse(WarpScan.isValidReply(init, reply(2, 92), 200))
    }

    @Test
    fun wrongReservedOrReceiverRejected() {
        val init = initiation()
        val badReserved = reply(2, 92).also { it[2] = 99 }
        assertFalse(WarpScan.isValidReply(init, badReserved, 92))
        val badReceiver = reply(2, 92).also { it[9] = 99 }
        assertFalse(WarpScan.isValidReply(init, badReceiver, 92))
    }

    @Test
    fun zeroReservedReplyAccepted() {
        // 服务端回包 reserved 全零（不回显 client_id）也收；
        // 非零且对不上仍拒（见 wrongReservedOrReceiverRejected）。
        val init = initiation()
        val zeroed = reply(2, 92).also { it[1] = 0; it[2] = 0; it[3] = 0 }
        assertTrue(WarpScan.isValidReply(init, zeroed, 92))
        val zeroedCookie = reply(3, 64).also { it[1] = 0; it[2] = 0; it[3] = 0 }
        assertTrue(WarpScan.isValidReply(init, zeroedCookie, 64))
    }

    @Test
    fun retestWinnerNeedsTwoSamples() {
        // 单次极低 RTT 不许压过两次稳定回包的候选。
        val winner = WarpScan.pickRetestWinner(
            listOf(
                "lucky" to 5L,
                "steady" to 80L, "steady" to 90L,
            )
        )
        assertEquals("steady" to 85L, winner)
    }

    @Test
    fun retestWinnerRelaxesWhenAllSingle() {
        // 全员只有一次样本时放宽，不判全不通。
        val winner = WarpScan.pickRetestWinner(
            listOf("a" to 50L, "b" to 30L)
        )
        assertEquals("b" to 30L, winner)
        assertNull(WarpScan.pickRetestWinner(emptyList<Pair<String, Long>>()))
    }

    @Test
    fun medianRtt() {
        assertNull(WarpScan.medianRtt(emptyList()))
        assertEquals(20L, WarpScan.medianRtt(listOf(30L, 10L, 20L)))
        assertEquals(25L, WarpScan.medianRtt(listOf(10L, 20L, 30L, 40L)))
        assertEquals(7L, WarpScan.medianRtt(listOf(7L)))
    }
}
