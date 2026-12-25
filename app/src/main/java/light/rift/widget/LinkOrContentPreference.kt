package light.rift.widget

import android.content.Context
import android.net.Uri
import android.text.InputType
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

    /**
     * 保存前清理：去掉换行（粘贴带尾随/中间换行的链接最常见）
     * 再 trim。链接/content URI 里换行永远不是合法内容，
     * 原样存下会让订阅更新/测速拿着带换行的值去解析失败。
     */
    fun cleanForSave(raw: String?): String? =
        raw?.replace("\r", "")?.replace("\n", "")?.trim()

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
 * [LinkInputCheck]; the stored value is cleaned by
 * [LinkInputCheck.cleanForSave] (newlines removed, trimmed).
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

    // 组件层拦截保存：弹窗点确定走框架 setText，程序化写入
    // 也走这里，统一清理后再存，不靠各调用方记得 trim。
    override fun setText(text: String?) {
        super.setText(LinkInputCheck.cleanForSave(text))
    }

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
            // 长文本口径（329/330，审核后修正）：订阅链接与
            // 下载测速同走本组件。键盘保持 URI/英文（布局
            // textUri + 中央 applyEnglishInput），不再延后改回
            // 普通 text——光标粗细问题已降级，英文键盘优先。
            // paddingEnd 24dp 保留，clipToPadding 默认 true
            // 不动。330 去 singleLine：布局已改 maxLines=1，
            // 但中央 DialogGlass/EditTextPan 仍
            // setSingleLine(true) 回写，这里延后改回非
            // singleLine 口径（maxLines=1 + 横滚 + ltr），
            // 避开老单行横滚测量分支。setSingleLine(false)
            // 会重置 maxLines/横滚并给 inputType 加回
            // MULTI_LINE flag，须在其后重申并摘掉该 flag
            // （回车不换行，同中央 302）。
            // 竞态：中央上玻璃可能晚于一次延后（OnShow/
            // started/post 时序不定），单次 60ms 延后会被
            // 中央覆盖回去。故幂等 ensure + 多档重试 +
            // 全局布局观察：状态被中央改漂移就恢复，已对
            // 齐则直接返回不扰动编辑。观察随 detach 摘掉。
            val endPaddingPx =
                (24f * field.resources.displayMetrics.density + 0.5f).toInt()
            val ensureLinkFieldState = {
                val uriType = InputType.TYPE_CLASS_TEXT or
                    InputType.TYPE_TEXT_VARIATION_URI or
                    InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                val drifted = field.isSingleLine ||
                    field.paddingEnd != endPaddingPx ||
                    field.inputType != uriType ||
                    field.maxLines != 1
                if (drifted) {
                    val selectionStart = field.selectionStart
                    val selectionEnd = field.selectionEnd
                    if (field.isSingleLine) field.setSingleLine(false)
                    if (field.inputType != uriType) {
                        field.inputType = uriType
                        // 已聚焦时改 inputType 须重启输入法，
                        // URI/英文键盘才真正生效。
                        if (field.isFocused) {
                            (field.context.getSystemService(
                                Context.INPUT_METHOD_SERVICE
                            ) as? android.view.inputmethod.InputMethodManager)
                                ?.restartInput(field)
                        }
                    }
                    field.maxLines = 1
                    field.setHorizontallyScrolling(true)
                    field.textDirection =
                        android.view.View.TEXT_DIRECTION_LTR
                    field.setPaddingRelative(
                        field.paddingStart, field.paddingTop,
                        endPaddingPx, field.paddingBottom,
                    )
                    if (selectionStart >= 0 &&
                        selectionEnd >= selectionStart
                    ) {
                        field.setSelection(
                            selectionStart.coerceAtMost(field.text.length),
                            selectionEnd.coerceAtMost(field.text.length),
                        )
                    }
                    field.applyRiftCursor()
                }
            }
            // 多档重试盖住中央各时序（post/OnShow/started）。
            for (delayMs in longArrayOf(60, 250, 600)) {
                field.postDelayed(ensureLinkFieldState, delayMs)
            }
            val layoutObserver =
                android.view.ViewTreeObserver.OnGlobalLayoutListener {
                    ensureLinkFieldState()
                }
            field.viewTreeObserver.addOnGlobalLayoutListener(layoutObserver)
            field.addOnAttachStateChangeListener(
                object : android.view.View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(
                        v: android.view.View
                    ) = Unit

                    override fun onViewDetachedFromWindow(
                        v: android.view.View
                    ) {
                        v.viewTreeObserver
                            .removeOnGlobalLayoutListener(layoutObserver)
                        v.removeOnAttachStateChangeListener(this)
                    }
                }
            )
            // 不覆盖 TextInputLayout 的焦点监听（它靠它切
            // 标签/框体状态）：先取原监听，链式调用后再做
            // 自己的恢复。
            val originalFocusListener = field.onFocusChangeListener
            field.setOnFocusChangeListener { view, hasFocus ->
                originalFocusListener?.onFocusChange(view, hasFocus)
                if (hasFocus) field.postDelayed(ensureLinkFieldState, 60)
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
