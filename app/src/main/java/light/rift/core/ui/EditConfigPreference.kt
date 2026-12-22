package light.rift.core.ui

import android.content.Context
import android.content.Intent
import android.util.AttributeSet
import androidx.preference.Preference
import light.rift.Key
import light.rift.R
import light.rift.database.DataStore
import light.rift.ktx.Logs
import light.rift.ktx.app
import light.rift.ui.CustomConfigActivity
import light.rift.ui.profile.ConfigEditActivity

/**
 * Summary text for a raw-config row, as a pure decision: an empty (or
 * whitespace-only) config reads as "not set", otherwise the summary is
 * the line count. A trailing newline counts as one more line, exactly
 * as the stored text splits.
 */
internal object ConfigSummaryText {

    fun of(
        config: String,
        notSetText: CharSequence,
        linesText: (Int) -> CharSequence,
    ): CharSequence =
        if (config.isBlank()) notSetText else linesText(config.split('\n').size)
}

/**
 * Preference row that opens the raw-config editor. Its summary shows how
 * many lines the current config has, or "not set" when it is empty.
 * [useConfigStore] switches the row to read/write a named config in the
 * configuration store instead of the active server config.
 */
class EditConfigPreference
@JvmOverloads
constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = androidx.preference.R.attr.preferenceStyle,
    defStyleRes: Int = 0,
) : Preference(context, attrs, defStyleAttr, defStyleRes) {

    init {
        intent = Intent(context, ConfigEditActivity::class.java)
    }

    /** Data-store key holding the config this row edits. */
    var configKey = Key.SERVER_CONFIG

    /** True when [configKey] lives in the configuration store. */
    var useConfigStore = false

    /** Point this row at a named config inside the configuration store. */
    fun useConfigStore(key: String) {
        try {
            configKey = key
            useConfigStore = true
            intent = intent!!.apply {
                putExtra("useConfigStore", "1")
                putExtra("key", key)
            }
        } catch (e: Exception) {
            Logs.w(e)
        }
    }

    /**
     * 全局自定义配置行（2026-12-21 夜批①）：进双模式页
     * （常用项 | 源码 JSON），不再直达纯 JSON 编辑器。
     * 摘要仍按存量文本行数显示。
     */
    fun useGlobalCustomConfig() {
        configKey = Key.GLOBAL_CUSTOM_CONFIG
        useConfigStore = true
        intent = Intent(context, CustomConfigActivity::class.java)
    }

    override fun getSummary(): CharSequence = ConfigSummaryText.of(
        readConfig(),
        notSetText = app.resources.getString(androidx.preference.R.string.not_set),
        linesText = { lines -> app.resources.getString(R.string.lines, lines) },
    )

    private fun readConfig(): String {
        val stored = if (useConfigStore) {
            DataStore.configurationStore.getString(configKey)
        } else {
            DataStore.serverConfig
        }
        return stored ?: ""
    }

    public override fun notifyChanged() {
        super.notifyChanged()
    }
}
