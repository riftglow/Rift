package light.rift.ui

import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.Toast
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.MarginLayoutParams
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.core.graphics.ColorUtils
import androidx.core.widget.addTextChangedListener
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.blacksquircle.ui.editorkit.insert
import com.blacksquircle.ui.editorkit.plugin.autoindent.autoIndentation
import com.blacksquircle.ui.editorkit.plugin.base.PluginSupplier
import com.blacksquircle.ui.editorkit.plugin.delimiters.highlightDelimiters
import com.blacksquircle.ui.editorkit.plugin.linenumbers.lineNumbers
import com.blacksquircle.ui.language.json.JsonLanguage
import light.rift.R
import light.rift.bg.proto.CoreConfigValidator
import light.rift.bg.proto.CustomConfigVerdict
import light.rift.core.ui.ExtendedKeyboard
import light.rift.database.DataStore
import light.rift.databinding.LayoutCustomConfigBinding
import light.rift.fmt.CustomConfigDocument
import light.rift.fmt.CustomConfigItems
import light.rift.fmt.JsonPasteCheck
import light.rift.ktx.RiftAlertDialogBuilder
import light.rift.ktx.getColorAttr
import light.rift.ktx.onMainDispatcher
import light.rift.ktx.runOnDefaultDispatcher
import light.rift.ktx.toStringPretty
import org.json.JSONObject

/**
 * 自定义配置页（2026-12-21 夜批①）：胶囊分段「常用项 | 源码
 * JSON」，同一份 `DataStore.globalCustomConfig`。常用项只收
 * 设置页没有的项（清单见 CustomConfigItems），每项读写 JSON
 * 子树；源码页是原 JSON 编辑器。未知字段不动，怪形状行置灰
 * 「已在源码中自定义」。保存先过 JSON 解析、再过核心校验
 * （CoreConfigValidator.validateCustomConfig），不过不保存、
 * 当场明示。清空砖红二次确认、确认即落盘。
 */
class CustomConfigActivity : ThemedActivity() {

    private lateinit var binding: LayoutCustomConfigBinding

    /** 进页时已存文本，判脏与清空后刷新基准。 */
    private var originalText: String = ""

    /** 常用项工作文档；存量 JSON 不合法时为 null（整页置灰）。 */
    private var document: CustomConfigDocument? = null

    /** 源码被手改过且尚未同步回文档。 */
    private var sourceEdited = false

    /** 程序同步编辑器文本时抑制 text watcher 误判手改。 */
    private var syncingEditor = false

    /** 撤销/重做恢复大段文本不算粘贴，抑制粘贴校验。 */
    private var suppressPasteCheck = false

    private var showingSource = false
    private var inputSheetShowing = false
    private var saving = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = LayoutCustomConfigBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.apply {
            setTitle(R.string.custom_config)
            setDisplayHomeAsUpEnabled(true)
            setHomeAsUpIndicator(R.drawable.ic_navigation_close)
        }

        // 旋转/进程重建恢复未保存编辑（270 审核）：不恢复的话
        // 转个屏编辑静默全丢、也不提示。候选文本 + 基准 + 模式
        // 一起存，文档由候选重新解析（不合法则整页置灰同首进）。
        val restoredCandidate = savedInstanceState?.getString(KEY_CANDIDATE)
        originalText = savedInstanceState?.getString(KEY_ORIGINAL)
            ?: DataStore.globalCustomConfig
        document = CustomConfigItems.parse(restoredCandidate ?: originalText)

