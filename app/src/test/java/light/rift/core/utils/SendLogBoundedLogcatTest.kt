package light.rift.core.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * -110：writeBoundedLogcat（logcat 有界尾读 + 按行脱敏 + 流式写出）单测。
 *
 * 只覆盖纯流逻辑，不碰 logcat 进程 / SAF / RiftApp，可在 JVM 单测里跑：
 * writeBoundedLogcat 不碰 Logs（读失败以 readError 返回），SendLog 对象
 * 初始化只有 Regex，不触 Android 类。
 */
class SendLogBoundedLogcatTest {

    private fun runBounded(input: ByteArray, maxBytes: Long): Pair<SendLog.BoundedLogcatResult, String> {
        val out = ByteArrayOutputStream()
        val result = SendLog.writeBoundedLogcat(ByteArrayInputStream(input), out, maxBytes)
        return result to out.toString(Charsets.UTF_8)
    }

    @Test
    fun smallInput_passesThroughWithPerLineRedaction() {
        val input =
            "hello 123e4567-e89b-12d3-a456-426614174000 192.168.1.1 8.8.8.8\nsecond line\n"
                .toByteArray(Charsets.UTF_8)
        val (result, output) = runBounded(input, 1024 * 1024L)

        assertFalse(result.truncated)
        assertNull(result.readError)
        assertEquals(input.size.toLong(), result.bytesRead)
        assertTrue(output.contains("********-****-****-****-************"))
        assertTrue(output.contains("192.168.1.1"))
        assertTrue(output.contains("***.***.***.***"))
        assertFalse(output.contains("8.8.8.8"))
        assertTrue(output.contains("second line"))
        assertFalse(output.contains("truncated"))
    }

    @Test
    fun overCap_stopsReadingAndLeavesTruncationNote() {
        // 每行 5 字节；封顶 20 字节只能读走前 4 行，第 5 行读不到。
        val input = "aaaa\nbbbb\ncccc\ndddd\neeee\n".toByteArray(Charsets.UTF_8)
        val (result, output) = runBounded(input, 20L)

        assertTrue(result.truncated)
        assertNull(result.readError)
        assertEquals(20L, result.bytesRead)
        assertTrue(output.contains("aaaa"))
        assertTrue(output.contains("dddd"))
        assertFalse(output.contains("eeee"))
        assertTrue(output.contains("[logcat truncated at 20 bytes]"))
    }

    @Test
    fun exactFit_isNotTruncation() {
        // 正好读满封顶、后面没数据了：探一字节读到 EOF，不算截断。
        val input = "aaaa\nbbbb\ncccc\ndddd\n".toByteArray(Charsets.UTF_8)
        val (result, output) = runBounded(input, 20L)

        assertFalse(result.truncated)
        assertNull(result.readError)
        assertEquals(20L, result.bytesRead)
        assertFalse(output.contains("truncated"))
    }

    @Test
    fun trailingPartialLine_isStillEmitted() {
        val input = "first line\nlast line no newline".toByteArray(Charsets.UTF_8)
        val (result, output) = runBounded(input, 1024 * 1024L)

        assertFalse(result.truncated)
        assertNull(result.readError)
        assertTrue(output.contains("first line\n"))
        assertTrue(output.contains("last line no newline\n"))
    }

    @Test
    fun readError_returnsErrorAndKeepsAlreadyReadLines() {
        val data = "good line\n".toByteArray(Charsets.UTF_8)
        val failing = object : InputStream() {
            private var pos = 0
            override fun read(): Int =
                if (pos < data.size) data[pos++].toInt() and 0xFF else throw IOException("boom")

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (pos >= data.size) throw IOException("boom")
                val n = minOf(len, data.size - pos)
                data.copyInto(b, off, pos, pos + n)
                pos += n
                return n
            }
        }
        val out = ByteArrayOutputStream()
        val result = SendLog.writeBoundedLogcat(failing, out, 1024 * 1024L)

        assertFalse(result.truncated)
        assertNotNull(result.readError)
        assertTrue(result.readError!!.contains("boom"))
        assertTrue(out.toString(Charsets.UTF_8).contains("good line"))
    }

    @Test
    fun outputWriteFailure_propagatesAsIOException() {
        val brokenOut = object : OutputStream() {
            override fun write(b: Int) = throw IOException("saf broken")
            override fun write(b: ByteArray, off: Int, len: Int) = throw IOException("saf broken")
        }
        try {
            SendLog.writeBoundedLogcat(
                ByteArrayInputStream("some line\n".toByteArray(Charsets.UTF_8)),
                brokenOut,
                1024 * 1024L
            )
            fail("expected IOException from broken output")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("saf broken"))
        }
    }
}
