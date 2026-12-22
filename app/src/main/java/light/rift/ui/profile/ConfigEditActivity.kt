package light.rift.ui.profile

import android.annotation.SuppressLint
import android.content.DialogInterface
import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.ViewGroup.MarginLayoutParams
import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.core.content.ContextCompat
import androidx.core.widget.addTextChangedListener
import com.blacksquircle.ui.editorkit.insert
import com.blacksquircle.ui.editorkit.plugin.autoindent.autoIndentation
import com.blacksquircle.ui.editorkit.plugin.base.PluginSupplier
import com.blacksquircle.ui.editorkit.plugin.delimiters.highlightDelimiters
import com.blacksquircle.ui.editorkit.plugin.linenumbers.lineNumbers
import com.blacksquircle.ui.language.json.JsonLanguage
import light.rift.core.ui.Empty
import light.rift.core.ui.AlertDialogFragment
import light.rift.ktx.RiftAlertDialogBuilder
import light.rift.Key
import light.rift.R
import light.rift.database.DataStore
import light.rift.databinding.LayoutEditConfigBinding
import light.rift.ktx.readableMessage
import light.rift.ktx.toStringPretty
import light.rift.ui.ThemedActivity
import light.rift.ui.jsonEditorColorScheme
import light.rift.widget.ListListener
import light.rift.core.ui.ExtendedKeyboard
import org.json.JSONObject

class ConfigEditActivity : ThemedActivity() {

    var dirty = false
    var key = Key.SERVER_CONFIG
    var useConfigStore = false

    class UnsavedChangesDialogFragment : AlertDialogFragment<Empty, Empty>() {
        override fun AlertDialog.Builder.prepare(listener: DialogInterface.OnClickListener) {
            setTitle(R.string.unsaved_changes_prompt)
            setPositiveButton(R.string.yes) { _, _ ->
                (requireActivity() as ConfigEditActivity).saveAndExit()
            }
            setNegativeButton(R.string.no) { _, _ ->
                requireActivity().finish()
            }
            setNeutralButton(android.R.string.cancel, null)
        }
    }

    lateinit var binding: LayoutEditConfigBinding

    @SuppressLint("InlinedApi")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        intent?.extras?.apply {
            getString("key")?.let { key = it }
            getString("useConfigStore")?.let { useConfigStore = true }
        }

        binding = LayoutEditConfigBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.apply {
            setTitle(R.string.config_settings)
            setDisplayHomeAsUpEnabled(true)
            setHomeAsUpIndicator(R.drawable.ic_navigation_close)
        }

        setupEditor()
        setupActionButtons()
        setupExtendedKeyboard()

        val keyboardContainer = findViewById<LinearLayout>(R.id.keyboard_container)
        installKeyboardInsetsHandler(keyboardContainer)

        ViewCompat.setOnApplyWindowInsetsListener(binding.root, ListListener)
    }

    private fun setupEditor() {
        val night = resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        binding.editor.apply {
            language = JsonLanguage()
            // 同步源码 JSON 新样式（290）：浅色高对比高亮、当前行
            // 高亮、括号匹配、自动缩进/补括号引号；行号自绘栏。
            colorScheme = jsonEditorColorScheme(night)
            plugins(PluginSupplier.create {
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
            // 同自定义配置源码（289）：普通多行回车换行，
            // FORCE_ASCII + 英文 hint 尽量英文，不用密码
            // variation（触发小米安全键盘、回车不换行）。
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
            if (useConfigStore) {
                setTextContent(DataStore.configurationStore.getString(key) ?: "")
            } else {
                setTextContent(DataStore.profileCacheStore.getString(key) ?: "")
            }
            addTextChangedListener {
                if (!dirty) {
                    dirty = true
                    DataStore.dirty = true
                }
            }
        }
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
    }

    private fun setupActionButtons() {
        binding.actionTab.setOnClickListener {
            runQuietly { binding.editor.insert(binding.editor.tab()) }
        }
        binding.actionUndo.setOnClickListener {
            runQuietly { binding.editor.undo() }
        }
        binding.actionRedo.setOnClickListener {
            runQuietly { binding.editor.redo() }
        }
        binding.actionFormat.setOnClickListener {
            formatText()?.let {
                binding.editor.setTextContent(it)
            }
        }
    }

    private fun setupExtendedKeyboard() {
        val extendedKeyboard = findViewById<ExtendedKeyboard>(R.id.extended_keyboard)
        extendedKeyboard.setKeyListener { char ->
            runQuietly { binding.editor.insert(char) }
        }
        // 符号栏暖白深字（同源码页），不再深底。
        extendedKeyboard.keyTextColor =
            ContextCompat.getColor(this, R.color.color_rift_icon)
        extendedKeyboard.setHasFixedSize(true)
        extendedKeyboard.submitList("{},:_\"".map { it.toString() })
        extendedKeyboard.setBackgroundColor(
            ContextCompat.getColor(this, R.color.color_rift_primary)
        )
    }

    /**
     * Lifts the keyboard container above the IME: the bottom margin follows the
     * visible IME height minus the system bar height, and drops back to zero
     * once the keyboard is hidden.
     */
    private fun installKeyboardInsetsHandler(container: LinearLayout) {
        ViewCompat.setOnApplyWindowInsetsListener(container) { v, windowInsets ->
            val imeInsets = windowInsets.getInsets(WindowInsetsCompat.Type.ime())
            val systemBarInsets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
            val imeVisible = windowInsets.isVisible(WindowInsetsCompat.Type.ime())
            v.updateLayoutParams<MarginLayoutParams> {
                // systemBar insets are applied to the bottom of the keyboard
                if (imeVisible) {
                    bottomMargin = imeInsets.bottom - systemBarInsets.bottom
                } else {
                    bottomMargin = 0
                }
            }

            WindowInsetsCompat.CONSUMED
        }
    }

    /** Editor actions must never crash the page: a failed edit is just skipped. */
    private inline fun runQuietly(block: () -> Unit) {
        try {
            block()
        } catch (_: Exception) {
        }
    }

    fun formatText(): String? {
        try {
            val txt = binding.editor.text.toString()
            if (txt.isBlank()) {
                return ""
            }
            return JSONObject(txt).toStringPretty()
        } catch (e: Exception) {
            RiftAlertDialogBuilder(this).setTitle(R.string.error_title)
                .setMessage(e.readableMessage).show()
            return null
        }
    }

    fun saveAndExit() {
        formatText()?.let {
            if (useConfigStore) {
                DataStore.configurationStore.putString(key, it)
            } else {
                DataStore.profileCacheStore.putString(key, it)
            }
            finish()
        }
    }

    override fun onBackPressed() {
        if (dirty) UnsavedChangesDialogFragment().apply { key() }
            .show(supportFragmentManager, null) else super.onBackPressed()
    }

    override fun onSupportNavigateUp(): Boolean {
        // Same unsaved-changes check as onBackPressed (M-8): the toolbar ✕
        // must not silently discard edits.
        if (dirty) {
            UnsavedChangesDialogFragment().apply { key() }
                .show(supportFragmentManager, null)
        } else if (!super.onSupportNavigateUp()) finish()
        return true
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.profile_apply_menu, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.action_apply -> {
                saveAndExit()
                return true
            }
        }
        return super.onOptionsItemSelected(item)
    }
}
