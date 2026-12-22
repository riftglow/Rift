package light.rift.ktx

import androidx.preference.PreferenceDataStore
import kotlin.reflect.KProperty

/**
 * Delegated-property access to a [PreferenceDataStore], so a setting
 * is declared once and then read/written like a plain field:
 *
 *     var mtu by store.stringToInt(Key.MTU) { 1400 }
 *
 * Each factory below binds one key of one shape. The default is a
 * lambda rather than a value so it can be computed at read time
 * (for example "the current group") and so mutable defaults are
 * never shared between reads. Reads of a missing key yield the
 * default; writes go straight to the store. Nothing is cached here:
 * another process may have written the key since the last read.
 */

/** A string key, defaulting to empty. */
fun PreferenceDataStore.string(
    name: String,
    defaultValue: () -> String = { "" },
): PreferenceProxy<String> = PreferenceProxy(name, defaultValue, ::getString, ::putString)

/** A boolean key, defaulting to false. */
fun PreferenceDataStore.boolean(
    name: String,
    defaultValue: () -> Boolean = { false },
): PreferenceProxy<Boolean> = PreferenceProxy(name, defaultValue, ::getBoolean, ::putBoolean)

/** An int key, defaulting to 0. */
fun PreferenceDataStore.int(
    name: String,
    defaultValue: () -> Int = { 0 },
): PreferenceProxy<Int> = PreferenceProxy(name, defaultValue, ::getInt, ::putInt)

/** A long key, defaulting to 0. */
fun PreferenceDataStore.long(
    name: String,
    defaultValue: () -> Long = { 0L },
): PreferenceProxy<Long> = PreferenceProxy(name, defaultValue, ::getLong, ::putLong)

/** A string-set key, defaulting to the empty set. */
fun PreferenceDataStore.stringSet(
    name: String,
    defaultValue: () -> Set<String> = { setOf() },
): PreferenceProxy<Set<String>> =
    PreferenceProxy(name, defaultValue, ::getStringSet, ::putStringSet)

/**
 * An int kept in a string row. Some keys predate typed storage (and
 * the settings UI edits them as text), so the number travels as its
 * decimal spelling; an unparseable stored string reads as the default
 * instead of failing.
 */
fun PreferenceDataStore.stringToInt(
    name: String,
    defaultValue: () -> Int = { 0 },
): PreferenceProxy<Int> = PreferenceProxy(
    name,
    defaultValue,
    read = { key, fallback -> getString(key, fallback.toString())?.toIntOrNull() ?: fallback },
    write = { key, value -> putString(key, value.toString()) },
)

/**
 * Like [stringToInt], but a non-positive value means "not set" and is
 * stored as an empty string, which reads back as the default.
 */
fun PreferenceDataStore.stringToIntIfExists(
    name: String,
    defaultValue: () -> Int = { 0 },
): PreferenceProxy<Int> = PreferenceProxy(
    name,
    defaultValue,
    read = { key, fallback -> getString(key, fallback.toString())?.toIntOrNull() ?: fallback },
    write = { key, value -> putString(key, if (value > 0) value.toString() else "") },
)

/** A long kept in a string row; see [stringToInt] for why. */
fun PreferenceDataStore.stringToLong(
    name: String,
    defaultValue: () -> Long = { 0L },
): PreferenceProxy<Long> = PreferenceProxy(
    name,
    defaultValue,
    read = { key, fallback -> getString(key, fallback.toString())?.toLongOrNull() ?: fallback },
    write = { key, value -> putString(key, value.toString()) },
)

/**
 * One typed key inside a [PreferenceDataStore], exposed as a
 * delegated property. [read] receives the key and the current default
 * and may return null only if the underlying store does, which the
 * factories above never let happen for a present default — hence the
 * non-null assertion on read, preserving the long-standing contract
 * that a delegated setting always yields a value.
 */
class PreferenceProxy<T>(
    val name: String,
    val defaultValue: () -> T,
    val read: (String, T) -> T?,
    val write: (String, T) -> Unit,
) {
    operator fun getValue(thisObj: Any?, property: KProperty<*>): T =
        read(name, defaultValue())!!

    operator fun setValue(thisObj: Any?, property: KProperty<*>, value: T) {
        write(name, value)
    }
}
