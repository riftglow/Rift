package light.rift.core.proxy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Pins [BindingCodec] conversions and [findField] lookup
 * (de-NekoBox stage 3, batch 282): cached forms and drop-on-mismatch
 * behaviour are exactly what the profile-edit screens had before.
 */
class BindingCodecTest {

    @Test
    fun decode_defaultsForMissingCache() {
        assertEquals("", BindingCodec.decode(Type.Text, null))
        assertEquals(0, BindingCodec.decode(Type.TextToInt, null))
        assertEquals(0, BindingCodec.decode(Type.TextToInt, "not-a-number"))
        assertEquals(0, BindingCodec.decode(Type.Int, null))
        assertEquals(false, BindingCodec.decode(Type.Bool, null))
    }

    @Test
    fun decode_values() {
        assertEquals("example.com", BindingCodec.decode(Type.Text, "example.com"))
        assertEquals(443, BindingCodec.decode(Type.TextToInt, "443"))
        assertEquals(8443, BindingCodec.decode(Type.Int, 8443))
        assertEquals(true, BindingCodec.decode(Type.Bool, true))
    }

    @Test
    fun textToDouble_emptyDefaultIllegalSentinel() {
        // Sudoku paddingRate (339): empty means unset, a
        // non-empty illegal value becomes the -1.0 sentinel
        // for validateBean to name, NaN passes through.
        assertEquals(0.0, BindingCodec.decode(Type.TextToDouble, null))
        assertEquals(0.0, BindingCodec.decode(Type.TextToDouble, ""))
        assertEquals(0.0, BindingCodec.decode(Type.TextToDouble, "  "))
        assertEquals(0.5, BindingCodec.decode(Type.TextToDouble, "0.5"))
        assertEquals(1.0, BindingCodec.decode(Type.TextToDouble, "1"))
        assertEquals(-1.0, BindingCodec.decode(Type.TextToDouble, "abc"))
        assertEquals(
            Double.NaN,
            BindingCodec.decode(Type.TextToDouble, "NaN"),
        )
        assertEquals(
            Type.Text to "0.5",
            BindingCodec.encode(Type.TextToDouble, 0.5),
        )
        assertEquals(
            Type.Text to "0",
            BindingCodec.encode(Type.TextToDouble, 0.0),
        )
        assertEquals(
            Type.Text to "0.0000001",
            BindingCodec.encode(Type.TextToDouble, 0.0000001),
        )
        assertNull(BindingCodec.encode(Type.TextToDouble, "0.5"))
        assertNull(BindingCodec.encode(Type.TextToDouble, 1))
        assertNull(BindingCodec.encode(Type.TextToDouble, null))
    }

    @Test
    fun decode_unknownTypeIsNull() {
        assertNull(BindingCodec.decode(99, "x"))
        assertNull(BindingCodec.decode(-1, null))
    }

    @Test
    fun encode_cacheKinds() {
        assertEquals(Type.Text to "a", BindingCodec.encode(Type.Text, "a"))
        // TextToInt stores as text, that is the whole point of the type.
        assertEquals(Type.Text to "443", BindingCodec.encode(Type.TextToInt, 443))
        assertEquals(Type.Int to 8443, BindingCodec.encode(Type.Int, 8443))
        assertEquals(Type.Bool to true, BindingCodec.encode(Type.Bool, true))
    }

    @Test
    fun encode_typeMismatchDropped() {
        assertNull(BindingCodec.encode(Type.Text, 443))
        assertNull(BindingCodec.encode(Type.TextToInt, "443"))
        assertNull(BindingCodec.encode(Type.Int, "8443"))
        assertNull(BindingCodec.encode(Type.Bool, 1))
        assertNull(BindingCodec.encode(Type.Text, null))
        assertNull(BindingCodec.encode(99, "a"))
    }

    private open class BaseBean {
        var inherited: String = "base"
    }

    private class ChildBean : BaseBean() {
        var port: Int = 443
    }

    @Test
    fun findField_privateAndInherited() {
        val bean = ChildBean()
        val port = findField(ChildBean::class.java, "port")
        assertNotNull(port)
        port!!.set(bean, 8443)
        assertEquals(8443, bean.port)
        val inherited = findField(ChildBean::class.java, "inherited")
        assertNotNull(inherited)
        assertEquals("base", inherited!!.get(bean))
        assertNull(findField(ChildBean::class.java, "noSuchField"))
    }
}
