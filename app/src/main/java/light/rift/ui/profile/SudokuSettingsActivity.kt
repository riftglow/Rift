package light.rift.ui.profile

import android.os.Bundle
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.SwitchPreference
import light.rift.Key
import light.rift.R
import light.rift.core.ui.SimpleMenuPreference
import light.rift.database.preference.EditTextPreferenceModifiers
import light.rift.fmt.sudoku.SudokuBean
import light.rift.fmt.sudoku.sudokuMaskPlaintextHint
import light.rift.fmt.sudoku.sudokuV2DefaultsOnServerKeyFilled
import light.rift.ktx.applyDefaultValues
import light.rift.core.proxy.PreferenceBinding
import light.rift.core.proxy.PreferenceBindingManager
import light.rift.core.proxy.Type
import light.rift.database.DataStore

class SudokuSettingsActivity : ProfileSettingsActivity<SudokuBean>() {

    override fun createEntity() = SudokuBean().applyDefaultValues()

    private val pbm = PreferenceBindingManager()
    private val name = pbm.add(PreferenceBinding(Type.Text, "name"))
    private val serverAddress = pbm.add(PreferenceBinding(Type.Text, "serverAddress"))
    private val serverPort = pbm.add(PreferenceBinding(Type.TextToInt, "serverPort"))
    private val key = pbm.add(PreferenceBinding(Type.Text, "key"))
    private val serverKey = pbm.add(PreferenceBinding(Type.Text, "serverKey"))
    private val aeadMethod = pbm.add(PreferenceBinding(Type.Text, "aeadMethod"))
    private val tableType = pbm.add(PreferenceBinding(Type.Text, "tableType"))
    private val customTable = pbm.add(PreferenceBinding(Type.Text, "customTable"))
    private val customTables = pbm.add(PreferenceBinding(Type.Text, "customTables"))
    private val paddingMin = pbm.add(PreferenceBinding(Type.TextToInt, "paddingMin"))
    private val paddingMax = pbm.add(PreferenceBinding(Type.TextToInt, "paddingMax"))
    private val paddingRate =
        pbm.add(PreferenceBinding(Type.TextToDouble, "paddingRate"))
    private val udpMode = pbm.add(PreferenceBinding(Type.Text, "udpMode"))
    private val conns = pbm.add(PreferenceBinding(Type.TextToInt, "conns"))
    private val enablePureDownlink =
        pbm.add(PreferenceBinding(Type.Bool, "enablePureDownlink"))
    private val multiplex = pbm.add(PreferenceBinding(Type.Text, "multiplex"))
    private val httpmaskDisable =
        pbm.add(PreferenceBinding(Type.Bool, "httpmaskDisable"))
    private val httpmaskMode = pbm.add(PreferenceBinding(Type.Text, "httpmaskMode"))
    private val httpmaskTls = pbm.add(PreferenceBinding(Type.Text, "httpmaskTls"))
    private val httpmaskHost = pbm.add(PreferenceBinding(Type.Text, "httpmaskHost"))
    private val httpmaskPathRoot =
        pbm.add(PreferenceBinding(Type.Text, "httpmaskPathRoot"))

    override fun SudokuBean.init() {
        pbm.writeToCacheAll(this)
    }

    override fun SudokuBean.serialize() {
        pbm.fromCacheAll(this)
    }

