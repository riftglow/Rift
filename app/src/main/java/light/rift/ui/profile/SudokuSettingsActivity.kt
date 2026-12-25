package light.rift.ui.profile

import android.os.Bundle
import androidx.preference.EditTextPreference
import androidx.preference.PreferenceFragmentCompat
import light.rift.Key
import light.rift.R
import light.rift.database.preference.EditTextPreferenceModifiers
import light.rift.fmt.sudoku.SudokuBean
import light.rift.ktx.applyDefaultValues
import light.rift.core.proxy.PreferenceBinding
import light.rift.core.proxy.PreferenceBindingManager
import light.rift.core.proxy.Type

class SudokuSettingsActivity : ProfileSettingsActivity<SudokuBean>() {

    override fun createEntity() = SudokuBean().applyDefaultValues()

    private val pbm = PreferenceBindingManager()
    private val name = pbm.add(PreferenceBinding(Type.Text, "name"))
    private val serverAddress = pbm.add(PreferenceBinding(Type.Text, "serverAddress"))
    private val serverPort = pbm.add(PreferenceBinding(Type.TextToInt, "serverPort"))
    private val key = pbm.add(PreferenceBinding(Type.Text, "key"))
    private val aeadMethod = pbm.add(PreferenceBinding(Type.Text, "aeadMethod"))
    private val tableType = pbm.add(PreferenceBinding(Type.Text, "tableType"))
    private val customTable = pbm.add(PreferenceBinding(Type.Text, "customTable"))
    private val customTables = pbm.add(PreferenceBinding(Type.Text, "customTables"))
    private val paddingMin = pbm.add(PreferenceBinding(Type.TextToInt, "paddingMin"))
    private val paddingMax = pbm.add(PreferenceBinding(Type.TextToInt, "paddingMax"))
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
        // 掩盖显示（同 Naive password 口径）。
        findPreference<EditTextPreference>("key")!!.apply {
            summaryProvider = PasswordSummaryProvider
        }
    }

}
