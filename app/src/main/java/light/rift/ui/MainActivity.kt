package light.rift.ui

import android.Manifest.permission.POST_NOTIFICATIONS
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.RemoteException
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.IdRes
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.drawerlayout.widget.DrawerLayout
import androidx.preference.PreferenceDataStore
import com.google.android.material.card.MaterialCardView
import com.google.android.material.snackbar.Snackbar
import light.rift.Action
import light.rift.BuildConfig
import light.rift.GroupType
import light.rift.Key
import light.rift.R
import light.rift.RiftApp
import light.rift.aidl.IRiftAppService
import light.rift.aidl.SpeedDisplayData
import light.rift.aidl.TrafficData
import light.rift.bg.BaseService
import light.rift.bg.RiftConnection
import light.rift.bg.ServiceNotification
import light.rift.core.ServiceMap
import light.rift.database.DataStore
import light.rift.database.GroupManager
import light.rift.database.ProfileManager
import light.rift.database.ProxyGroup
import light.rift.database.SubscriptionBean
import light.rift.database.preference.OnPreferenceDataStoreChangeListener
import light.rift.databinding.LayoutMainBinding
import light.rift.fmt.AbstractBean
import light.rift.fmt.KryoConverters
import light.rift.group.GroupInterfaceAdapter
import light.rift.group.GroupUpdater
import light.rift.ktx.Logs
import light.rift.ktx.RiftAlertDialogBuilder
import light.rift.ktx.alert
import light.rift.ktx.getColorAttr
import light.rift.ktx.isPlay
import light.rift.ktx.isPreview
import light.rift.ktx.launchCustomTab
import light.rift.ktx.onMainDispatcher
import light.rift.ktx.parseProxies
import light.rift.ktx.readableMessage
import light.rift.ktx.runOnDefaultDispatcher
import light.rift.ktx.runOnMainDispatcher
import light.rift.core.utils.Util

// 抽屉毛玻璃方案二（2026-12-18 设计文稿）：毛玻璃给抽屉本体，
// 右侧遮罩取消模糊、只留暖深棕轻暗。抽屉填充暖白 #F7F3EC 76%
// 不透明（夜间深暖 #171410 同档），内部分组卡 #FFFDF9 72%，透出底下
// 快照，快照层模糊
// 22dp，右缘 1dp 亮边（白天白 65%、夜间白 18% 防刺眼）
// + 暖深棕柔和阴影。选中行暖杏 #FFEBD4 80% + 陶土棕字标。
private const val DRAWER_GLASS_FILL_ALPHA = 0xC2 // 76%（菜单/协议/抽屉填充同档）
private const val DRAWER_GLASS_CARD_ALPHA = 0xB8 // 72%（与协议卡同档，光影透得出）
private const val DRAWER_GLASS_BLUR_DP = 22f
private const val DRAWER_SCRIM_DAY = 0x2E2C2621 // 暖深棕 18%（16-20%）
private const val DRAWER_SCRIM_NIGHT = 0x4D2C2621 // 夜间加深一档 30%

