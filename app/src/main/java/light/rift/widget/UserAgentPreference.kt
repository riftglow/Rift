package light.rift.widget

import android.content.Context
import android.util.AttributeSet
import androidx.core.content.res.TypedArrayUtils
import androidx.preference.EditTextPreference
import light.rift.R
import light.rift.ktx.USER_AGENT

/**
 * Summary decision for the User-Agent row: a blank override means the
 * built-in agent is what actually goes out, so that is what the summary
 * shows; the stored summary is only consulted for a real override.
 */
internal object UserAgentSummaryText {

    fun of(
        text: CharSequence?,
        fallback: CharSequence,
        storedSummary: () -> CharSequence?,
    ): CharSequence? =
        if (text.isNullOrBlank()) fallback else storedSummary()
}

/**
 * User-Agent override field. When the user leaves it blank the summary
 * shows the app's built-in [USER_AGENT] instead of an empty value.
 */
class UserAgentPreference
@JvmOverloads
constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = TypedArrayUtils.getAttr(
        context, R.attr.editTextPreferenceStyle, android.R.attr.editTextPreferenceStyle,
    ),
    defStyleRes: Int = 0,
) : EditTextPreference(context, attrs, defStyle, defStyleRes) {

    public override fun notifyChanged() {
        super.notifyChanged()
    }

    override fun getSummary(): CharSequence? =
        UserAgentSummaryText.of(text, USER_AGENT) { super.getSummary() }
}