    override fun PreferenceFragmentCompat.createPreferences(
        savedInstanceState: Bundle?,
        rootKey: String?,
    ) {
        addPreferencesFromResource(R.xml.sudoku_preferences)

        findPreference<EditTextPreference>(Key.SERVER_PORT)!!.apply {
            setOnBindEditTextListener(EditTextPreferenceModifiers.Port)
        }

        // key 是真凭据（Ed25519 私钥/共享密钥），密码字段
        // 掩盖显示（同 Naive password 口径）。serverKey 是
        // 服务端公钥，普通文本不掩盖（339）。
        findPreference<EditTextPreference>("key")!!.apply {
            summaryProvider = PasswordSummaryProvider
        }
        findPreference<EditTextPreference>("paddingRate")!!.apply {
            setOnBindEditTextListener(EditTextPreferenceModifiers.Decimal)
        }
        findPreference<EditTextPreference>("conns")!!.apply {
            setOnBindEditTextListener(EditTextPreferenceModifiers.Number)
        }

        // 版本显隐（339）：serverKey 非空即 v2，隐藏 v1 专属
        // 行（aead/custom/multiplex/pure-downlink/httpmask
        // mode 与 path-root/padding min/max），显示 udpMode/
        // conns；清空则反之。paddingRate 两版都显，不动。
        // 隐藏行存值保留，切回版本还在（同 Snell 版本折叠）。
        val v1OnlyKeys = listOf(
            "aeadMethod", "customTable", "customTables",
            "multiplex", "enablePureDownlink",
            "httpmaskMode", "httpmaskPathRoot",
            "paddingMin", "paddingMax",
        )
        val v2OnlyKeys = listOf("udpMode", "conns")
        // v2 裸跑提醒（346）：伪装关时开关行下一句说明，
        // 伪装开或 v1 不显示。只提醒不拦。347 开关正着
        // 读「HTTP 伪装」：UI key httpmaskEnable、checked
        // = !httpmaskDisable，存值字段不变。
        // 348 H2 兜底：伪装开但 tls 不是 true 时隧道是
        // 明文 HTTP（443 也不例外），同行明说。
        fun updateMaskSummary(
            isV2: Boolean,
            maskDisabled: Boolean,
            tls: String = httpmaskTls.readStringFromCache(),
        ) {
            findPreference<SwitchPreference>("httpmaskEnable")?.summary =
                when {
                    isV2 && maskDisabled ->
                        getString(R.string.sudoku_httpmask_bare)
                    sudokuMaskPlaintextHint(isV2, maskDisabled, tls) ->
                        getString(R.string.sudoku_httpmask_plaintext)
                    else -> null
                }
        }
        fun updateVersionFields(isV2: Boolean) {
            v1OnlyKeys.forEach { prefKey ->
                findPreference<Preference>(prefKey)?.isVisible = !isV2
            }
            v2OnlyKeys.forEach { prefKey ->
                findPreference<Preference>(prefKey)?.isVisible = isV2
            }
            updateMaskSummary(
                isV2,
                httpmaskDisable.readBoolFromCache(),
            )
        }
        findPreference<SwitchPreference>("httpmaskEnable")!!.apply {
            isChecked = !httpmaskDisable.readBoolFromCache()
            setOnPreferenceChangeListener { _, newValue ->
                val enable = newValue as Boolean
                DataStore.profileCacheStore
                    .putBoolean("httpmaskDisable", !enable)
                updateMaskSummary(
                    serverKey.readStringFromCache().isNotBlank(),
                    !enable,
                )
                true
            }
        }
        findPreference<SimpleMenuPreference>("httpmaskTls")!!
            .setOnPreferenceChangeListener { _, newValue ->
                updateMaskSummary(
                    serverKey.readStringFromCache().isNotBlank(),
                    httpmaskDisable.readBoolFromCache(),
                    newValue as String,
                )
                true
            }
        updateVersionFields(serverKey.readStringFromCache().isNotBlank())
        findPreference<EditTextPreference>("serverKey")!!
            .setOnPreferenceChangeListener { _, newValue ->
                val newServerKey = newValue as String
                // 监听返回 true 后框架才写缓存，此刻缓存里
                // 还是旧 serverKey 与各行当前存值。首次由空
                // 变非空且仍是 v1 默认形态时翻 v2 默认存值
                // （347 默认开伪装，只清 mode/table）；
                // 用户已改过的值不翻。
                // 写 pref.value/isChecked 同步落缓存并刷
                // 行显示（同 Snell 版本切换口径）。
                sudokuV2DefaultsOnServerKeyFilled(
                    oldServerKey = serverKey.readStringFromCache(),
                    newServerKey = newServerKey,
                    tableType = tableType.readStringFromCache(),
                    httpmaskDisable =
                        httpmaskDisable.readBoolFromCache(),
                    httpmaskMode = httpmaskMode.readStringFromCache(),
                    httpmaskHost = httpmaskHost.readStringFromCache(),
                    httpmaskTls = httpmaskTls.readStringFromCache(),
                    serverPort = serverPort.readStringToIntFromCache(),
                )?.let { flip ->
                    val tablePref =
                        findPreference<SimpleMenuPreference>("tableType")!!
                    if (tablePref.value != flip.tableType) {
                        tablePref.value = flip.tableType
                    }
                    val enablePref =
                        findPreference<SwitchPreference>("httpmaskEnable")!!
                    if (enablePref.isChecked != !flip.httpmaskDisable) {
                        enablePref.isChecked = !flip.httpmaskDisable
                        DataStore.profileCacheStore.putBoolean(
                            "httpmaskDisable", flip.httpmaskDisable,
                        )
                    }
                    val modePref =
                        findPreference<SimpleMenuPreference>("httpmaskMode")!!
                    if (modePref.value != flip.httpmaskMode) {
                        modePref.value = flip.httpmaskMode
                    }
                    // 348 H2：443 + 伪装开 + tls 未填翻 true，
                    // 不让明文隧道占 443 冒充 HTTPS。
                    val tlsPref =
                        findPreference<SimpleMenuPreference>("httpmaskTls")!!
                    if (tlsPref.value != flip.httpmaskTls) {
                        tlsPref.value = flip.httpmaskTls
                    }
                }
                updateVersionFields(newServerKey.isNotBlank())
                true
            }
    }

}
