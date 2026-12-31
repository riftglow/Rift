package light.rift.ui.profile

import android.os.Bundle
import androidx.preference.EditTextPreference
import androidx.preference.PreferenceFragmentCompat
import light.rift.Key
import light.rift.R
import light.rift.database.preference.EditTextPreferenceModifiers
import light.rift.fmt.masque.MasqueBean
import light.rift.ktx.applyDefaultValues
import light.rift.core.proxy.PreferenceBinding
import light.rift.core.proxy.PreferenceBindingManager
import light.rift.core.proxy.Type

// 第 6 批 MASQUE：节点创建/编辑页。字段与 MasqueBean 对齐。
class MasqueSettingsActivity : ProfileSettingsActivity<MasqueBean>() {

    override fun createEntity() = MasqueBean().applyDefaultValues()

    private val pbm = PreferenceBindingManager()
    private val name = pbm.add(PreferenceBinding(Type.Text, "name"))
    private val serverAddress = pbm.add(PreferenceBinding(Type.Text, "serverAddress"))
    private val serverPort = pbm.add(PreferenceBinding(Type.TextToInt, "serverPort"))
    private val username = pbm.add(PreferenceBinding(Type.Text, "username"))
    private val password = pbm.add(PreferenceBinding(Type.Text, "password"))
    private val serverName = pbm.add(PreferenceBinding(Type.Text, "serverName"))
    private val allowInsecure = pbm.add(PreferenceBinding(Type.Bool, "allowInsecure"))
    private val path = pbm.add(PreferenceBinding(Type.Text, "path"))
    private val version = pbm.add(PreferenceBinding(Type.TextToInt, "version"))
    // 368 Issue #1：证书型节点字段可看可改，保存不丢。
    private val protocol = pbm.add(PreferenceBinding(Type.Text, "protocol"))
    private val headers = pbm.add(PreferenceBinding(Type.Text, "headers"))
    private val address = pbm.add(PreferenceBinding(Type.Text, "address"))
    private val mtu = pbm.add(PreferenceBinding(Type.TextToInt, "mtu"))
    private val clientCertificate =
        pbm.add(PreferenceBinding(Type.Text, "clientCertificate"))
    private val clientKey = pbm.add(PreferenceBinding(Type.Text, "clientKey"))
    private val certificatePublicKeySha256 = pbm.add(
        PreferenceBinding(Type.Text, "certificatePublicKeySha256")
    )
    // 369 Issue #1 第二轮：五字段可看可改，保存不丢；
    // 均非凭据，普通行不掩码。
    private val http2ConnectMode =
        pbm.add(PreferenceBinding(Type.Text, "http2ConnectMode"))
    private val disableVersionFallback = pbm.add(
        PreferenceBinding(Type.Bool, "disableVersionFallback")
    )
    private val disableCapsuleContextId = pbm.add(
        PreferenceBinding(Type.Bool, "disableCapsuleContextId")
    )
    private val tlsEngine =
        pbm.add(PreferenceBinding(Type.Text, "tlsEngine"))
    private val tlsAlpn =
        pbm.add(PreferenceBinding(Type.Text, "tlsAlpn"))

    override fun MasqueBean.init() {
        pbm.writeToCacheAll(this)
    }

    override fun MasqueBean.serialize() {
        pbm.fromCacheAll(this)
    }

    override fun PreferenceFragmentCompat.createPreferences(
        savedInstanceState: Bundle?,
        rootKey: String?,
    ) {
        addPreferencesFromResource(R.xml.masque_preferences)

        findPreference<EditTextPreference>(Key.SERVER_PORT)!!.apply {
            setOnBindEditTextListener(EditTextPreferenceModifiers.Port)
        }

        findPreference<EditTextPreference>("password")!!.apply {
            summaryProvider = PasswordSummaryProvider
        }
        // 多行字段绑 Multiline（minLines=3）：DialogGlass
        // 只认 minLines>1 为真多行，不绑会被中央单行化
        // （横滑一条、回车不换行、多行粘贴被压成一行），
        // address/pin/alpn 一行一个、headers/证书/私钥
        // 逐行看改都靠它。headers/证书/私钥不再走
        // layout_password_dialog 单行密码形态——弹窗内
        // 明文逐行可编辑（同点眼睛看明文口径），摘要
        // 掩码只显已设置/未设置不铺原文。
        for (key in listOf(
            "address", "certificatePublicKeySha256",
            "tlsAlpn", "headers", "clientCertificate",
            "clientKey",
        )) {
            findPreference<EditTextPreference>(key)!!.apply {
                setOnBindEditTextListener(
                    EditTextPreferenceModifiers.Multiline
                )
            }
        }
        for (key in listOf(
            "clientCertificate", "clientKey", "headers",
        )) {
            findPreference<EditTextPreference>(key)!!.apply {
                summaryProvider = MaskedSummaryProvider
            }
        }
        findPreference<EditTextPreference>("mtu")!!.apply {
            setOnBindEditTextListener(
                EditTextPreferenceModifiers.Number
            )
        }
    }

}
