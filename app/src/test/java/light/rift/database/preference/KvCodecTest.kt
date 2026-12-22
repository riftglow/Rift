package light.rift.database.preference

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.BufferUnderflowException

/**
 * Pins the persisted byte format of preference values (KvCodec).
 * The golden-byte cases are the format as existing installs and old
 * backups already hold it; if one of these fails, the change would
 * make stored settings unreadable and must not ship.
 */
class KvCodecTest {

    private fun bytes(vararg values: Int): ByteArray =
        ByteArray(values.size) { values[it].toByte() }

    // ---- type codes are persisted values, not an enum to renumber ----

    @Test
    fun typeCodes_areFrozen() {
        assertEquals(0, KeyValuePair.TYPE_UNINITIALIZED)
        assertEquals(1, KeyValuePair.TYPE_BOOLEAN)
        assertEquals(2, KeyValuePair.TYPE_FLOAT)
        @Suppress("DEPRECATION")
        assertEquals(3, KeyValuePair.TYPE_INT)
        assertEquals(4, KeyValuePair.TYPE_LONG)
        assertEquals(5, KeyValuePair.TYPE_STRING)
        assertEquals(6, KeyValuePair.TYPE_STRING_SET)
        // The codec's copies must agree with the entity's.
        assertEquals(KeyValuePair.TYPE_UNINITIALIZED, KvCodec.TYPE_UNINITIALIZED)
        assertEquals(KeyValuePair.TYPE_BOOLEAN, KvCodec.TYPE_BOOLEAN)
        assertEquals(KeyValuePair.TYPE_FLOAT, KvCodec.TYPE_FLOAT)
        @Suppress("DEPRECATION")
        assertEquals(KeyValuePair.TYPE_INT, KvCodec.TYPE_INT)
        assertEquals(KeyValuePair.TYPE_LONG, KvCodec.TYPE_LONG)
        assertEquals(KeyValuePair.TYPE_STRING, KvCodec.TYPE_STRING)
        assertEquals(KeyValuePair.TYPE_STRING_SET, KvCodec.TYPE_STRING_SET)
    }

    // ---- golden bytes ----

    @Test
    fun boolean_isOneByte() {
        assertArrayEquals(bytes(1), KvCodec.encodeBoolean(true))
        assertArrayEquals(bytes(0), KvCodec.encodeBoolean(false))
        assertTrue(KvCodec.decodeBoolean(bytes(1)))
        assertTrue(!KvCodec.decodeBoolean(bytes(0)))
        // Any non-zero byte reads as true, as the old reader behaved.
        assertTrue(KvCodec.decodeBoolean(bytes(0x7F)))
    }

    @Test
    fun float_isFourBigEndianBytes() {
        // 1.5f == 0x3FC00000
        assertArrayEquals(bytes(0x3F, 0xC0, 0x00, 0x00), KvCodec.encodeFloat(1.5f))
        assertEquals(1.5f, KvCodec.decodeFloat(bytes(0x3F, 0xC0, 0x00, 0x00)))
        assertEquals(-0.25f, KvCodec.decodeFloat(KvCodec.encodeFloat(-0.25f)))
        assertTrue(KvCodec.decodeFloat(KvCodec.encodeFloat(Float.NaN)).isNaN())
    }

    @Test
    fun int_isFourBigEndianBytes() {
        assertArrayEquals(bytes(0x01, 0x02, 0x03, 0x04), KvCodec.encodeInt(0x01020304))
        assertArrayEquals(bytes(0xFF, 0xFF, 0xFF, 0xFE), KvCodec.encodeInt(-2))
        assertEquals(Int.MIN_VALUE, KvCodec.decodeInt(KvCodec.encodeInt(Int.MIN_VALUE)))
        assertEquals(Int.MAX_VALUE, KvCodec.decodeInt(KvCodec.encodeInt(Int.MAX_VALUE)))
    }

    @Test
    fun long_isEightBigEndianBytes() {
        assertArrayEquals(
            bytes(0, 0, 0, 0, 0, 0, 0, 1), KvCodec.encodeLong(1L)
        )
        assertArrayEquals(
            bytes(0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFE),
            KvCodec.encodeLong(-2L)
        )
        assertEquals(Long.MIN_VALUE, KvCodec.decodeLong(KvCodec.encodeLong(Long.MIN_VALUE)))
        assertEquals(Long.MAX_VALUE, KvCodec.decodeLong(KvCodec.encodeLong(Long.MAX_VALUE)))
    }

    @Test
    fun string_isRawUtf8() {
        // 中 = E4 B8 AD, 文 = E6 96 87; no length prefix, no terminator.
        assertArrayEquals(
            bytes(0xE4, 0xB8, 0xAD, 0xE6, 0x96, 0x87),
            KvCodec.encodeString("中文")
        )
        assertEquals("中文", KvCodec.decodeString(bytes(0xE4, 0xB8, 0xAD, 0xE6, 0x96, 0x87)))
        assertEquals("", KvCodec.decodeString(ByteArray(0)))
    }

    // ---- string set ----

