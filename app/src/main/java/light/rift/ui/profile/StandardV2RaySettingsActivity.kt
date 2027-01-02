package light.rift.ui.profile

import android.os.Bundle
import android.widget.Toast
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceFragmentCompat
import light.rift.Key
import light.rift.R
import light.rift.database.DataStore
import light.rift.database.preference.EditTextPreferenceModifiers
import light.rift.fmt.http.HttpBean
import light.rift.fmt.trojan.TrojanBean
import light.rift.fmt.v2ray.StandardV2RayBean
import light.rift.fmt.v2ray.VMessBean
import light.rift.fmt.v2ray.XhttpExtraConverter
import light.rift.core.proxy.PreferenceBinding
import light.rift.core.proxy.PreferenceBindingManager
import light.rift.core.proxy.Type
import light.rift.core.ui.SimpleMenuPreference

abstract class StandardV2RaySettingsActivity : ProfileSettingsActivity<StandardV2RayBean>() {

    var tmpBean: StandardV2RayBean? = null

    private val pbm = PreferenceBindingManager()

    // short hands for the field table below; the Type and the bean field name are unchanged
    private fun textField(field: String) = pbm.add(PreferenceBinding(Type.Text, field))
    private fun intField(field: String) = pbm.add(PreferenceBinding(Type.TextToInt, field))
    private fun boolField(field: String) = pbm.add(PreferenceBinding(Type.Bool, field))

    private val name = textField("name")
    private val serverAddress = textField("serverAddress")
    private val serverPort = intField("serverPort")
    private val uuid = textField("uuid")
    private val username = textField("username")
    private val password = textField("password")
    private val alterId = intField("alterId")
    private val encryption = textField("encryption")
    private val type = textField("type")
    private val host = textField("host")
    private val path = textField("path")
    private val packetEncoding = intField("packetEncoding")
    private val wsMaxEarlyData = intField("wsMaxEarlyData")
    private val earlyDataHeaderName = textField("earlyDataHeaderName")
    private val security = textField("security")
    private val sni = textField("sni")
    private val alpn = textField("alpn")
    private val certificates = textField("certificates")
    private val pinnedCertSha256 = textField("pinnedCertSha256")
    private val allowInsecure = boolField("allowInsecure")
    private val utlsFingerprint = textField("utlsFingerprint")
    private val realityPubKey = textField("realityPubKey")
    private val realityShortId = textField("realityShortId")

    private val enableECH = boolField("enableECH")
    private val echConfig = textField("echConfig")

    private val enableMux = boolField("enableMux")
    private val muxPadding = boolField("muxPadding")
    private val muxType = intField("muxType")
    private val muxConcurrency = intField("muxConcurrency")

    private val xhttpMode = textField("xhttpMode")
    private val xhttpExtra = textField("xhttpExtra")

    // xmux 图形化填空（最大并发 / 保活间隔）不进 bean：值从 xhttpExtra 的
    // xmux 里读出、保存时写回 xhttpExtra（XhttpExtraConverter.applyXmuxGui），
    // 不新增 bean 字段、不动备份格式。两个填空与它们打开页面时的种子值都
    // 暂存在 profileCacheStore；种子值用来判“用户动过没有”——没动过就不
    // 写回，存量 xmux（哪怕只有保活一项）原样保留，不被补默认值改行为。
    // 种子值存缓存而不是内存，转屏重建后判定不丢。
    private var xmuxHasMaxConnections = false

    private fun cacheString(key: String): String =
        DataStore.profileCacheStore.getString(key) ?: ""

    private fun seedXmuxGui(extra: String) {
        val values = XhttpExtraConverter.readXmuxGui(extra)
        val concurrency = values?.maxConcurrency ?: ""
        val keepAlive = values?.keepAlivePeriod ?: ""
        DataStore.profileCacheStore.putString(KEY_XMUX_MAX_CONCURRENCY, concurrency)
        DataStore.profileCacheStore.putString(KEY_XMUX_KEEP_ALIVE_PERIOD, keepAlive)
        DataStore.profileCacheStore.putString(KEY_XMUX_SEEDED_MAX_CONCURRENCY, concurrency)
        DataStore.profileCacheStore.putString(KEY_XMUX_SEEDED_KEEP_ALIVE_PERIOD, keepAlive)
        xmuxHasMaxConnections = values?.hasMaxConnections == true
    }

