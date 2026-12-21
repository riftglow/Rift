package light.rift.widget

import android.Manifest
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.RemoteViews
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.preference.PreferenceDataStore
import light.rift.Key
import light.rift.R
import light.rift.RiftApp
import light.rift.aidl.IRiftAppService
import light.rift.bg.BaseService
import light.rift.bg.RiftConnection
import light.rift.bg.ServiceNotification
import light.rift.database.DataStore
import light.rift.database.ProfileManager
import light.rift.database.preference.OnPreferenceDataStoreChangeListener
import light.rift.ktx.Logs
import light.rift.ktx.runOnDefaultDispatcher
import light.rift.ui.MainActivity
import light.rift.ui.VpnRequestActivity
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 桌面小部件（2026-12-21）：状态 + 当前节点/延时 + 一键开关。
 *
 * 状态源与刷新：
 * - 权威状态在 :bg 进程 BaseService.Data.state，经 binder
 *   getState()/getProfileName()/getProfileId() 读。DataStore.serviceState
 *   是各进程的内存镜像，主进程没活着的 RiftConnection 回调时
 *   它就是旧值，不能拿来画小部件——所以每次刷新都像
 *   TileService / QuickToggleShortcut 一样 bind 一次问 binder，
 *   问完即断。bind 带 BIND_AUTO_CREATE，服务没跑时会把服务
 *   实例建起来（状态 Stopped），与磁贴/快捷方式同一行为。
 * - 刷新时机以事件为主：系统 onUpdate（添加/重启/启动器恢复）、
 *   改尺寸、BaseService.Data.changeState 钩子、selector 切节点
 *   钩子（NativeInterface.selector_OnProxySelected）、binder 死亡
 *   （RiftConnection.binderDied）、服务 onDestroy（Binder.close）、
 *   主进程选中节点/服务模式/错误行变化（DataStore 监听）、
 *   点开关后。钩子只发 ACTION_APPWIDGET_UPDATE 广播，provider
 *   再 bind 问真实状态，不在广播里塞状态副本。
 * - H4 兜底：updatePeriodMillis=1800000（30 分钟，系统下限量级）。
 *   :bg 被系统杀掉时没有任何钩子能响，桌面会一直假报已连接；
 *   周期刷新 bind 问到真实状态（服务实例重建为 Stopped）后
 *   纠正。代价是每 30 分钟唤醒一次主进程 + 建一次服务实例，
 *   没放小部件时系统根本不发。
 * - M10 去抖：requestRefresh 350ms 窗口内合并，窗口尾补发一次，
 *   Connecting→Connected 这类连发不丢最后一帧、也不广播风暴。
 *   去抖状态是进程内的（:bg 与主进程各一份），跨进程重复广播
 *   靠 M12 代次在 provider 侧收口。
 * - M12 代次：每次刷新按 widget id 发号，旧刷新落地时号已过期
 *   就丢弃，慢 bind 的旧状态不覆盖新画面。
 * - 没有小部件时 requestRefresh 先查 ids 直接返回，不唤醒
 *   主进程、不 bind。
 *
 * 开关路径（H3）：电源键 PendingIntent.getActivity 拉起透明
 * trampoline Activity（RiftWidgetToggleActivity），在前台
 * Activity 里 bind 问状态再启停。旧版广播接收器里直接
 * startForegroundService + VpnService.onStartCommand 里
 * startActivity 拉授权页，两步都是后台启动、被系统 BAL/FGS
 * 限制静默吞掉，无授权时点了没反应。trampoline 里正规走
 * 通知权限（同 MainActivity 口径）→ VpnRequestActivity.StartService
 * （VpnService.prepare 授权）→ RiftApp.startService()；被拒/
 * 异常都 Toast 明示，不静默。
 *
 * 夜模式：布局与 drawable 里的 @color 由启动器进程按系统
 * uiMode 解析（values-night），provider 不程序设色——App 内
 * 夜间开关可与系统不一致，程序设色会跟启动器底色打架。
 * 状态色靠换 drawable（圆点/电源键/延时胶囊），色值选
 * 昼夜都可读的中间调。
 */
class RiftWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        refresh(context, appWidgetIds)
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle,
    ) {
        // 改尺寸后宽/紧凑布局可能要换，按新尺寸重画这一个。
        refresh(context, intArrayOf(appWidgetId))
    }

    override fun onRestored(context: Context, oldWidgetIds: IntArray, newWidgetIds: IntArray) {
        refresh(context, newWidgetIds)
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        refreshGate.forget(appWidgetIds)
    }

    private fun refresh(context: Context, appWidgetIds: IntArray) {
        if (appWidgetIds.isEmpty()) return
        ensureDataStoreHook(context)
        // M12：先发号再 bind，号序即刷新启动序。
        val generations = appWidgetIds.associateWith { refreshGate.next(it) }
        val pending = goAsync()
        queryState(context) { state, binderName, binderProfileId ->
            // DB 读（选中节点/延时/错误行）放后台线程，不堵广播主线程。
            runOnDefaultDispatcher {
                try {
                    renderAll(context, generations, state, binderName, binderProfileId)
                } catch (e: Exception) {
                    Logs.w(e)
                } finally {
                    pending.finish()
                }
            }
        }
    }

    companion object {
        /** 宽布局门槛：2 格约 110~180dp、4 格约 250dp+，200 分界。 */
        private const val WIDE_MIN_WIDTH_DP = 200

        private const val QUERY_TIMEOUT_MS = 6_000L

        /** M10 去抖窗口：连发状态变化合并成首发 + 尾补发。 */
        private const val REFRESH_DEBOUNCE_MS = 350L

        internal val refreshGate = WidgetRefreshGate()

        private val refreshLock = Any()
        private val refreshHandler = Handler(Looper.getMainLooper())
        private var lastBroadcastAt = 0L
        private var trailingScheduled = false

        /**
         * 状态变了叫小部件重画。:bg 的 changeState / selector
         * 切换 / binder 死亡 / 服务销毁钩子调这里；没有小部件
         * 时查完 ids 直接返回。
         */
        fun requestRefresh(context: Context) {
            try {
                ensureDataStoreHook(context)
                val appContext = context.applicationContext
                if (widgetIds(appContext).isEmpty()) return
                synchronized(refreshLock) {
                    val now = SystemClock.elapsedRealtime()
                    if (WidgetState.refreshDue(lastBroadcastAt, now, REFRESH_DEBOUNCE_MS)) {
                        lastBroadcastAt = now
                        broadcastUpdate(appContext)
                    } else if (!trailingScheduled) {
                        trailingScheduled = true
                        val delay = REFRESH_DEBOUNCE_MS - (now - lastBroadcastAt)
                        refreshHandler.postDelayed({
                            synchronized(refreshLock) {
                                trailingScheduled = false
                                lastBroadcastAt = SystemClock.elapsedRealtime()
                            }
                            try {
                                if (widgetIds(appContext).isNotEmpty()) {
                                    broadcastUpdate(appContext)
                                }
                            } catch (e: Exception) {
                                Logs.w(e)
                            }
                        }, delay.coerceAtLeast(1L))
                    }
                }
            } catch (e: Exception) {
                // 刷新失败不能拖垮服务状态机；下次 onUpdate/点按会重画。
                Logs.w(e)
            }
        }

        private fun widgetIds(context: Context): IntArray =
            AppWidgetManager.getInstance(context).getAppWidgetIds(
                ComponentName(context, RiftWidgetProvider::class.java)
            )

        private fun broadcastUpdate(context: Context) {
            val ids = widgetIds(context)
            if (ids.isEmpty()) return
            context.sendBroadcast(
                Intent(context, RiftWidgetProvider::class.java)
                    .setAction(AppWidgetManager.ACTION_APPWIDGET_UPDATE)
                    .putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids)
            )
        }

        // M10 漏点收口：未连接时小部件显示的是选中节点，应用里换
        // 节点/切服务模式/错误行落盘都不会响 changeState 钩子。
        // 主进程挂一次 DataStore 监听补上；:bg 进程不挂（它写
        // lastServiceError 时 changeState 已同路刷新，重复挂只会
        // 多一份跨进程广播）。监听器与 appContext 都是进程级单例，
        // 不注销（与 DataStore 自身监听同寿命）。
        private val hookInstalled = AtomicBoolean(false)

        @Volatile
        private var hookContext: Context? = null

        private val dataStoreListener = object : OnPreferenceDataStoreChangeListener {
            override fun onPreferenceDataStoreChanged(
                store: PreferenceDataStore,
                key: String,
            ) {
                when (key) {
                    Key.PROFILE_ID, Key.SERVICE_MODE, "lastServiceError" ->
                        hookContext?.let { requestRefresh(it) }
                }
            }
        }

        private fun ensureDataStoreHook(context: Context) {
            if ((context.applicationContext as? RiftApp)?.isBgProcess == true) return
            if (!hookInstalled.compareAndSet(false, true)) return
            hookContext = context.applicationContext
            try {
                DataStore.configurationStore.registerChangeListener(dataStoreListener)
            } catch (e: Exception) {
                hookInstalled.set(false)
                Logs.w(e)
            }
        }

        internal fun mapState(state: BaseService.State): WidgetConnState = when (state) {
            BaseService.State.Connected -> WidgetConnState.CONNECTED
            BaseService.State.Connecting -> WidgetConnState.CONNECTING
            BaseService.State.Stopping -> WidgetConnState.STOPPING
            BaseService.State.Stopped -> WidgetConnState.DISCONNECTED
            // Idle 只在 binder close() 后出现（服务已拆），当未知
            // 处理：显示明说、开关不开盲盒（开应用）。
            BaseService.State.Idle -> WidgetConnState.UNKNOWN
        }

        /**
         * bind 问一次 binder 状态，问完断开。回调恰好一次：
         * 连上/状态回调/断开/binder 死亡/超时谁先到谁算，超时
         * 与 bind 失败都报 UNKNOWN 不假报未连接。onResult 在
         * 主线程调。profileId 是 H5 的实际成员 id，取不到为 0。
         */
        internal fun queryState(
            context: Context,
            onResult: (WidgetConnState, String?, Long) -> Unit,
        ) {
            val appContext = context.applicationContext
            val done = AtomicBoolean(false)
            val handler = Handler(Looper.getMainLooper())
            // listenForDeath=true：:bg 查询途中被杀时 onBinderDied
            // 立刻报 UNKNOWN，不等 6 秒超时（旧版没开死亡监听，
            // onBinderDied 是死代码）。
            val connection = RiftConnection(
                RiftConnection.CONNECTION_ID_WIDGET, listenForDeath = true
            )

            fun finish(state: WidgetConnState, binderName: String?, profileId: Long) {
                if (!done.compareAndSet(false, true)) return
                handler.removeCallbacksAndMessages(null)
                connection.disconnect(appContext)
                onResult(state, binderName, profileId)
            }

            handler.postDelayed({ finish(WidgetConnState.UNKNOWN, null, 0L) }, QUERY_TIMEOUT_MS)
            try {
                val bound = connection.connect(appContext, object : RiftConnection.Callback {
                    override fun onServiceConnected(service: IRiftAppService) {
                        val state = try {
                            // ordinal 越界（:bg 是更新的版本）当未知，
                            // 不让 values()[state] 抛错把刷新打挂。
                            BaseService.State.values().getOrNull(service.state)
                                ?.let { mapState(it) } ?: WidgetConnState.UNKNOWN
                        } catch (e: Exception) {
                            Logs.w(e)
                            WidgetConnState.UNKNOWN
                        }
                        val name = try {
                            service.profileName
                        } catch (e: Exception) {
                            null
                        }
                        // H5：旧 :bg 残留进程没有 getProfileId，
                        // 事务码未知抛 RemoteException，回落 0
                        // （按选中节点显示，同旧行为）。
                        val profileId = try {
                            service.profileId
                        } catch (e: Exception) {
                            0L
                        }
                        finish(state, name, profileId)
                    }

                    override fun stateChanged(
                        state: BaseService.State,
                        profileName: String?,
                        msg: String?,
                    ) {
                        // 状态广播不带成员 id；这次刷新先按名字显示，
                        // 紧随的 changeState 刷新会 bind 到 id 对账。
                        finish(mapState(state), profileName, 0L)
                    }

                    override fun onServiceDisconnected() =
                        finish(WidgetConnState.UNKNOWN, null, 0L)

                    override fun onBinderDied() =
                        finish(WidgetConnState.UNKNOWN, null, 0L)
                })
                // M16：bindService 返回 false（服务类被禁用/模式
                // 存值与 manifest 对不上）立即报 UNKNOWN，不等
                // 超时、更不假报未连接。
                if (!bound) finish(WidgetConnState.UNKNOWN, null, 0L)
            } catch (e: Throwable) {
                // serviceMode 存值损坏时 RiftConnection.serviceClass
                // 抛 UnknownError；小部件边界上兜住，报未知不开盲盒。
                Logs.w(e)
                finish(WidgetConnState.UNKNOWN, null, 0L)
            }
        }

        private fun renderAll(
            context: Context,
            generations: Map<Int, Long>,
            state: WidgetConnState,
            binderName: String?,
            binderProfileId: Long,
        ) {
            val manager = AppWidgetManager.getInstance(context)
            val selectedId = DataStore.selectedProxy
            val selected = ProfileManager.getProfile(selectedId)
            val selectedName = selected?.let {
                runCatching { it.displayName() }.getOrNull()
            }
            // H5：已连接/连接中按 binder 报的实际成员 id 取节点
            // （failover/balancer 自动切成员时 selectedProxy 不动）；
            // id 对不上库（节点已删）回落旧的名字逻辑。
            val shownId = WidgetState.shownProfileId(state, binderProfileId, selectedId)
            val shown = if (shownId == selectedId) selected
            else ProfileManager.getProfile(shownId)
            val nodeName = shown?.let {
                runCatching { ServiceNotification.genTitle(it) }.getOrNull()
                    ?: runCatching { it.displayName() }.getOrNull()
            } ?: WidgetState.displayNodeName(state, binderName, selectedName)
            val candidateNames = listOfNotNull(
                selectedName,
                selected?.let { runCatching { ServiceNotification.genTitle(it) }.getOrNull() },
            )
            val ping = when {
                shown != null && shownId != selectedId -> shown.ping
                WidgetState.pingBelongsToShownNode(binderName, candidateNames) ->
                    selected?.ping ?: 0
                else -> 0
            }
            val pingText = WidgetState.pingText(state, ping)
            val errorLine = WidgetState.errorLine(state, DataStore.lastServiceError)

            for ((id, generation) in generations) {
                // M12：更新的刷新已启动，这帧旧结果整帧丢弃。
                if (!refreshGate.isCurrent(id, generation)) continue
                val minWidth = manager.getAppWidgetOptions(id)
                    ?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0) ?: 0
                val compact = minWidth in 1 until WIDE_MIN_WIDTH_DP
                val views = RemoteViews(
                    context.packageName,
                    if (compact) R.layout.widget_rift_compact else R.layout.widget_rift,
                )
                views.setTextViewText(
                    R.id.widget_status,
                    context.getString(
                        when (state) {
                            WidgetConnState.CONNECTED -> R.string.widget_status_connected
                            WidgetConnState.CONNECTING -> R.string.widget_status_connecting
                            WidgetConnState.STOPPING -> R.string.widget_status_stopping
                            WidgetConnState.DISCONNECTED -> R.string.home_status_disconnected
                            WidgetConnState.UNKNOWN -> R.string.widget_status_unknown
                        }
                    ),
                )
                views.setImageViewResource(
                    R.id.widget_dot,
                    when (state) {
                        WidgetConnState.CONNECTED -> R.drawable.widget_dot_on
                        WidgetConnState.CONNECTING, WidgetConnState.STOPPING ->
                            R.drawable.widget_dot_busy
                        else -> R.drawable.widget_dot_off
                    },
                )
                views.setTextViewText(
                    R.id.widget_node,
                    nodeName ?: context.getString(R.string.home_status_node_none),
                )
                if (pingText != null) {
                    views.setViewVisibility(R.id.widget_ping, View.VISIBLE)
                    views.setTextViewText(R.id.widget_ping, pingText)
                    views.setInt(
                        R.id.widget_ping, "setBackgroundResource",
                        when (WidgetState.pingLevel(ping)) {
                            WidgetPingLevel.GOOD -> R.drawable.widget_ping_pill_good
                            WidgetPingLevel.BAD -> R.drawable.widget_ping_pill_bad
                            else -> R.drawable.widget_ping_pill_ok
                        },
                    )
                } else {
                    views.setViewVisibility(R.id.widget_ping, View.GONE)
                }
                if (!compact) {
                    if (errorLine != null) {
                        views.setViewVisibility(R.id.widget_error, View.VISIBLE)
                        views.setTextViewText(R.id.widget_error, errorLine)
                    } else {
                        views.setViewVisibility(R.id.widget_error, View.GONE)
                    }
                }
                val powerOn = WidgetState.powerOn(state)
                views.setInt(
                    R.id.widget_power, "setBackgroundResource",
                    if (powerOn) R.drawable.widget_power_bg_on
                    else R.drawable.widget_power_bg_off,
                )
                views.setImageViewResource(
                    R.id.widget_power_icon,
                    if (powerOn) R.drawable.ic_widget_power_on
                    else R.drawable.ic_widget_power_off,
                )
                views.setContentDescription(
                    R.id.widget_power,
                    context.getString(
                        if (powerOn) R.string.widget_action_disconnect
                        else R.string.widget_action_connect
                    ),
                )
                views.setOnClickPendingIntent(R.id.widget_root, openAppIntent(context, id))
                views.setOnClickPendingIntent(R.id.widget_power, toggleIntent(context, id))
                // 落地前再验一次代次：建 RemoteViews 期间新刷新
                // 可能已启动，旧帧不能盖上去。
                if (!refreshGate.isCurrent(id, generation)) continue
                manager.updateAppWidget(id, views)
            }
        }

        private fun pendingFlags(): Int =
            PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    PendingIntent.FLAG_IMMUTABLE
                } else {
                    0
                }

        // PendingIntent 身份不含 extras：requestCode 按动作分段
        // （开应用 2*id、电源键 2*id+1）再带 data URI 双保险，
        // 多个小部件/两个动作互不碰撞覆盖。
        private fun openAppIntent(context: Context, widgetId: Int): PendingIntent =
            PendingIntent.getActivity(
                context,
                widgetId * 2,
                Intent(context, MainActivity::class.java)
                    .setData(Uri.parse("rift://widget/$widgetId/open"))
                    .addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                    ),
                pendingFlags(),
            )

        private fun toggleIntent(context: Context, widgetId: Int): PendingIntent =
            PendingIntent.getActivity(
                context,
                widgetId * 2 + 1,
                Intent(context, RiftWidgetToggleActivity::class.java)
                    .setAction(RiftWidgetToggleActivity.ACTION_TOGGLE)
                    .setData(Uri.parse("rift://widget/$widgetId/toggle"))
                    .addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP
                    ),
                pendingFlags(),
            )
    }
}