    @Test
    fun stringSet_lengthPrefixCountsUtf8Bytes() {
        // "中文" is 2 characters but 6 UTF-8 bytes; the prefix must say 6.
        val encoded = KvCodec.encodeStringSet(linkedSetOf("ab", "中文"))
        assertArrayEquals(
            bytes(
                0, 0, 0, 2, 'a'.code, 'b'.code,
                0, 0, 0, 6, 0xE4, 0xB8, 0xAD, 0xE6, 0x96, 0x87
            ),
            encoded
        )
        assertEquals(setOf("ab", "中文"), KvCodec.decodeStringSet(encoded))
    }

    @Test
    fun stringSet_roundTrips() {
        val cases = listOf(
            emptySet(),
            setOf(""),
            setOf("only"),
            setOf("节点一", "节点二", "plain", ""),
        )
        for (case in cases) {
            assertEquals(case, KvCodec.decodeStringSet(KvCodec.encodeStringSet(case)))
        }
        // An empty byte array is an empty set, not corruption.
        assertEquals(emptySet<String>(), KvCodec.decodeStringSet(ByteArray(0)))
    }

    @Test
    fun stringSet_legacyAsciiBytesStillParse() {
        // Written by the pre-2026-12-07 encoder, which prefixed the
        // character count. For ASCII that equals the byte count, so
        // old rows must keep reading.
        val legacy = bytes(
            0, 0, 0, 2, 'a'.code, 'b'.code,
            0, 0, 0, 1, 'c'.code
        )
        assertEquals(setOf("ab", "c"), KvCodec.decodeStringSet(legacy))
    }

    @Test
    fun stringSet_corruptBytesReturnNullNotThrow() {
        // Truncated length prefix.
        assertNull(KvCodec.decodeStringSet(bytes(0, 0)))
        // Negative length.
        assertNull(KvCodec.decodeStringSet(bytes(0xFF, 0xFF, 0xFF, 0xFF)))
        // Length runs past the end of the stream.
        assertNull(KvCodec.decodeStringSet(bytes(0, 0, 0, 5, 'a'.code, 'b'.code)))
        // A valid entry followed by trailing garbage.
        assertNull(
            KvCodec.decodeStringSet(
                bytes(0, 0, 0, 1, 'a'.code, 0, 0)
            )
        )
        // The old character-count encoder holding non-ASCII text:
        // prefix says 2, six UTF-8 bytes follow, the stream desyncs.
        // This is the 2026-12-07 crash shape; it must read as null so
        // the caller falls back to its default and rewrites the key.
        assertNull(
            KvCodec.decodeStringSet(
                bytes(0, 0, 0, 2, 0xE4, 0xB8, 0xAD, 0xE6, 0x96, 0x87)
            )
        )
    }

    // ---- long view / legacy int rows ----

    @Test
    fun longView_widensLegacyIntRows() {
        @Suppress("DEPRECATION")
        val intType = KeyValuePair.TYPE_INT
        assertEquals(-5L, KvCodec.decodeLongView(intType, KvCodec.encodeInt(-5)))
        assertEquals(
            Int.MAX_VALUE.toLong(),
            KvCodec.decodeLongView(intType, KvCodec.encodeInt(Int.MAX_VALUE))
        )
        assertEquals(
            1234567890123L,
            KvCodec.decodeLongView(KeyValuePair.TYPE_LONG, KvCodec.encodeLong(1234567890123L))
        )
        // Other types have no long view.
        assertNull(KvCodec.decodeLongView(KeyValuePair.TYPE_STRING, KvCodec.encodeString("7")))
        assertNull(KvCodec.decodeLongView(KeyValuePair.TYPE_UNINITIALIZED, ByteArray(0)))
    }

    @Test
    fun truncatedScalar_throwsLikeTheOldReader() {
        for (decode in listOf<(ByteArray) -> Any>(
            { KvCodec.decodeBoolean(it) },
            { KvCodec.decodeFloat(it) },
            { KvCodec.decodeInt(it) },
            { KvCodec.decodeLong(it) },
        )) {
            try {
                decode(ByteArray(0))
                fail("expected BufferUnderflowException")
            } catch (expected: BufferUnderflowException) {
                // expected
            }
        }
    }

    // ---- KeyValuePair wiring (no Android runtime calls) ----

    @Test
    fun keyValuePair_putAndTypedViewsAgree() {
        val bool = KeyValuePair("k").put(true)
        assertEquals(KeyValuePair.TYPE_BOOLEAN, bool.valueType)
        assertEquals(true, bool.boolean)
        assertNull(bool.string)
        assertNull(bool.long)

        val long = KeyValuePair("k").put(-42L)
        assertEquals(KeyValuePair.TYPE_LONG, long.valueType)
        assertEquals(-42L, long.long)

        @Suppress("DEPRECATION")
        val legacyInt = KeyValuePair("k").put(7)
        assertEquals(7L, legacyInt.long)

        val text = KeyValuePair("k").put("中文节点")
        assertEquals(KeyValuePair.TYPE_STRING, text.valueType)
        assertEquals("中文节点", text.string)

        val set = KeyValuePair("k").put(setOf("甲", "乙"))
        assertEquals(KeyValuePair.TYPE_STRING_SET, set.valueType)
        assertEquals(setOf("甲", "乙"), set.stringSet)

        // Re-putting restamps the type; the old view stops answering.
        val reused = KeyValuePair("k").put(true).put("now text")
        assertNull(reused.boolean)
        assertEquals("now text", reused.string)
    }
}
