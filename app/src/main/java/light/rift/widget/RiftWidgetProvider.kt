package light.rift.widget

import android.Manifest
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Paint
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.format.Formatter
import android.util.TypedValue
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
import java.util.concurrent.atomic.AtomicLong

/**
 * 桌面小部件（2026-12-21，2026-12-27 磨玻璃 + 4x1 条形）：
 * 4x2 左信息（状态/节点/延时+协议+模式标签/实时速度）右
 * 开关；2x2 紧凑（开关/状态/节点/延时）；拉矮到 1 行高
 * 得条形（状态点+节点+协议+延时 / 状态+模式+上下行，
 * 右 38dp 开关，窄宽降级隐藏协议/模式，上下行同进退）；
 * 2x1（条形高 + 宽 <170dp，与旧藏延迟胶囊阈值同界）走
 * 专用迷你布局：节点名一行、第二行延时小字+状态文案
 * （延时常显不藏）、右 34dp 开关。条形/迷你未连接有
 * 失败原因时第二行换错误文案。四布局 id 集对齐（迷你
 * 无模式/速度 id，分支只碰自有 id），
 * 数据/点击/刷新同一通路；底半透明磨玻璃（RemoteViews 无
 * 实时模糊，透而不糊），胶囊底 alpha 92%，电源键实底。
 * 布局选择与降级判定是 WidgetState 纯函数（高度先于宽度）。
 *
 * 速度（2026-12-21 优化）：不新增轮询。:bg 的 TrafficLooper
 * 本就每 speedInterval（默认 1 秒）算一轮平滑速率，算完顺手
 * 调 updateSpeed 做 RemoteViews 局部更新（只改速度文案与
 * 相关 visibility，不 bind、不读库；紧凑布局无速度行跳过，
 * 宽/条形各用各的布局局部更新）；没放小部件时查完 ids
 * 直接返回。未连接时速度显「↓ — ↑ —」占位（行高不跳，
 * 条形窄宽按降级隐藏），有失败原因时宽布局速度行、条形
 * 第二行让给错误文案。
 * 全量 render 不知道当前速率（binder
 * 无速度口），先摆占位，下一轮流量事件（≤1 秒）填真值。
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
/**
 * 354 固定四档：每档一个 provider 子类，resizeMode=none、
 * targetCell 定死，启动器列表里四个入口（4x2/4x1/2x2/2x1），
 * 不再靠拉伸变形——HyperOS 不认 maxResize、自由拉只会出
 * 3x3 大空卡这类无排版尺寸。旧 provider 本体即 4x2 档，
 * 存量实例不丢（跨度非 4x2 时按尺寸吸附渲染，见
 * WidgetState.resolveLayout）；新三档为子类，布局/数据/
 * 点击/刷新全走本类同一通路。刷新广播按 provider 分发，
 * widgetIds 汇总四档。
 */
open class RiftWidgetProvider : AppWidgetProvider() {

    /** 本 provider 的固定布局档。 */
    open val fixedLayout: WidgetLayout = WidgetLayout.WIDE

