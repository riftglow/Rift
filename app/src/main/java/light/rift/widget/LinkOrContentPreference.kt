package light.rift.widget

import android.content.Context
import android.net.Uri
import android.util.AttributeSet
import androidx.core.content.res.TypedArrayUtils
import androidx.core.widget.addTextChangedListener
import androidx.preference.EditTextPreference
import com.google.android.material.textfield.TextInputLayout
import light.rift.R
import light.rift.ktx.app
import light.rift.ktx.applyRiftCursor
import light.rift.ktx.readableMessage
import okhttp3.HttpUrl.Companion.toHttpUrl

/**
 * Live validation for a link-or-content field, as a pure decision: the
 * Android/OkHttp parsing is injected so every branch (including the
 * historical quirks below) is unit-testable on the JVM.
 *
 * Rules, unchanged from the original row:
 * - blank input and `content:` URIs are fine;
 * - plain `http:` shows the cleartext warning;
 * - a stray newline replaces the error text with "Unexpected new line"
 *   but does not by itself enable the error display (so an https value
 *   with a newline carries the text while staying visually clean —
 *   in practice OkHttp rejects such input before this point);
 * - anything unparsable shows the parser's own message.
 */
internal object LinkInputCheck {

    /**
     * What to apply to the input layout. [updateErrorText] is false when
     * the previous error text must be left untouched (only the enabled
     * flag changes), matching the original row.
     */
    data class Outcome(
        val errorText: String?,
        val updateErrorText: Boolean,
        val errorEnabled: Boolean,
    )

    private val clean = Outcome(errorText = null, updateErrorText = false, errorEnabled = false)

    fun evaluate(
        text: CharSequence?,
        uriScheme: (String) -> String?,
        httpScheme: (String) -> String,
        describeError: (Exception) -> String,
        cleartextWarning: String,
    ): Outcome {
        if (text.isNullOrBlank()) return clean
        val raw = text.toString()
        return try {
            if (uriScheme(raw) == "content") {
                clean
            } else {
                val isCleartext = "http".equals(httpScheme(raw), ignoreCase = true)
                var outcome = if (isCleartext) {
                    Outcome(cleartextWarning, updateErrorText = true, errorEnabled = true)
                } else {
                    clean
                }
                if (raw.contains("\n")) {
                    outcome = outcome.copy(
                        errorText = "Unexpected new line",
                        updateErrorText = true,
                    )
                }
                outcome
            }
        } catch (e: Exception) {
            Outcome(describeError(e), updateErrorText = true, errorEnabled = true)
        }
    }
}

/**
 * Edit-text preference for a value that may be a URL or a content URI.
 * While the dialog is open the input is validated live via
 * [LinkInputCheck]; the stored value is whatever the user typed.
 */
class LinkOrContentPreference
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

    init {
        dialogLayoutResource = R.layout.layout_urltest_preference_dialog
        setOnBindEditTextListener { field ->
            val linkLayout = field.rootView.findViewById<TextInputLayout>(R.id.input_layout)
            val validate: () -> Unit = {
                applyOutcome(
                    LinkInputCheck.evaluate(
                        text = field.text,
                        uriScheme = { raw -> Uri.parse(raw).scheme },
                        httpScheme = { raw -> raw.toHttpUrl().scheme },
                        describeError = { e -> e.readableMessage },
                        cleartextWarning = app.getString(R.string.cleartext_http_warning),
                    ),
                    linkLayout,
                )
            }
            validate()
            field.addTextChangedListener { validate() }
            // 长文本细光标（328）：订阅链接打开已横滚到尾、
            // 光标贴右缘，框架滚动定位发生在中央 DialogGlass
            // 最后一次钉光标之后，真机光标被换回/重绘成系统
            // 细样（其它短文本弹窗粗、正常）。只给这一处在
            // 打开/聚焦后 post 再钉一次粗光标，时机压到框架
            // 滚动定位之后；中央逻辑不动。
            field.post { field.applyRiftCursor() }
            field.setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) field.post { field.applyRiftCursor() }
            }
        }
    }

    private fun applyOutcome(outcome: LinkInputCheck.Outcome, linkLayout: TextInputLayout) {
        // 错误区常驻预留（312 复核）：此前出错才启用，打字
        // 中途弹窗长高跳变。无错误时文本清空、区域留空。
        // 错误图标禁用（2026-12-25）：只留框下错误文字，
        // 不为图标预留右内边距，链接尾后不再空一大截；
        // 与 DialogGlass 中央口径一致，这里再守一道时机。
        linkLayout.errorIconDrawable = null
        linkLayout.isErrorEnabled = true
        linkLayout.error = if (outcome.errorEnabled) {
            outcome.errorText
        } else {
            null
        }
    }
}
