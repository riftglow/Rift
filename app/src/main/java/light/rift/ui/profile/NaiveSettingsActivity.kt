package light.rift.ui.profile

import android.os.Bundle
import androidx.preference.EditTextPreference
import androidx.preference.PreferenceFragmentCompat
import light.rift.Key
import light.rift.R
import light.rift.database.preference.EditTextPreferenceModifiers
import light.rift.fmt.naive.NaiveBean
import light.rift.ktx.applyDefaultValues
import light.rift.core.proxy.PreferenceBinding
import light.rift.core.proxy.PreferenceBindingManager
import light.rift.core.proxy.Type

class NaiveSettingsActivity : ProfileSettingsActivity<NaiveBean>() {

    override fun createEntity() = NaiveBean().applyDefaultValues()

    private val pbm = PreferenceBindingManager()
    private val name = pbm.add(PreferenceBinding(Type.Text, "name"))
    private val serverAddress = pbm.add(PreferenceBinding(Type.Text, "serverAddress"))
    private val serverPort = pbm.add(PreferenceBinding(Type.TextToInt, "serverPort"))
    private val proto = pbm.add(PreferenceBinding(Type.Text, "proto"))
    private val username = pbm.add(PreferenceBinding(Type.Text, "username"))
    private val password = pbm.add(PreferenceBinding(Type.Text, "password"))
    private val sni = pbm.add(PreferenceBinding(Type.Text, "sni"))
    private val certificates = pbm.add(PreferenceBinding(Type.Text, "certificates"))
    private val extraHeaders = pbm.add(PreferenceBinding(Type.Text, "extraHeaders"))
    private val insecureConcurrency =
        pbm.add(PreferenceBinding(Type.TextToInt, "insecureConcurrency"))
    private val udpOverTcp = pbm.add(PreferenceBinding(Type.Bool, "udpOverTcp"))

    override fun NaiveBean.init() {
        pbm.writeToCacheAll(this)
    }

    override fun NaiveBean.serialize() {
        pbm.fromCacheAll(this)
    }

    override fun PreferenceFragmentCompat.createPreferences(
        savedInstanceState: Bundle?,
        rootKey: String?,
    ) {
        addPreferencesFromResource(R.xml.naive_preferences)

        findPreference<EditTextPreference>(Key.SERVER_PORT)!!.apply {
            setOnBindEditTextListener(EditTextPreferenceModifiers.Port)
        }

        findPreference<EditTextPreference>("password")!!.apply {
            summaryProvider = PasswordSummaryProvider
        }
        // extraHeaders 可放 Authorization/Cookie，摘要不铺原文。
        // 本页没调 pbm.setPreferenceFragment，binding.preference
        // 会 NPE，走 findPreference（同上方密码行写法）。
        findPreference<EditTextPreference>("extraHeaders")!!.apply {
            summaryProvider = MaskedSummaryProvider
        }
    }

}
