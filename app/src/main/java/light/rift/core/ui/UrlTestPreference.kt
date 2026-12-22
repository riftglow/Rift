package light.rift.core.ui

import android.content.Context
import android.util.AttributeSet
import android.widget.EditText
import android.widget.LinearLayout
import androidx.core.content.res.TypedArrayUtils
import androidx.core.view.isVisible
import androidx.preference.EditTextPreference
import light.rift.R
import light.rift.database.DataStore

/**
 * Parsing for the connection-test concurrency box, as a pure decision:
 * blank, non-numeric, zero or negative input all fall back to
 * [DEFAULT_CONCURRENT]; anything else is taken as typed.
 */
internal object ConcurrentCountInput {

    const val DEFAULT_CONCURRENT = 5

    fun parse(text: String?): Int {
        val typed = text?.toIntOrNull()
        return if (typed == null || typed <= 0) DEFAULT_CONCURRENT else typed
    }
}

/**
 * Connection-test URL field with a second input for the concurrency level.
 * The concurrency box is shown inside the same dialog; when the dialog is
 * accepted its value is saved via [ConcurrentCountInput].
 */
class UrlTestPreference
@JvmOverloads
constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = TypedArrayUtils.getAttr(
        context, R.attr.editTextPreferenceStyle,
        android.R.attr.editTextPreferenceStyle,
    ),
    defStyleRes: Int = 0,
) : EditTextPreference(context, attrs, defStyleAttr, defStyleRes) {

    /** The concurrency input inside the open dialog, if one is open. */
    var concurrent: EditText? = null

    init {
        dialogLayoutResource = R.layout.layout_urltest_preference_dialog
        setOnBindEditTextListener { field ->
            val dialogRoot = field.rootView
            concurrent = dialogRoot.findViewById(R.id.edit_concurrent)
            concurrent?.setText(DataStore.connectionTestConcurrent.toString())
            dialogRoot.findViewById<LinearLayout>(R.id.concurrent_layout)?.isVisible = true
        }
        setOnPreferenceChangeListener { _, _ ->
            DataStore.connectionTestConcurrent =
                ConcurrentCountInput.parse(concurrent?.text?.toString())
            true
        }
    }
}