        setupSegment()
        setupEditor()
        binding.clearCard.setOnClickListener { confirmClear() }
        if (restoredCandidate != null) {
            syncEditor(restoredCandidate)
            sourceEdited = savedInstanceState?.getBoolean(KEY_SOURCE_EDITED) ?: false
        }
        refreshCommonRows()
        showMode(source = savedInstanceState?.getBoolean(KEY_SHOWING_SOURCE) ?: false)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        val candidate = candidateText()
        // 超大配置不进 Bundle，防 TransactionTooLargeException
        // 把旋转本身变成崩溃；常规量级都覆盖得到。
        if (candidate.length <= 100_000 && originalText.length <= 100_000) {
            outState.putString(KEY_CANDIDATE, candidate)
            outState.putString(KEY_ORIGINAL, originalText)
            outState.putBoolean(KEY_SOURCE_EDITED, sourceEdited)
            outState.putBoolean(KEY_SHOWING_SOURCE, showingSource)
        }
    }

    // ---- 分段与模式切换 ----

    private fun setupSegment() {
        binding.segmentCommon.setOnClickListener { showMode(source = false) }
        binding.segmentSource.setOnClickListener { showMode(source = true) }
    }

    private fun showMode(source: Boolean) {
        if (source && !showingSource) {
            // 进源码：文档是准的就把编辑器刷成文档文本。
            document?.let { syncEditor(it.toJsonText()) }
        }
        if (!source && showingSource && sourceEdited) {
            // 回常用项：源码手改先解析回文档；不合法则文档置空、
            // 整页置灰 + 横幅，源码文本保留待修/待保存校验拦截。
            val parsed = CustomConfigItems.parse(binding.editor.text.toString())
            document = parsed
            if (parsed != null) {
                sourceEdited = false
                syncEditor(parsed.toJsonText())
            }
            refreshCommonRows()
        }
        showingSource = source
        binding.commonScroll.visibility = if (source) View.GONE else View.VISIBLE
        binding.sourceContainer.visibility = if (source) View.VISIBLE else View.GONE
        styleSegment(binding.segmentCommon, selected = !source)
        styleSegment(binding.segmentSource, selected = source)
    }

    private fun styleSegment(view: TextView, selected: Boolean) {
        view.setBackgroundResource(
            if (selected) R.drawable.bg_custom_config_segment_selected else 0
        )
        view.setTextColor(
            ContextCompat.getColor(
                this,
                if (selected) R.color.color_rift_icon else R.color.color_rift_secondary_text,
            )
        )
        view.typeface = if (selected) {
            android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        } else {
            android.graphics.Typeface.DEFAULT
        }
    }

    // ---- 源码编辑器（与 ConfigEditActivity 同套） ----

    private fun setupEditor() {
        binding.editor.apply {
            language = JsonLanguage()
            // 浅色高对比高亮（287 按设计图）：原默认 Darcula
            // 深底配色套在暖白底上，括号/逗号近乎隐身。白天
            // 暖白卡配深炭符号+焦糖键名+苔藓绿字符串，夜间
            // 黑卡配暖白字同色系，不再一律深色主题。
            colorScheme = jsonEditorColorScheme(
                resources.configuration.uiMode and
                    Configuration.UI_MODE_NIGHT_MASK ==
                    Configuration.UI_MODE_NIGHT_YES
            )
            plugins(PluginSupplier.create {
                // 行号改自绘栏（288，见 EditorGutterView）：插件
                // 行号在 2.6.0 真机字号放大挤叠、被卡片裁半截；
                // 这里只留当前行高亮，行号栏独立贴左。
                lineNumbers {
                    lineNumbers = false
                    highlightCurrentLine = true
                }
                highlightDelimiters()
                autoIndentation {
                    autoIndentLines = true
                    autoCloseBrackets = true
                    autoCloseQuotes = true
                }
            })
            // 英文键盘（289 查因）：288 的 VISIBLE_PASSWORD
            // 虽切英文，却触发小米安全键盘且回车被当确认、
            // 不换行。改普通多行文本（回车必换行）+
            // FORCE_ASCII + 英文 hintLocales 尽量切英文，
            // 不再用任何密码 variation。聚焦时 restartInput
            // 兜底，防切模式回来沿用上一字段的中文布局。
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_FLAG_FORCE_ASCII or
                EditorInfo.IME_FLAG_NO_EXTRACT_UI
            if (android.os.Build.VERSION.SDK_INT >= 24) {
                imeHintLocales = android.os.LocaleList(
                    java.util.Locale.US
                )
            }
            setOnFocusChangeListener { view, hasFocus ->
                if (hasFocus) {
                    (getSystemService(INPUT_METHOD_SERVICE)
                        as? android.view.inputmethod.InputMethodManager)
                        ?.restartInput(view)
                }
            }
            setHorizontallyScrolling(true)
            setTextContent(originalText)
            addTextChangedListener {
                if (!syncingEditor) sourceEdited = true
            }
            addTextChangedListener(pasteWatcher)
        }
        // 自绘行号栏（288）：字号与编辑器同 px，颜色随昼夜
        // 与 jsonEditorColorScheme 的 gutter 三色一致。
        val night = resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        binding.editorGutter.apply {
            setTextSizePx(binding.editor.textSize)
            if (night) {
                setColors(
                    Color.parseColor("#8A9BA8"),
                    Color.parseColor("#E8A33D"),
                    Color.parseColor("#3A3A3A"),
                )
            } else {
                setColors(
                    Color.parseColor("#A79E8F"),
                    Color.parseColor("#B45309"),
                    Color.parseColor("#E7E2DA"),
                )
            }
            bind(binding.editor)
        }
        binding.actionTab.setOnClickListener {
            runQuietly { binding.editor.insert(binding.editor.tab()) }
        }
        binding.actionUndo.setOnClickListener {
            suppressPasteCheck = true
            try {
                runQuietly { binding.editor.undo() }
            } finally {
                suppressPasteCheck = false
            }
        }
        binding.actionRedo.setOnClickListener {
            suppressPasteCheck = true
            try {
                runQuietly { binding.editor.redo() }
            } finally {
                suppressPasteCheck = false
            }
        }
        binding.actionFormat.setOnClickListener {
            formatSourceText()?.let { syncEditor(it) }
        }
        val keyboard = findViewById<ExtendedKeyboard>(R.id.extended_keyboard)
        // 符号栏暖白深字（287）：原深藏青底+黑图标糊成一片。
        keyboard.keyTextColor = ContextCompat.getColor(this, R.color.color_rift_icon)
        keyboard.setKeyListener { char -> runQuietly { binding.editor.insert(char) } }
        keyboard.setHasFixedSize(true)
        keyboard.submitList("{},:_\"".map { it.toString() })
        keyboard.setBackgroundColor(
            ContextCompat.getColor(this, R.color.color_rift_primary)
        )
        // 键盘容器抬到 IME 上方（同 ConfigEditActivity）。
        ViewCompat.setOnApplyWindowInsetsListener(binding.keyboardContainer) { v, insets ->
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime())
            v.updateLayoutParams<MarginLayoutParams> {
                bottomMargin = if (imeVisible) ime.bottom - bars.bottom else 0
            }
            WindowInsetsCompat.CONSUMED
        }
    }

    /**
     * 粘贴校验（287）：大段插入后判整份合法性——合法自动
     * 格式化（粘贴片段缩进常乱），带全角符号或不合法只
     * Toast 明示、不吞不改，用户自己修，保存还有正式校验。
     */
    private val pasteWatcher = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun afterTextChanged(s: Editable?) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
            if (syncingEditor || suppressPasteCheck || s == null || count <= 0) return
            val inserted = s.subSequence(start, start + count).toString()
            val fullText = s.toString()
            val verdict = JsonPasteCheck.check(inserted, fullText)
            if (verdict == JsonPasteCheck.Verdict.NOT_PASTE) return
            // watcher 里不能改文本，post 到下一帧处理。
            binding.editor.post {
                if (isFinishing || isDestroyed) return@post
                // post 间隔内又改了文本：旧判定作废，不拿旧结论
                // 处理新文本。
                if (binding.editor.text.toString() != fullText) return@post
                when (verdict) {
                    JsonPasteCheck.Verdict.VALID -> {
                        // 静默格式化：轻量判定放行的尾随逗号等
                        // JSONObject 仍会拒，降级 Toast 不弹窗。
                        val formatted = try {
                            JSONObject(fullText).toStringPretty()
                        } catch (_: Exception) {
                            null
                        }
                        if (formatted == null) {
                            Toast.makeText(
                                this@CustomConfigActivity,
                                R.string.custom_config_paste_invalid,
                                Toast.LENGTH_LONG,
                            ).show()
                        } else if (formatted != fullText) {
                            // 整段替换走 Editable，不用
                            // setTextContent 清撤销栈，粘贴可撤销。
                            val cursor = binding.editor.selectionStart
                            syncingEditor = true
                            try {
                                binding.editor.text.replace(
                                    0, binding.editor.text.length, formatted,
                                )
                            } finally {
                                syncingEditor = false
                            }
                            binding.editor.setSelection(
                                cursor.coerceIn(0, formatted.length)
                            )
                            sourceEdited = true
                        }
                    }
                    JsonPasteCheck.Verdict.FULL_WIDTH -> Toast.makeText(
                        this@CustomConfigActivity,
                        R.string.custom_config_paste_full_width,
                        Toast.LENGTH_LONG,
                    ).show()
                    JsonPasteCheck.Verdict.INVALID -> Toast.makeText(
                        this@CustomConfigActivity,
                        R.string.custom_config_paste_invalid,
                        Toast.LENGTH_LONG,
                    ).show()
                    JsonPasteCheck.Verdict.NOT_PASTE -> Unit
                }
            }
        }
    }

    private inline fun runQuietly(block: () -> Unit) {
        try {
            block()
        } catch (_: Exception) {
        }
    }

    private fun syncEditor(text: String) {
        syncingEditor = true
        try {
            binding.editor.setTextContent(text)
        } finally {
            syncingEditor = false
        }
    }

    /**
     * 非法 JSON 报错（288）：中文说法 + 「知道了」按钮，
     * 不再把 JSONObject 英文原文（Expected literal value…）
     * 无按钮弹窗甩给用户。原文里带 character N 时译成
     * 「第 N 个字符附近」帮定位，其余细节不露。
     */
    private fun showJsonInvalid(e: Exception) {
        val position = JsonPasteCheck.errorPosition(e.message)
        val message = if (position != null) {
            getString(R.string.custom_config_json_invalid_at, position)
        } else {
            getString(R.string.custom_config_json_invalid)
        }
        RiftAlertDialogBuilder(this).setTitle(R.string.error_title)
            .setMessage(message)
            .setPositiveButton(R.string.got_it, null)
            .show()
    }

    /** 源码文本格式化；不合法弹窗明示并返回 null。 */
    private fun formatSourceText(): String? {
        val text = binding.editor.text.toString()
        if (text.isBlank()) return ""
        return try {
            JSONObject(text).toStringPretty()
        } catch (e: Exception) {
            showJsonInvalid(e)
            null
        }
    }

    // ---- 常用项行生成 ----

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun refreshCommonRows() {
        val doc = document
        binding.invalidBanner.visibility = if (doc == null) View.VISIBLE else View.GONE
        buildDnsCard(doc)
        buildTunCard(doc)
        buildCacheCard(doc)
        buildLogCard(doc)
    }

    /** 常用项改动后：同步源码页文本 + 刷新行状态。 */
    private fun onDocumentChanged() {
        document?.let { syncEditor(it.toJsonText()) }
        sourceEdited = false
        refreshCommonRows()
    }

    private fun groupTitle(parent: LinearLayout, titleRes: Int) {
        parent.addView(TextView(this).apply {
            setText(titleRes)
            textSize = 14f
            typeface = android.graphics.Typeface.create(
                "sans-serif-medium", android.graphics.Typeface.NORMAL,
            )
            setTextColor(getColorAttr(android.R.attr.textColorSecondary))
            setPadding(dp(16), dp(10), dp(16), dp(2))
        })
    }

    private fun divider(parent: LinearLayout) {
        parent.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1),
            ).apply { marginStart = dp(16); marginEnd = dp(16) }
            setBackgroundColor(ContextCompat.getColor(this@CustomConfigActivity, R.color.color_rift_card_stroke))
        })
    }

    private fun rowTexts(title: String, summary: String?): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addView(TextView(this@CustomConfigActivity).apply {
                text = title
                textSize = 15f
                setTextColor(getColorAttr(android.R.attr.textColorPrimary))
            })
            if (summary != null) {
                addView(TextView(this@CustomConfigActivity).apply {
                    text = summary
                    textSize = 12f
                    setTextColor(getColorAttr(android.R.attr.textColorSecondary))
                })
            }
        }

    private fun rowContainer(enabled: Boolean): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(52)
        setPadding(dp(16), dp(8), dp(16), dp(8))
        if (!enabled) alpha = 0.45f
    }

    /** 值行：左标题/摘要，右值 + ›。customized 时置灰不可点。 */
    private fun valueRow(
        parent: LinearLayout,
        titleRes: Int,
        summary: String?,
        valueText: String?,
        customized: Boolean,
        onClick: (View) -> Unit,
    ) {
        val row = rowContainer(enabled = !customized)
        row.addView(
            rowTexts(
                getString(titleRes),
                if (customized) getString(R.string.custom_config_customized) else summary,
            )
        )
        if (!customized && valueText != null) {
            row.addView(TextView(this).apply {
                text = valueText
                textSize = 14f
                setTextColor(getColorAttr(android.R.attr.textColorSecondary))
            })
            row.addView(TextView(this).apply {
                text = " ›"
                textSize = 14f
                setTextColor(getColorAttr(android.R.attr.textColorSecondary))
            })
        }
        if (!customized) {
            row.setBackgroundResource(getSelectableBackground())
            row.setOnClickListener { onClick(row) }
        }
        parent.addView(row)
    }

    private fun switchRow(
        parent: LinearLayout,
        titleRes: Int,
        summary: String?,
        checked: Boolean,
        customized: Boolean,
        onChange: (Boolean) -> Unit,
    ) {
        val row = rowContainer(enabled = !customized)
        row.addView(
            rowTexts(
                getString(titleRes),
                if (customized) getString(R.string.custom_config_customized) else summary,
            )
        )
        row.addView(SwitchCompat(this).apply {
            isChecked = checked
            isEnabled = !customized
            setOnCheckedChangeListener { _, isChecked -> onChange(isChecked) }
        })
        parent.addView(row)
    }

    private fun getSelectableBackground(): Int {
        val attrs = obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground))
        val res = attrs.getResourceId(0, 0)
        attrs.recycle()
        return res
    }

    private fun buildDnsCard(doc: CustomConfigDocument?) {
        val card = binding.cardDns
        card.removeAllViews()
        groupTitle(card, R.string.custom_config_group_dns)

        val hosts = doc?.hosts()
        val hostsEntries = (hosts as? CustomConfigItems.ItemState.Value)?.value
        valueRow(
            card, R.string.custom_config_hosts,
            summary = if (hostsEntries.isNullOrEmpty()) {
                getString(R.string.custom_config_hosts_summary)
            } else {
                getString(R.string.custom_config_hosts_count, hostsEntries.size)
            },
            valueText = getString(R.string.custom_config_manage),
            customized = hosts !is CustomConfigItems.ItemState.Value,
        ) { editHosts(hostsEntries ?: emptyList()) }
        divider(card)

        val cacheMode = doc?.dnsCacheMode()
        val mode = (cacheMode as? CustomConfigItems.ItemState.Value)?.value
        valueRow(
            card, R.string.custom_config_dns_cache,
            summary = null,
            valueText = getString(
                when (mode) {
                    CustomConfigItems.DnsCacheMode.OFF -> R.string.custom_config_dns_cache_off
                    CustomConfigItems.DnsCacheMode.INDEPENDENT ->
                        R.string.custom_config_dns_cache_independent
                    else -> R.string.custom_config_dns_cache_default
                }
            ),
            customized = cacheMode !is CustomConfigItems.ItemState.Value,
        ) { view -> editDnsCacheMode(view, mode) }
        divider(card)

        val capacity = doc?.dnsCacheCapacity()
        val capacityValue = (capacity as? CustomConfigItems.ItemState.Value)?.value
        valueRow(
            card, R.string.custom_config_dns_capacity,
            summary = capacityValue?.toString() ?: getString(R.string.custom_config_not_set),
            valueText = getString(R.string.custom_config_fill),
            customized = capacity !is CustomConfigItems.ItemState.Value,
        ) { editDnsCapacity(capacityValue) }
        divider(card)

        val ecs = doc?.dnsClientSubnet()
        val ecsValue = (ecs as? CustomConfigItems.ItemState.Value)?.value
        valueRow(
            card, R.string.custom_config_ecs,
            summary = ecsValue ?: getString(R.string.custom_config_not_set),
            valueText = getString(R.string.custom_config_fill),
            customized = ecs !is CustomConfigItems.ItemState.Value,
        ) { editEcs(ecsValue) }
    }

    private fun buildTunCard(doc: CustomConfigDocument?) {
        val card = binding.cardTun
        card.removeAllViews()
        groupTitle(card, R.string.custom_config_group_tun)

        val exclude = doc?.tunExcludeAddress()
        val excludeList = (exclude as? CustomConfigItems.ItemState.Value)?.value
        valueRow(
            card, R.string.custom_config_tun_exclude,
            summary = if (excludeList.isNullOrEmpty()) {
                getString(R.string.custom_config_tun_exclude_summary)
            } else {
                getString(R.string.custom_config_tun_exclude_count, excludeList.size)
            },
            valueText = getString(R.string.custom_config_manage),
            customized = exclude !is CustomConfigItems.ItemState.Value,
        ) { editTunExclude(excludeList ?: emptyList()) }
        divider(card)

        val udpTimeout = doc?.tunUdpTimeoutSeconds()
        val udpValue = (udpTimeout as? CustomConfigItems.ItemState.Value)?.value
        valueRow(
            card, R.string.custom_config_udp_timeout,
            summary = null,
            valueText = udpValue?.let { getString(R.string.custom_config_udp_timeout_value, it) }
                ?: getString(R.string.custom_config_dns_cache_default),
            customized = udpTimeout !is CustomConfigItems.ItemState.Value,
        ) { editUdpTimeout(udpValue) }
        divider(card)

        val strict = doc?.tunStrictRoute()
        switchRow(
            card, R.string.custom_config_strict_route,
            summary = getString(R.string.custom_config_strict_route_summary),
            checked = (strict as? CustomConfigItems.ItemState.Value)?.value ?: false,
            customized = strict !is CustomConfigItems.ItemState.Value,
        ) { enabled ->
            document?.setTunStrictRoute(enabled)
            onDocumentChanged()
        }
    }

    private fun buildCacheCard(doc: CustomConfigDocument?) {
        val card = binding.cardCache
        card.removeAllViews()
        groupTitle(card, R.string.custom_config_group_cache)

        val storeFakeIp = doc?.storeFakeIp()
        switchRow(
            card, R.string.custom_config_store_fakeip,
            summary = null,
            checked = (storeFakeIp as? CustomConfigItems.ItemState.Value)?.value ?: true,
            customized = storeFakeIp !is CustomConfigItems.ItemState.Value,
        ) { enabled ->
            document?.setStoreFakeIp(enabled)
            onDocumentChanged()
        }
        divider(card)

        val storeDns = doc?.storeDns()
        switchRow(
            card, R.string.custom_config_store_dns,
            summary = null,
            checked = (storeDns as? CustomConfigItems.ItemState.Value)?.value ?: true,
            customized = storeDns !is CustomConfigItems.ItemState.Value,
        ) { enabled ->
            document?.setStoreDns(enabled)
            onDocumentChanged()
        }
        divider(card)

        val ntp = doc?.ntp()
        val ntpValue = (ntp as? CustomConfigItems.ItemState.Value)?.value
        valueRow(
            card, R.string.custom_config_ntp,
            summary = when {
                ntpValue == null -> getString(R.string.custom_config_not_set)
                ntpValue.enabled -> ntpValue.server
                else -> getString(R.string.custom_config_ntp_disabled, ntpValue.server)
            },
            valueText = getString(R.string.custom_config_fill),
            customized = ntp !is CustomConfigItems.ItemState.Value,
        ) { editNtp(ntpValue) }
    }

    private fun buildLogCard(doc: CustomConfigDocument?) {
        val card = binding.cardLog
        card.removeAllViews()
        groupTitle(card, R.string.custom_config_group_log)

        val timestamp = doc?.logTimestamp()
        switchRow(
            card, R.string.custom_config_log_timestamp,
            summary = null,
            checked = (timestamp as? CustomConfigItems.ItemState.Value)?.value ?: false,
            customized = timestamp !is CustomConfigItems.ItemState.Value,
        ) { enabled ->
            document?.setLogTimestamp(enabled)
            onDocumentChanged()
        }
    }

    // ---- 填空弹窗 ----

    /**
     * 填写弹窗（290 改底部弹出，291 改浮卡，292 键盘联动）：
     * 开键盘时浮卡贴键盘上方随键盘一起升降、留 24dp 间距
     * 不贴键盘；关键盘后浮卡回屏幕中间（同其它编辑弹窗的
     * 居中位置），再开键盘又贴回上方。形态与其它编辑弹窗
     * 同一套逻辑——84% 屏宽（上限 380dp）左右留边距、18dp
     * 全圆角暖白玻璃卡，点卡外关闭。字段列表 + 红字错误行；
     * 校验不过不关弹窗、当场明示。onConfirm 返回错误文本，
     * null 表示成功关闭。
     */
    private fun inputDialog(
        titleRes: Int,
        fields: List<View>,
        onConfirm: () -> String?,
    ) {
        if (inputSheetShowing) return
        inputSheetShowing = true
        val night = resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        val textColor = if (night) 0xFFF3EDE4.toInt() else 0xFF2C2621.toInt()
        val secondary = ColorUtils.setAlphaComponent(textColor, 0xB3)
        // 玻璃判定与填充/描边口径同 DialogGlass：约 90% 真
        // 半透明 + 白高光内描边，玻璃关/低内存实色暖灰描边。
        val glass = DataStore.glassEffect &&
            (getSystemService(ACTIVITY_SERVICE)
                as? android.app.ActivityManager)?.isLowRamDevice != true
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(16))
            // 点卡内空白不穿透到外层关闭区（同其它弹窗点卡内不关）；
            // 只吞点击不抢焦点/无障碍（子控件照常可达）。
            isClickable = true
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            elevation = dp(8).toFloat()
            val fillBase = if (night) 0xFF171410.toInt() else 0xFFF7F3EC.toInt()
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(
                    ColorUtils.setAlphaComponent(
                        fillBase, if (glass) 0xE6 else 0xFF,
                    )
                )
                setStroke(
                    dp(1),
                    when {
                        glass && night ->
                            ColorUtils.setAlphaComponent(Color.WHITE, 0x33)
                        glass ->
                            ColorUtils.setAlphaComponent(Color.WHITE, 0xD9)
                        night ->
                            ColorUtils.setAlphaComponent(Color.WHITE, 0x2E)
                        else ->
                            ColorUtils.setAlphaComponent(0xFFCBB99F.toInt(), 0x73)
                    },
                )
            }
        }
        val titleView = TextView(this).apply {
            text = getString(titleRes)
            textSize = 17f
            setTextColor(textColor)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, 0, 0, dp(14))
        }
        container.addView(titleView)
        // 字段区可滚、按钮行钉在滚动区外：多行字段打到十几行
        // 或横屏/大字体时确定/取消仍够得着（审查高危）。
        val fieldColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        fields.forEach { field ->
            when (field) {
                is EditText -> styleSheetField(field, night, textColor)
                is SwitchCompat -> {
                    field.setTextColor(textColor)
                    field.setPadding(0, dp(8), 0, dp(8))
                }
            }
            fieldColumn.addView(field, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) })
        }
        val errorView = TextView(this).apply {
            textSize = 13f
            setTextColor(ContextCompat.getColor(this@CustomConfigActivity, R.color.color_rift_danger))
            visibility = View.GONE
            setPadding(0, 0, 0, dp(10))
        }
        fieldColumn.addView(errorView)
        // 字段区限高可收缩（291 审查中高）：高度被键盘上方
        // 空间/maxHeight cap 住时，滚动区先让位，标题与按钮
        // 行不被挤出卡外；上限随 wrapper 实际高动态算（见下
        // layout 监听），内容矮时不撑高。
        val fieldScroll = CappedNestedScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(fieldColumn)
        }
        container.addView(
            fieldScroll,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        val dialog = BottomSheetDialog(
            this, R.style.Theme_Rift_TransparentBottomSheetDialog,
        )
        val buttonRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        buttonRow.addView(Button(this).apply {
            text = getString(android.R.string.cancel)
            setTextColor(secondary)
            val ripple = android.util.TypedValue()
            theme.resolveAttribute(
                android.R.attr.selectableItemBackground, ripple, true,
            )
            setBackgroundResource(ripple.resourceId)
            stateListAnimator = null
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setOnClickListener { dialog.dismiss() }
        })
        buttonRow.addView(Button(this).apply {
            text = getString(android.R.string.ok)
            setTextColor(if (night) 0xFFE8B36A.toInt() else 0xFFA66A1F.toInt())
            background = android.graphics.drawable.StateListDrawable().apply {
                fun capsule(color: Int) = GradientDrawable().apply {
                    cornerRadius = dp(999).toFloat()
                    setColor(color)
                }
                addState(
                    intArrayOf(android.R.attr.state_pressed),
                    capsule(if (night) 0xFF3D2E1B.toInt() else 0xFFF6D29A.toInt()),
                )
                addState(
                    intArrayOf(),
                    capsule(if (night) 0xFF2A2113.toInt() else 0xFFFFEBD4.toInt()),
                )
            }
            stateListAnimator = null
            setPadding(dp(20), dp(8), dp(20), dp(8))
            setOnClickListener {
                val error = onConfirm()
                if (error == null) {
                    dialog.dismiss()
                } else {
                    errorView.text = error
                    errorView.visibility = View.VISIBLE
                }
            }
        })
        container.addView(buttonRow)
        // 浮卡外层：卡宽同其它编辑弹窗（84% 屏宽、上限
        // 380dp、下限口径同 DialogGlass.narrowDialog），居中
        // 左右留边距；底部垫 24dp 与键盘留间距（键盘收起时
        // 浮在导航栏上方同一间距）。点卡外关闭，同其它弹窗。
        val screenW = resources.displayMetrics.widthPixels
        val cardWidth = minOf((screenW * 0.84f).toInt(), dp(380))
            .coerceAtLeast(minOf(dp(300), screenW - dp(32)))
        val wrapper = FrameLayout(this).apply {
            // 顶部 12dp 给卡阴影/高度 cap 时留安全距，不贴顶边。
            setPadding(0, dp(12), 0, dp(24))
            setOnClickListener { dialog.dismiss() }
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            addView(
                container,
                FrameLayout.LayoutParams(
                    cardWidth,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM,
                ),
            )
        }
        // 窗口宽≠屏宽（分屏/折叠屏）时卡宽钳到 wrapper 内
        // 左右各留 16dp，不被两侧裁；wrapper 高变化（键盘
        // 升降/高度 cap）时重算字段区限高，按钮行始终在卡内。
        wrapper.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            if (v.width > 0) {
                val clamped = minOf(cardWidth, v.width - dp(32))
                    .coerceAtLeast(dp(200))
                val lp = container.layoutParams as FrameLayout.LayoutParams
                if (lp.width != clamped) {
                    lp.width = clamped
                    container.layoutParams = lp
                }
            }
            if (v.height > 0 && titleView.height > 0 &&
                buttonRow.height > 0
            ) {
                val budget = v.height - v.paddingTop - v.paddingBottom -
                    container.paddingTop - container.paddingBottom -
                    titleView.height - buttonRow.height
                val cap = budget.coerceAtLeast(dp(72))
                if (fieldScroll.capPx != cap) {
                    fieldScroll.capPx = cap
                    fieldScroll.requestLayout()
                }
            }
        }
        dialog.setContentView(wrapper)
        dialog.behavior.apply {
            state = BottomSheetBehavior.STATE_EXPANDED
            skipCollapsed = true
            isFitToContents = true
            // 输入型 sheet 不拖拽：免抢多行字段滚动/选区手势误关丢输入。
            isDraggable = false
            maxHeight = resources.displayMetrics.heightPixels * 72 / 100
        }
        dialog.setOnDismissListener { inputSheetShowing = false }
        // 显示前定遮罩/底色（同协议 sheet），滑入首帧不跳变；
        // adjustResize 让浮卡随键盘一起升降、间距不变。
        dialog.window?.apply {
            setBackgroundDrawable(
                android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
            )
            setDimAmount(if (night) 0.5f else 0.3f)
            decorView.background = null
            decorView.backgroundTintList = null
            setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE or
                    WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE,
            )
        }
        val clearSheetChrome = {
            dialog.findViewById<View>(
                com.google.android.material.R.id.design_bottom_sheet,
            )?.apply {
                background = null
                backgroundTintList = null
                elevation = 0f
            }
            var ancestor = container.parent as? View
            while (ancestor != null) {
                ancestor.background = null
                ancestor.backgroundTintList = null
                ancestor = ancestor.parent as? View
            }
        }
        clearSheetChrome()
        dialog.setOnShowListener { clearSheetChrome() }
        // 浮卡底部间距：键盘升起时 adjustResize 已把窗口底
        // 缩到键盘顶（键盘在导航栏上方），只垫 24dp 即卡与
        // 键盘的间距，再叠导航栏会变成 24+导航栏高；键盘
        // 收起时垫 24+导航栏，浮在三键导航上方同一间距。
        // 292 键盘联动、293 修触发：关键盘浮卡回屏幕中间、
        // 开键盘贴回键盘上方。sheet 本身仍底部锚定，居中靠
        // translationY 上移（改 gravity 居中不了——wrapper 高
        // 是内容高）；平移加在 design_bottom_sheet 上不加
        // container：container 上移出 wrapper 边界会被裁剪
        // 且点不到（292 审查高危），sheet 在全屏
        // CoordinatorLayout 内平移绘制/触摸都正常。
        // 292 用 ime insets 判键盘显隐，实机永不触发：
        // adjustResize + fitsSystemWindows 下窗口已被键盘
        // 顶缩，ime inset 恒报 0、isVisible 恒 false。293
        // 改测 decor 高度——键盘升起窗口变矮、收起变回
        // 全高，高度差超阈值即键盘在场。首次打开键盘自动
        // 升起，先见过键盘收起才居中，免得先闪中间再跳上方。
        val sheetView = dialog.findViewById<View>(
            com.google.android.material.R.id.design_bottom_sheet,
        )
        val decorView = dialog.window?.decorView
        var imeWasVisible = false
        var cardCentered = false
        var cardAnimating = false
        var animGen = 0
        var fullDecorH = 0
        var minDecorH = Int.MAX_VALUE
        var firstDecorH = 0
        var lastDecorH = 0
        var pendingCenter: Runnable? = null
        fun centerOffsetY(): Float {
            val sheet = sheetView ?: return 0f
            if (fullDecorH <= 0 || container.height <= 0) {
                return sheet.translationY
            }
            val loc = IntArray(2)
            container.getLocationInWindow(loc)
            val cardCenter = loc[1] + container.height / 2f
            // 窗口还在长回全高时 sheet 底锚会再下移剩余高度，
            // 目标平移先扣掉这段，动画结束正好落屏幕中间。
            val decorH = decorView?.height ?: fullDecorH
            return sheet.translationY +
                (fullDecorH / 2f - cardCenter) - (fullDecorH - decorH)
        }
        // 落定后贴正用当前 decor 高为中心：落定高度永久比
        // 历史最高矮一截（导航栏模式切换等）时预测公式会
        // 永久偏心，当前高度口径幂等贴正（293 审查 M2）。
        fun centerOffsetExactY(): Float {
            val sheet = sheetView ?: return 0f
            val decorH = decorView?.height ?: 0
            if (decorH <= 0 || container.height <= 0) {
                return sheet.translationY
            }
            val loc = IntArray(2)
            container.getLocationInWindow(loc)
            val cardCenter = loc[1] + container.height / 2f
            return sheet.translationY + (decorH / 2f - cardCenter)
        }
        fun animateCardTo(offsetY: Float) {
            val sheet = sheetView ?: return
            // 代际先递增再 cancel：cancel 同步触发旧动画
            // endAction，顺序反了旧回调会误贴正瞬跳（M1）。
            val gen = ++animGen
            sheet.animate().cancel()
            cardAnimating = true
            sheet.animate()
                .translationY(offsetY)
                .setDuration(220)
                .setInterpolator(
                    android.view.animation.DecelerateInterpolator()
                )
                .withEndAction {
                    if (gen == animGen) {
                        cardAnimating = false
                        // 窗口落定高度与预测有差时贴正中心。
                        if (cardCentered) {
                            sheet.translationY = centerOffsetExactY()
                        }
                    }
                }
                .start()
        }
        // 居中态走 behavior 隐藏滑动关闭时，translationY
        // 不随滑动清零会露一截再跳没（293 审查 M4）：隐藏
        // 滑动中按比例把平移收向 0，与滑出同步。
        var dismissBaseY: Float? = null
        dialog.behavior.addBottomSheetCallback(
            object : BottomSheetBehavior.BottomSheetCallback() {
                override fun onStateChanged(
                    bottomSheet: View, newState: Int,
                ) = Unit

                override fun onSlide(
                    bottomSheet: View, slideOffset: Float,
                ) {
                    val sheet = sheetView ?: return
                    val state = dialog.behavior.state
                    if (slideOffset < 0 &&
                        (state == BottomSheetBehavior.STATE_SETTLING ||
                            state == BottomSheetBehavior.STATE_HIDDEN)
                    ) {
                        val base = dismissBaseY
                            ?: sheet.translationY.also { dismissBaseY = it }
                        sheet.translationY = base * (1f + slideOffset)
                    } else if (slideOffset >= 0) {
                        dismissBaseY = null
                    }
                }
            }
        )
        decorView?.addOnLayoutChangeListener {
                _, _, top, _, bottom, _, _, _, _ ->
            val decorH = bottom - top
            if (decorH <= 0 || sheetView == null) {
                return@addOnLayoutChangeListener
            }
            if (firstDecorH == 0) firstDecorH = decorH
            val shrinking = lastDecorH > 0 &&
                decorH < lastDecorH - dp(8)
            lastDecorH = decorH
            if (decorH > fullDecorH) fullDecorH = decorH
            if (decorH < minDecorH) minDecorH = decorH
            val threshold = maxOf(dp(100), fullDecorH * 12 / 100)
            if (fullDecorH - decorH > threshold) {
                // 键盘在场：取消待居中；已居中则贴回键盘上方
                // （translation 归零，底锚随 adjustResize 升）。
                imeWasVisible = true
                pendingCenter?.let { container.removeCallbacks(it) }
                pendingCenter = null
                if (cardCentered) {
                    cardCentered = false
                    animateCardTo(0f)
                }
            } else if (!cardCentered && imeWasVisible) {
                // 关键盘：高度差跌破阈值即动画回中间（目标
                // 已扣窗口剩余生长，不等完全落定再动）。
                cardCentered = true
                animateCardTo(centerOffsetY())
            } else if (!cardCentered && !shrinking &&
                decorH > firstDecorH + threshold &&
                fullDecorH - minDecorH > threshold
            ) {
                // 首帧窗口已是键盘顶缩高、没见过键盘在场：
                // decor 长过首帧高+阈值才证明键盘已收（切
                // IME 面板再切回不会误触发，293 审查 M3），
                // 等高度稳定再居中，免得拿中间高度算错中心。
                pendingCenter?.let { container.removeCallbacks(it) }
                val scheduledH = decorH
                val task = Runnable {
                    pendingCenter = null
                    val nowH = decorView?.height ?: 0
                    if (!cardCentered && dialog.isShowing &&
                        container.isAttachedToWindow &&
                        nowH >= scheduledH - dp(16) &&
                        fullDecorH - nowH <= threshold
                    ) {
                        imeWasVisible = true
                        cardCentered = true
                        animateCardTo(centerOffsetExactY())
                    }
                }
                pendingCenter = task
                container.postDelayed(task, 90)
            } else if (cardCentered && !cardAnimating) {
                // 已居中时窗口尺寸变了（分屏/导航栏显隐）贴正。
                sheetView.translationY = centerOffsetExactY()
            }
            if (shrinking && pendingCenter != null) {
                // 高度在收缩（键盘重开）取消待居中，不续排。
                pendingCenter?.let { container.removeCallbacks(it) }
                pendingCenter = null
            }
        }
        ViewCompat.setOnApplyWindowInsetsListener(wrapper) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime())
            v.setPadding(
                0, dp(12), 0,
                dp(24) + if (imeVisible) 0 else bars.bottom,
            )
            insets
        }
        dialog.show()
        // 焦点进第一个输入框并带出键盘，sheet 随键盘一起上来。
        fields.filterIsInstance<EditText>().firstOrNull()?.let { field ->
            field.requestFocus()
            field.post {
                (getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)
                    ?.showSoftInput(field, InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }

    /** sheet 内输入框样式：半透明浅白底淡描边 + × 清空 + 英文键盘（同弹窗玻璃口径）。 */
    private fun styleSheetField(field: EditText, night: Boolean, textColor: Int) {
        field.background = GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            setColor(
                if (night) ColorUtils.setAlphaComponent(Color.WHITE, 0x14)
                else ColorUtils.setAlphaComponent(Color.WHITE, 0x66)
            )
            setStroke(
                dp(1),
                if (night) ColorUtils.setAlphaComponent(Color.WHITE, 0x2E)
                else ColorUtils.setAlphaComponent(Color.WHITE, 0x99),
            )
        }
        field.setPadding(dp(16), dp(12), dp(40), dp(12))
        if (field.inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE != 0) {
            // 多行字段限高内部滚，不把 sheet 顶出屏。
            field.maxHeight = dp(180)
            field.isVerticalScrollBarEnabled = true
        }
        field.setTextColor(textColor)
        field.setHintTextColor(ColorUtils.setAlphaComponent(textColor, 0x80))
        // 英文字段默认英文键盘：普通文本换 URI + 无联想，数字不动。
        val type = field.inputType
        if (type and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_TEXT &&
            type and InputType.TYPE_MASK_VARIATION ==
            InputType.TYPE_TEXT_VARIATION_NORMAL
        ) {
            val kept = type and InputType.TYPE_TEXT_FLAG_MULTI_LINE
            field.inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_URI or kept or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        // × 一键清空，有字才显示（同弹窗玻璃）。
        val icon = ContextCompat.getDrawable(this, R.drawable.ic_navigation_close)
            ?.mutate() ?: return
        icon.setTint(ColorUtils.setAlphaComponent(textColor, 0x80))
        icon.setBounds(0, 0, dp(18), dp(18))
        fun refresh() {
            field.setCompoundDrawablesRelative(
                null, null,
                if (field.text.isNullOrEmpty()) null else icon,
                null,
            )
        }
        field.addTextChangedListener { refresh() }
        field.setOnTouchListener { v, event ->
            val rtl = v.layoutDirection == View.LAYOUT_DIRECTION_RTL
            val inClear = if (rtl) event.x < dp(40) else event.x > v.width - dp(40)
            if (inClear && !field.text.isNullOrEmpty()) {
                if (event.action == MotionEvent.ACTION_UP) {
                    field.setText("")
                    field.setSelection(0)
                }
                true
            } else {
                false
            }
        }
        refresh()
    }

    private fun inputField(
        hintRes: Int,
        initial: String,
        inputType: Int = InputType.TYPE_CLASS_TEXT,
        multiline: Boolean = false,
    ): EditText = EditText(this).apply {
        setHint(hintRes)
        setText(initial)
        this.inputType = inputType or
            if (multiline) InputType.TYPE_TEXT_FLAG_MULTI_LINE else 0
        if (multiline) {
            minLines = 3
            gravity = Gravity.TOP
        } else {
            // 单行占位字防裁（288）：弹窗玻璃给右侧留 × 位，
            // 长 hint 末字曾被右缘裁掉半个。单行 + 省略号 +
            // 左右内边距，占位字再长也完整收尾。
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        setSelection(text.length)
    }

    private fun editHosts(current: List<CustomConfigItems.HostEntry>) {
        val field = inputField(
            R.string.custom_config_hosts_hint,
            current.joinToString("\n") { "${it.domain} ${it.ips.joinToString(" ")}" },
            multiline = true,
        )
        inputDialog(R.string.custom_config_hosts, listOf(field)) {
            val merged = linkedMapOf<String, MutableList<String>>()
            for (line in field.text.toString().lines()) {
                val trimmed = line.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
                val parts = trimmed.split(Regex("[\\s,]+")).filter { it.isNotEmpty() }
                val domain = parts.firstOrNull()?.lowercase()
                val ips = parts.drop(1)
                if (domain == null || !CustomConfigItems.isValidDomain(domain) ||
                    ips.isEmpty() || ips.any { !CustomConfigItems.isValidIp(it) }
                ) {
                    return@inputDialog getString(R.string.custom_config_invalid_line, trimmed)
                }
                merged.getOrPut(domain) { mutableListOf() }.addAll(ips)
            }
            document?.setHosts(
                merged.map { (domain, ips) ->
                    CustomConfigItems.HostEntry(domain, ips.distinct())
                }
            )
            onDocumentChanged()
            null
        }
    }

    private fun editDnsCacheMode(anchor: View, current: CustomConfigItems.DnsCacheMode?) {
        val modes = CustomConfigItems.DnsCacheMode.entries
        val labels = listOf(
            getString(R.string.custom_config_dns_cache_default),
            getString(R.string.custom_config_dns_cache_off),
            getString(R.string.custom_config_dns_cache_independent),
        )
        showGlassChoiceMenu(
            anchor, labels, modes.indexOf(current ?: CustomConfigItems.DnsCacheMode.DEFAULT),
            header = getString(R.string.custom_config_dns_cache),
        ) { index ->
            document?.setDnsCacheMode(modes[index])
            onDocumentChanged()
        }
    }

    private fun editDnsCapacity(current: Int?) {
        val field = inputField(
            R.string.custom_config_dns_capacity_hint,
            current?.toString() ?: "",
            InputType.TYPE_CLASS_NUMBER,
        )
        inputDialog(R.string.custom_config_dns_capacity, listOf(field)) {
            val text = field.text.toString().trim()
            if (text.isEmpty()) {
                document?.setDnsCacheCapacity(null)
            } else {
                // 核心 <1024 直接忽略，写进去等于假设置，当场拦。
                val value = text.toIntOrNull()
                if (value == null || value !in 1024..10_000_000) {
                    return@inputDialog getString(R.string.custom_config_invalid_value)
                }
                document?.setDnsCacheCapacity(value)
            }
            onDocumentChanged()
            null
        }
    }

    private fun editEcs(current: String?) {
        val field = inputField(R.string.custom_config_ecs_hint, current ?: "")
        inputDialog(R.string.custom_config_ecs, listOf(field)) {
            val text = field.text.toString().trim()
            if (text.isNotEmpty() &&
                !CustomConfigItems.isValidCidr(text, allowBareIp = true)
            ) {
                return@inputDialog getString(R.string.custom_config_invalid_line, text)
            }
            document?.setDnsClientSubnet(text.ifEmpty { null })
            onDocumentChanged()
            null
        }
    }

    private fun editTunExclude(current: List<String>) {
        val field = inputField(
            R.string.custom_config_tun_exclude_hint,
            current.joinToString("\n"),
            multiline = true,
        )
        inputDialog(R.string.custom_config_tun_exclude, listOf(field)) {
            val cidrs = mutableListOf<String>()
            for (line in field.text.toString().lines()) {
                val trimmed = line.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
                if (!CustomConfigItems.isValidCidr(trimmed)) {
                    return@inputDialog getString(R.string.custom_config_invalid_line, trimmed)
                }
                cidrs.add(trimmed)
            }
            document?.setTunExcludeAddress(cidrs.distinct())
            onDocumentChanged()
            null
        }
    }

    private fun editUdpTimeout(current: Int?) {
        val field = inputField(
            R.string.custom_config_udp_timeout_hint,
            current?.toString() ?: "",
            InputType.TYPE_CLASS_NUMBER,
        )
        inputDialog(R.string.custom_config_udp_timeout, listOf(field)) {
            val text = field.text.toString().trim()
            if (text.isEmpty()) {
                document?.setTunUdpTimeoutSeconds(null)
            } else {
                val value = text.toIntOrNull()
                if (value == null || value !in 1..86400) {
                    return@inputDialog getString(R.string.custom_config_invalid_value)
                }
                document?.setTunUdpTimeoutSeconds(value)
            }
            onDocumentChanged()
            null
        }
    }

    private fun editNtp(current: CustomConfigItems.NtpConfig?) {
        val serverField = inputField(
            R.string.custom_config_ntp_server_hint, current?.server ?: "",
        )
        val portField = inputField(
            R.string.custom_config_ntp_port_hint,
            current?.port?.toString() ?: "", InputType.TYPE_CLASS_NUMBER,
        )
        val intervalField = inputField(
            R.string.custom_config_ntp_interval_hint,
            current?.intervalMinutes?.toString() ?: "", InputType.TYPE_CLASS_NUMBER,
        )
        val enabledSwitch = SwitchCompat(this).apply {
            setText(R.string.enable)
            isChecked = current?.enabled ?: true
        }
        inputDialog(
            R.string.custom_config_ntp,
            listOf(serverField, portField, intervalField, enabledSwitch),
        ) {
            val server = serverField.text.toString().trim()
            if (server.isEmpty()) {
                document?.setNtp(null)
                onDocumentChanged()
                return@inputDialog null
            }
            if (!CustomConfigItems.isValidDomain(server) &&
                !CustomConfigItems.isValidIp(server)
            ) {
                return@inputDialog getString(R.string.custom_config_invalid_line, server)
            }
            val portText = portField.text.toString().trim()
            val port = if (portText.isEmpty()) null else portText.toIntOrNull()
            if (portText.isNotEmpty() && (port == null || port !in 1..65535)) {
                return@inputDialog getString(R.string.custom_config_invalid_value)
            }
            val intervalText = intervalField.text.toString().trim()
            val interval = if (intervalText.isEmpty()) null else intervalText.toIntOrNull()
            if (intervalText.isNotEmpty() && (interval == null || interval !in 1..10080)) {
                return@inputDialog getString(R.string.custom_config_invalid_value)
            }
            document?.setNtp(
                CustomConfigItems.NtpConfig(
                    server, port, interval, enabledSwitch.isChecked,
                )
            )
            onDocumentChanged()
            null
        }
    }

    // ---- 清空 / 保存 / 退出 ----

    private fun confirmClear() {
        val dialog = RiftAlertDialogBuilder(this)
            .setTitle(R.string.custom_config_clear)
            .setMessage(R.string.custom_config_clear_confirm)
            .setPositiveButton(R.string.yes) { _, _ ->
                // 清空确认即落盘（与编辑页删除同口径），不走 ✓。
                DataStore.globalCustomConfig = ""
                originalText = ""
                document = CustomConfigItems.parse("")
                sourceEdited = false
                syncEditor("")
                refreshCommonRows()
            }
            .setNegativeButton(R.string.no, null)
            .show()
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)
            .setTextColor(ContextCompat.getColor(this, R.color.color_rift_danger))
    }

    /** 当前候选文本：源码手改以编辑器为准，否则文档文本。 */
    private fun candidateText(): String =
        if (sourceEdited) binding.editor.text.toString()
        else document?.toJsonText() ?: binding.editor.text.toString()

    private fun isDirty(): Boolean {
        val candidate = candidateText().trim()
        val original = originalText.trim()
        if (candidate == original) return false
        // 仅格式差异（缩进/键序）不算改动。
        val candidateDoc = CustomConfigItems.parse(candidate)
        val originalDoc = CustomConfigItems.parse(original)
        if (candidateDoc != null && originalDoc != null) {
            return candidateDoc.root.toString() != originalDoc.root.toString()
        }
        return true
    }

    private fun saveAndExit() {
        if (saving) return
        val candidate = candidateText()
        val formatted = if (candidate.isBlank()) {
            ""
        } else {
            try {
                JSONObject(candidate).toStringPretty()
            } catch (e: Exception) {
                showJsonInvalid(e)
                return
            }
        }
        if (formatted.isBlank()) {
            DataStore.globalCustomConfig = ""
            finish()
            return
        }
        // 核心校验不过不保存：后台验，拒绝原文当场明示。
        // 基线也坏判未校验：明示没验成、由用户决定存不存，
        // 不静默放行当已校验。
        saving = true
        runOnDefaultDispatcher {
            val validation = CoreConfigValidator.validateCustomConfig(formatted)
            onMainDispatcher {
                saving = false
                if (isFinishing || isDestroyed) return@onMainDispatcher
                // 校验期间又改了或清了（270 审核）：以新状态为准，
                // 不拿旧候选覆盖清空/新编辑，也不误报旧拒绝原因。
                if (candidateText() != candidate) return@onMainDispatcher
                when (validation.verdict) {
                    CustomConfigVerdict.REJECTED ->
                        RiftAlertDialogBuilder(this@CustomConfigActivity)
                            .setTitle(R.string.error_title)
                            .setMessage(
                                getString(
                                    R.string.custom_config_core_rejected,
                                    validation.rejection.orEmpty(),
                                )
                            )
                            .setPositiveButton(R.string.got_it, null)
                            .show()
                    CustomConfigVerdict.UNVERIFIED ->
                        RiftAlertDialogBuilder(this@CustomConfigActivity)
                            .setTitle(R.string.error_title)
                            .setMessage(
                                getString(
                                    R.string.custom_config_not_validated,
                                    validation.rejection.orEmpty(),
                                )
                            )
                            .setPositiveButton(
                                R.string.custom_config_save_anyway
                            ) { _, _ ->
                                // 弹窗期间又改了就不存旧候选。
                                if (candidateText() == candidate) {
                                    DataStore.globalCustomConfig = formatted
                                    finish()
                                }
                            }
                            .setNegativeButton(android.R.string.cancel, null)
                            .show()
                    CustomConfigVerdict.ACCEPTED -> {
                        DataStore.globalCustomConfig = formatted
                        finish()
                    }
                }
            }
        }
    }

    private fun confirmExit() {
        if (!isDirty()) {
            finish()
            return
        }
        RiftAlertDialogBuilder(this)
            .setTitle(R.string.unsaved_changes_prompt)
            .setPositiveButton(R.string.yes) { _, _ -> saveAndExit() }
            .setNegativeButton(R.string.no) { _, _ -> finish() }
            .setNeutralButton(android.R.string.cancel, null)
            .show()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        confirmExit()
    }

    override fun onSupportNavigateUp(): Boolean {
        confirmExit()
        return true
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.profile_apply_menu, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == R.id.action_apply) {
            saveAndExit()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private companion object {
        const val KEY_CANDIDATE = "candidate"
        const val KEY_ORIGINAL = "original"
        const val KEY_SOURCE_EDITED = "sourceEdited"
        const val KEY_SHOWING_SOURCE = "showingSource"
    }
}

/**
 * 限高 NestedScrollView（291）：测量高不超过 [capPx]，内容
 * 矮时按内容高。常用项浮卡字段区用，高度受限时滚动区让位
 * 给标题/按钮行，不把按钮挤出卡外。
 */
private class CappedNestedScrollView(
    context: android.content.Context,
) : androidx.core.widget.NestedScrollView(context) {

    var capPx: Int = Int.MAX_VALUE

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val mode = MeasureSpec.getMode(heightMeasureSpec)
        val size = MeasureSpec.getSize(heightMeasureSpec)
        val capped = when {
            mode == MeasureSpec.UNSPECIFIED -> capPx
            size > capPx -> capPx
            else -> size
        }
        super.onMeasure(
            widthMeasureSpec,
            MeasureSpec.makeMeasureSpec(capped, MeasureSpec.AT_MOST),
        )
    }
}