    /** 旧 provider 存量实例跨度可能非 4x2，允许吸附渲染。 */
    open val legacyInstance: Boolean = true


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
        // 改尺寸后宽/紧凑/条形布局可能要换，按新尺寸重画这一个。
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
                    renderAll(
                        context, generations, state, binderName,
                        binderProfileId, fixedLayout, legacyInstance,
                    )
                } catch (e: Exception) {
                    Logs.w(e)
                } finally {
                    pending.finish()
                }
            }
        }
    }

    companion object {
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

        /** 四档 provider（354）：旧本体 4x2 + 三个固定子类。 */
        private val PROVIDERS = listOf(
            RiftWidgetProvider::class.java,
            RiftWidgetBarProvider::class.java,
            RiftWidgetCompactProvider::class.java,
            RiftWidgetMiniProvider::class.java,
        )

        private fun widgetIds(context: Context): IntArray {
            val manager = AppWidgetManager.getInstance(context)
            return PROVIDERS.flatMap {
                manager.getAppWidgetIds(ComponentName(context, it)).asList()
            }.toIntArray()
        }

        private fun broadcastUpdate(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            for (provider in PROVIDERS) {
                val ids = manager.getAppWidgetIds(
                    ComponentName(context, provider)
                )
                if (ids.isEmpty()) continue
                context.sendBroadcast(
                    Intent(context, provider)
                        .setAction(AppWidgetManager.ACTION_APPWIDGET_UPDATE)
                        .putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids)
                )
            }
        }

        /** 按实例所属 provider 定布局档（354）。 */
        private fun layoutForId(
            manager: AppWidgetManager,
            id: Int,
            minWidth: Int,
            minHeight: Int,
        ): WidgetLayout {
            val cls = manager.getAppWidgetInfo(id)?.provider?.className
            val (fixed, legacy) = when (cls) {
                RiftWidgetBarProvider::class.java.name ->
                    WidgetLayout.BAR to false
                RiftWidgetCompactProvider::class.java.name ->
                    WidgetLayout.COMPACT to false
                RiftWidgetMiniProvider::class.java.name ->
                    WidgetLayout.MINI to false
                else -> WidgetLayout.WIDE to true
            }
            return WidgetState.resolveLayout(fixed, legacy, minWidth, minHeight)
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
                    // ROUTE_MODE：应用内切分流模式，模式标签跟上
                    // （通知栏切模式在 :bg 改值，靠 reload 的
                    // changeState + BaseService 显式刷新）。
                    Key.PROFILE_ID, Key.SERVICE_MODE, Key.ROUTE_MODE,
                    "lastServiceError" ->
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
            fixedLayout: WidgetLayout,
            legacyInstance: Boolean,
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
            // ping 与 status 同源取（分档要 status 区分失败/未测）：
            // 实际成员走 shown，选中节点走 selected，名字对不上
            // （selector 已切、selectedProxy 未跟）两者都不取。
            val pingEntity = when {
                shown != null && shownId != selectedId -> shown
                WidgetState.pingBelongsToShownNode(binderName, candidateNames) -> selected
                else -> null
            }
            val ping = pingEntity?.ping ?: 0
            val pingStatus = pingEntity?.status ?: 0
            val pingText = WidgetState.pingText(state, ping, pingStatus)
                ?: if (WidgetState.pingTimedOut(state, pingStatus)) {
                    // status 2/3 含解析失败/拒绝连接，不全是超时，
                    // 标签写「不可用」（同节点列表 status 3 的兜底文案）。
                    context.getString(R.string.unavailable)
                } else {
                    PING_PLACEHOLDER
                }
            val pingLevel = WidgetState.pingLevel(state, ping, pingStatus)
            val errorLine = WidgetState.errorLine(state, DataStore.lastServiceError)
            // 协议标签跟显示节点走（实际成员/选中节点，同节点名
            // 口径）；取不到隐藏，不假报。模式标签读 DataStore
            // routeMode，与核心 ConfigBuilder 同判定。
            val protocolText = WidgetState.protocolLabel(
                shown?.let { runCatching { it.displayType() }.getOrNull() }
            )
            val modeText = modeText(context)

            for ((id, generation) in generations) {
                // M12：更新的刷新已启动，这帧旧结果整帧丢弃。
                if (!refreshGate.isCurrent(id, generation)) continue
                // 348 M5：竖屏 minWidth×maxHeight、横屏
                // maxWidth×minHeight，恒用 min×min 会在
                // 两个方向都可能选错布局。
                val (rawWidth, minHeight) =
                    widgetSizeDp(context, manager.getAppWidgetOptions(id))
                // 354：布局由 provider 档位定死（旧实例吸附
                // 例外见 resolveLayout）；宽度只供降级判定，
                // options 没给时用档位名义宽。
                // 实例档位权威（广播按 provider 分发，ids
                // 必属本档），不靠 getAppWidgetInfo 反查。
                val layout = WidgetState.resolveLayout(
                    fixedLayout, legacyInstance, rawWidth, minHeight,
                )
                val minWidth = WidgetState.nominalWidthDp(layout, rawWidth)
                val views = RemoteViews(
                    context.packageName,
                    when (layout) {
                        WidgetLayout.BAR -> R.layout.widget_rift_bar_v4
                        WidgetLayout.MINI -> R.layout.widget_rift_mini_v3
                        WidgetLayout.COMPACT -> R.layout.widget_rift_compact_v3
                        WidgetLayout.WIDE -> R.layout.widget_rift_wide_v3
                    },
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
                        // 条形/迷你 8dp 小点用规格绿/暖灰，连接中沿用 busy。
                        WidgetConnState.CONNECTED ->
                            if (layout == WidgetLayout.BAR ||
                                layout == WidgetLayout.MINI
                            ) {
                                R.drawable.widget_dot_bar_on
                            } else {
                                R.drawable.widget_dot_on
                            }
                        WidgetConnState.CONNECTING, WidgetConnState.STOPPING ->
                            R.drawable.widget_dot_busy
                        else ->
                            if (layout == WidgetLayout.BAR ||
                                layout == WidgetLayout.MINI
                            ) {
                                R.drawable.widget_dot_bar_off
                            } else {
                                R.drawable.widget_dot_off
                            }
                    },
                )
                views.setTextViewText(
                    R.id.widget_node,
                    nodeName ?: context.getString(R.string.home_status_node_none),
                )
                // 延时四档各一个 TextView（底色+字色都在布局
                // 资源里，启动器按 uiMode 解析昼夜；程序设字色会在
                // 系统切夜间时滞后）。只显当前档，其余隐藏；无数据
                // 档常显中性「— ms」，布局高度不跳。迷你（2x1）
                // 第二行延时小字常显——<170dp 已不是条形降级档
                // 而是迷你布局，绝不把 2x1 延时藏掉；条形侧
                // barShowPing 守卫阈值与迷你界同源（条形恒
                // >=170dp 恒显），宽/紧凑不受影响。迷你有错误
                // 行时下方分支再整组隐藏让位错误文案。
                for ((level, viewId) in PING_VIEWS) {
                    if (level == pingLevel &&
                        (layout != WidgetLayout.BAR ||
                            WidgetState.barShowPing(minWidth))
                    ) {
                        views.setViewVisibility(viewId, View.VISIBLE)
                        views.setTextViewText(viewId, pingText)
                    } else {
                        views.setViewVisibility(viewId, View.GONE)
                    }
                }
                when (layout) {
                    WidgetLayout.WIDE -> {
                        // 366：协议上限按实际总宽动态算（判定在
                        // WidgetState.wideProtocolMaxWidthDp），
                        // 延时/模式胶囊宽按 14sp 实测 + 左右
                        // padding 18dp；预算不够整颗藏协议，
                        // 模式胶囊不再被挤成空白药丸。宽度
                        // 未知（rawWidth<=0）给满上限旧口径。
                        val protocolMaxDp = if (protocolText != null) {
                            WidgetState.wideProtocolMaxWidthDp(
                                rawWidth,
                                pillWidthDp(context, pingText),
                                pillWidthDp(context, modeText),
                            )
                        } else {
                            null
                        }
                        if (protocolText != null && protocolMaxDp != null &&
                            WidgetState.wideShowProtocol(minWidth)
                        ) {
                            views.setViewVisibility(R.id.widget_protocol_wrap, View.VISIBLE)
                            views.setViewVisibility(R.id.widget_protocol, View.VISIBLE)
                            views.setInt(
                                R.id.widget_protocol, "setMaxWidth",
                                (protocolMaxDp *
                                    context.resources.displayMetrics.density)
                                    .toInt().coerceAtLeast(1),
                            )
                            views.setTextViewText(R.id.widget_protocol, protocolText)
                        } else {
                            views.setViewVisibility(R.id.widget_protocol_wrap, View.GONE)
                            views.setViewVisibility(R.id.widget_protocol, View.GONE)
                        }
                        // 366 设计图：模式胶囊必带文字，每次
                        // 刷新都写（速度局部帧同）；文本为空
                        // 整颗 GONE，绝不留空白胶囊。
                        views.setTextViewText(R.id.widget_mode, modeText)
                        views.setViewVisibility(
                            R.id.widget_mode,
                            if (modeText.isBlank()) View.GONE else View.VISIBLE,
                        )
                        // 速度行与错误行共用一行高：有失败原因时错误
                        // 优先（未连接才有错误行）；其余显速度行，
                        // 先摆「—」占位，已连接时下一轮流量事件的
                        // 局部更新（updateSpeed）填真值，未连接就
                        // 一直是「—」，旧速率不冒充。
                        if (errorLine != null) {
                            views.setViewVisibility(R.id.widget_error, View.VISIBLE)
                            views.setTextViewText(R.id.widget_error, errorLine)
                            views.setViewVisibility(R.id.widget_speed_row, View.GONE)
                        } else {
                            views.setViewVisibility(R.id.widget_error, View.GONE)
                            views.setViewVisibility(R.id.widget_speed_row, View.VISIBLE)
                            views.setTextViewText(
                                R.id.widget_speed_down, SPEED_PLACEHOLDER_DOWN
                            )
                            views.setTextViewText(
                                R.id.widget_speed_up, SPEED_PLACEHOLDER_UP
                            )
                        }
                    }
                    WidgetLayout.BAR -> {
                        // 条形第二行：状态+模式+速度。未连接有失败
                        // 原因时状态文案换错误文案（独立 danger 色
                        // TextView，不程序设色），速度与模式隐藏，
                        // 同宽布局「错误占速度行」口径；错误文案
                        // weight+ellipsize 不超宽，窄宽也保留。其余
                        // 按窄宽逐档降级：<260dp 隐藏协议与模式、
                        // <200dp 再隐藏上下行与状态文案
                        // （<170dp 已是迷你布局、不进条形分支），
                        // 速度先摆「—」占位，流量事件填真值。
                        views.setTextViewText(R.id.widget_mode, modeText)
                        if (protocolText != null) {
                            views.setTextViewText(R.id.widget_protocol, protocolText)
                        }
                        views.setTextViewText(
                            R.id.widget_speed_down, SPEED_PLACEHOLDER_DOWN
                        )
                        views.setTextViewText(
                            R.id.widget_speed_up, SPEED_PLACEHOLDER_UP
                        )
                        if (errorLine != null) {
                            views.setViewVisibility(R.id.widget_status, View.GONE)
                            views.setViewVisibility(R.id.widget_error, View.VISIBLE)
                            views.setTextViewText(R.id.widget_error, errorLine)
                            views.setViewVisibility(R.id.widget_mode, View.GONE)
                            views.setViewVisibility(R.id.widget_protocol, View.GONE)
                            views.setViewVisibility(R.id.widget_bar_spacer, View.GONE)
                            views.setViewVisibility(R.id.widget_speed_down, View.GONE)
                            views.setViewVisibility(R.id.widget_speed_up, View.GONE)
                        } else {
                            views.setViewVisibility(
                                R.id.widget_status,
                                if (WidgetState.barShowStatus(minWidth)) {
                                    View.VISIBLE
                                } else {
                                    View.GONE
                                },
                            )
                            views.setViewVisibility(R.id.widget_error, View.GONE)
                            views.setViewVisibility(R.id.widget_bar_spacer, View.VISIBLE)
                            views.setViewVisibility(
                                R.id.widget_mode,
                                if (modeText.isNotBlank() &&
                                    WidgetState.barShowMode(minWidth)
                                ) {
                                    View.VISIBLE
                                } else {
                                    View.GONE
                                },
                            )
                            views.setViewVisibility(
                                R.id.widget_protocol,
                                if (protocolText != null &&
                                    WidgetState.barShowProtocol(minWidth)
                                ) {
                                    View.VISIBLE
                                } else {
                                    View.GONE
                                },
                            )
                            views.setViewVisibility(
                                R.id.widget_speed_down,
                                if (WidgetState.barShowDownSpeed(minWidth)) {
                                    View.VISIBLE
                                } else {
                                    View.GONE
                                },
                            )
                            views.setViewVisibility(
                                R.id.widget_speed_up,
                                if (WidgetState.barShowUpSpeed(minWidth)) {
                                    View.VISIBLE
                                } else {
                                    View.GONE
                                },
                            )
                        }
                    }
                    WidgetLayout.MINI -> {
                        // 迷你第二行：延时小字（上方循环已显当前
                        // 档）+ 状态文案。未连接有失败原因时换
                        // 错误文案、延时与状态隐藏（同条形口径，
                        // 此时延时本就是「—」）；其余状态文案
                        // 常显（weight 收缩让位延时）。无模式/
                        // 速度 id，不碰。
                        if (errorLine != null) {
                            views.setViewVisibility(R.id.widget_status, View.GONE)
                            views.setViewVisibility(R.id.widget_error, View.VISIBLE)
                            views.setTextViewText(R.id.widget_error, errorLine)
                            for ((_, viewId) in PING_VIEWS) {
                                views.setViewVisibility(viewId, View.GONE)
                            }
                        } else {
                            views.setViewVisibility(R.id.widget_status, View.VISIBLE)
                            views.setViewVisibility(R.id.widget_error, View.GONE)
                        }
                    }
                    // 紧凑布局只有开关/状态/节点/延时，无协议/
                    // 模式/速度/错误行（错误详情点卡片进应用看）。
                    WidgetLayout.COMPACT -> Unit
                }
                val powerOn = WidgetState.powerOn(state)
                // 352：电源底开/关双层 visibility 切换，不再
                // setImageViewResource 换底图——351 真机关闭后
                // 图标变灰、底仍藏青，HyperOS 重放时换底图
                // 动作丢了；visibility 重放可靠（延时胶囊
                // 四档同法）。布局改名 v3 强制重建旧实例，
                // 开关切换走全量 render 底+图标一起刷。
                setPowerLayers(views, powerOn)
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

        /** 模式胶囊文案（全量 render 与速度局部帧共用）。 */
        private fun modeText(context: Context): String = context.getString(
            when (WidgetState.routeMode(DataStore.routeMode)) {
                WidgetRouteMode.GLOBAL -> R.string.route_mode_global
                WidgetRouteMode.DIRECT -> R.string.route_mode_direct
                WidgetRouteMode.RULE -> R.string.route_mode_rule
            }
        )

        /**
         * 宽布局标签胶囊实测宽（366）：14sp 文案宽（按系统
         * 字体缩放）+ 左右 padding 18dp，向上取整。启动器
         * 与本进程同字体缩放口径，估算误差由预算余量兜。
         */
        private fun pillWidthDp(context: Context, text: String): Int {
            val metrics = context.resources.displayMetrics
            val paint = Paint().apply {
                textSize = TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_SP, 14f, metrics,
                )
            }
            val textDp = paint.measureText(text) / metrics.density
            return kotlin.math.ceil(textDp).toInt() + 18
        }

        /** 电源键底+图标按开/关刷（352 双层 visibility）。 */
        private fun setPowerLayers(views: RemoteViews, powerOn: Boolean) {
            views.setViewVisibility(
                R.id.widget_power_bg_on,
                if (powerOn) View.VISIBLE else View.GONE,
            )
            views.setViewVisibility(
                R.id.widget_power_bg_off,
                if (powerOn) View.GONE else View.VISIBLE,
            )
            views.setImageViewResource(
                R.id.widget_power_icon,
                if (powerOn) R.drawable.ic_widget_power_on
                else R.drawable.ic_widget_power_off,
            )
        }

        private const val SPEED_PLACEHOLDER_DOWN = "↓ —"
        private const val SPEED_PLACEHOLDER_UP = "↑ —"
        private const val PING_PLACEHOLDER = "— ms"

        /** 延时分档 → TextView（四布局同 id 集，迷你无胶囊底）。 */
        private val PING_VIEWS = listOf(
            WidgetPingLevel.GOOD to R.id.widget_ping_good,
            WidgetPingLevel.OK to R.id.widget_ping_ok,
            WidgetPingLevel.BAD to R.id.widget_ping_bad,
            WidgetPingLevel.NONE to R.id.widget_ping_none,
        )

        // 速度局部更新去重（:bg 进程内）：文案没变不重复发
        // RemoteViews（空闲 0 B/s 时每秒一发纯浪费）；但留
        // 15 秒心跳重发——小部件在连接中途被添加/改尺寸后
        // 全量 render 摆的是占位，文案恰好与缓存相同时靠
        // 心跳补上真值。停服务时 TrafficLooper.stop 清缓存，
        // 重连首帧必发。
        private var lastSpeedText: String? = null
        private var lastSpeedSentAt = 0L

        // 348 M7：速度帧代次与每 id 上一帧布局（:bg 进程
        // 内，与 TrafficLooper 同进程）。断开清缓存时 bump
        // 代次，断开前已在飞的迟到帧落地时自检丢弃，不把
        // 速度刷回已断开的画面；布局变了（改尺寸/转屏）
        // 局部更新套错布局，转全量重画。
        private val speedGeneration = AtomicLong(0L)
        private val lastSpeedLayout = HashMap<Int, WidgetLayout>()

        fun clearSpeedCache() {
            speedGeneration.incrementAndGet()
            synchronized(refreshLock) {
                lastSpeedText = null
                lastSpeedSentAt = 0L
                lastSpeedLayout.clear()
            }
        }

        /** 当前方向尺寸（348 M5，判定在 WidgetState）。 */
        private fun widgetSizeDp(
            context: Context,
            options: Bundle?,
        ): Pair<Int, Int> = WidgetState.sizeDp(
            minWidthDp = options
                ?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0) ?: 0,
            maxWidthDp = options
                ?.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 0) ?: 0,
            minHeightDp = options
                ?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 0) ?: 0,
            maxHeightDp = options
                ?.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0) ?: 0,
            landscape = context.resources.configuration.orientation ==
                Configuration.ORIENTATION_LANDSCAPE,
        )

        /**
         * 实时速度局部更新（2026-12-21）：TrafficLooper 每轮
         * 流量事件调这里，只改宽/条形布局速度文案与相关
         * visibility（紧凑无速度行跳过；条形窄宽降级口径与
         * 全量 render 一致，局部更新不把已隐藏的刷回），
         * 不 bind、不读库。txRate/rxRate 是平滑后的代理
         * 速率（与通知/状态卡同口径，直连不计）。
         * 348 M7：代次门控（断开清缓存 bump，迟到帧丢弃）、
         * 布局与上一帧不一致转全量、未连接整帧不发，
         * 不再靠 changeState 全量 render 事后盖回。
         */
        fun updateSpeed(context: Context, txRate: Long, rxRate: Long) {
            try {
                val appContext = context.applicationContext
                val ids = widgetIds(appContext)
                if (ids.isEmpty()) return
                // 348 M7 代次门控：帧首捕获代次，断开清缓存
                // 会 bump；落地前逐 id 自检，迟到帧整帧丢弃。
                // 连接态读 :bg 进程的 DataStore 镜像（与
                // TrafficLooper 同进程，changeState 同步写）。
                val generation = speedGeneration.get()
                if (!DataStore.serviceState.connected) return
                val down = "↓ " + appContext.getString(
                    R.string.speed, Formatter.formatFileSize(appContext, rxRate)
                )
                val up = "↑ " + appContext.getString(
                    R.string.speed, Formatter.formatFileSize(appContext, txRate)
                )
                val manager = AppWidgetManager.getInstance(appContext)
                // 先算每 id 布局再去重：布局变了要转全量，
                // 不能被相同文案的去重挡住（348 M7）。
                val frames = ids.map { id ->
                    val (rawWidth, minHeight) = widgetSizeDp(
                        appContext, manager.getAppWidgetOptions(id),
                    )
                    // 速度帧在 companion 里汇总四档 ids，
                    // 按实例所属 provider 定档（354）。
                    val layout = layoutForId(
                        manager, id, rawWidth, minHeight,
                    )
                    Triple(
                        id,
                        WidgetState.nominalWidthDp(layout, rawWidth),
                        layout,
                    )
                }
                var needFullRefresh = false
                synchronized(refreshLock) {
                    for ((id, _, layout) in frames) {
                        when (
                            WidgetState.speedFrameAction(
                                connected = true,
                                generationCurrent =
                                    speedGeneration.get() == generation,
                                lastLayout = lastSpeedLayout[id],
                                layout = layout,
                            )
                        ) {
                            WidgetSpeedAction.FULL_REFRESH -> {
                                needFullRefresh = true
                                lastSpeedLayout[id] = layout
                            }
                            WidgetSpeedAction.PARTIAL ->
                                lastSpeedLayout[id] = layout
                            WidgetSpeedAction.SKIP -> Unit
                        }
                    }
                    if (needFullRefresh) {
                        // 全量 render 摆占位，下一帧速度不能
                        // 被去重挡住。
                        lastSpeedText = null
                        lastSpeedSentAt = 0L
                    }
                }
                if (needFullRefresh) {
                    requestRefresh(appContext)
                    return
                }
                val now = SystemClock.elapsedRealtime()
                synchronized(refreshLock) {
                    if ("$down|$up" == lastSpeedText &&
                        now - lastSpeedSentAt < SPEED_HEARTBEAT_MS
                    ) {
                        return
                    }
                    lastSpeedText = "$down|$up"
                    lastSpeedSentAt = now
                }
                for ((id, minWidth, layout) in frames) {
                    // 落地前自检：期间断开（代次 bump/状态
                    // 变）就停，旧速率不刷回断开画面。
                    if (speedGeneration.get() != generation ||
                        !DataStore.serviceState.connected
                    ) {
                        return
                    }
                    // 紧凑/迷你布局没有速度行，跳过（局部更新
                    // 的布局须与当前布局一致，条形用条形布局；
                    // 改尺寸进出迷你靠上方布局不一致转全量）。
                    if (layout == WidgetLayout.COMPACT ||
                        layout == WidgetLayout.MINI
                    ) {
                        continue
                    }

                    val views = RemoteViews(
                        appContext.packageName,
                        if (layout == WidgetLayout.BAR) {
                            R.layout.widget_rift_bar_v4
                        } else {
                            R.layout.widget_rift_wide_v3
                        },
                    )
                    if (layout == WidgetLayout.BAR) {
                        // 已连接才有速度帧：第二行切回状态+模式+
                        // 速度（错误文案让位），窄宽降级逐项同
                        // 全量 render（状态/↓/↑/模式/延迟胶囊），
                        // 已隐藏的不刷回；模式文案每帧重写
                        // （366：局部帧不写会留空白胶囊），
                        // 文本为空整颗 GONE。
                        views.setViewVisibility(
                            R.id.widget_status,
                            if (WidgetState.barShowStatus(minWidth)) {
                                View.VISIBLE
                            } else {
                                View.GONE
                            },
                        )
                        views.setViewVisibility(R.id.widget_error, View.GONE)
                        views.setViewVisibility(R.id.widget_bar_spacer, View.VISIBLE)
                        val barModeText = modeText(appContext)
                        views.setTextViewText(R.id.widget_mode, barModeText)
                        views.setViewVisibility(
                            R.id.widget_mode,
                            if (barModeText.isNotBlank() &&
                                WidgetState.barShowMode(minWidth)
                            ) {
                                View.VISIBLE
                            } else {
                                View.GONE
                            },
                        )
                        views.setViewVisibility(
                            R.id.widget_speed_down,
                            if (WidgetState.barShowDownSpeed(minWidth)) {
                                View.VISIBLE
                            } else {
                                View.GONE
                            },
                        )
                        views.setViewVisibility(
                            R.id.widget_speed_up,
                            if (WidgetState.barShowUpSpeed(minWidth)) {
                                View.VISIBLE
                            } else {
                                View.GONE
                            },
                        )
                        // 延迟胶囊局部更新不知当前档、只藏不显：
                        // 条形恒 >=170dp（<170dp 是迷你、无速度
                        // 帧），守卫保留与全量一致；>=170dp 留
                        // 全量 render 摆好的那一档不动（改尺寸
                        // 会走全量重画，不靠这里恢复）。
                        if (!WidgetState.barShowPing(minWidth)) {
                            for ((_, viewId) in PING_VIEWS) {
                                views.setViewVisibility(viewId, View.GONE)
                            }
                        }
                    } else {
                        views.setViewVisibility(R.id.widget_speed_row, View.VISIBLE)
                        views.setViewVisibility(R.id.widget_error, View.GONE)
                        // 366 设计图：模式文字每帧重写，空则
                        // 整颗 GONE，不留空白胶囊。
                        val wideModeText = modeText(appContext)
                        views.setTextViewText(R.id.widget_mode, wideModeText)
                        views.setViewVisibility(
                            R.id.widget_mode,
                            if (wideModeText.isBlank()) {
                                View.GONE
                            } else {
                                View.VISIBLE
                            },
                        )
                    }
                    views.setTextViewText(R.id.widget_speed_down, down)
                    views.setTextViewText(R.id.widget_speed_up, up)
                    // 352：速度帧只在已连接发，电源底开层+
                    // 图标按开态重设（双层 visibility，同全量）。
                    setPowerLayers(views, powerOn = true)
                    manager.partiallyUpdateAppWidget(id, views)
                }
            } catch (e: Exception) {
                // 速度刷不上不能拖垮流量循环；下一轮再试。
                Logs.w(e)
            }
        }

        private const val SPEED_HEARTBEAT_MS = 15_000L

        private fun pendingFlags(): Int =
            PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    PendingIntent.FLAG_IMMUTABLE
                } else {
                    0
                }

        // PendingIntent 身份不含 extras：requestCode 按动作分段
        // （开应用 2*id、电源键 2*id+1），再加各自 action 双
        // 保险，多个小部件/两个动作互不碰撞覆盖。
        // 2026-12-21 修点击报错：旧版靠 data URI
        // （rift://widget/<id>/open）区分身份，但 MainActivity
        // 已运行时点主体走 onNewIntent，data 被当节点链接解析，
        // 弹「未在此链接内找到服务器配置」。打开首页的 Intent
        // 绝不能带 data——身份区分用 action + requestCode 足够。
        // MainActivity 侧另加 scheme 白名单兜底（见 onNewIntent）。
        private const val ACTION_OPEN = "light.rift.widget.OPEN"

        private fun openAppIntent(context: Context, widgetId: Int): PendingIntent =
            PendingIntent.getActivity(
                context,
                widgetId * 2,
                Intent(context, MainActivity::class.java)
                    .setAction(ACTION_OPEN)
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
                    .addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP
                    ),
                pendingFlags(),
            )
    }
}

/** 4x1 条形档（354 固定尺寸，resizeMode=none）。 */
class RiftWidgetBarProvider : RiftWidgetProvider() {
    override val fixedLayout = WidgetLayout.BAR
    override val legacyInstance = false
}

/** 2x2 紧凑档（354 固定尺寸，resizeMode=none）。 */
class RiftWidgetCompactProvider : RiftWidgetProvider() {
    override val fixedLayout = WidgetLayout.COMPACT
    override val legacyInstance = false
}

/** 2x1 迷你档（354 固定尺寸，resizeMode=none）。 */
class RiftWidgetMiniProvider : RiftWidgetProvider() {
    override val fixedLayout = WidgetLayout.MINI
    override val legacyInstance = false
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