class MainActivity : ThemedActivity(),
    RiftConnection.Callback,
    OnPreferenceDataStoreChangeListener {

    companion object {
        // 首启预设应用中（185）：转屏重建时不要再弹一次选择框，
        // 更不能让重建后的“自己设置”与正在写入的预设竞态。
        @Volatile
        private var firstLaunchPresetApplying = false

        // 首启预设等授权返回（186）：去系统设置授应用列表权限后，
        // onResume 自动补算名单，不让用户再找入口。
        @Volatile
        private var firstLaunchPresetAwaitingPermission = false

        @Volatile
        private var firstLaunchPresetLastSilentAttemptMs = 0L

        // 189 名单托管静默重算本进程已触发过：Activity 重建（转屏/
        // 夜间切换）不重复跑；进程冷启动标记自然重置，下次冷启动
        // 再重算（连接中跳过的也靠下次冷启动重试）。
        @Volatile
        private var managedListRefreshTriggered = false
    }

    private var startupPromptsDone = false

    lateinit var binding: LayoutMainBinding

    // 抽屉当前选中行（2026-11-10 第 19 项手写行）：displayFragmentWithId 与
    // Activity 重建后都经 updateDrawerItemSelection 更新，点已在当前页的行只关抽屉。
    private var selectedDrawerId: Int = R.id.nav_configuration

    // -131 D2：上一次速度回调里核心报的主代理成员 tag。failover 组由核心
    // 按 3m 探活自动切成员，tag 变了才重算状态卡节点名；连上时清掉，保证
    // 重连后第一次回调就重算。
    private var lastActiveOutboundTag: String? = null

    // -145：failover 组当前在跑的成员 id（由 onFailoverMemberChanged 维护，
    // 供状态卡 refreshStatusCard 用；非 failover 分组时忽略）。
    @Volatile
    var currentFailoverMemberId: Long? = null

    // 抽屉毛玻璃快照（方案二）：抽屉拉开时截的主内容 1/4 缩略图，
    // 模糊后垫在抽屉填充下；关抽屉即释放，不常驻。
    private var drawerBackdropBitmap: Bitmap? = null
    private var drawerBackdropTried = false

    // 延时重测进行中标记（状态卡徽章点按）：防连点并发测两次。
    private var retestInFlight = false

    // 低内存设备（玻璃与景深共用；设备属性，不会变，懒加载一次）。
    private val isLowRamDevice: Boolean by lazy {
        (getSystemService(ACTIVITY_SERVICE) as ActivityManager).isLowRamDevice
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 应用内更新的安装授权 launcher（0.2.29 -26）：必须在 onStart 前注册。
        AppUpdater.registerInstallLauncher(this)

        // 首启预设判定（185）须在节点页建种子组、链接导入之前：
        // 这时库里只有种子组/无节点才算全新；老用户在此静默盖章。
        // 弹窗本身等界面建好后再出（见 onCreate 末尾），预览提示、
        // 更新检查都排到用户选择之后，不叠弹窗；通知权限不在启动时
        // 要，延后到首次点连接（187，见 connectWithNotificationPermission）。
        val showFirstLaunchPreset =
            !firstLaunchPresetApplying && FirstLaunchPreset.shouldShow()
        // 186：上次选了预设但名单待授权补全，这次启动先补算，
        // 补不完且从未主动提示过才弹授权引导（187 只弹一次）；
        // 绝不能被老用户判定静默盖章。
        val pendingFirstLaunchPreset =
            !firstLaunchPresetApplying && FirstLaunchPreset.isPending()

        binding = LayoutMainBinding.inflate(layoutInflater)
        // 抽屉：手写行（2026-11-10 第 19 项，OwnBox 式），不用 NavigationView，
        // 旧 nav_view_black 也随之去掉，只剩一个抽屉容器。
        // 抽屉宽按本机算：min(280dp, 屏宽 × 0.64)，两台机占屏比例一致。
        // 之前 min(280dp, 屏宽 - 56dp) 两台都是 280dp，但 15 屏小、占比更大，
        // 看上去更宽更笨重（2026-11-15）。按比例后 14 Pro 仍 280dp，15 约 267dp。
        // 320dp 对这几个短词太宽了，280dp 更像抽屉（-7 改）。
        val drawerWidth = minOf(
            (280 * resources.displayMetrics.density).toInt(),
            (resources.displayMetrics.widthPixels * 0.64).toInt(),
        )
        binding.navView.layoutParams = binding.navView.layoutParams.apply { width = drawerWidth }
        // 抽屉行点按：已在当前页只关抽屉，否则切页（与旧 NavigationView 行为一致）。
        listOf(
            binding.navConfiguration to R.id.nav_configuration,
            binding.navGroup to R.id.nav_group,
            binding.navRoute to R.id.nav_route,
            binding.navLog to R.id.nav_log,
            binding.navDashboard to R.id.nav_dashboard,
            binding.navConnections to R.id.nav_connections,
            binding.navUsage to R.id.nav_usage,
            binding.navTools to R.id.nav_tools,
            binding.navAbout to R.id.nav_about,
            binding.navSettings to R.id.nav_settings,
        ).forEach { (row, id) -> row.setOnClickListener { onDrawerRowClicked(id) } }

        // 抽屉头留白：nav_view 已有 fitsSystemWindows，系统已把状态栏高度
        // 算进容器顶部内边距，这里只补 12dp 缝。之前把状态栏高度又加了一遍，
        // 头顶空出一大片（-7 修）。
        val headerView = binding.navHeader
        val gap = (12 * resources.displayMetrics.density).toInt()
        headerView.root.updatePadding(top = gap)

        if (savedInstanceState == null) {
            displayFragmentWithId(R.id.nav_configuration)
        } else {
            // Activity 重建（如切黑白模式）：FragmentManager 会自动恢复当前页，
            // 抽屉选中态跟着恢复，否则还停在默认的配置行。
            // 非抽屉页（如设置页打开的日志）不映射，保持默认选中。
            val current = supportFragmentManager.findFragmentById(R.id.fragment_holder)
            if (current is ToolbarFragment) {
                updateDrawerItemSelection(idForFragment(current))
            }
        }
        onBackPressedDispatcher.addCallback {
            // 返回键：多选模式先退出多选；节点页回桌面；分类子页回设置总表；其他页回节点页。
            val current = supportFragmentManager.findFragmentById(R.id.fragment_holder)
            if (current is ConfigurationFragment) {
                val adapter = current.getCurrentGroupFragment()?.adapter
                if (adapter?.selectionMode == true) {
                    adapter.exitSelectionMode()
                    return@addCallback
                }
            }
            when {
                current is ConfigurationFragment -> moveTaskToBack(true)
                current is SettingsCategoryFragment -> displayFragment(SettingsFragment())
                else -> displayFragmentWithId(R.id.nav_configuration)
            }
        }

        setContentView(binding.root)
        setupDrawerGlass()
        applyDrawerGlass()
        changeState(BaseService.State.Idle)
        connection.connect(this, this)
        DataStore.configurationStore.registerChangeListener(this)
        GroupManager.userInterface = GroupInterfaceAdapter(this)

        if (intent?.action == Intent.ACTION_VIEW) {
            onNewIntent(intent)
        }
        // 连后 DNS 自检通知冷启动点进来（184）：直达泄露检测页。
        // 只在首次创建时处理，Activity 重建（转屏/夜间切换）不重复跳。
        if (savedInstanceState == null) {
            handleOpenLeakCheck(intent)
        }

        refreshNavMenu(DataStore.enableClashAPI)

        when {
            showFirstLaunchPreset ->
                showFirstLaunchPresetDialog { runStartupPromptsOnce() }
            pendingFirstLaunchPreset ->
                runFirstLaunchPresetApply(completing = true) { runStartupPromptsOnce() }
            else -> {
                runStartupPromptsOnce()
                // 189：非首启弹窗、非 pending 的冷启动，异步静默
                // 重算托管名单（新装国内应用自动进直连）；不挡首帧，
                // 不影响上面的启动提示。托管/完整性/连接判定都在
                // refreshManagedList 内，非托管直接返回。
                runManagedListRefreshOnce()
            }
        }
    }

    /**
     * 189 名单托管静默重算触发：本进程只跑一次（防转屏/夜间切换
     * 重建重复跑），后台线程执行不挡首帧；首启预设应用中不触发
     * （名单正由应用/补全流程写，重算只会竞态）。连接中、表不
     * 完整、非托管等跳过判定在 refreshManagedList 内。
     */
    private fun runManagedListRefreshOnce() {
        if (firstLaunchPresetApplying || managedListRefreshTriggered) return
        managedListRefreshTriggered = true
        runOnDefaultDispatcher { FirstLaunchPreset.refreshManagedList() }
    }

    /**
     * 首启预设选择（185，186 修静默失败）：不可取消，必须二选一；
     * 选择前杀进程标记未落盘，下次启动再弹。应用过程有进度弹窗，
     * 结果必须接住：成功才算完成；名单待授权弹引导；失败弹重试。
     * 绝不重演 185「点了预设、后台失败、界面毫无提示」。
     */
    private fun showFirstLaunchPresetDialog(onDone: () -> Unit) {
        RiftAlertDialogBuilder(this)
            .setTitle(R.string.first_launch_preset_title)
            .setMessage(R.string.first_launch_preset_message)
            .setCancelable(false)
            .setPositiveButton(R.string.first_launch_preset_apply) { _, _ ->
                runFirstLaunchPresetApply(completing = false, onDone)
            }
            .setNegativeButton(R.string.first_launch_preset_skip) { _, _ ->
                FirstLaunchPreset.skip()
                onDone()
            }
            .show()
    }

    private fun runFirstLaunchPresetApply(completing: Boolean, onDone: () -> Unit) {
        if (firstLaunchPresetApplying) return
        firstLaunchPresetApplying = true
        val progress = RiftAlertDialogBuilder(this)
            .setTitle(R.string.first_launch_preset_title)
            .setMessage(R.string.first_launch_preset_applying)
            .setCancelable(false)
            .create()
        progress.show()
        runOnDefaultDispatcher {
            val result = try {
                if (completing) {
                    FirstLaunchPreset.completePending()
                } else {
                    FirstLaunchPreset.applyRecommended()
                }
            } catch (e: Throwable) {
                Logs.w(e)
                FirstLaunchPreset.ApplyResult.FAILED
            } finally {
                firstLaunchPresetApplying = false
            }
            runOnMainDispatcher {
                runCatching { progress.dismiss() }
                if (isFinishing || isDestroyed) return@runOnMainDispatcher
                when (result) {
                    FirstLaunchPreset.ApplyResult.APPLIED -> onDone()
                    FirstLaunchPreset.ApplyResult.NEEDS_APP_LIST_PERMISSION ->
                        showFirstLaunchPresetPermissionDialog(onDone)
                    FirstLaunchPreset.ApplyResult.FAILED ->
                        showFirstLaunchPresetFailedDialog(completing, onDone)
                }
            }
        }
    }

    /**
     * 名单待授权补全（186）：五开关已生效，只差全名单。
     * 授权引导只主动弹一次（187）：弹前先查标记，已提示过（点过
     * 稍后/去授权/不再提示，或弹窗期间进程被杀）一律静默 onDone，
     * 冷启动 completing 与 onResume 从系统设置返回补算不完整都不
     * 再二次弹；未提示过则先落标记再弹，保证只出这一次。
     * 「不再提示」的 abandonPending 语义不变，仍作废 pending。
     */
    private fun showFirstLaunchPresetPermissionDialog(onDone: () -> Unit) {
        if (DataStore.firstLaunchPresetPermissionPrompted) {
            onDone()
            return
        }
        DataStore.firstLaunchPresetPermissionPrompted = true
        RiftAlertDialogBuilder(this)
            .setTitle(R.string.first_launch_preset_title)
            .setMessage(R.string.first_launch_preset_permission_message)
            .setCancelable(false)
            .setPositiveButton(R.string.first_launch_preset_grant) { _, _ ->
                firstLaunchPresetAwaitingPermission = true
                val intent = Intent(
                    android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS
                ).apply {
                    data = Uri.fromParts("package", packageName, null)
                }
                runCatching { startActivity(intent) }.onFailure {
                    firstLaunchPresetAwaitingPermission = false
                    onDone()
                }
            }
            .setNegativeButton(R.string.first_launch_preset_later) { _, _ -> onDone() }
            .setNeutralButton(R.string.first_launch_preset_abandon) { _, _ ->
                FirstLaunchPreset.abandonPending()
                onDone()
            }
            .show()
    }

    /** 应用失败（186）：未盖章，可重试；不许静默当成功。 */
    private fun showFirstLaunchPresetFailedDialog(completing: Boolean, onDone: () -> Unit) {
        RiftAlertDialogBuilder(this)
            .setTitle(R.string.first_launch_preset_title)
            .setMessage(R.string.first_launch_preset_failed_message)
            .setCancelable(false)
            .setPositiveButton(R.string.first_launch_preset_retry) { _, _ ->
                runFirstLaunchPresetApply(completing, onDone)
            }
            .setNegativeButton(
                if (completing) R.string.first_launch_preset_later
                else R.string.first_launch_preset_skip
            ) { _, _ ->
                if (!completing) FirstLaunchPreset.skip()
                onDone()
            }
            .show()
    }

    private fun runStartupPromptsOnce() {
        if (startupPromptsDone) return
        startupPromptsDone = true
        runStartupPrompts()
    }

    /**
     * 启动时提示串行：预览版提示 → 每日更新检查。
     * 通知权限不在启动时要（187）：首启弹窗已经够多，延后到首次
     * 点连接时再请求（见 connectWithNotificationPermission）。
     */
    private fun runStartupPrompts() {
        if (isPreview) {
            RiftAlertDialogBuilder(this)
                .setTitle(BuildConfig.PRE_VERSION_NAME)
                .setMessage(R.string.preview_version_hint)
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }

        // 应用内更新每天自动查一次（0.2.29 -26）：静默，有更新才弹对话框。
        AppUpdater.checkDaily(this)
    }

    override fun onResume() {
        super.onResume()
        // 从安装授权设置回来时再认一次：用户开了权限按返回键时 launcher
        // 回调是 RESULT_CANCELED，待安装的包靠这里补装。
        AppUpdater.retryPendingInstall(this)
        // 首启预设授权返回（186）：从系统设置回来自动补算名单；
        // 仍未授权也不再弹引导（187 标记已落，补算走
        // showFirstLaunchPresetPermissionDialog 时静默 onDone）。
        if (firstLaunchPresetAwaitingPermission) {
            firstLaunchPresetAwaitingPermission = false
            runFirstLaunchPresetApply(completing = true) { runStartupPromptsOnce() }
        } else if (!firstLaunchPresetApplying && FirstLaunchPreset.isPending() &&
            System.currentTimeMillis() - firstLaunchPresetLastSilentAttemptMs > 30_000
        ) {
            firstLaunchPresetLastSilentAttemptMs = System.currentTimeMillis()
            // 从分应用页等处回来时静默试补全（186）：用户可能已在
            // 那边授了权限；补得完就盖章，补不完不弹窗打扰，
            // 引导只在从未主动提示过时于下次冷启动出一次（187）。
            // 手动改过名单时 pending 已作废。
            firstLaunchPresetApplying = true
            runOnDefaultDispatcher {
                try {
                    FirstLaunchPreset.completePending()
                } finally {
                    firstLaunchPresetApplying = false
                }
            }
        }
    }

    fun refreshNavMenu(clashApi: Boolean) {
        // 实时连接入口只在 Clash API 开时出现（行隐藏，不切页）。
        binding.navConnections.isVisible = clashApi
        // 173：仪表板入口只在 Clash API 开且已连接时出现——它依赖正在
        // 运行的 Clash API 服务（127.0.0.1:9090/ui），没启动或开关关时
        // 都只是个打不开的入口（404/拒绝连接）。开关拨动时由设置页调这里
        // 重算，连接/断开时由 changeState() 重算，不要只在启动时算一次。
        binding.navDashboard.isVisible = clashApi && DataStore.serviceState.connected
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)

        // 连后 DNS 自检通知热启动点进来（184）：直达泄露检测页。
        if (handleOpenLeakCheck(intent)) return

        val uri = intent.data ?: return

        runOnDefaultDispatcher {
            if (uri.scheme == "sn" && uri.host == "subscription" || uri.scheme == "clash") {
                importSubscription(uri)
            } else {
                importProfile(uri)
            }
        }
    }

    // 连后 DNS 自检异常通知（184）带 Action.OPEN_LEAK_CHECK 进来时，
    // 打开工具页并落到泄露检测标签；处理完摘掉标记，免得重建时再跳。
    private fun handleOpenLeakCheck(intent: Intent?): Boolean {
        if (intent?.getBooleanExtra(Action.OPEN_LEAK_CHECK, false) != true) return false
        intent.removeExtra(Action.OPEN_LEAK_CHECK)
        displayFragment(ToolsFragment.newInstance(ToolsFragment.TAB_LEAK_CHECK))
        updateDrawerItemSelection(R.id.nav_tools)
        return true
    }

    fun urlTest(): Int {
        if (!DataStore.serviceState.connected || connection.service == null) {
            error("not started")
        }
        return connection.service!!.urlTest()
    }

    fun routeMatch(target: String, port: Int): String {
        if (!DataStore.serviceState.connected || connection.service == null) {
            error("not started")
        }
        return connection.service!!.routeMatch(target, port)
    }

    fun networkQualityTest(
        outboundTag: String,
        configURL: String,
        serial: Boolean,
        maxRuntimeSeconds: Int,
        useHTTP3: Boolean,
    ): String {
        if (!DataStore.serviceState.connected || connection.service == null) {
            error("not started")
        }
        return connection.service!!.networkQualityTest(
            outboundTag, configURL, serial, maxRuntimeSeconds, useHTTP3
        )
    }

    fun stunNATTest(server: String): String {
        if (!DataStore.serviceState.connected || connection.service == null) {
            error("not started")
        }
        return connection.service!!.stunNATTest(server)
    }

    suspend fun importSubscription(uri: Uri) {
        val group: ProxyGroup

        val url = uri.getQueryParameter("url")
        if (!url.isNullOrBlank()) {
            group = ProxyGroup(type = GroupType.SUBSCRIPTION)
            val subscription = SubscriptionBean()
            group.subscription = subscription
            // 183：新建订阅的自动更新间隔固定为 1440 分钟（原全局默认值）。
            subscription.autoUpdateDelay = 1440

            // cleartext format
            subscription.link = url
            group.name = uri.getQueryParameter("name")
        } else {
            val data = uri.encodedQuery.takeIf { !it.isNullOrBlank() } ?: return
            try {
                group = KryoConverters.deserialize(
                    ProxyGroup().apply { export = true }, Util.zlibDecompress(Util.b64Decode(data))
                ).apply {
                    export = false
                }
            } catch (e: Exception) {
                onMainDispatcher {
                    alert(e.readableMessage).show()
                }
                return
            }
        }

        // 审核 #10：深链订阅只放行 http/https——content/file 等
        // scheme 不许借深链读本地文件或走别的抓取路径。url 参数与
        // Kryo 组内 link 两条路都查。
        val link = group.subscription?.link.orEmpty()
        val linkUri = Uri.parse(link)
        if (link.isNotBlank() && linkUri.scheme != "http" && linkUri.scheme != "https") {
            onMainDispatcher {
                alert(getString(R.string.subscription_import_invalid_url)).show()
            }
            return
        }

        // name 缺省时只拿 host 充数，不拿完整链接/token 进确认框。
        val name = group.name.takeIf { !it.isNullOrBlank() }
            ?: linkUri.host?.takeIf { it.isNotBlank() }
            ?: group.subscription?.token?.takeIf { it.isNotBlank() }
                ?.let { "Subscription" }
        if (name.isNullOrBlank()) return

        group.name = group.name.takeIf { !it.isNullOrBlank() }
            ?: ("Subscription #" + System.currentTimeMillis())

        onMainDispatcher {

            displayFragmentWithId(R.id.nav_group)

            // 审核 #10：确认框必显真实 host，name 可伪装藏主机；
            // 只显 host 不显完整链接，token 不进弹窗截图。
            val host = linkUri.host ?: linkUri.authority.orEmpty()
            val message = getString(R.string.subscription_import_message, name) +
                if (host.isNotBlank()) {
                    "\n" + getString(R.string.import_real_host, host)
                } else {
                    ""
                }
            RiftAlertDialogBuilder(this@MainActivity).setTitle(R.string.subscription_import)
                .setMessage(message)
                .setPositiveButton(R.string.yes) { _, _ ->
                    runOnDefaultDispatcher {
                        finishImportSubscription(group)
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()

        }

    }

    private suspend fun finishImportSubscription(subscription: ProxyGroup) {
        GroupManager.createGroup(subscription)
        GroupUpdater.startUpdate(subscription, true)
    }

    suspend fun importProfile(uri: Uri) {
        val profile = try {
            parseProxies(uri.toString()).profiles.getOrNull(0) ?: error(getString(R.string.no_proxies_found))
        } catch (e: Exception) {
            onMainDispatcher {
                alert(e.readableMessage).show()
            }
            return
        }

        onMainDispatcher {
            // 审核 #10：确认框必显真实 server:port，节点名可伪装。
            RiftAlertDialogBuilder(this@MainActivity).setTitle(R.string.profile_import)
                .setMessage(
                    getString(R.string.profile_import_message, profile.displayName()) +
                        "\n" + getString(
                            R.string.import_real_host,
                            "${profile.serverAddress}:${profile.serverPort}"
                        )
                )
                .setPositiveButton(R.string.yes) { _, _ ->
                    runOnDefaultDispatcher {
                        finishImportProfile(profile)
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

    }

    private suspend fun finishImportProfile(profile: AbstractBean) {
        val targetId = DataStore.selectedGroupForImport()

        ProfileManager.createProfile(targetId, profile)

        onMainDispatcher {
            displayFragmentWithId(R.id.nav_configuration)

            snackbar(resources.getQuantityString(R.plurals.added, 1, 1)).show()
        }
    }

    private fun onDrawerRowClicked(@IdRes id: Int) {
        if (id == selectedDrawerId) {
            binding.drawerLayout.closeDrawers()
        } else {
            displayFragmentWithId(id)
        }
    }

    // 抽屉选中态：跟当前页走，不只在初次打开时标一次。
    // 切页（displayFragmentWithId）与 Activity 重建后都调这里。
    private fun updateDrawerItemSelection(@IdRes selectedId: Int) {
        selectedDrawerId = selectedId
        // 图标/文字色沿用抽屉旧选择器（navigation_icon.xml）：选中用主文字色，
        // 未选中用 textColorPrimary，与 NavigationView 时代一致。
        val rowColors = ContextCompat.getColorStateList(this, R.color.navigation_icon)
        val selectedColor = if (isNightMode) {
            rowColors?.getColorForState(
                intArrayOf(android.R.attr.state_checked), Color.BLACK
            ) ?: Color.BLACK
        } else {
            0xFF9C5228.toInt() // 陶土棕，配暖杏选中底
        }
        val unselectedColor = rowColors?.getColorForState(intArrayOf(), Color.BLACK) ?: Color.BLACK
        for (row in drawerRows()) {
            val selected = row.id == selectedId
            row.isSelected = selected
            row.background = drawerRowBackground(selected)
            val color = if (selected) selectedColor else unselectedColor
            (row.getChildAt(0) as? ImageView)?.drawable?.mutate()?.setTint(color)
            (row.getChildAt(1) as? TextView)?.setTextColor(color)
        }
    }

    // 卡片式抽屉：行在 MaterialCardView 内（卡片 > 纵向容器 > 行），组头是 TextView。
    // 直接遍历 drawerMenuItems 的子项会拿到卡片而非行，故下钻一层收集全部导航行。
    private fun drawerRows(): List<LinearLayout> {
        val rows = mutableListOf<LinearLayout>()
        for (i in 0 until binding.drawerMenuItems.childCount) {
            val card = binding.drawerMenuItems.getChildAt(i) as? MaterialCardView ?: continue
            val container = card.getChildAt(0) as? LinearLayout ?: continue
            for (j in 0 until container.childCount) {
                val row = container.getChildAt(j) as? LinearLayout ?: continue
                if (row.id != View.NO_ID) rows.add(row)
            }
        }
        return rows
    }

    // 选中行 12dp 圆角暖杏底（白天 #FFEBD4 80%、夜间 #2A2113），
    // 未选中透明；按压水波纹限制在圆角内。12dp 是嵌在 16dp 卡片内的内层圆角。
    private fun drawerRowBackground(selected: Boolean): RippleDrawable {
        val fillColor = if (selected) {
            if (isNightMode) {
                ContextCompat.getColor(this, R.color.color_rift_drawer_selected)
            } else {
                ColorUtils.setAlphaComponent(0xFFFFEBD4.toInt(), 0xCC) // 80%，高卡片一档
            }
        } else {
            Color.TRANSPARENT
        }
        val fill = GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            setColor(fillColor)
        }
        val ripple = ColorUtils.setAlphaComponent(getColorAttr(R.attr.primaryOrTextPrimary), 20)
        return RippleDrawable(ColorStateList.valueOf(ripple), fill, null)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    // Fragment 到抽屉行的映射（Activity 重建后恢复选中态用；非抽屉页返回当前选中，保持不动）。
    private fun idForFragment(fragment: Any?): Int = when (fragment) {
        is ConfigurationFragment -> R.id.nav_configuration
        is GroupFragment -> R.id.nav_group
        is RouteFragment -> R.id.nav_route
        is SettingsFragment -> R.id.nav_settings
        is SettingsCategoryFragment -> R.id.nav_settings
        is LogcatFragment -> R.id.nav_log
        is WebviewFragment -> R.id.nav_dashboard
        is ConnectionsFragment -> R.id.nav_connections
        is UsageFragment -> R.id.nav_usage
        is ToolsFragment -> R.id.nav_tools
        is AboutFragment -> R.id.nav_about
        else -> selectedDrawerId
    }



    // 首页状态卡电源开关（201 第6批）：原底部纸飞机按钮的点击动作，
    // 通知权限延后请求 + VPN 授权那条路不变。
    fun toggleService() {
        if (DataStore.serviceState.canStop) RiftApp.stopService()
        else connectWithNotificationPermission()
    }

    // 状态卡延时徽章点一下重测（原底栏点击测速挪到这里）：URL 测速
    // 结果写回当前节点 ping，徽章随 refreshStatusCard 跟上；失败必须
    // 明说（徽章恢复 + snackbar），不许停在“测速中…”。
    fun retestCurrentNode() {
        if (!DataStore.serviceState.connected || retestInFlight) return
        retestInFlight = true
        // M5：徽章显示的是 displayId（failover 时是实际在跑的
        // 成员），测的也是当前出口；写回必须写同一个 id，写
        // selectedProxy 会把成员的延时记到选中节点、徽章不变。
        // 点击时捕获，测速期间 failover 切成员也不串账。
        val targetId = failoverDisplayNodeId(this)
        currentConfigurationFragment()?.setPingTesting(true)
        runOnDefaultDispatcher {
            try {
                val elapsed = urlTest()
                // 延时同步：把重测结果写回显示节点，徽章/卡片才跟着变。
                // 与批量测成功分支一致：status = 1、ping = 结果。
                val profile = ProfileManager.getProfile(targetId)
                if (profile != null) {
                    profile.status = 1
                    profile.ping = elapsed
                    ProfileManager.updateProfile(profile)
                }
                onMainDispatcher {
                    retestInFlight = false
                    currentConfigurationFragment()?.apply {
                        setPingTesting(false)
                        refreshStatusCard()
                    }
                }
            } catch (e: Exception) {
                Logs.w(e.toString())
                onMainDispatcher {
                    retestInFlight = false
                    currentConfigurationFragment()?.apply {
                        setPingTesting(false)
                        refreshStatusCard()
                    }
                    // 切换节点时核心关闭，正在跑的检查会被掐断，
                    // 报 "use of closed network connection"——不是节点不通。
                    // 这种不弹失败提示，等新连接上来状态自然刷新。
                    if (!e.readableMessage.contains(
                            "use of closed network connection", ignoreCase = true
                        )
                    ) {
                        snackbar(
                            getString(R.string.connection_test_error, e.readableMessage)
                        ).show()
                    }
                }
            }
        }
    }

    // 抽屉毛玻璃方案二（2026-12-18）：旧景深虚化把整个主内容区
    // 糊掉，右侧遮罩又叠纯黑，整体发灰发闷。新方案模糊只给抽屉
    // 本体：拉开时截主内容（coordinator，不含抽屉与遮罩）1/4
    // 缩略图垫进抽屉、模糊 22dp，随滑动反向平移对齐屏坐标，上面
    // 盖 76% 暖白填充与 72% 分组卡；右侧只留暖深棕轻暗遮罩、
    // 不模糊。快照在抽屉打开期间静止（填充+卡片已遮大半，看不出
    // 流量数字不动），关抽屉即释放。玻璃开关关、Android <12 或
    // 低内存机：不截快照，抽屉实色（半透明无模糊会透字重叠）。
    private val drawerGlassEnabled: Boolean
        get() = DataStore.glassEffect &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !isLowRamDevice

    private val isNightMode: Boolean
        get() = resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

    private fun setupDrawerGlass() {
        // 抽屉右缘暖深棕柔和阴影（#2C2218 约 10%）：elevation 投影，
        // 只落在右侧内容上，与亮边一起勾层级。
        binding.navView.apply {
            elevation = 16f * resources.displayMetrics.density
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val shadow = ColorUtils.setAlphaComponent(0xFF2C2218.toInt(), 0x1A)
                outlineSpotShadowColor = shadow
                outlineAmbientShadowColor = shadow
            }
        }
        binding.drawerLayout.setScrimColor(
            if (isNightMode) DRAWER_SCRIM_NIGHT else DRAWER_SCRIM_DAY
        )
        binding.drawerLayout.addDrawerListener(object : DrawerLayout.DrawerListener {
            override fun onDrawerSlide(drawerView: View, slideOffset: Float) {
                if (slideOffset <= 0f) return
                captureDrawerBackdrop()
                // 快照与屏坐标对齐：抽屉左移多少，快照矩阵右移多少，
                // 透出的色块位置与底下真实内容一致（RTL 同理）。
                updateDrawerBackdropMatrix(drawerView.left)
            }

            override fun onDrawerOpened(drawerView: View) = Unit

            override fun onDrawerClosed(drawerView: View) {
                clearDrawerBackdrop()
            }

            override fun onDrawerStateChanged(newState: Int) = Unit
        })
    }

    private fun captureDrawerBackdrop() {
        if (!drawerGlassEnabled || drawerBackdropTried) return
        val content = binding.coordinator
        if (content.width <= 0 || content.height <= 0) return
        drawerBackdropTried = true
        val bitmap = runCatching {
            Bitmap.createBitmap(
                (content.width / 4).coerceAtLeast(1),
                (content.height / 4).coerceAtLeast(1),
                Bitmap.Config.ARGB_8888,
            ).also { bmp ->
                val canvas = Canvas(bmp)
                canvas.scale(0.25f, 0.25f)
                content.draw(canvas)
            }
        }.getOrNull() ?: return
        drawerBackdropBitmap = bitmap
        binding.drawerBackdrop.apply {
            // 快照层必须保持 match_parent（抽屉宽）：nav_view 是
            // wrap_content，把快照设成全屏宽会把抽屉撑到近全屏。
            // 全屏快照靠 imageMatrix 放大平移对齐、view 边界裁剪。
            layoutParams = layoutParams.apply {
                width = ViewGroup.LayoutParams.MATCH_PARENT
                height = ViewGroup.LayoutParams.MATCH_PARENT
            }
            setImageBitmap(bitmap)
            updateDrawerBackdropMatrix(binding.navView.left)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val radius = DRAWER_GLASS_BLUR_DP * resources.displayMetrics.density
                setRenderEffect(
                    RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP)
                )
            }
            isVisible = true
        }
    }

    // 快照是主内容 1/4 缩略图：矩阵放大回主内容尺寸，再按抽屉
    // 当前 left 反向平移，屏坐标 x 的内容落在抽屉内 x-left 处；
    // 超出抽屉宽的部分被 view 边界裁掉。LTR/RTL 公式一致。
    private fun updateDrawerBackdropMatrix(drawerLeft: Int) {
        val bitmap = drawerBackdropBitmap ?: return
        val content = binding.coordinator
        if (bitmap.width <= 0 || bitmap.height <= 0) return
        binding.drawerBackdrop.imageMatrix = Matrix().apply {
            setScale(
                content.width.toFloat() / bitmap.width,
                content.height.toFloat() / bitmap.height,
            )
            postTranslate(-drawerLeft.toFloat(), 0f)
        }
    }

    private fun clearDrawerBackdrop() {
        binding.drawerBackdrop.apply {
            isVisible = false
            setImageBitmap(null)
            imageMatrix = Matrix()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) setRenderEffect(null)
        }
        drawerBackdropBitmap?.recycle()
        drawerBackdropBitmap = null
        drawerBackdropTried = false
    }

    // 填充/卡片/亮边随玻璃开关与夜间切换；开关在抽屉开着时拨动
    // 也即时生效（关：清快照回实色；开：下一次滑动补截快照）。
    private fun applyDrawerGlass() {
        val enabled = drawerGlassEnabled
        val fillBase = if (isNightMode) 0xFF171410.toInt() else 0xFFF7F3EC.toInt()
        // 填充层在快照之上；关时透明，露出 nav_view 实色底。
        binding.drawerGlassFill.setBackgroundColor(
            if (enabled) ColorUtils.setAlphaComponent(fillBase, DRAWER_GLASS_FILL_ALPHA)
            else Color.TRANSPARENT
        )
        val cardBase = if (isNightMode) {
            ContextCompat.getColor(this, R.color.color_rift_card)
        } else {
            0xFFFFFDF9.toInt()
        }
        val cardColor = ColorUtils.setAlphaComponent(
            cardBase, if (enabled) DRAWER_GLASS_CARD_ALPHA else 0xFF,
        )
        for (i in 0 until binding.drawerMenuItems.childCount) {
            (binding.drawerMenuItems.getChildAt(i) as? MaterialCardView)
                ?.setCardBackgroundColor(cardColor)
        }
        binding.drawerGlassEdge.apply {
            isVisible = enabled
            setBackgroundColor(
                ColorUtils.setAlphaComponent(
                    Color.WHITE, if (isNightMode) 0x2E else 0xA6 // 夜 18% / 昼 65%
                )
            )
        }
        if (!enabled) clearDrawerBackdrop()
    }

    @SuppressLint("CommitTransaction")
    fun displayFragment(fragment: ToolbarFragment) {
        supportFragmentManager.beginTransaction()
            .replace(R.id.fragment_holder, fragment)
            .commitAllowingStateLoss()
        binding.drawerLayout.closeDrawers()
    }

    fun displayFragmentWithId(@IdRes id: Int): Boolean {
        when (id) {
            R.id.nav_configuration -> {
                displayFragment(ConfigurationFragment())
            }

            R.id.nav_group -> displayFragment(GroupFragment())
            R.id.nav_route -> displayFragment(RouteFragment())
            R.id.nav_settings -> displayFragment(SettingsFragment())
            R.id.nav_log -> displayFragment(LogcatFragment())
            R.id.nav_dashboard -> displayFragment(WebviewFragment())
            R.id.nav_connections -> displayFragment(ConnectionsFragment())
            R.id.nav_usage -> displayFragment(UsageFragment())
            R.id.nav_tools -> displayFragment(ToolsFragment())
            R.id.nav_about -> displayFragment(AboutFragment())

            else -> return false
        }
        updateDrawerItemSelection(id)
        return true
    }

    private fun changeState(
        state: BaseService.State,
        msg: String? = null,
    ) {
        DataStore.serviceState = state
        // 173：仪表板入口跟连接状态实时走（见 refreshNavMenu）：连上出现，
        // 断开藏起，不要断开后还留着能点。
        refreshNavMenu(DataStore.enableClashAPI)

        // 首页状态卡（电源开关/已连接/延时徽章）跟状态走；人不在首页
        // 时收不到，回首页时 ConfigurationFragment 按 serviceState 同步。
        currentConfigurationFragment()?.onServiceStateChanged(state)
        if (state == BaseService.State.Connected) {
            // -131 D2：重连后第一次速度回调就重算 failover 成员名。
            lastActiveOutboundTag = null
            // -145：同上，成员 id 也清掉，状态卡先回选中节点，等第一次
            // 回调算出实际成员再跟过去。
            currentFailoverMemberId = null
            // 服务地图预取（三个时机之一：会话连上；启动时 VPN 往往还没
            // 起来，下载会被 reset，连上后再跑一次才可靠）。
            ServiceMap.prefetch()
            // 状态卡出口 IP 行（国旗 + IP + 国家 + 城市）：走现有出口
            // 自检通路（EgressIp 经 mixed 入站），不新增直连请求。
            // 静默失败：查不到就只显示节点名，不打扰用户。
            runOnDefaultDispatcher {
                val nodeIdAtStart = DataStore.selectedProxy
                val info = EgressIp.fetch()
                onMainDispatcher {
                    if (!isFinishing && !isDestroyed) {
                        // 2026-11-22 -57: 只认发起查询时那个节点的结果；
                        // 切节点后才回来的旧查询直接丢掉，不让它把旧 IP 写回界面。
                        // 快速连点时旧查询会比新查询晚到，没有这道关就一直顶旧 IP。
                        if (DataStore.selectedProxy != nodeIdAtStart) return@onMainDispatcher
                        currentConfigurationFragment()?.onExitIpChanged(info?.ip, info?.countryCode, info?.city)
                    }
                }
            }
        } else {
            // 断开时清掉状态卡的出口 IP。
            currentConfigurationFragment()?.onExitIpChanged(null, null, null)
            // -149：断开时成员 id 也清掉，否则状态卡断开后还显示旧成员
            // （refreshStatusCard 每秒跑，断开态也会按成员 id 取名）。
            currentFailoverMemberId = null
        }
        if (msg != null) snackbar(getString(R.string.vpn_error, msg)).show()
    }

    override fun snackbarInternal(text: CharSequence): Snackbar {
        return Snackbar.make(binding.coordinator, text, Snackbar.LENGTH_LONG)
    }

    override fun stateChanged(state: BaseService.State, profileName: String?, msg: String?) {
        changeState(state, msg)
    }

    val connection = RiftConnection(RiftConnection.CONNECTION_ID_MAIN_ACTIVITY_FOREGROUND, true)
    override fun onServiceConnected(service: IRiftAppService) = changeState(
        try {
            BaseService.State.values()[service.state]
        } catch (_: RemoteException) {
            BaseService.State.Idle
        }
    )

    override fun onServiceDisconnected() = changeState(BaseService.State.Idle)
    override fun onBinderDied() {
        connection.disconnect(this)
        connection.connect(this, this)
    }

    private val connect = registerForActivityResult(VpnRequestActivity.StartService()) {
        if (it) snackbar(R.string.vpn_permission_denied).show()
    }

    // 通知权限延后到首次点连接（187）：与 connect 同为属性初始化
    // 注册（构造期、onStart 前，满足 registerForActivityResult 时机），
    // 两 launcher 并存互不干扰。回调无论同意/拒绝都继续连接，
    // 通知权限弹窗先落定、VPN 系统授权随后才出，不叠弹窗。
    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        connect.launch(null)
    }

    /**
     * 电源开关连接入口（187）：SDK 33+ 且通知权限未授予、且从未被拒过
     * （rationale=false）时先请求通知权限，回调里再 connect；
     * 已授予、SDK<33、或已拒绝过一次（rationale=true）直接连接，
     * 不每次点连接都反复弹。永久拒绝时 rationale 同为 false，
     * 会走请求分支，但系统即时回调拒绝、无可见弹窗，随即连接。
     */
    private fun connectWithNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED &&
            !shouldShowRequestPermissionRationale(POST_NOTIFICATIONS)
        ) {
            notificationPermission.launch(POST_NOTIFICATIONS)
        } else {
            connect.launch(null)
        }
    }

    // 批三第 16 项：主页状态卡的数据源。速度/节点名/出口 IP 由这里转发给当前
    // 的 ConfigurationFragment（在主页时才有，其他页返回 null，不做事）。
    private fun currentConfigurationFragment(): ConfigurationFragment? =
        supportFragmentManager.findFragmentById(R.id.fragment_holder) as? ConfigurationFragment

    // -117 A5/C2：用量页实时曲线的数据源（在用量页时才有，其他页返回 null）。
    private fun currentUsageFragment(): UsageFragment? =
        supportFragmentManager.findFragmentById(R.id.fragment_holder) as? UsageFragment

    // may NOT called when app is in background
    // ONLY do UI update here, write DB in bg process
    override fun cbSpeedUpdate(stats: SpeedDisplayData) {
        currentConfigurationFragment()?.onSpeedUpdate(
            stats.txRateProxy, stats.rxRateProxy, stats.txTotal, stats.rxTotal
        )
        currentUsageFragment()?.onSpeedUpdate(stats.txRateProxy, stats.rxRateProxy)
        // -131 D2：主代理成员 tag 变了（failover 组核心自动切走），刷新
        // 状态卡节点名。tag 不变不重算——每秒回调一次，DB 读放后台。
        val tag = stats.activeOutboundTag
        if (tag != null && tag != lastActiveOutboundTag) {
            lastActiveOutboundTag = tag
            onFailoverMemberChanged(tag)
        }
    }

    /**
     * -131 D2 / -145：failover 组当前成员变了，显示跟过去——状态卡、
     * 通知栏标题。只在主代理所在分组是 failover 模式时用核心给的
     * 成员名；否则仍显示 selectedProxy（selector/单节点时核心给的 tag
     * 就是当前选中）。tag 形如 "g-<id>"（链式是 "g-<头id>-<成员id>"，
     * 取最后一段），"proxy"（单节点主代理）取不到 id，直接跳过。
     * 状态卡不直接写 statusNode：refreshStatusCard 每秒都会按
     * selectedProxy 重算写回去，这里只记 currentFailoverMemberId，
     * 让 refreshStatusCard 自己取成员名和延时；onNodeChanged 顺带清
     * 出口 IP 缓存、立刻刷一次卡。通知栏在 :bg 进程，UI 够不着
     * ServiceNotification，走 AIDL setNotificationTitle 推过去。
     */
    private fun onFailoverMemberChanged(tag: String) {
        runOnDefaultDispatcher {
            val profile = ProfileManager.getProfile(DataStore.selectedProxy)
                ?: return@runOnDefaultDispatcher
            if (DataStore.groupOutboundMode(profile.groupId) != "failover") {
                return@runOnDefaultDispatcher
            }
            val memberId = tag.substringAfterLast('-').toLongOrNull()
                ?: return@runOnDefaultDispatcher
            val entity = ProfileManager.getProfile(memberId)
                ?: return@runOnDefaultDispatcher
            val name = entity.displayName()
            val oldMemberId = currentFailoverMemberId
            currentFailoverMemberId = memberId
            // 列表高亮跟过去：重绑旧成员行（去掉高亮）与新成员行（加上高亮）。
            if (oldMemberId != null && oldMemberId != memberId) {
                ProfileManager.postUpdate(oldMemberId, true)
            }
            ProfileManager.postUpdate(memberId, true)
            // 通知栏标题跟过去（锁屏/通知栏也显示实际在跑的成员）；
            // 服务死了就丢掉，不打扰 UI。
            runCatching {
                connection.service?.setNotificationTitle(ServiceNotification.genTitle(entity))
            }
            onMainDispatcher {
                if (DataStore.serviceState.connected) {
                    currentConfigurationFragment()?.onNodeChanged(memberId, name)
                }
            }
        }
    }

    override fun cbTrafficUpdate(data: TrafficData) {
        runOnDefaultDispatcher {
            ProfileManager.postUpdate(data)
        }
    }

    // Auto speed test progress (step ②): forward to the visible group list.
    override fun cbTestProgress(profileId: Long, state: Int) {
        currentConfigurationFragment()?.onTestProgress(profileId, state)
    }

    override fun cbSelectorUpdate(id: Long) {
        val old = DataStore.selectedProxy
        DataStore.selectedProxy = id
        DataStore.currentProfile = id
        runOnDefaultDispatcher {
            ProfileManager.postUpdate(old, true)
            ProfileManager.postUpdate(id, true)
            val name = ProfileManager.getProfile(id)?.displayName()
            onMainDispatcher {
                currentConfigurationFragment()?.onNodeChanged(id, name)
            }
        }
    }

    override fun onPreferenceDataStoreChanged(store: PreferenceDataStore, key: String) {
        when (key) {
            Key.SERVICE_MODE -> onBinderDied()
            // 通知栏切分流（0.2.21）：routeMode 在后台进程改了，首页控件
            // 不会自动跟上，这里推给当前节点页重刷选中态。
            Key.ROUTE_MODE -> currentConfigurationFragment()?.refreshRouteMode()
            Key.GLASS_EFFECT -> {
                // 玻璃开关管抽屉毛玻璃/首页菜单/弹窗；关时
                // applyDrawerGlass 内清快照回实色。
                applyDrawerGlass()
            }
            Key.PROXY_APPS, Key.BYPASS_MODE, Key.INDIVIDUAL -> {
                if (DataStore.serviceState.canStop) {
                    snackbar(getString(R.string.need_reload)).setAction(R.string.apply) {
                        RiftApp.reloadService()
                    }.show()
                }
            }
        }
    }

    override fun onStart() {
        connection.updateConnectionId(RiftConnection.CONNECTION_ID_MAIN_ACTIVITY_FOREGROUND)
        super.onStart()
    }

    override fun onStop() {
        connection.updateConnectionId(RiftConnection.CONNECTION_ID_MAIN_ACTIVITY_BACKGROUND)
        super.onStop()
    }

    override fun onDestroy() {
        super.onDestroy()
        GroupManager.userInterface = null
        DataStore.configurationStore.unregisterChangeListener(this)
        connection.disconnect(this)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (super.onKeyDown(keyCode, event)) return true
                binding.drawerLayout.open()
                // 焦点落到当前选中行，方向键可直接在行间移动
                //（旧 NavigationView 是焦点容器，现在行自己接焦点）。
                binding.drawerMenuItems.findViewById<View>(selectedDrawerId)?.requestFocus()
            }

            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (binding.drawerLayout.isOpen) {
                    binding.drawerLayout.close()
                    return true
                }
            }
        }

        if (super.onKeyDown(keyCode, event)) return true
        if (binding.drawerLayout.isOpen) return false

        val fragment =
            supportFragmentManager.findFragmentById(R.id.fragment_holder) as? ToolbarFragment
        return fragment != null && fragment.onKeyDown(keyCode, event)
    }

}
