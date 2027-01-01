package light.rift.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.annotation.XmlRes
import androidx.core.app.ActivityCompat
import androidx.preference.*
import light.rift.Key
import light.rift.R
import light.rift.BootReceiver
import light.rift.RiftApp
import light.rift.bg.AutoSpeedTest
import light.rift.core.utils.Util
import light.rift.database.DataStore
import light.rift.database.preference.EditTextPreferenceModifiers
import light.rift.database.preference.OnPreferenceDataStoreChangeListener
import light.rift.ktx.*
import light.rift.ui.profile.ProfileSettingsActivity.PasswordSummaryProvider
import light.rift.utils.Theme
import java.io.File
import java.net.Inet4Address
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import light.rift.core.ui.*

class SettingsPreferenceFragment : PreferenceFragmentCompat(),
    OnPreferenceDataStoreChangeListener {

    // 设置分类（2026-11-11 -7 拆 7 页；2026-12-21 设置整理合并为 6 页，
    // Hysteria2/AnyTLS 并入协议设置双卡片，杂项更名测速与高级）。
    // 子页只加载自己的 XML，所以下面所有 findPreference 都判空——某类页里
    // 没有的偏好就是 null，只跳过、不设监听、不崩溃。
    enum class Category(@XmlRes val xmlRes: Int, @StringRes val titleRes: Int) {
        GENERAL(R.xml.settings_general, R.string.general_settings),
        ROUTE(R.xml.settings_route, R.string.cag_route),
        DNS(R.xml.settings_dns, R.string.cag_dns),
        PROTOCOL(R.xml.settings_protocol, R.string.cag_protocol),
        INBOUND(R.xml.settings_inbound, R.string.inbound_settings),
        MISC(R.xml.settings_misc, R.string.cag_misc),
    }

    companion object {
        private const val ARG_CATEGORY = "category"
        private const val ARG_HIGHLIGHT_KEY = "highlightKey"

        private val ROUTE_SWITCH_KEYS = setOf(
            Key.PROXY_APPS, Key.SYSTEM_TRAFFIC_PROTECTION,
            Key.BYPASS_LAN, Key.BYPASS_LAN_IN_CORE,
            Key.BLOCK_STUN, Key.FORCE_DOT_PROXY,
            Key.BLOCK_DOT, Key.DNS_SELF_CHECK,
        )

        fun newInstance(category: Category, highlightKey: String? = null) =
            SettingsPreferenceFragment().apply {
                arguments = Bundle().apply {
                    putString(ARG_CATEGORY, category.name)
                    if (!highlightKey.isNullOrBlank()) {
                        putString(ARG_HIGHLIGHT_KEY, highlightKey)
                    }
                }
            }
    }

    private lateinit var isProxyApps: SwitchPreference

    private lateinit var globalCustomConfig: EditConfigPreference

    // 自定义配置页返回后判改动用（2026-12-21 夜批①）：那页是
    // 独立 Activity 落盘，Preference 的 change listener 从不
    // 触发，reloadListener 接了也白接——onResume 比对存值，
    // 变了才提示重连。
    private var lastSeenGlobalCustomConfig: String? = null

    // 设置搜索跳入要定位的 key：折叠隐藏的子项（认证密码、
    // 乐观 DNS 缓存期、自动测速子项、局域网地址）跳入时
    // 临时展开显示，syncFoldVisibility/refreshLanAddress
    // 重算显隐时不许把它又藏回去。只改显示、不拨父开关、
    // 不动存值；下次普通进页按父开关原样折叠。
    private var highlightKey: String? = null


    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        listView.layoutManager = FixedLinearLayoutManager(listView)
        // 设置子页卡片化（2026-11-15）：按 PreferenceCategory 把同组偏好画进白圆角卡片。
        listView.addItemDecoration(SettingsCardItemDecoration(requireContext()))
        // 关掉框架自带的分隔线（2026-11-15，深度审核根因）：PreferenceFragmentCompat
        // 会在每行下方画一条 1dp #1F000000 的 DividerDecoration（onDrawOver，盖在最上层），
        // 每组末行下面那条正好落在卡片底边上，横贯全宽——就是用户说的那条线。
        // 卡片装饰六版改法都动不到它。卡内行间分隔线由 SettingsCardItemDecoration 自己画，不受影响。
        setDivider(null)
        // 364 设置搜索跳入：滚动到命中项并闪一下高亮，
        // 让眼睛立刻落到那一行。折叠隐藏的子项先临时展开
        // 显示（不拨父开关、不动存值），否则搜到也落不到。
        // key 对不上就只停在页顶，不报错。
        val key = arguments?.getString(ARG_HIGHLIGHT_KEY)
        if (!key.isNullOrBlank()) {
            highlightKey = key
            view.post {
                if (!isAdded) return@post
                findPreference<Preference>(key)?.isVisible = true
                if (key == "lanAddress") refreshLanAddress()
                scrollToPreference(key)
                highlightPreference(key)
            }
        }
    }

    /**
     * 高亮命中行：滚动落位前 holder 取不到，不猜固定延时——
     * 每 100ms 重算 position 并重试取 holder，最多约 2 秒；
     * 取到才开动画。背景用 20dp 圆角 drawable（与卡片同
     * 圆角，不直角出界），动画结束/取消恢复行原背景。
     */
    private fun highlightPreference(key: String, attempt: Int = 0) {
        if (!isAdded) return
        val pref = findPreference<Preference>(key) ?: return
        val adapter = listView.adapter as? PreferenceGroupAdapter ?: return
        val position = adapter.getPreferenceAdapterPosition(pref)
        val itemView = if (position >= 0) {
            listView.findViewHolderForAdapterPosition(position)?.itemView
        } else {
            null
        }
        if (itemView == null) {
            if (attempt < 20) {
                listView.postDelayed(
                    { highlightPreference(key, attempt + 1) }, 100
                )
            }
            return
        }
        val originalBackground = itemView.background
        val highlight = requireContext()
            .getColor(R.color.color_rift_text_highlight)
        val drawable = GradientDrawable().apply {
            cornerRadius = 20f * resources.displayMetrics.density
            setColor(highlight)
        }
        itemView.background = drawable
        val animator = ValueAnimator.ofArgb(highlight, 0)
        animator.duration = 1200
        animator.addUpdateListener {
            // 动画中用户滚动导致行被回收复用时停手，
            // 不把高亮刷到别的设置行上。
            val currentPosition = adapter.getPreferenceAdapterPosition(pref)
            if (currentPosition < 0 ||
                listView.findViewHolderForAdapterPosition(currentPosition)
                    ?.itemView !== itemView
            ) {
                it.cancel()
                return@addUpdateListener
            }
            drawable.setColor(it.animatedValue as Int)
        }
        animator.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                itemView.background = originalBackground
            }

            override fun onAnimationCancel(animation: Animator) {
                itemView.background = originalBackground
            }
        })
        animator.start()
    }

    private val reloadListener = Preference.OnPreferenceChangeListener { _, _ ->
        needReload()
        true
    }

    // 设置子页卡片化（2026-11-15）：分组标题套小标题布局；可跳转/弹窗的偏好
    // （下拉、输入框、自定义配置等）右侧加小箭头。开关自带 Switch、不设箭头；
    // 不可选的说明项不设。卡片背景与分隔线由 SettingsCardItemDecoration 画。
    private fun applyCardStyling() {
        fun walk(group: PreferenceGroup) {
            for (i in 0 until group.preferenceCount) {
                val pref = group.getPreference(i)
                if (pref is PreferenceCategory) {
                    pref.layoutResource = R.layout.preference_category_header
                    walk(pref)
                } else if (pref is PreferenceGroup) {
                    walk(pref)
                } else if (pref.isSelectable && pref !is SwitchPreference) {
                    pref.widgetLayoutResource = R.layout.preference_chevron
                }
            }
        }
        preferenceScreen?.let { walk(it) }
    }

    override fun onDisplayPreferenceDialog(preference: Preference) {
        super.onDisplayPreferenceDialog(preference)
        // 框架弹窗（EditTextPreference 等）统一暖白圆角磨砂。
        childFragmentManager.applyGlassToPreferenceDialog()
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceManager.preferenceDataStore = DataStore.configurationStore
        DataStore.initGlobal()
        val category = arguments?.getString(ARG_CATEGORY)?.let {
            runCatching { Category.valueOf(it) }.getOrDefault(Category.GENERAL)
        } ?: Category.GENERAL
        addPreferencesFromResource(category.xmlRes)
        applyCardStyling()

        findPreference<SimpleMenuPreference>(Key.NIGHT_THEME)?.let { nightTheme ->
            nightTheme.setOnPreferenceChangeListener { _, newTheme ->
                Theme.currentNightMode = (newTheme as String).toInt()
                Theme.applyNightTheme()
                true
            }
        }
        // 开机自启（第 11 项）：开关本身早已存在（isAutoConnect），但 BootReceiver
        // 在清单里默认是禁用的，只有服务启动时才同步一次组件状态。拨动开关时直接同步，
        // 否则只改了存值、接收器仍是禁用的，开机不会自启。
        findPreference<SwitchPreference>(Key.PERSIST_ACROSS_REBOOT)?.setOnPreferenceChangeListener { _, newValue ->
            BootReceiver.enabled = newValue as Boolean
            true
        }
        val mixedPort = findPreference<EditTextPreference>(Key.MIXED_PORT)
        val localProxyAuth = findPreference<SwitchPreference>(Key.LOCAL_PROXY_AUTH)
        val mixedInboundUser = findPreference<EditTextPreference>(Key.MIXED_INBOUND_USER)
        val mixedInboundPass = findPreference<EditTextPreference>(Key.MIXED_INBOUND_PASS)
        // 183：列表摘要只显示掩码圆点，点行进编辑弹窗仍可查看/修改原文。
        mixedInboundPass?.summaryProvider = PasswordSummaryProvider
        // 2026-12-21 设置整理：本地代理认证关时折叠隐藏密码行（原 dependency
        // 置灰），存值保留。局域网地址行随允许局域网连接展开，点击复制。
        // 373：用户名行与密码行同口径折叠。
        mixedInboundUser?.isVisible = localProxyAuth?.isChecked == true
        mixedInboundPass?.isVisible = localProxyAuth?.isChecked == true
        findPreference<Preference>("lanAddress")?.setOnPreferenceClickListener { pref ->
            val address = pref.summary?.toString()
            if (!address.isNullOrEmpty() &&
                address != getString(R.string.lan_address_no_wifi) &&
                RiftApp.trySetPrimaryClip(address)
            ) {
                Toast.makeText(
                    requireContext(), R.string.lan_address_copied, Toast.LENGTH_SHORT
                ).show()
            }
            true
        }
        refreshLanAddress()
        val serviceMode = findPreference<Preference>(Key.SERVICE_MODE)
        val allowAccess = findPreference<Preference>(Key.ALLOW_ACCESS)
        val appendHttpProxy = findPreference<SwitchPreference>(Key.APPEND_HTTP_PROXY)

        val showDirectSpeed = findPreference<SwitchPreference>(Key.SHOW_DIRECT_SPEED)
        val systemTrafficProtection =
            findPreference<SwitchPreference>(Key.SYSTEM_TRAFFIC_PROTECTION)
        val ipv6Mode = findPreference<Preference>(Key.IPV6_MODE)
        val blockStun = findPreference<SwitchPreference>(Key.BLOCK_STUN)
        val forceDotProxy = findPreference<SwitchPreference>(Key.FORCE_DOT_PROXY)
        val blockDot = findPreference<SwitchPreference>(Key.BLOCK_DOT)
        // 2026-12-21 设置整理：DoT/DoQ 强制代理与拦截互斥联动（开 A 关 B、
        // 开 B 关 A、可全关），替掉 182 的置灰。旧存值两者同开时核心本就以
        // 拦截为准（ConfigBuilder 先判 blockDot、强制代理是 else 分支），
        // 进页归一只改强制代理的 UI 显示、不落盘——存值保留，用户关掉
        // 拦截后强制代理按存值自动恢复（见 blockDot 的 onSafe），不静默
        // 改掉他没动过的设置。程序化 isChecked 不触发 change 监听，
        // 不会递归；reload 提示由拨动那侧的监听统一发。
        if (forceDotProxy?.isChecked == true && blockDot?.isChecked == true) {
            setCheckedDisplayOnly(forceDotProxy, false)
        }
        // 186 危险选项警告：拨向危险值时先拦截（返回 false 不落盘、
        // 开关自动保持原位），确认后才落值+重载提示；取消无事发生。
        // 安全方向保持原 reloadListener 语义。只选四个防泄漏开关，
        // 宁少勿滥，警告疲劳比没警告更糟。
        fun SwitchPreference?.confirmDangerous(
            dangerousValue: Boolean,
            @StringRes message: Int,
            onConfirmed: () -> Unit = {},
            onSafe: () -> Unit = {},
        ) {
            this?.setOnPreferenceChangeListener { pref, newValue ->
                val value = newValue as Boolean
                if (value != dangerousValue) {
                    onSafe()
                    // 191：手动拨预设开关只清 managed、不取消 pending
                    // （补全保留手动开关现值，见 onPresetSwitchTakeover）。
                    if (pref.key == Key.BLOCK_STUN) {
                        FirstLaunchPreset.onPresetSwitchTakeover()
                    }
                    needReload()
                    true
                } else {
                    // 188 防重入：确认框未关时连点不叠框（叠框时取消
                    // 上层、确认下层危险值照样落盘）。
                    if (dangerDialogShowing) return@setOnPreferenceChangeListener false
                    dangerDialogShowing = true
                    val dialog = RiftAlertDialogBuilder(requireContext())
                        .setTitle(R.string.confirm)
                        .setMessage(message)
                        .setNegativeButton(R.string.no, null)
                        .setPositiveButton(R.string.yes) { _, _ ->
                            (pref as SwitchPreference).isChecked = dangerousValue
                            if (pref.key == Key.BLOCK_STUN) {
                                FirstLaunchPreset.onPresetSwitchTakeover()
                            }
                            onConfirmed()
                            if (isAdded) needReload()
                        }
                        .create()
                    dialog.setOnDismissListener { dangerDialogShowing = false }
                    dialog.tryToShow()
                    if (!dialog.isShowing) dangerDialogShowing = false
                    false
                }
            }
        }
        // -79 C-S-1：STUN 拦截与 AAAA fake-ip 都只在 VPN（tun）模式生效——
        // 仅代理模式下没有 tun 入站，应用的 STUN UDP 根本不进核心，开关开
        // 着也拦不住。灰掉开关并改摘要，免得给人“已受保护”的错觉。
        // -80：VPN 模式不写摘要（设置页不留解释说明行）；仅代理模式的
        // “仅 VPN 模式生效”是灰掉状态的功能提示，保留。
        if (DataStore.serviceMode == Key.MODE_PROXY) {
            blockStun?.isEnabled = false
            blockStun?.summary = getString(R.string.block_stun_summary_proxy_only)
        } else {
            blockStun?.isEnabled = true
            blockStun?.summary = null
        }
        // 连后 DNS 自检（184）：只在 VPN 模式跑（仅代理模式系统 DNS
        // 本来就直连，探针结果没有意义），同 blockStun 一样在仅代理
        // 模式灰掉并说明，免得给人“已在自检”的错觉。不接
        // reloadListener：开关不进核心配置，连上时现读，拨动后下次
        // 连接生效，不需要重载当前连接。
        val dnsSelfCheck = findPreference<SwitchPreference>(Key.DNS_SELF_CHECK)
        if (DataStore.serviceMode == Key.MODE_PROXY) {
            dnsSelfCheck?.isEnabled = false
            dnsSelfCheck?.summary = getString(R.string.dns_self_check_summary_proxy_only)
        } else {
            dnsSelfCheck?.isEnabled = true
            dnsSelfCheck?.summary = null
        }
        val trafficSniffing = findPreference<Preference>(Key.TRAFFIC_SNIFFING)

        val bypassLan = findPreference<SwitchPreference>(Key.BYPASS_LAN)
        val bypassLanInCore = findPreference<SwitchPreference>(Key.BYPASS_LAN_IN_CORE)

        val remoteDns = findPreference<EditTextPreference>(Key.REMOTE_DNS)
        val directDns = findPreference<EditTextPreference>(Key.DIRECT_DNS)
        val enableDnsRouting = findPreference<SwitchPreference>(Key.ENABLE_DNS_ROUTING)
        val enableFakeDns = findPreference<SwitchPreference>(Key.ENABLE_FAKEDNS)
        // Optimistic DNS（第 14 项；2026-12-21 设置整理改折叠）：开关关时
        // 隐藏缓存有效期，不再置灰占位。存值保留，重新打开仍是原值。
        val dnsOptimisticEnabled = findPreference<SwitchPreference>(Key.DNS_OPTIMISTIC_ENABLED)
        val dnsOptimisticTimeout = findPreference<SimpleMenuPreference>(Key.DNS_OPTIMISTIC_TIMEOUT)
        if (dnsOptimisticEnabled != null && dnsOptimisticTimeout != null) {
            dnsOptimisticTimeout.isVisible = dnsOptimisticEnabled.isChecked
            dnsOptimisticEnabled.setOnPreferenceChangeListener { _, newValue ->
                dnsOptimisticTimeout.isVisible = newValue as Boolean
                needReload()
                true
            }
        }
        findPreference<Preference>("clearDnsCache")?.setOnPreferenceClickListener {
            clearDnsCache()
            true
        }

        // Hysteria2 增强（第 13 项）与 AnyTLS 会话复用（第 14 项）：全局设置，
        // 改动后重载服务；AnyTLS 三个数字框只接受数字输入，空 = 未设。
        val hy2BbrProfile = findPreference<SimpleMenuPreference>(Key.HY2_BBR_PROFILE)
        val hy2DisableChromeParrot = findPreference<SwitchPreference>(Key.HY2_DISABLE_CHROME_PARROT)
        val hy2HopIntervalMax = findPreference<SimpleMenuPreference>(Key.HY2_HOP_INTERVAL_MAX)
        val hy2BrutalDebug = findPreference<SwitchPreference>(Key.HY2_BRUTAL_DEBUG)
        val anytlsIdleCheckInterval = findPreference<EditTextPreference>(Key.ANYTLS_IDLE_CHECK_INTERVAL)
        val anytlsIdleTimeout = findPreference<EditTextPreference>(Key.ANYTLS_IDLE_TIMEOUT)
        val anytlsMinIdleSession = findPreference<EditTextPreference>(Key.ANYTLS_MIN_IDLE_SESSION)
        anytlsIdleCheckInterval?.setOnBindEditTextListener(EditTextPreferenceModifiers.Number)
        anytlsIdleTimeout?.setOnBindEditTextListener(EditTextPreferenceModifiers.Number)
        anytlsMinIdleSession?.setOnBindEditTextListener(EditTextPreferenceModifiers.Number)

        val logLevel = findPreference<LongClickListPreference>(Key.LOG_LEVEL)
        val mtu = findPreference<MTUPreference>(Key.MTU)
        findPreference<EditConfigPreference>(Key.GLOBAL_CUSTOM_CONFIG)?.let {
            globalCustomConfig = it
            it.useGlobalCustomConfig()
        }
        lastSeenGlobalCustomConfig = DataStore.globalCustomConfig

        logLevel?.let {
            it.setOnPreferenceChangeListener { _, _ ->
                needRestart()
                true
            }
            // 日志上限长按入口已删：-29 方案 A 把上限定死 2MB（保留后半段），
            // 再小的设置值都会被 rift.go 钳回 2048KB，入口留着只会误导
            // 人以为能调小。DataStore.logBufSize 与 rift.go 的钳制保留，
            // 上限实际恒为 2MB。
        }

        mixedPort?.setOnBindEditTextListener(EditTextPreferenceModifiers.Port)

        findPreference<Preference>(Key.METERED_NETWORK)?.let { metedNetwork ->
            if (Build.VERSION.SDK_INT < 28) {
                metedNetwork.remove()
            }
        }
        findPreference<SwitchPreference>(Key.PROXY_APPS)?.let {
            isProxyApps = it
            it.setOnPreferenceChangeListener { _, newValue ->
                // 191：这里不接管——拨开关只是进分应用页看一眼，
                // 页面还会把 proxyApps 强制拨回 true，「关」根本落
                // 不了地，唯一效果是误杀托管/取消 pending。真正的
                // 接管都在页面内：Disable chip、模式切换、名单编辑
                // 各自已接管，进门本身不是手动决定。
                startActivity(Intent(activity, AppManagerActivity::class.java))
                if (newValue as Boolean) DataStore.dirty = true
                newValue
            }
        }

        val profileTrafficStatistics =
            findPreference<SwitchPreference>(Key.PROFILE_TRAFFIC_STATISTICS)
        val speedInterval = findPreference<SimpleMenuPreference>(Key.SPEED_INTERVAL)
        if (profileTrafficStatistics != null && speedInterval != null) {
            profileTrafficStatistics.isEnabled = speedInterval.value.toString() != "0"
            speedInterval.setOnPreferenceChangeListener { _, newValue ->
                profileTrafficStatistics.isEnabled = newValue.toString() != "0"
                needReload()
                true
            }
        }

        serviceMode?.setOnPreferenceChangeListener { _, _ ->
            if (DataStore.serviceState.started) RiftApp.stopService()
            true
        }

        // Kill Switch（仅链接）：系统级断网保护只能在系统 VPN 设置里开，应用无权代开。
        // Intent 用字面量——Settings.ACTION_VPN_SETTINGS 常量是 API 24 才加的，
        // minSdk 21 直接引用会触发 lint NewApi；无该页面的机型由 runCatching 兜住。
        findPreference<Preference>(Key.KILL_SWITCH)?.setOnPreferenceClickListener {
            runCatching { startActivity(Intent("android.settings.VPN_SETTINGS")) }
            true
        }

        val acquireWakeLock = findPreference<SwitchPreference>(Key.ACQUIRE_WAKE_LOCK)
        findPreference<SwitchPreference>(Key.ENABLE_CLASH_API)?.setOnPreferenceChangeListener { _, newValue ->
            (activity as MainActivity?)?.refreshNavMenu(newValue as Boolean)
            needReload()
            true
        }

        // Auto speed test (step ②, 2026-11-25): switch/interval change re-schedules
        // the :bg periodic worker (or cancels it when switched off).
        val autoSpeedTestListener = Preference.OnPreferenceChangeListener { _, _ ->
            runOnDefaultDispatcher { AutoSpeedTest.reconfigure() }
            true
        }
        // 2026-12-21 设置整理：自动测速关时折叠隐藏间隔/仅 WiFi/线路/
        // 上次测速四项，存值保留。
        val autoSpeedTestChildren = listOfNotNull(
            findPreference<Preference>(Key.AUTO_SPEED_TEST_INTERVAL),
            findPreference<Preference>(Key.AUTO_SPEED_TEST_WIFI_ONLY),
            findPreference<Preference>(Key.AUTO_SPEED_TEST_MODE),
            findPreference<Preference>(Key.AUTO_SPEED_TEST_LAST_TIME),
        )
        findPreference<SwitchPreference>(Key.AUTO_SPEED_TEST_ENABLED)?.let { enabled ->
            autoSpeedTestChildren.forEach { it.isVisible = enabled.isChecked }
            enabled.onPreferenceChangeListener =
                Preference.OnPreferenceChangeListener { _, newValue ->
                    autoSpeedTestChildren.forEach { it.isVisible = newValue as Boolean }
                    runOnDefaultDispatcher { AutoSpeedTest.reconfigure() }
                    true
                }
        }
        findPreference<SimpleMenuPreference>(Key.AUTO_SPEED_TEST_INTERVAL)?.onPreferenceChangeListener =
            autoSpeedTestListener
        // "Last auto test" is display-only: show the last run time, or "never".
        findPreference<Preference>(Key.AUTO_SPEED_TEST_LAST_TIME)?.let { lastTime ->
            val ts = DataStore.autoSpeedTestLastTime
            lastTime.summary = if (ts > 0) Util.timeStamp2Text(ts)
            else getString(R.string.auto_speed_test_never)
        }

        // 用户手动改端口：记为非自动分配，之后端口冲突时 BaseService 不会
        // 静默把它打回默认（随机端口才自动重置）。
        mixedPort?.onPreferenceChangeListener = Preference.OnPreferenceChangeListener { _, _ ->
            DataStore.mixedPortAuto = false
            needReload()
            // 端口落盘在监听返回之后，下一帧再刷新地址行才读到新端口。
            view?.post { if (isAdded) refreshLanAddress() }
            true
        }
        // 本地代理认证开关/密码改动也要重载服务：运行中的核心仍用旧 users 配置，
        // 而诊断侧每次读最新 DataStore，错配会导致 URL 检查/流媒体报认证失败。
        localProxyAuth?.onPreferenceChangeListener =
            Preference.OnPreferenceChangeListener { _, newValue ->
                val authOn = newValue as Boolean
                mixedInboundUser?.isVisible = authOn
                mixedInboundPass?.isVisible = authOn
                needReload()
                view?.post { if (isAdded) refreshLanAddress() }
                true
            }
        // 373：用户名校验（trim 后非空、≤64、无空白/冒号/控制
        // 字符），非法拒绝保存并明示；合法存 trim 值——与输入
        // 不同时手动 setText 落 trim 值并返回 false，免框架把
        // 未 trim 的原文存进去。改动同密码接 reload 提示。
        mixedInboundUser?.onPreferenceChangeListener =
            Preference.OnPreferenceChangeListener { preference, newValue ->
                val raw = newValue as? String
                val normalized = LocalProxyUsername.normalize(raw)
                if (normalized == null) {
                    Toast.makeText(
                        requireContext(),
                        R.string.local_proxy_username_invalid,
                        Toast.LENGTH_SHORT,
                    ).show()
                    false
                } else {
                    if (normalized != raw) {
                        (preference as EditTextPreference).text = normalized
                    }
                    needReload()
                    normalized == raw
                }
            }
        mixedInboundPass?.onPreferenceChangeListener = reloadListener
        appendHttpProxy?.onPreferenceChangeListener = reloadListener
        showDirectSpeed?.onPreferenceChangeListener = reloadListener
        trafficSniffing?.onPreferenceChangeListener = reloadListener
        // 191：手动拨局域网两开关只清 managed、不取消 pending
        // （补全保留手动开关现值，见 onPresetSwitchTakeover）。
        val presetSwitchTakeoverListener = Preference.OnPreferenceChangeListener { _, _ ->
            FirstLaunchPreset.onPresetSwitchTakeover()
            needReload()
            true
        }
        bypassLan?.onPreferenceChangeListener = presetSwitchTakeoverListener
        bypassLanInCore?.onPreferenceChangeListener = presetSwitchTakeoverListener
        mtu?.onPreferenceChangeListener = reloadListener

        enableFakeDns?.onPreferenceChangeListener = reloadListener
        remoteDns?.onPreferenceChangeListener = reloadListener
        directDns?.onPreferenceChangeListener = reloadListener
        enableDnsRouting?.onPreferenceChangeListener = reloadListener
        dnsOptimisticTimeout?.onPreferenceChangeListener = reloadListener
        hy2BbrProfile?.onPreferenceChangeListener = reloadListener
        hy2DisableChromeParrot?.onPreferenceChangeListener = reloadListener
        hy2HopIntervalMax?.onPreferenceChangeListener = reloadListener
        hy2BrutalDebug?.onPreferenceChangeListener = reloadListener
        anytlsIdleCheckInterval?.onPreferenceChangeListener = reloadListener
        anytlsIdleTimeout?.onPreferenceChangeListener = reloadListener
        anytlsMinIdleSession?.onPreferenceChangeListener = reloadListener

        ipv6Mode?.onPreferenceChangeListener = reloadListener
        // 分应用名单只在建 VPN 时读一次，拨动后提示重载（断开重连生效）。
        // 186：四个防泄漏开关拨向危险值先确认（见 confirmDangerous）。
        systemTrafficProtection.confirmDangerous(
            false, R.string.danger_system_traffic_protection_off
        )
        blockStun.confirmDangerous(false, R.string.danger_block_stun_off)
        // DoT/DoQ 互斥：开强制代理自动关拦截；开拦截经危险确认后自动关
        // 强制代理（取消确认则两者都不动）。关任一侧不影响另一侧，可全关。
        forceDotProxy.confirmDangerous(
            false, R.string.danger_force_dot_proxy_off,
            onSafe = { if (blockDot?.isChecked == true) blockDot.isChecked = false },
        )
        blockDot.confirmDangerous(
            true, R.string.danger_block_dot_on,
            onSafe = {
                // 关拦截：强制代理显示按存值恢复——进页/sync 归一没落盘，
                // 存值还在，关拦截即自动恢复生效；联动拨动关掉的那种
                // 存值已是关，恢复即保持关，不替用户改主意。
                if (forceDotProxy != null) {
                    setCheckedDisplayOnly(forceDotProxy, DataStore.forceDotProxy)
                }
            },
            onConfirmed = {
                if (forceDotProxy?.isChecked == true) forceDotProxy.isChecked = false
            },
        )
        allowAccess?.onPreferenceChangeListener =
            Preference.OnPreferenceChangeListener { _, _ ->
                needReload()
                view?.post { if (isAdded) refreshLanAddress() }
                true
            }

        acquireWakeLock?.onPreferenceChangeListener = reloadListener
        if (::globalCustomConfig.isInitialized) {
            globalCustomConfig.onPreferenceChangeListener = reloadListener
        }
    }

    // 186：外部写入（首启预设后台落盘等）后设置页开关 UI 必须跟上，
    // 不能出现存值已开、界面还显示关的陈旧状态。onResume 全量同步
    // 路由页开关，页面打开期间的外部写入经数据存储监听即时同步。
    // 局域网地址行（2026-12-21 设置整理）：允许局域网连接开才展开，
    // 显示本机 Wi-Fi 地址:代理端口，点击复制。只认 Wi-Fi 网络的私网
    // IPv4——蜂窝网络的地址是运营商内网 IP，展示出来既连不上又误导，
    // 未连 Wi-Fi 明示。VPN 开着时 activeNetwork 是 VPN，须遍历
    // allNetworks 找 Wi-Fi 那条；且须排除 TRANSPORT_VPN——TUN 网络
    // 的 caps 也带底层 Wi-Fi transport，只判 WiFi 会把 TUN 地址
    // （172.19.0.1 之类私网段）当局域网地址显示，与 LeakChecks /
    // UdpProbe 遍历 allNetworks 的既有口径一致。
    private fun refreshLanAddress() {
        val pref = findPreference<Preference>("lanAddress") ?: return
        // 与核心 lanListenEnabled 同口径：认证关时入站只绑 127.0.0.1，
        // 地址行展开了也是假的，两开关都开才显示。
        val allow = findPreference<SwitchPreference>(Key.ALLOW_ACCESS)
        val auth = findPreference<SwitchPreference>(Key.LOCAL_PROXY_AUTH)
        // 搜索跳入定位本行时临时展开（见 highlightKey），
        // 地址摘要照常算，开关存值不动。
        pref.isVisible = (allow?.isChecked == true &&
            auth?.isChecked == true) || highlightKey == "lanAddress"
        if (!pref.isVisible) return
        val cm = RiftApp.connectivity
        val wifiIp = cm.allNetworks.firstNotNullOfOrNull { network ->
            val caps = cm.getNetworkCapabilities(network) ?: return@firstNotNullOfOrNull null
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            ) {
                return@firstNotNullOfOrNull null
            }
            cm.getLinkProperties(network)?.linkAddresses
                ?.firstOrNull { it.address is Inet4Address && it.address.isSiteLocalAddress }
                ?.address?.hostAddress
        }
        pref.summary = if (wifiIp != null) {
            "$wifiIp:${DataStore.mixedPort}"
        } else {
            getString(R.string.lan_address_no_wifi)
        }
    }

    // 清空 DNS 缓存（2026-12-21 设置整理）：清 FakeIP 映射 + DNS 缓存。
    // 途径按核心状态分三路，失败明示、不假报成功：
    // ① 连接中且 Clash API 开：POST /cache/dns/flush + /cache/fakeip/flush
    //    （sing-box experimental/clashapi/cache.go，内存与 cache.db 一并清，
    //    是唯一能清运行中内存缓存的正规接口；libcore 未暴露等价方法）。
    // ② 连接中但 Clash API 关：核心占着 cache.db 的 bbolt 锁且内存缓存
    //    无接口可达，删文件也只删到下次启动、当前映射还在——不做假动作，
    //    明示断开后可清。
    // ③ 未连接：删 no_backup/cache.db（核心工作目录，InitCore chdir 处）。
    //    同库还存 selector/mode 等少量状态，一并重置无碍；规则集是本地
    //    .srs 文件，不受影响。文件不存在视为已清。
    private fun clearDnsCache() {
        val ctx = context ?: return
        if (DataStore.serviceState.started && !DataStore.enableClashAPI) {
            Toast.makeText(ctx, R.string.dns_cache_clear_clash_api_off, Toast.LENGTH_LONG).show()
            return
        }
        runOnIoDispatcher {
            val ok = runCatching {
                if (DataStore.serviceState.started) {
                    listOf("dns", "fakeip").all { kind ->
                        val conn = URL("http://127.0.0.1:9090/cache/$kind/flush")
                            .openConnection(Proxy.NO_PROXY) as HttpURLConnection
                        try {
                            conn.requestMethod = "POST"
                            conn.setRequestProperty(
                                "Authorization", "Bearer ${DataStore.clashApiSecret}"
                            )
                            conn.connectTimeout = 3000
                            conn.readTimeout = 3000
                            conn.responseCode in 200..299
                        } finally {
                            conn.disconnect()
                        }
                    }
                } else {
                    val cacheDb = File(RiftApp.application.noBackupFilesDir, "cache.db")
                    !cacheDb.exists() || cacheDb.delete()
                }
            }.getOrDefault(false)
            runOnMainDispatcher {
                Toast.makeText(
                    ctx,
                    if (ok) R.string.dns_cache_cleared else R.string.dns_cache_clear_failed,
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    private var syncingRouteSwitches = false
    private var dangerDialogShowing = false

    // 只改开关 UI 显示、不落盘：临时关 persistent 再 setChecked，
    // persistBoolean 因 shouldPersist()=false 直接返回，notifyChanged
    // 照常发、界面照常刷新。用于 DoT/DoQ 归一这类显示与存值有意
    // 不一致的场合——存值留给核心口径（拦截为准）与关拦截后恢复。
    private fun setCheckedDisplayOnly(pref: SwitchPreference, checked: Boolean) {
        if (pref.isChecked == checked) return
        val wasPersistent = pref.isPersistent
        pref.isPersistent = false
        try {
            pref.isChecked = checked
        } finally {
            pref.isPersistent = wasPersistent
        }
    }

    private fun syncRouteSwitches() {
        if (syncingRouteSwitches || preferenceScreen == null) return
        syncingRouteSwitches = true
        try {
            val store = DataStore.configurationStore
            fun sync(key: String, default: Boolean) {
                findPreference<SwitchPreference>(key)?.let {
                    val value = store.getBoolean(key) ?: default
                    if (it.isChecked != value) it.isChecked = value
                }
            }
            sync(Key.PROXY_APPS, false)
            sync(Key.SYSTEM_TRAFFIC_PROTECTION, true)
            sync(Key.BYPASS_LAN, false)
            sync(Key.BYPASS_LAN_IN_CORE, false)
            sync(Key.BLOCK_STUN, false)
            sync(Key.BLOCK_DOT, false)
            sync(Key.DNS_SELF_CHECK, true)
            // 强制代理显示 = 存值 && !拦截：外部写入（预设/恢复）把两者
            // 写成同开时只归一显示、不落盘（核心本就以拦截为准），存值
            // 保留、关拦截自动恢复；外部把拦截写关时这里也把显示恢复
            // 回存值。全程 display-only，sync 不替用户改存值。
            // syncingRouteSwitches 守卫防递归。
            findPreference<SwitchPreference>(Key.FORCE_DOT_PROXY)?.let { force ->
                val stored = store.getBoolean(Key.FORCE_DOT_PROXY) ?: true
                val block = findPreference<SwitchPreference>(Key.BLOCK_DOT)
                setCheckedDisplayOnly(force, stored && block?.isChecked != true)
            }
        } finally {
            syncingRouteSwitches = false
        }
    }

    override fun onPreferenceDataStoreChanged(store: PreferenceDataStore, key: String) {
        if (key !in ROUTE_SWITCH_KEYS) return
        view?.post { if (isAdded) syncRouteSwitches() }
    }

    // 折叠显隐按当前存值重算（认证密码/乐观 DNS 缓存期/自动测速
    // 子项）：onCreatePreferences 与拨动监听只覆盖进页与手动拨动，
    // 页面在后台时外部写入（备份恢复等）改了存值，回来显隐与父
    // 开关显示都会是旧的。父开关 display-only 同步到存值（不落盘、
    // 不触发 change 监听的副作用），子项显隐随存值走。
    private fun syncFoldVisibility() {
        // 搜索跳入定位的子项保持展开（见 highlightKey），
        // 其余按父开关存值折叠。
        findPreference<SwitchPreference>(Key.LOCAL_PROXY_AUTH)?.let { auth ->
            val value = DataStore.localProxyAuthEnabled
            setCheckedDisplayOnly(auth, value)
            findPreference<EditTextPreference>(Key.MIXED_INBOUND_USER)?.isVisible =
                value || highlightKey == Key.MIXED_INBOUND_USER
            findPreference<EditTextPreference>(Key.MIXED_INBOUND_PASS)?.isVisible =
                value || highlightKey == Key.MIXED_INBOUND_PASS
        }
        findPreference<SwitchPreference>(Key.DNS_OPTIMISTIC_ENABLED)?.let { enabled ->
            val value = DataStore.dnsOptimisticEnabled
            setCheckedDisplayOnly(enabled, value)
            findPreference<SimpleMenuPreference>(Key.DNS_OPTIMISTIC_TIMEOUT)?.isVisible =
                value || highlightKey == Key.DNS_OPTIMISTIC_TIMEOUT
        }
        findPreference<SwitchPreference>(Key.AUTO_SPEED_TEST_ENABLED)?.let { enabled ->
            val value = DataStore.autoSpeedTestEnabled
            setCheckedDisplayOnly(enabled, value)
            listOf(
                Key.AUTO_SPEED_TEST_INTERVAL,
                Key.AUTO_SPEED_TEST_WIFI_ONLY,
                Key.AUTO_SPEED_TEST_MODE,
                Key.AUTO_SPEED_TEST_LAST_TIME,
            ).forEach { key ->
                findPreference<Preference>(key)?.isVisible =
                    value || highlightKey == key
            }
        }
    }

    override fun onResume() {
        super.onResume()
        DataStore.configurationStore.registerChangeListener(this)
        syncRouteSwitches()
        syncFoldVisibility()
        refreshLanAddress()

        if (::globalCustomConfig.isInitialized) {
            globalCustomConfig.notifyChanged()
            val current = DataStore.globalCustomConfig
            if (lastSeenGlobalCustomConfig != null &&
                lastSeenGlobalCustomConfig != current
            ) {
                needReload()
            }
            lastSeenGlobalCustomConfig = current
        }
    }

    override fun onPause() {
        DataStore.configurationStore.unregisterChangeListener(this)
        super.onPause()
    }

}
