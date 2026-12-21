package light.rift.ui.profile

import android.os.Bundle
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import light.rift.Key
import light.rift.R
import light.rift.database.preference.EditTextPreferenceModifiers
import light.rift.fmt.snell.SnellBean
import light.rift.ktx.applyDefaultValues
import light.rift.core.proxy.PreferenceBinding
import light.rift.core.proxy.PreferenceBindingManager
import light.rift.core.proxy.Type
import light.rift.core.ui.SimpleMenuPreference

class SnellSettingsActivity : ProfileSettingsActivity<SnellBean>() {

    override fun createEntity() = SnellBean().applyDefaultValues()

    private val pbm = PreferenceBindingManager()
    private val name = pbm.add(PreferenceBinding(Type.Text, "name"))
    private val serverAddress = pbm.add(PreferenceBinding(Type.Text, "serverAddress"))
    private val serverPort = pbm.add(PreferenceBinding(Type.TextToInt, "serverPort"))
    private val psk = pbm.add(PreferenceBinding(Type.Text, "psk"))
    private val userKey = pbm.add(PreferenceBinding(Type.Text, "userKey"))
    private val version = pbm.add(PreferenceBinding(Type.TextToInt, "version"))
    private val network = pbm.add(PreferenceBinding(Type.Text, "network"))
    private val obfsMode = pbm.add(PreferenceBinding(Type.Text, "obfsMode"))
    private val obfsHost = pbm.add(PreferenceBinding(Type.Text, "obfsHost"))
    private val mode = pbm.add(PreferenceBinding(Type.Text, "mode"))
    private val reuse = pbm.add(PreferenceBinding(Type.Bool, "reuse"))

    override fun SnellBean.init() {
        pbm.writeToCacheAll(this)
    }

    override fun SnellBean.serialize() {
        pbm.fromCacheAll(this)
    }

    override fun PreferenceFragmentCompat.createPreferences(
        savedInstanceState: Bundle?,
        rootKey: String?,
    ) {
        addPreferencesFromResource(R.xml.snell_preferences)

        findPreference<EditTextPreference>(Key.SERVER_PORT)!!.apply {
            setOnBindEditTextListener(EditTextPreferenceModifiers.Port)
        }

        findPreference<EditTextPreference>("psk")!!.apply {
            summaryProvider = PasswordSummaryProvider
        }

        val userKeyPref = findPreference<EditTextPreference>("userKey")!!.apply {
            summaryProvider = PasswordSummaryProvider
        }

        val versionPref = findPreference<SimpleMenuPreference>("version")!!
        val networkPref = findPreference<SimpleMenuPreference>("network")!!
        val reusePref = findPreference<Preference>("reuse")!!
        val obfsModePref = findPreference<SimpleMenuPreference>("obfsMode")!!
        val obfsHostPref = findPreference<EditTextPreference>("obfsHost")!!
        val modePref = findPreference<SimpleMenuPreference>("mode")!!

        val initialVersion = versionPref.value?.toIntOrNull() ?: 4
        updateNetworkOptions(initialVersion, networkPref)
        updateReuseEnabled(initialVersion, reusePref)
        updateObfsModeOptions(initialVersion, obfsModePref)
        updateVersionFields(initialVersion, userKeyPref, obfsModePref, obfsHostPref, modePref)

        // obfs 未选时折叠 obfs 主机行（2026-12-21），存值保留；
        // v6 时两行都由版本逻辑隐藏，这里只管非 v6 的折叠。
        // 版本须传参：版本监听里 versionPref.value 还是旧值（监听返回
        // true 后框架才写入），读它会让 v4↔v6 切换当下显隐反着来。
        fun updateObfsFold(currentVersion: Int) {
            obfsHostPref.isVisible =
                currentVersion != 6 && !obfsModePref.value.isNullOrBlank()
        }
        updateObfsFold(initialVersion)
        obfsModePref.setOnPreferenceChangeListener { _, newValue ->
            val version = versionPref.value?.toIntOrNull() ?: 4
            obfsHostPref.isVisible =
                version != 6 && !(newValue as String).isBlank()
            true
        }

        versionPref.setOnPreferenceChangeListener { _, newValue ->
            val newVersion = (newValue as? String)?.toIntOrNull() ?: 4
            updateNetworkOptions(newVersion, networkPref)
            updateReuseEnabled(newVersion, reusePref)
            updateObfsModeOptions(newVersion, obfsModePref)
            updateVersionFields(newVersion, userKeyPref, obfsModePref, obfsHostPref, modePref)
            updateObfsFold(newVersion)
            true
        }
    }

    private fun updateNetworkOptions(version: Int, networkPref: SimpleMenuPreference) {
        if (version <= 2) {
            networkPref.entries = arrayOf("Auto", "TCP")
            networkPref.entryValues = arrayOf("", "tcp")
            if (networkPref.value == "udp") {
                networkPref.value = ""
            }
        } else {
            networkPref.setEntries(R.array.snell_network_entry)
            networkPref.setEntryValues(R.array.snell_network_value)
        }
    }

    private fun updateReuseEnabled(version: Int, reusePref: Preference) {
        reusePref.isEnabled = version >= 4
    }

    private fun updateObfsModeOptions(version: Int, obfsModePref: SimpleMenuPreference) {
        if (version in 4..5) {
            obfsModePref.entries = arrayOf("None", "HTTP")
            obfsModePref.entryValues = arrayOf("", "http")
            if (obfsModePref.value == "tls") {
                obfsModePref.value = ""
            }
        } else if (version <= 3) {
            obfsModePref.setEntries(R.array.snell_obfs_modes_entry)
            obfsModePref.setEntryValues(R.array.snell_obfs_modes_value)
        }
    }

    private fun updateVersionFields(
        version: Int,
        userKeyPref: EditTextPreference,
        obfsModePref: SimpleMenuPreference,
        obfsHostPref: EditTextPreference,
        modePref: SimpleMenuPreference,
    ) {
        userKeyPref.isVisible = version >= 4
        val isV6 = version == 6
        obfsModePref.isVisible = !isV6
        obfsHostPref.isVisible = !isV6
        modePref.isVisible = isV6
        if (isV6 && modePref.value.isNullOrBlank()) {
            modePref.value = "default"
        }
    }

}
