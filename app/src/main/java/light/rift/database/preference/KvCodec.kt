package light.rift.database.preference

import java.nio.BufferUnderflowException

/**
 * Byte encoding for one stored preference value.
 *
 * This is the on-disk format of the `value` column, so it is frozen:
 * changing any of it would make existing installs (and old backups)
 * unreadable. The layout, per type code:
 *
 *  - boolean: a single byte, 1 for true and 0 for false;
 *  - float / int: 4 bytes, big-endian;
 *  - long: 8 bytes, big-endian;
 *  - string: the raw UTF-8 bytes, no length prefix;
 *  - string set: entries back to back, each a 4-byte big-endian length
 *    (the UTF-8 *byte* count) followed by that many UTF-8 bytes.
 *
 * Pure JVM on purpose (no Android types) so the format can be pinned
 * down by unit tests. Decoding a scalar from too few bytes throws
 * [BufferUnderflowException], as the previous ByteBuffer-based code
 * did; a malformed string set decodes to null instead of throwing, so
 * callers fall back to their default (see [decodeStringSet]).
 */
internal object KvCodec {

    const val TYPE_UNINITIALIZED = 0
    const val TYPE_BOOLEAN = 1
    const val TYPE_FLOAT = 2
    const val TYPE_INT = 3
    const val TYPE_LONG = 4
    const val TYPE_STRING = 5
    const val TYPE_STRING_SET = 6

    // ---- boolean ----

    fun encodeBoolean(value: Boolean): ByteArray =
        byteArrayOf(if (value) 1 else 0)

    fun decodeBoolean(bytes: ByteArray): Boolean {
        requireBytes(bytes, 1)
        return bytes[0].toInt() != 0
    }

    // ---- float ----

    fun encodeFloat(value: Float): ByteArray = encodeInt(value.toBits())

    fun decodeFloat(bytes: ByteArray): Float = Float.fromBits(decodeInt(bytes))

    // ---- int ----

    fun encodeInt(value: Int): ByteArray = ByteArray(4) { shift ->
        (value ushr (24 - shift * 8)).toByte()
    }

    fun decodeInt(bytes: ByteArray): Int {
        requireBytes(bytes, 4)
        var result = 0
        for (i in 0 until 4) {
            result = (result shl 8) or (bytes[i].toInt() and 0xFF)
        }
        return result
    }

    // ---- long ----

    fun encodeLong(value: Long): ByteArray = ByteArray(8) { shift ->
        (value ushr (56 - shift * 8)).toByte()
    }

    fun decodeLong(bytes: ByteArray): Long {
        requireBytes(bytes, 8)
        var result = 0L
        for (i in 0 until 8) {
            result = (result shl 8) or (bytes[i].toLong() and 0xFF)
        }
        return result
    }

    /**
     * Long view of a stored value. Rows written by the old int type
     * (code [TYPE_INT], 4 bytes) widen to long; anything that is
     * neither int nor long has no long view and yields null.
     */
    fun decodeLongView(valueType: Int, bytes: ByteArray): Long? = when (valueType) {
        TYPE_INT -> decodeInt(bytes).toLong()
        TYPE_LONG -> decodeLong(bytes)
        else -> null
    }

    // ---- string ----

    fun encodeString(value: String): ByteArray = value.toByteArray(Charsets.UTF_8)

    fun decodeString(bytes: ByteArray): String = String(bytes, Charsets.UTF_8)

    // ---- string set ----

    fun encodeStringSet(values: Set<String>): ByteArray {
        val encoded = values.map { encodeString(it) }
        val out = ByteArray(encoded.sumOf { 4 + it.size })
        var offset = 0
        for (entry in encoded) {
            // The prefix counts UTF-8 bytes, not characters. Writing the
            // character count (the pre-2026-12-07 bug) desynchronised the
            // stream for any non-ASCII entry and crashed the reader.
            encodeInt(entry.size).copyInto(out, offset)
            offset += 4
            entry.copyInto(out, offset)
            offset += entry.size
        }
        return out
    }

    /**
     * Parse a string set, or return null when the bytes are not a
     * well-formed sequence of length-prefixed entries: a truncated
     * length prefix, a negative length, or a length running past the
     * end all mean the stream is corrupt (notably sets written by the
     * old character-count encoder holding non-ASCII text). Null lets
     * the caller use its default and rewrite the key in the current
     * format; throwing here crashed subscription updates.
     *
     * All-ASCII sets written by the old encoder still parse, because
     * there the character count equalled the byte count. An empty
     * byte array is a valid empty set, not corruption.
     */
    fun decodeStringSet(bytes: ByteArray): Set<String>? {
        val result = HashSet<String>()
        var offset = 0
        while (offset < bytes.size) {
            if (bytes.size - offset < 4) return null
            val length = decodeInt(bytes.copyOfRange(offset, offset + 4))
            offset += 4
            if (length < 0 || length > bytes.size - offset) return null
            result.add(decodeString(bytes.copyOfRange(offset, offset + length)))
            offset += length
        }
        return result
    }

    private fun requireBytes(bytes: ByteArray, needed: Int) {
        if (bytes.size < needed) throw BufferUnderflowException()
    }
}