    private fun xmuxGuiChanged(): Boolean =
        cacheString(KEY_XMUX_MAX_CONCURRENCY).trim() !=
            cacheString(KEY_XMUX_SEEDED_MAX_CONCURRENCY).trim() ||
            cacheString(KEY_XMUX_KEEP_ALIVE_PERIOD).trim() !=
            cacheString(KEY_XMUX_SEEDED_KEEP_ALIVE_PERIOD).trim()

    override fun StandardV2RayBean.init() {
        if (this is TrojanBean) {
            // trojan has no uuid of its own: the uuid row edits the password instead,
            // and the separate password row is switched off
            this@StandardV2RaySettingsActivity.uuid.fieldName = "password"
            this@StandardV2RaySettingsActivity.password.disable = true
        }

        // keep a handle on the bean being edited so the page can tell which protocol it is
        tmpBean = this
        pbm.writeToCacheAll(this)
        // this 是 bean；不写 this 会撞上同名的 xhttpExtra 绑定字段。
        seedXmuxGui(this.xhttpExtra)
    }

    override fun StandardV2RayBean.serialize() {
        pbm.fromCacheAll(this)
        // 填空动过才写回 xhttpExtra；没动过保持附加数据原样。
        // 校验与互斥在 saveAndExit 先拦，这里写不进去（附加数据非法
        // JSON）时保持原样，不静默覆盖。
        if (xmuxGuiChanged()) {
            XhttpExtraConverter.applyXmuxGui(
                this.xhttpExtra,
                cacheString(KEY_XMUX_MAX_CONCURRENCY),
                cacheString(KEY_XMUX_KEEP_ALIVE_PERIOD),
            )?.let { this.xhttpExtra = it }
        }
    }

    // xmux 填空保存前校验：填错、与 max_connections 互斥、或附加数据
    // 不是合法 JSON 写不进去时，拦下保存并明说，不等连接时静默回落。
    // 没动过填空不拦——存量附加数据的问题不在这次保存里追责。
    override suspend fun saveAndExit() {
        // 375 字段隔离：Reality 公钥在场且 TLS 开着时保存明示
        // （非 VLESS 存量值保留、连接仍按 Reality；与 ECH
        // 冲突合并一条）。security 口径与 isTLS 一致。
        val bean = tmpBean
        val sec = security.readStringFromCache().trim().lowercase()
        val realityOn = realityPubKey.readStringFromCache().isNotBlank() &&
            (sec == "tls" || sec == "reality")
        val warnRes = when {
            realityOn && enableECH.readBoolFromCache() ->
                R.string.ech_reality_conflict_saved
            realityOn && bean != null && !bean.isVLESS ->
                R.string.reality_non_vless_saved
            else -> null
        }
        if (xmuxGuiChanged()) {
            val concurrency = cacheString(KEY_XMUX_MAX_CONCURRENCY)
            val keepAlive = cacheString(KEY_XMUX_KEEP_ALIVE_PERIOD)
            val extra = cacheString("xhttpExtra")
            val errorRes = when {
                !XhttpExtraConverter.isValidXmuxMaxConcurrency(concurrency) ->
                    R.string.xhttp_xmux_max_concurrency_invalid
                !XhttpExtraConverter.isValidXmuxKeepAlivePeriod(keepAlive) ->
                    R.string.xhttp_xmux_keep_alive_period_invalid
                concurrency.isNotBlank() &&
                    XhttpExtraConverter.readXmuxGui(extra)?.hasMaxConnections == true ->
                    R.string.xhttp_xmux_max_connections_conflict
                XhttpExtraConverter.applyXmuxGui(extra, concurrency, keepAlive) == null ->
                    R.string.xhttp_xmux_extra_invalid
                else -> null
            }
            if (errorRes != null) {
                // saveAndExit 在后台线程被调，Toast 回主线程发。
                runOnUiThread {
                    Toast.makeText(this, errorRes, Toast.LENGTH_LONG).show()
                }
                return
            }
        }
        // xmux 校验过后才发 Reality/ECH 警告：同次改 xmux
        // 不再吞警告，校验拦截未保存时也不误报已保存。
        if (warnRes != null) {
            runOnUiThread {
                Toast.makeText(this, warnRes, Toast.LENGTH_LONG).show()
            }
        }
        super.saveAndExit()
    }

