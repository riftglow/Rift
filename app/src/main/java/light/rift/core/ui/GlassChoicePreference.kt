package light.rift.core.ui

import android.view.View
import androidx.preference.ListPreference
import light.rift.ui.showGlassChoiceMenu
import java.lang.ref.WeakReference

/**
 * Shared plumbing for the list-style preference rows that open Rift's
 * glass choice menu instead of a system dialog/spinner popup
 * (SimpleMenuPreference, LongClickListPreference, MTUPreference).
 *
 * The row view a preference was last bound to is only held weakly: the
 * RecyclerView owns it and may recycle it at any time, so the menu is
 * anchored to it only while it is still attached to the window.
 */
internal class RowAnchor {

    private var rowRef: WeakReference<View>? = null

    fun bind(row: View) {
        rowRef = WeakReference(row)
    }

    /** The bound row, or null once it has left the window/been recycled. */
    fun attachedRow(): View? = rowRef?.get()?.takeIf { it.isAttachedToWindow }
}

/** Pure selection decisions for the glass choice menu, unit-tested. */
internal object GlassChoiceSelection {

    /** Stored value behind the tapped entry, null when out of range. */
    fun valueAt(entryValues: Array<CharSequence>?, index: Int): String? =
        entryValues?.getOrNull(index)?.toString()

    /**
     * Re-picking the current value is not a change: it must not fire the
     * change listener (the old Spinner/ListPreference behaviour).
     */
    fun shouldCommit(newValue: String, currentValue: String?): Boolean =
        newValue != currentValue
}

/**
 * Open the glass choice menu for this list preference. Stored values and
 * entries are untouched: a pick goes through [callChangeListener] first
 * and only then [setValue], exactly like the platform widgets did.
 *
 * When there is nothing sensible to anchor to (row not bound yet, row
 * detached) or no entries to show, [fallback] runs the platform
 * behaviour instead of silently doing nothing.
 */
internal fun ListPreference.openGlassChoice(
    anchor: RowAnchor,
    header: String? = null,
    fallback: () -> Unit,
) {
    val row = anchor.attachedRow()
    val labels = entries
    val values = entryValues
    if (row == null || labels.isNullOrEmpty() || values.isNullOrEmpty()) {
        fallback()
        return
    }
    showGlassChoiceMenu(row, labels.toList(), findIndexOfValue(value), header) { index ->
        val newValue = GlassChoiceSelection.valueAt(values, index)
            ?: return@showGlassChoiceMenu
        if (GlassChoiceSelection.shouldCommit(newValue, value) &&
            callChangeListener(newValue)
        ) {
            setValue(newValue)
        }
    }
}