/**
 * 电源键 trampoline（H3）：透明 Activity，前台身份完成启停。
 * exported=false：只有本应用 PendingIntent 能拉起，别的应用
 * 不能借它开关 VPN。singleTop + 进程级 in-flight 守卫防连点
 * 双启双停；第二个点击明示“正在处理”而不是静默吞掉。
 *
 * ComponentActivity 而非 AppCompatActivity：透明主题是系统
 * Theme.Translucent，AppCompat 要求 AppCompat 主题会崩；
 * registerForActivityResult 在 ComponentActivity 上可用。
 */
class RiftWidgetToggleActivity : ComponentActivity() {

    private var handled = false

    // VPN 授权 + 启动：与首页同一条 StartService 契约
    // （prepare 需要授权时弹系统授权页，拒绝回调 true）。
    private val connect = registerForActivityResult(VpnRequestActivity.StartService()) { denied ->
        if (denied) {
            Toast.makeText(this, R.string.vpn_permission_denied, Toast.LENGTH_LONG).show()
        }
        finishToggle()
    }

    // 通知权限：同 MainActivity 口径，首次连接先问、无论结果
    // 都继续连接，弹窗不与 VPN 授权叠。
    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        launchConnect()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.action != ACTION_TOGGLE) {
            finish()
            return
        }
        if (!toggleInFlight.compareAndSet(false, true)) {
            Toast.makeText(this, R.string.widget_toggle_in_progress, Toast.LENGTH_SHORT)
                .show()
            finish()
            return
        }
        handled = true
        RiftWidgetProvider.queryState(this) { state, _, _ ->
            if (isFinishing || isDestroyed) return@queryState
            try {
                // 选中节点存在性放后台查，不堵主线程 DB。
                runOnDefaultDispatcher {
                    val hasProfile =
                        ProfileManager.getProfile(DataStore.selectedProxy) != null
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            onToggleAction(state, hasProfile)
                        }
                    }
                }
            } catch (e: Exception) {
                Logs.w(e)
                failAndOpenApp()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // singleTop 下连点的第二下落这里：第一下还在处理，
        // 明示后忽略，不排队双 toggles。
        Toast.makeText(this, R.string.widget_toggle_in_progress, Toast.LENGTH_SHORT).show()
    }

    private fun onToggleAction(state: WidgetConnState, hasProfile: Boolean) {
        try {
            when (WidgetState.toggleAction(state, hasProfile)) {
                WidgetToggleAction.START -> startWithPermissions()
                WidgetToggleAction.STOP -> {
                    RiftApp.stopService()
                    finishToggle()
                }
                WidgetToggleAction.WAIT -> {
                    Toast.makeText(
                        this, R.string.widget_status_stopping, Toast.LENGTH_SHORT
                    ).show()
                    finishToggle()
                }
                WidgetToggleAction.OPEN_APP -> {
                    Toast.makeText(
                        this,
                        if (state == WidgetConnState.UNKNOWN) {
                            R.string.widget_toggle_failed
                        } else {
                            R.string.profile_empty
                        },
                        Toast.LENGTH_LONG,
                    ).show()
                    openApp()
                    finishToggle()
                }
            }
        } catch (e: Exception) {
            Logs.w(e)
            failAndOpenApp()
        }
    }

    private fun startWithPermissions() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED &&
            !shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            launchConnect()
        }
    }

    private fun launchConnect() {
        if (isFinishing || isDestroyed) return
        try {
            connect.launch(null)
        } catch (e: Exception) {
            // 授权页拉不起来/前台服务启动被拒：明示并开应用，
            // 让用户在应用里手动连，不静默失败（H3）。
            Logs.w(e)
            failAndOpenApp()
        }
    }

    private fun failAndOpenApp() {
        Toast.makeText(this, R.string.widget_start_failed, Toast.LENGTH_LONG).show()
        openApp()
        finishToggle()
    }

    private fun openApp() {
        try {
            startActivity(
                Intent(this, MainActivity::class.java).addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                )
            )
        } catch (e: Exception) {
            Logs.w(e)
        }
    }

    private fun finishToggle() {
        // 立刻重画一次（连接中/已停靠 changeState 钩子再跟上）；
        // WAIT/失败也重画，把真实状态摆回桌面。
        RiftWidgetProvider.requestRefresh(this)
        finish()
    }

    override fun onDestroy() {
        // 只释放自己占的那把 in-flight 锁：连点被拒的第二个
        // 实例 handled=false，不能把第一个的锁提前放掉。
        if (handled) toggleInFlight.set(false)
        super.onDestroy()
    }

    companion object {
        const val ACTION_TOGGLE = "light.rift.widget.TOGGLE"

        private val toggleInFlight = AtomicBoolean(false)
    }
}