    // TLS 安全与伪装合并一卡（2026-12-21）；WS/XHTTP 子项并入服务器卡，
    // 按传输协议逐行显隐，不再有独立分类。
    private lateinit var securityCategory: PreferenceCategory
    private var usesTls = false

    // 当前表单 fragment，createPreferences 每次重挂表单时更新。xmux 两行
    // 不进 pbm 绑定，updateView 须从它现找行——不能用基类的 child
    // （lazy 缓存首个 fragment）：粘贴套用换新 fragment 后，显隐会打在
    // 旧 fragment 的行上，新表单的 xmux 行不随传输显隐。
    private var currentFragment: PreferenceFragmentCompat? = null

    // port rows only accept numbers
    private fun PreferenceBinding.bindPortInput() {
        preference.apply {
            this as EditTextPreference
            setOnBindEditTextListener(EditTextPreferenceModifiers.Port)
        }
    }

    override fun PreferenceFragmentCompat.createPreferences(
        savedInstanceState: Bundle?,
        rootKey: String?,
    ) {
        addPreferencesFromResource(R.xml.standard_v2ray_preferences)
        currentFragment = this
        pbm.setPreferenceFragment(this)
        securityCategory = findPreference(Key.SERVER_SECURITY_CATEGORY)!!


        // vmess/vless/http/trojan
        val isHttp = tmpBean is HttpBean
        val isVmess = tmpBean is VMessBean && tmpBean?.isVLESS == false
        val isVless = tmpBean?.isVLESS == true

        serverPort.bindPortInput()
        alterId.bindPortInput()

        uuid.preference.summaryProvider = PasswordSummaryProvider
        // HTTP 密码行摘要掩码（361 审核：此前恒空白）；
        // xhttpExtra 可含 headers，摘要只显已设置不铺原文。
        password.preference.summaryProvider = PasswordSummaryProvider
        xhttpExtra.preference.summaryProvider = MaskedSummaryProvider

        // rows that only make sense for some protocols
        type.preference.isVisible = !isHttp
        uuid.preference.isVisible = !isHttp
        packetEncoding.preference.isVisible = isVmess || isVless
        alterId.preference.isVisible = isVmess
        encryption.preference.isVisible = isVmess || isVless
        username.preference.isVisible = isHttp
        password.preference.isVisible = isHttp
        // 375：Reality 仅 VLESS 露；存量非 VLESS 已带值时露行
        // 供查看/清除，干净的非 VLESS 不露。Mux 对 HTTP 隐藏。
        val stockReality = realityPubKey.readStringFromCache().isNotBlank() ||
            realityShortId.readStringFromCache().isNotBlank()
        realityPubKey.preference.isVisible = isVless || stockReality
        realityShortId.preference.isVisible = isVless || stockReality
        enableMux.preference.isVisible = !isHttp

        if (tmpBean is TrojanBean) {
            uuid.preference.title = resources.getString(R.string.password)
            // Trojan 复用 uuid 行编辑真密码；uuid 行 XML 已带
            // 密码弹窗（2026-12-28 凭据统一隐藏+眼睛）。
        }

        encryption.preference.apply {
            this as SimpleMenuPreference
            if (isVless) {
                title = resources.getString(R.string.xtls_flow)
                setIcon(R.drawable.ic_baseline_stream_24)
                // entries 首项标「无」，entryValues 首项仍为空串，
                // 存值不变，summary 选中空值显「无」。
                setEntries(R.array.xtls_flow_entry)
                setEntryValues(R.array.xtls_flow_value)
            } else {
                setEntries(R.array.vmess_encryption_value)
                setEntryValues(R.array.vmess_encryption_value)
            }
        }

        // menu with listener

        type.preference.apply {
            updateView(type.readStringFromCache())
            this as SimpleMenuPreference
            setOnPreferenceChangeListener { _, newValue ->
                updateView(newValue as String)
                true
            }
        }

        security.preference.apply {
            updateTls(security.readStringFromCache())
        }

        // 多路复用 / ECH 折叠（2026-12-21）：关时子项隐藏、开时展开，
        // 存值保留。ECH 还受 TLS 总开关管（见 updateTls）。
        fun updateMuxFold(enabled: Boolean) {
            val show = enabled && !isHttp
            muxType.preference.isVisible = show
            muxConcurrency.preference.isVisible = show
            muxPadding.preference.isVisible = show
        }
        updateMuxFold((enableMux.preference as androidx.preference.SwitchPreference).isChecked)
        enableMux.preference.setOnPreferenceChangeListener { _, newValue ->
            updateMuxFold(newValue as Boolean)
            true
        }
        fun updateEchFold() {
            val enabled =
                (enableECH.preference as androidx.preference.SwitchPreference).isChecked
            // 375：Reality 与 ECH 互斥（构建 Reality 优先不发
            // ECH）。有公钥时 ECH 置灰并改摘要明示。
            val realityOn = realityPubKey.readStringFromCache().isNotBlank()
            enableECH.preference.isVisible = usesTls
            enableECH.preference.isEnabled = !realityOn
            enableECH.preference.setSummary(
                if (realityOn) R.string.ech_reality_conflict_sum
                else R.string.ech_sum
            )
            echConfig.preference.isVisible = usesTls && enabled && !realityOn
            // 377：pin 与 Reality 互斥口径同 ECH，存量有值露行可清。
            pinnedCertSha256.preference.isVisible = !realityOn ||
                pinnedCertSha256.readStringFromCache().isNotBlank()
        }
        updateEchFold()
        enableECH.preference.setOnPreferenceChangeListener { _, newValue ->
            echConfig.preference.isVisible = usesTls && (newValue as Boolean) &&
                realityPubKey.readStringFromCache().isBlank()
            true
        }
        realityPubKey.preference.setOnPreferenceChangeListener { _, newValue ->
            DataStore.profileCacheStore.putString(
                "realityPubKey", newValue as String
            )
            updateEchFold()
            true
        }
        // updateTls 需要刷新 ECH 折叠，挂到 security 监听链上重算一次。
        security.preference.setOnPreferenceChangeListener { _, newValue ->
            updateTls(newValue as String)
            updateEchFold()
            true
        }

        // xmux 填空：输入形态、填错当场拦、互斥提示、与附加数据互相同步。
        val xmuxConcurrency =
            findPreference<EditTextPreference>(KEY_XMUX_MAX_CONCURRENCY)!!
        val xmuxKeepAlive =
            findPreference<EditTextPreference>(KEY_XMUX_KEEP_ALIVE_PERIOD)!!
        // 转屏重建时 init 没重跑，互斥状态按缓存里的附加数据现算。
        xmuxHasMaxConnections = XhttpExtraConverter.readXmuxGui(
            cacheString("xhttpExtra")
        )?.hasMaxConnections == true
        xmuxConcurrency.setOnBindEditTextListener(
            EditTextPreferenceModifiers.NumberRange
        )
        xmuxKeepAlive.setOnBindEditTextListener(EditTextPreferenceModifiers.Number)

        val conflictText = getString(R.string.xhttp_xmux_max_connections_conflict)
        val notSetText = getString(androidx.preference.R.string.not_set)
        xmuxConcurrency.summaryProvider =
            Preference.SummaryProvider<EditTextPreference> { preference ->
                val value = preference.text?.trim().orEmpty()
                when {
                    xmuxHasMaxConnections && value.isEmpty() -> conflictText
                    xmuxHasMaxConnections -> "$value · $conflictText"
                    value.isEmpty() -> notSetText
                    else -> value
                }
            }
        xmuxConcurrency.setOnPreferenceChangeListener { _, newValue ->
            val value = (newValue as String).trim()
            val errorRes = when {
                !XhttpExtraConverter.isValidXmuxMaxConcurrency(value) ->
                    R.string.xhttp_xmux_max_concurrency_invalid
                value.isNotEmpty() && xmuxHasMaxConnections ->
                    R.string.xhttp_xmux_max_connections_conflict
                else -> null
            }
            if (errorRes == null) {
                true
            } else {
                Toast.makeText(
                    this@StandardV2RaySettingsActivity, errorRes, Toast.LENGTH_LONG
                ).show()
                false
            }
        }
        xmuxKeepAlive.setOnPreferenceChangeListener { _, newValue ->
            if (XhttpExtraConverter.isValidXmuxKeepAlivePeriod(newValue as String)) {
                true
            } else {
                Toast.makeText(
                    this@StandardV2RaySettingsActivity,
                    R.string.xhttp_xmux_keep_alive_period_invalid,
                    Toast.LENGTH_LONG,
                ).show()
                false
            }
        }
        // 手改附加数据后，两个填空按新内容重新种子（合法 JSON 才动，
        // 写坏了不把填空清掉）；种子同步更新，保存时不会拿旧填空盖回去。
        (xhttpExtra.preference as EditTextPreference)
            .setOnPreferenceChangeListener { _, newValue ->
                val values = XhttpExtraConverter.readXmuxGui(newValue as String)
                if (values != null) {
                    xmuxHasMaxConnections = values.hasMaxConnections
                    xmuxConcurrency.text = values.maxConcurrency
                    xmuxKeepAlive.text = values.keepAlivePeriod
                    DataStore.profileCacheStore.putString(
                        KEY_XMUX_SEEDED_MAX_CONCURRENCY, values.maxConcurrency
                    )
                    DataStore.profileCacheStore.putString(
                        KEY_XMUX_SEEDED_KEEP_ALIVE_PERIOD, values.keepAlivePeriod
                    )
                    // 互斥提示挂在 summary 上，状态变了刷新这一行
                    // （setSummary 触发 notifyChanged，provider 重新算）。
                    xmuxConcurrency.summary = xmuxConcurrency.summary
                }
                true
            }
    }

