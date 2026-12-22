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

    /**
     * The menu can only be shown when every label has a stored value
     * behind it; mismatched entries/entryValues (broken XML) must go
     * through the platform fallback instead of a menu whose tail
     * picks silently do nothing.
     */
    fun canShow(
        entries: Array<CharSequence>?,
        entryValues: Array<CharSequence>?,
    ): Boolean = !entries.isNullOrEmpty() && entries.size == entryValues?.size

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
 * detached), no entries to show, or entries/entryValues lengths
 * disagree, [fallback] runs the platform behaviour instead of
 * silently doing nothing.
 */
internal fun ListPreference.openGlassChoice(
    anchor: RowAnchor,
    header: String? = null,
    // 点中当前值时的回调（默认无动作）：「选择配置…」这类动作型
    // 档位已是当前值时也要能再点开选择器换节点（295）。
    onSameValuePick: ((String) -> Unit)? = null,
    fallback: () -> Unit,
) {
    val row = anchor.attachedRow()
    val labels = entries
    val values = entryValues
    if (row == null || !GlassChoiceSelection.canShow(labels, values)) {
        fallback()
        return
    }
    // canShow above guarantees both are non-null and equal length.
    showGlassChoiceMenu(row, labels!!.toList(), findIndexOfValue(value), header) { index ->
        val newValue = GlassChoiceSelection.valueAt(values, index)
            ?: return@showGlassChoiceMenu
        if (!GlassChoiceSelection.shouldCommit(newValue, value)) {
            onSameValuePick?.invoke(newValue)
        } else if (callChangeListener(newValue)) {
            setValue(newValue)
        }
    }
}
