package light.rift.core.proxy

import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import light.rift.database.DataStore
import light.rift.ktx.Logs
import java.lang.reflect.Field

/** Cache encoding of one bound field; values are persisted in call sites, never renumber. */
object Type {
    const val Text = 0
    const val TextToInt = 1
    const val Int = 2
    const val Bool = 3

    /** Double field edited as text (Sudoku paddingRate, 339). */
    const val TextToDouble = 4
}

/**
 * Pure type conversion between a bean field value and its cached form
 * (de-NekoBox stage 3). The profile cache is stringly typed for some
 * rows, so each [Type] pins exactly which Kotlin type crosses in each
 * direction; anything else is dropped, as before.
 */
object BindingCodec {

    /** Cached raw value -> field value, or null for an unknown [type]. */
    fun decode(type: Int, raw: Any?): Any? = when (type) {
        Type.Text -> raw as? String ?: ""
        Type.TextToInt -> (raw as? String)?.toIntOrNull() ?: 0
        Type.Int -> raw as? Int ?: 0
        Type.Bool -> raw as? Boolean ?: false
        // Empty means unset (0.0); a non-empty illegal value
        // becomes the -1.0 sentinel so validateBean names it
        // instead of silently saving the default. "NaN"
        // parses to NaN and is likewise left for validation.
        Type.TextToDouble -> {
            val text = (raw as? String)?.trim().orEmpty()
            if (text.isEmpty()) 0.0 else text.toDoubleOrNull() ?: -1.0
        }
        else -> null
    }

    /**
     * Field value -> (cache kind, value to store), or null when the
     * value's type does not match [type] and must be discarded.
     * Cache kind is one of [Type.Text]/[Type.Int]/[Type.Bool] — note
     * [Type.TextToInt]/[Type.TextToDouble] store as text.
     */
    fun encode(type: Int, value: Any?): Pair<Int, Any>? = when (type) {
        Type.Text -> (value as? String)?.let { Type.Text to it }
        Type.TextToInt -> (value as? Int)?.let { Type.Text to it.toString() }
        Type.Int -> (value as? Int)?.let { Type.Int to it }
        Type.Bool -> (value as? Boolean)?.let { Type.Bool to it }
        // Locale-independent, no trailing zeros, no scientific
        // notation in the edit box; NaN/Infinity keep their
        // literal form so decode round-trips them to validation.
        Type.TextToDouble -> (value as? Double)?.let {
            Type.Text to if (it.isFinite()) {
                java.math.BigDecimal.valueOf(it)
                    .stripTrailingZeros().toPlainString()
            } else {
                it.toString()
            }
        }
        else -> null
    }
}

/** 沿继承链找字段（含私有）：Kotlin 属性的 backing field 是私有的，Class.getField 只找公开字段。 */
internal fun findField(clazz: Class<*>, name: String): Field? {
    var current: Class<*>? = clazz
    while (current != null) {
        // Only "not on this class" is expected; anything else
        // (SecurityException and friends) must fail loud, not be
        // mistaken for a missing field and silently skipped.
        val field = try {
            current.getDeclaredField(name)
        } catch (_: NoSuchFieldException) {
            null
        }
        if (field != null) return field.apply { isAccessible = true }
        current = current.superclass
    }
    return null
}

/**
 * Binds one preference row to one bean field through the profile
 * cache: [fromCache] loads the cached value into the bean,
 * [writeToCache] stores the bean's value back. A missing field is a
 * logged no-op, never a crash; [disable] rows are skipped entirely.
 */
class PreferenceBinding(
    val type: Int = Type.Text,
    var fieldName: String,
    var bean: Any? = null,
    var pf: PreferenceFragmentCompat? = null
) {
    var cacheName = fieldName
    var disable = false

    private val store get() = DataStore.profileCacheStore

    fun readStringFromCache(): String = store.getString(cacheName) ?: ""

    fun readBoolFromCache(): Boolean = store.getBoolean(cacheName, false)

    fun readIntFromCache(): Int = store.getInt(cacheName, 0)

    fun readStringToIntFromCache(): Int = store.getString(cacheName)?.toIntOrNull() ?: 0

    private fun beanField(): Field? {
        val target = bean ?: run {
            Logs.d("binding no bean: $fieldName")
            return null
        }
        val field = findField(target.javaClass, fieldName)
        if (field == null) Logs.d("binding no field: $fieldName")
        return field
    }

    private fun readCachedRaw(): Any? = when (type) {
        Type.Text, Type.TextToInt, Type.TextToDouble ->
            store.getString(cacheName)
        Type.Int -> store.getInt(cacheName, 0)
        Type.Bool -> store.getBoolean(cacheName, false)
        else -> null
    }

    fun fromCache() {
        if (disable) return
        val field = beanField() ?: return
        val value = BindingCodec.decode(type, readCachedRaw()) ?: return
        field.set(bean, value)
    }

    fun writeToCache() {
        if (disable) return
        val field = beanField() ?: return
        val (kind, value) = BindingCodec.encode(type, field.get(bean)) ?: return
        when (kind) {
            Type.Text -> store.putString(cacheName, value as String)
            Type.Int -> store.putInt(cacheName, value as Int)
            Type.Bool -> store.putBoolean(cacheName, value as Boolean)
        }
    }

    val preference by lazy {
        pf!!.findPreference<Preference>(cacheName)!!
    }
}
