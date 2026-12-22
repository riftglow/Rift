package light.rift.core.ui

import android.content.Context
import android.util.AttributeSet
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.preference.ListPreference
import androidx.preference.PreferenceViewHolder
import light.rift.R
import light.rift.ktx.RiftAlertDialogBuilder

/**
 * Parsing for a hand-typed MTU, as a pure decision: values inside
 * [MIN_MTU]..[MAX_MTU] are accepted, values outside are rejected
 * (null, silently ignored by the caller), and non-numeric input throws
 * [NumberFormatException] exactly as the original row did.
 */
internal object CustomMtuInput {

    /** Smallest accepted custom MTU. */
    const val MIN_MTU = 1000

    /** Largest accepted custom MTU. */
    const val MAX_MTU = 10000

    fun parse(text: String): Int? {
        val typed = text.toInt()
        return typed.takeIf { it in MIN_MTU..MAX_MTU }
    }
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
                    ?: return@setPositiveButton
                value = accepted.toString()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
