package light.rift.core.ui

import android.content.Context
import android.util.AttributeSet
import android.view.View
import androidx.preference.ListPreference
import androidx.preference.PreferenceViewHolder
import light.rift.R
import light.rift.ui.showGlassChoiceMenu
import java.lang.ref.WeakReference

/**
 * A [ListPreference] that also reports long presses on its row, so screens
 * can offer a secondary action (for example a custom-value editor) without
 * adding another row. Without a listener, a long press is consumed and
 * does nothing.
 */
class LongClickListPreference
@JvmOverloads
constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = R.attr.dropdownPreferenceStyle,
) : ListPreference(context, attrs, defStyle, 0) {

    private var longClickListener: View.OnLongClickListener? = null
    private var anchorRef: WeakReference<View>? = null

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        anchorRef = WeakReference(holder.itemView)
        holder.itemView.setOnLongClickListener { view ->
            longClickListener?.onLongClick(view) ?: true
        }
    }

    /**
     * 单选改玻璃下拉（2026-12-21，同 SimpleMenuPreference）：
     * 不再弹 ListPreference 系统白框对话框。存值/entries 不变，
     * 选中走 callChangeListener 后 setValue；entries 为空或行
     * 未绑定回退原对话框。
     */
    override fun onClick() {
        val anchor = anchorRef?.get()
        val entries = entries
        val entryValues = entryValues
        if (anchor == null || !anchor.isAttachedToWindow ||
            entries.isNullOrEmpty() || entryValues.isNullOrEmpty()
        ) {
            super.onClick()
            return
        }
        showGlassChoiceMenu(anchor, entries.toList(), findIndexOfValue(value)) { index ->
            val newValue = entryValues.getOrNull(index)?.toString()
                ?: return@showGlassChoiceMenu
            if (newValue != value && callChangeListener(newValue)) {
                setValue(newValue)
            }
        }
    }

    /** Set the listener invoked on a long press of the row. */
    fun setOnLongClickListener(listener: View.OnLongClickListener) {
        longClickListener = listener
    }

}