    // host/path rows follow the transport; only the rows a transport actually uses are shown
    private fun showHostAndPath(hostTitle: Int, pathTitle: Int, show: Boolean) {
        host.preference.setTitle(hostTitle)
        path.preference.setTitle(pathTitle)
        host.preference.isVisible = show
        path.preference.isVisible = show
    }

    private fun updateView(network: String) {
        host.preference.isVisible = false
        path.preference.isVisible = false
        wsMaxEarlyData.preference.isVisible = false
        earlyDataHeaderName.preference.isVisible = false
        xhttpMode.preference.isVisible = false
        xhttpExtra.preference.isVisible = false
        currentFragment?.findPreference<Preference>(KEY_XMUX_MAX_CONCURRENCY)?.isVisible = false
        currentFragment?.findPreference<Preference>(KEY_XMUX_KEEP_ALIVE_PERIOD)?.isVisible = false

        when (network) {
            "tcp" -> showHostAndPath(R.string.http_host, R.string.http_path, show = false)
            "http" -> showHostAndPath(R.string.http_host, R.string.http_path, show = true)
            "ws" -> {
                showHostAndPath(R.string.ws_host, R.string.ws_path, show = true)
                wsMaxEarlyData.preference.isVisible = true
                earlyDataHeaderName.preference.isVisible = true
            }

            "grpc" -> {
                path.preference.setTitle(R.string.grpc_service_name)
                path.preference.isVisible = true
            }

            "httpupgrade" -> showHostAndPath(
                R.string.http_upgrade_host, R.string.http_upgrade_path, show = true
            )

            "xhttp" -> {
                showHostAndPath(R.string.xhttp_host, R.string.xhttp_path, show = true)
                xhttpMode.preference.isVisible = true
                xhttpExtra.preference.isVisible = true
                currentFragment?.findPreference<Preference>(KEY_XMUX_MAX_CONCURRENCY)?.isVisible = true
                currentFragment?.findPreference<Preference>(KEY_XMUX_KEEP_ALIVE_PERIOD)?.isVisible = true
            }
        }
    }

    private fun updateTls(tls: String) {
        usesTls = "tls" in tls
        securityCategory.isVisible = usesTls
    }

    companion object {
        // 与 standard_v2ray_preferences.xml 里两个填空的 key 对应；
        // seeded 两键只存缓存、不上界面。
        const val KEY_XMUX_MAX_CONCURRENCY = "xhttpXmuxMaxConcurrency"
        const val KEY_XMUX_KEEP_ALIVE_PERIOD = "xhttpXmuxKeepAlivePeriod"
        const val KEY_XMUX_SEEDED_MAX_CONCURRENCY = "xhttpXmuxSeededMaxConcurrency"
        const val KEY_XMUX_SEEDED_KEEP_ALIVE_PERIOD = "xhttpXmuxSeededKeepAlivePeriod"
    }

}
