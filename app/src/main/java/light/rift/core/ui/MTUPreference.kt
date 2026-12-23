package light.rift.core.ui

import android.content.Context
import android.util.AttributeSet
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.Toast
import androidx.preference.ListPreference
import androidx.preference.PreferenceViewHolder
import light.rift.R
import light.rift.ktx.RiftAlertDialogBuilder

/**
 * Parsing for a hand-typed MTU, as a pure decision: values inside
 * [MIN_MTU]..[MAX_MTU] are accepted; everything else — empty,
 * non-numeric, overlong (past Int range) or out of range — is
 * rejected as null so the caller can prompt instead of crashing
 * (the original row let [NumberFormatException] propagate and
 * silently dropped out-of-range values).
 */
internal object CustomMtuInput {

    /** Smallest accepted custom MTU. */
    const val MIN_MTU = 1000

    /** Largest accepted custom MTU. */
    const val MAX_MTU = 10000

    fun parse(text: String): Int? =
        text.trim().toIntOrNull()?.takeIf { it in MIN_MTU..MAX_MTU }
}

/**
 * MTU picker: a dropdown of presets whose summary always shows the current
 * value. Tapping opens Rift's glass choice menu (2026-12-21, with the
 * long-press help text kept as the menu header; see [openGlassChoice]).
 * Long-pressing the row opens a dialog to type a custom MTU, checked by
 * [CustomMtuInput]. Stored values and entries are unchanged.
 */
class MTUPreference
@JvmOverloads
constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = R.attr.dropdownPreferenceStyle,
) : ListPreference(context, attrs, defStyle, 0) {

    private val anchor = RowAnchor()

    init {
        setSummaryProvider { value.toString() }
        dialogLayoutResource = R.layout.layout_mtu_help
        // 专属行布局隔离回收池（见 preference_mtu_row.xml）：
        // 长按监听挂在行 view 上，行被回收给别的偏好时监听
        // 不会自动清，会在别的行上串行弹出自定义 MTU。
        layoutResource = R.layout.preference_mtu_row
    }

    override fun onClick() {
        openGlassChoice(anchor, header = context.getString(R.string.mtu_help)) {
            super.onClick()
        }
    }

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        anchor.bind(holder.itemView)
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
                val accepted = CustomMtuInput.parse(field.text.toString())
                if (accepted == null) {
                    Toast.makeText(
                        context,
                        context.getString(
                            R.string.mtu_invalid_range,
                            CustomMtuInput.MIN_MTU, CustomMtuInput.MAX_MTU,
                        ),
                        Toast.LENGTH_LONG,
                    ).show()
                    return@setPositiveButton
                }
                // Same path as a preset pick (see openGlassChoice):
                // callChangeListener first so the reload prompt fires,
                // and re-typing the current value is not a change.
                val newValue = accepted.toString()
                if (newValue != value && callChangeListener(newValue)) {
                    setValue(newValue)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
