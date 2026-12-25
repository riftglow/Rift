package light.rift.database.preference

import android.graphics.Typeface
import android.text.InputFilter
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.preference.EditTextPreference

/**
 * Ready-made bind-time tweaks for the edit-text preferences on the
 * settings screens. Each entry is an
 * [EditTextPreference.OnBindEditTextListener] that shapes the dialog's
 * text field for one kind of value — a port, a host list, a block of
 * config text — so call sites just name the flavour they want.
 */
object EditTextPreferenceModifiers {

    /** Monospace rendering, for config / JSON text. */
    val Monospace = bind { it.typeface = Typeface.MONOSPACE }

    /** Long host lists: scroll sideways instead of wrapping, cursor at the end. */
    val Hosts = bind {
        it.setHorizontallyScrolling(true)
        it.cursorToEnd()
    }

    /** Port numbers: digits only, at most five of them, one line. */
    val Port = bind {
        it.inputType = EditorInfo.TYPE_CLASS_NUMBER
        it.filters = arrayOf(InputFilter.LengthFilter(5))
        it.setSingleLine()
        it.cursorToEnd()
    }

    /** One entry per line (mirror links): multi-line URI-flavoured text. */
    val Multiline = bind {
        it.inputType = EditorInfo.TYPE_CLASS_TEXT or
            EditorInfo.TYPE_TEXT_FLAG_MULTI_LINE or
            EditorInfo.TYPE_TEXT_VARIATION_URI
        it.setSingleLine(false)
        it.minLines = 3
        it.cursorToEnd()
    }

    /** Plain numbers: digit keyboard, one line. */
    val Number = bind {
        it.inputType = EditorInfo.TYPE_CLASS_NUMBER
        it.setSingleLine()
        it.cursorToEnd()
    }

    /** Decimal numbers (Sudoku padding rate): digit keyboard with a dot. */
    val Decimal = bind {
        it.inputType = EditorInfo.TYPE_CLASS_NUMBER or
            EditorInfo.TYPE_NUMBER_FLAG_DECIMAL
        it.setSingleLine()
        it.cursorToEnd()
    }

    /**
     * A number or an a-b range (xmux max concurrency). SIGNED only so
     * the digit keyboard offers '-'; whether the value makes sense is
     * checked when it is saved.
     */
    val NumberRange = bind {
        it.inputType = EditorInfo.TYPE_CLASS_NUMBER or
            EditorInfo.TYPE_NUMBER_FLAG_SIGNED
        it.setSingleLine()
        it.cursorToEnd()
    }

    private fun bind(tweak: (EditText) -> Unit) =
        EditTextPreference.OnBindEditTextListener { editText -> tweak(editText) }

    private fun EditText.cursorToEnd() {
        setSelection(text.length)
    }
}
