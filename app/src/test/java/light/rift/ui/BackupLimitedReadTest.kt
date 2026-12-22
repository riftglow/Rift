package light.rift.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

/** 备份导入限量读：上限内照常、超限返回 null 且不多读。 */
class BackupLimitedReadTest {

    @Test
    fun withinLimitReadsAll() {
        val text = """{"version":4,"name":"备份"}"""
        assertEquals(
            text,
            readBackupTextLimited(
                ByteArrayInputStream(text.toByteArray(Charsets.UTF_8)), 1024,
            ),
        )
        assertEquals(
            "",
            readBackupTextLimited(ByteArrayInputStream(ByteArray(0)), 1024),
        )
    }

    @Test
    fun exactlyAtLimitOkOneByteOverRejected() {
        val atLimit = ByteArray(100) { 'a'.code.toByte() }
        assertEquals(
            100,
            readBackupTextLimited(ByteArrayInputStream(atLimit), 100)?.length,
        )
        val over = ByteArray(101) { 'a'.code.toByte() }
        assertNull(readBackupTextLimited(ByteArrayInputStream(over), 100))
    }

    @Test
    fun oversizedStreamNotFullyConsumed() {
        // 无限流：只许读到上限 +1 就停，不能整读进内存。
        var produced = 0L
        val infinite = object : InputStream() {
            override fun read(): Int {
                produced++
                return 'a'.code
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                produced += len
                b.fill('a'.code.toByte(), off, off + len)
                return len
            }
        }
        assertNull(readBackupTextLimited(infinite, 1000))
        assertTrue("produced=$produced", produced <= 1001)
    }
}
