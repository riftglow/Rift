package light.rift.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.RemoteViews
import android.widget.Toast
import light.rift.R
import light.rift.RiftApp
import light.rift.aidl.IRiftAppService
import light.rift.bg.BaseService
import light.rift.bg.RiftConnection
import light.rift.bg.ServiceNotification
import light.rift.database.DataStore
import light.rift.database.ProfileManager
import light.rift.ktx.Logs
import light.rift.ktx.runOnDefaultDispatcher
import light.rift.ui.MainActivity
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 桌面小部件（2026-12-21）：状态 + 当前节点/延时 + 一键开关。
 *
 * 状态源与刷新（不轮询、updatePeriodMillis=0）：
 * - 权威状态在 :bg 进程 BaseService.Data.state，经 binder
 *   getState()/getProfileName() 读。DataStore.serviceState 是
 *   各进程的内存镜像，主进程没活着的 RiftConnection 回调时
 *   它就是旧值，不能拿来画小部件——所以每次刷新都像
 *   TileService / QuickToggleShortcut 一样 bind 一次问 binder，
 *   问完即断。bind 带 BIND_AUTO_CREATE，服务没跑时会把服务
 *   实例建起来（状态 Stopped），与磁贴/快捷方式同一行为。
 * - 刷新时机全是事件：系统 onUpdate（添加/重启/启动器恢复）、
 *   改尺寸、BaseService.Data.changeState 钩子、selector 切节点
 *   钩子（NativeInterface.selector_OnProxySelected）、点开关后。
 *   钩子只发 ACTION_APPWIDGET_UPDATE 广播，provider 再 bind
 *   问真实状态，不在广播里塞状态副本，免得两份真相打架。
 * - 没有小部件时 requestRefresh 先查 ids 直接返回，不唤醒
 *   主进程、不 bind。
 *
 * 开关路径与磁贴/快捷方式完全同一条：bind 问状态 ->
 * canStop 调 RiftApp.stopService()（Action.CLOSE 广播）、
 * Stopped 调 RiftApp.startService()（前台服务，VPN 授权由
 * VpnService.onStartCommand 转 VpnRequestActivity）。不另开后门。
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

    private fun refresh(context: Context, appWidgetIds: IntArray) {
        if (appWidgetIds.isEmpty()) return
        val pending = goAsync()
        queryState(context) { state, binderName ->
            // DB 读（选中节点/延时/错误行）放后台线程，不堵广播主线程。
            runOnDefaultDispatcher {
                try {
                    renderAll(context, appWidgetIds, state, binderName)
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

        /**
         * 状态变了叫小部件重画。:bg 的 changeState / selector
         * 切换钩子调这里；没有小部件时查完 ids 直接返回。
         */
        fun requestRefresh(context: Context) {
            try {
                val manager = AppWidgetManager.getInstance(context)
                val ids = manager.getAppWidgetIds(
                    ComponentName(context, RiftWidgetProvider::class.java)
                )
                if (ids.isEmpty()) return
                context.sendBroadcast(
                    Intent(context, RiftWidgetProvider::class.java)
                        .setAction(AppWidgetManager.ACTION_APPWIDGET_UPDATE)
                        .putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids)
                )
            } catch (e: Exception) {
                // 刷新失败不能拖垮服务状态机；下次 onUpdate/点按会重画。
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
         * 连上/状态回调/断开/超时谁先到谁算，超时报 UNKNOWN
         * 不假报未连接。onResult 在主线程调。
         */
        internal fun queryState(
            context: Context,
            onResult: (WidgetConnState, String?) -> Unit,
        ) {
            val appContext = context.applicationContext
            val done = AtomicBoolean(false)
            val handler = Handler(Looper.getMainLooper())
            val connection = RiftConnection(RiftConnection.CONNECTION_ID_WIDGET)

            fun finish(state: WidgetConnState, binderName: String?) {
                if (!done.compareAndSet(false, true)) return
                handler.removeCallbacksAndMessages(null)
                connection.disconnect(appContext)
                onResult(state, binderName)
            }

            handler.postDelayed({ finish(WidgetConnState.UNKNOWN, null) }, QUERY_TIMEOUT_MS)
            try {
                connection.connect(appContext, object : RiftConnection.Callback {
                    override fun onServiceConnected(service: IRiftAppService) {
                        val state = try {
                            mapState(BaseService.State.values()[service.state])
                        } catch (e: Exception) {
                            Logs.w(e)
                            WidgetConnState.UNKNOWN
                        }
                        val name = try {
                            service.profileName
                        } catch (e: Exception) {
                            null
                        }
                        finish(state, name)
                    }

                    override fun stateChanged(
                        state: BaseService.State,
                        profileName: String?,
                        msg: String?,
                    ) {
                        finish(mapState(state), profileName)
                    }

                    override fun onServiceDisconnected() =
                        finish(WidgetConnState.UNKNOWN, null)

                    override fun onBinderDied() = finish(WidgetConnState.UNKNOWN, null)
                })
            } catch (e: Throwable) {
                // serviceMode 存值损坏时 RiftConnection.serviceClass
                // 抛 UnknownError；小部件边界上兜住，报未知不开盲盒。
                Logs.w(e)
                finish(WidgetConnState.UNKNOWN, null)
            }
        }

        private const val QUERY_TIMEOUT_MS = 6_000L

        private fun renderAll(
            context: Context,
            appWidgetIds: IntArray,
            state: WidgetConnState,
            binderName: String?,
        ) {
            val manager = AppWidgetManager.getInstance(context)
            val selected = ProfileManager.getProfile(DataStore.selectedProxy)
            val selectedName = selected?.let {
                runCatching { it.displayName() }.getOrNull()
            }
            val candidateNames = listOfNotNull(
                selectedName,
                selected?.let { runCatching { ServiceNotification.genTitle(it) }.getOrNull() },
            )
            val nodeName = WidgetState.displayNodeName(state, binderName, selectedName)
            val ping = if (WidgetState.pingBelongsToShownNode(binderName, candidateNames)) {
                selected?.ping ?: 0
            } else {
                0
            }
            val pingText = WidgetState.pingText(state, ping)
            val errorLine = WidgetState.errorLine(state, DataStore.lastServiceError)

            for (id in appWidgetIds) {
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

        private fun openAppIntent(context: Context, widgetId: Int): PendingIntent =
            PendingIntent.getActivity(
                context,
                widgetId,
                Intent(context, MainActivity::class.java).addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                ),
                pendingFlags(),
            )

        private fun toggleIntent(context: Context, widgetId: Int): PendingIntent =
            PendingIntent.getBroadcast(
                context,
                widgetId,
                Intent(context, RiftWidgetToggleReceiver::class.java)
                    .setAction(RiftWidgetToggleReceiver.ACTION_TOGGLE),
                pendingFlags(),
            )
    }
}

/**
 * 电源键点击接收器。exported=false：只有本应用的 PendingIntent
 * 能送达，别的应用不能借广播开关 VPN（provider 本体同理，
 * 系统的 APPWIDGET_UPDATE 由系统进程发送、不受 exported 限制）。
 */
class RiftWidgetToggleReceiver : android.content.BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_TOGGLE) return
        val pending = goAsync()
        RiftWidgetProvider.queryState(context) { state, _ ->
            try {
                val hasProfile =
                    ProfileManager.getProfile(DataStore.selectedProxy) != null
                when (WidgetState.toggleAction(state, hasProfile)) {
                    WidgetToggleAction.START -> RiftApp.startService()
                    WidgetToggleAction.STOP -> RiftApp.stopService()
                    WidgetToggleAction.WAIT -> Toast.makeText(
                        context, R.string.widget_status_stopping, Toast.LENGTH_SHORT
                    ).show()
                    WidgetToggleAction.OPEN_APP -> {
                        Toast.makeText(
                            context,
                            if (state == WidgetConnState.UNKNOWN) {
                                R.string.widget_toggle_failed
                            } else {
                                R.string.profile_empty
                            },
                            Toast.LENGTH_LONG,
                        ).show()
                        context.startActivity(
                            Intent(context, MainActivity::class.java).addFlags(
                                Intent.FLAG_ACTIVITY_NEW_TASK or
                                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                            )
                        )
                    }
                }
            } catch (e: Exception) {
                Logs.w(e)
                Toast.makeText(
                    context, R.string.widget_toggle_failed, Toast.LENGTH_LONG
                ).show()
            } finally {
                // 立刻重画一次（连接中/已停靠 changeState 钩子再跟上）；
                // WAIT/失败也重画，把真实状态摆回桌面。
                RiftWidgetProvider.requestRefresh(context)
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_TOGGLE = "light.rift.widget.TOGGLE"
    }
}
