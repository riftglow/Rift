package light.rift.core.ui

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.preference.ListPreference
import androidx.preference.PreferenceViewHolder
import light.rift.ktx.RiftAlertDialogBuilder
import light.rift.R
import light.rift.ui.showGlassChoiceMenu
import java.lang.ref.WeakReference

/**
 * MTU picker: a dropdown of presets whose summary always shows the current
 * value. Long-pressing the row opens a dialog to type a custom MTU; values
 * outside 1000–10000 are silently rejected, and a non-numeric entry throws
 * exactly as before.
 */
class MTUPreference
@JvmOverloads
constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = R.attr.dropdownPreferenceStyle,
) : ListPreference(context, attrs, defStyle, 0) {

    companion object {
        /** Smallest accepted custom MTU. */
        private const val MIN_MTU = 1000

        /** Largest accepted custom MTU. */
        private const val MAX_MTU = 10000
    }

    private var anchorRef: WeakReference<View>? = null

    init {
        setSummaryProvider { value.toString() }
        dialogLayoutResource = R.layout.layout_mtu_help
    }

    /**
     * 预设选择改玻璃下拉（2026-12-21，同 SimpleMenuPreference）：
     * 长按自定义的帮助文案作菜单标题保留，不再弹系统白框
     * 对话框。存值/entries 不变；回退条件同 LongClick 版。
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
        showGlassChoiceMenu(
            anchor, entries.toList(), findIndexOfValue(value),
            header = context.getString(R.string.mtu_help),
        ) { index ->
            val newValue = entryValues.getOrNull(index)?.toString()
                ?: return@showGlassChoiceMenu
            if (newValue != value && callChangeListener(newValue)) {
                setValue(newValue)
            }
        }
    }

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        anchorRef = WeakReference(holder.itemView)
        holder.itemView.setOnLongClickListener {
            showCustomMtuDialog()
            true
        }
    }

    private fun showCustomMtuDialog() {
        val field = EditText(context).apply {
            inputType = EditorInfo.TYPE_CLASS_NUMBER
            setText(preferenceDataStore?.getString(key, "") ?: "")
        }
        RiftAlertDialogBuilder(context)
            .setTitle("MTU")
            .setView(field)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val typed = field.text.toString().toInt()
                if (typed < MIN_MTU || typed > MAX_MTU) return@setPositiveButton
                value = typed.toString()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

}
