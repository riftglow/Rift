package light.rift.database.preference

import android.graphics.Typeface
import android.text.InputFilter
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.preference.EditTextPreference

/**
 * Small bind-time tweaks for the edit-text preferences used across the
 * settings screens: monospace rendering, cursor placement, and numeric
 * input flavours.
 */
object EditTextPreferenceModifiers {

    /** Put the cursor at the end of whatever text is already there. */
    private fun EditText.moveCursorToEnd() {
        setSelection(text.length)
    }

    /** Render the field in a monospace font (config / JSON text). */
    object Monospace : EditTextPreference.OnBindEditTextListener {
        override fun onBindEditText(editText: EditText) {
            editText.typeface = Typeface.MONOSPACE
        }
    }

    /** Long host lists: allow horizontal scrolling, start at the end. */
    object Hosts : EditTextPreference.OnBindEditTextListener {
        override fun onBindEditText(editText: EditText) {
            editText.setHorizontallyScrolling(true)
            editText.moveCursorToEnd()
        }
    }

    /** Port numbers: digits only, at most 5 characters, single line. */
    object Port : EditTextPreference.OnBindEditTextListener {
        private val lengthLimit = arrayOf(InputFilter.LengthFilter(5))

        override fun onBindEditText(editText: EditText) {
            editText.inputType = EditorInfo.TYPE_CLASS_NUMBER
            editText.filters = lengthLimit
            editText.setSingleLine()
            editText.moveCursorToEnd()
        }
    }

    /** One entry per line (mirror links): multi-line text input. */
    object Multiline : EditTextPreference.OnBindEditTextListener {
        override fun onBindEditText(editText: EditText) {
            editText.inputType = EditorInfo.TYPE_CLASS_TEXT or
                EditorInfo.TYPE_TEXT_FLAG_MULTI_LINE or
                EditorInfo.TYPE_TEXT_VARIATION_URI
            editText.setSingleLine(false)
            editText.minLines = 3
            editText.moveCursorToEnd()
        }
    }

    /** Plain numbers: digits only, single line. */
    object Number : EditTextPreference.OnBindEditTextListener {
        override fun onBindEditText(editText: EditText) {
            editText.inputType = EditorInfo.TYPE_CLASS_NUMBER
            editText.setSingleLine()
            editText.moveCursorToEnd()
        }
    }

    /** Number or a-b range (xmux max concurrency): digits and '-', single line. */
    object NumberRange : EditTextPreference.OnBindEditTextListener {
        override fun onBindEditText(editText: EditText) {
            // SIGNED 只为让数字键盘带 '-'，正负由保存校验管。
            editText.inputType = EditorInfo.TYPE_CLASS_NUMBER or
                EditorInfo.TYPE_NUMBER_FLAG_SIGNED
            editText.setSingleLine()
            editText.moveCursorToEnd()
        }
    }

}
