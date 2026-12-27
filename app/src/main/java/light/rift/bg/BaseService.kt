package light.rift.bg

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.*
import android.widget.Toast
import light.rift.Action
import light.rift.BootReceiver
import light.rift.R
import light.rift.RiftApp
import light.rift.aidl.IRiftAppService
import light.rift.aidl.IRiftAppServiceCallback
import light.rift.bg.proto.ProxyInstance
import light.rift.database.DataStore
import light.rift.database.RiftDatabase
import light.rift.ktx.*
import light.rift.ui.groupMemberTagProfileId
import light.rift.utils.DefaultNetworkListener
import light.rift.widget.RiftWidgetProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import libcore.Libcore
import libcore.NetworkQualityProgressCallback
import light.rift.core.Protocols
import light.rift.core.utils.SecurityHardening
import light.rift.core.utils.Util
import java.net.UnknownHostException

class BaseService {

    companion object {
        // The currently bound service binder (:bg process). The auto speed test
        // worker runs in :bg too and pushes per-node progress through it; null
        // when the service is not running (broadcast is then a no-op).
        @Volatile
        var currentBinder: Binder? = null
    }

    enum class State(
        val canStop: Boolean = false,
        val started: Boolean = false,
        val connected: Boolean = false,
    ) {
        /**
         * Idle state is only used by UI and will never be returned by BaseService.
         */
        Idle, Connecting(true, true, false), Connected(true, true, true), Stopping, Stopped,
    }

    interface ExpectedException

    class Data internal constructor(private val service: Interface) {
        var state = State.Stopped
        var proxy: ProxyInstance? = null
        var notification: ServiceNotification? = null

        val receiver = broadcastReceiver { ctx, intent ->
            when (intent.action) {
                Intent.ACTION_SHUTDOWN -> service.persistStats()
                Action.RELOAD -> runOnMainDispatcher {
                    service.reload(
                        force = intent.getBooleanExtra(
                            Action.EXTRA_FORCE_RELOAD, false
                        )
                    )
                }
                // Action.SWITCH_WAKE_LOCK -> runOnDefaultDispatcher { service.switchWakeLock() }
                PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        if (RiftApp.power.isDeviceIdleMode) {
                            proxy?.box?.sleep()
                        } else {
                            proxy?.box?.wake()
                            if (DataStore.wakeResetConnections && state.canStop) {
                                // 2026-11-06 长息屏断流（小米 14 Pro、纯移动网、未连 WiFi、
                                // 息屏 3h19m）：唤醒后仅 resetAllConnections 救不回来，
                                // 测延时仍断，必须手动切节点才活。切节点走的是 reload，
                                // 说明死掉的状态在只关连接清不掉的东西里（DNS 缓存/复用
                                // 会话/网卡绑定）。唤醒时直接走 reload（与切节点同一条路），
                                // 不再只做 resetAllConnections。state.canStop 保证 VPN
                                // 没开时不会因此自动启动。
                                // 唤醒重建必须全量重建：selector 组只重选不出站重建，
                                // 长息屏后死掉的状态（DNS 缓存/复用会话/网卡绑定）清不掉，
                                // force=true 绕过 canReloadSelector 快捷路径。
                                runOnMainDispatcher { service.reload(force = true) }
                            }
                        }
                    }
                }

                Action.RESET_UPSTREAM_CONNECTIONS -> runOnDefaultDispatcher {
                    Libcore.resetAllConnections(true)
                    runOnMainDispatcher {
                        Util.collapseStatusBar(ctx)
                        Toast.makeText(ctx, "Reset upstream connections done", Toast.LENGTH_SHORT)
                            .show()
                    }
                }

                // 通知栏切分流（2026-11-12，0.2.21）：规则 → 全局 → 直连 → 规则。
                // 通知只在服务运行时存在，state.canStop 为真才 reload，不会误启动。
                // 首页分流控件靠 DataStore 变化监听刷新（见 MainActivity）。
                Action.CYCLE_ROUTE_MODE -> {
                    DataStore.routeMode = when (DataStore.routeMode) {
                        1 -> 2
                        2 -> 0
                        else -> 1
                    }
                    if (service.data.state.canStop) {
                        runOnMainDispatcher { service.reload() }
                    }
                    runOnMainDispatcher { service.data.notification?.refreshActions() }
                    // 小部件模式标签跟上（2026-12-21）：reload 若
                    // 不走 changeState（selector 快捷路径），光靠
                    // 状态钩子标签会停在旧模式。
                    requestWidgetRefresh()
                }

                else -> service.stopRunner()
            }
        }
        var closeReceiverRegistered = false

        // 2026-11-07：串行化 reload。Doze 广播、UI（经 Action.RELOAD 广播）、
        // 快捷方式可能并发触发 reload，无互斥会丢动作或交错启停。
        // 体内不取其他 Mutex：stopRunner/startRunner 只发异步任务、
        // canReloadSelector 只读库，与 Binder.broadcastMutex /
        // ServiceNotification.buildLock 无嵌套，不会死锁。
        val reloadMutex = Mutex()

        // 307 切网无感：默认网络变化判定 + 待触发的重建任务。
        // tracker 跨 reload 存活（Data 不随 stopRunner 重建时基线
        // 已是新网络；Data 重建时首个事件只记基线），两条路都
        // 不会自触发循环。判定口径见 NetworkSwitchTracker。
        val networkSwitchTracker = NetworkSwitchTracker()
        var networkSwitchJob: Job? = null
        // 312 审核：监听注册代次，防异步注销乱序杀新监听；
        // 上次全量重建时刻，防切网待触发任务重复建；
        // Stopping 窗口内真停止意图，防重启把已断开的拉回来。
        var networkListenerGeneration = 0L
        var lastFullReloadAtMs = 0L
        var restartPending = false
        var stopAfterRestart = false
        var networkBaselineResetPending = false

        val binder = Binder(this)
        var connectingJob: Job? = null

        fun changeState(s: State, msg: String? = null) {
            if (state == s && msg == null) return
            state = s
            DataStore.serviceState = s
            // 235：失败原因持久化，首页状态卡常驻明示（核心拒绝
            // 不再只剩一条划走的 Snackbar + 静默未连接）。带 msg
            // 的 Stopped 是失败停机（启动失败/核心拒绝/进程死亡/
            // 无节点）；Connecting/Connected 是新尝试，清掉旧错误。
            // 用户主动断开 msg 为 null，不写也不清——上次失败原因
            // 还没解决时不该被一次手动断开抹掉。
            when {
                s == State.Stopped && !msg.isNullOrBlank() ->
                    DataStore.lastServiceError = ServiceErrorText.forDisplay(msg)
                s == State.Connecting || s == State.Connected ->
                    DataStore.lastServiceError = ""
            }
            binder.stateChanged(s, msg)
            // 348 M7：断开即清小部件速度缓存并 bump 代次，
            // 断开前在飞的速度帧落地自检丢弃，旧速率不刷
            // 回断开画面；重连首帧也不被去重挡住。TrafficLooper
            // stop 里那次清保留（双保险，幂等）。
            if (s == State.Stopping || s == State.Stopped) {
                RiftWidgetProvider.clearSpeedCache()
            }
            // 桌面小部件（2026-12-21）：状态变化事件驱动重画，
            // 30 分钟周期只作 :bg 被杀兜底（H4）。没放小部件时
            // requestRefresh 查完 ids 直接返回，不唤醒主进程；
            // 广播里不塞状态，provider 自己 bind 问 binder 真实状态。
            requestWidgetRefresh()
        }

        /** 小部件重画请求（changeState / Binder.close 共用）。 */
        fun requestWidgetRefresh() {
            (service as? Context)?.let { RiftWidgetProvider.requestRefresh(it) }
        }
    }

    class Binder(private var data: Data? = null) : IRiftAppService.Stub(), CoroutineScope,
        AutoCloseable {
        init {
            currentBinder = this
        }

        private val callbacks = object : RemoteCallbackList<IRiftAppServiceCallback>() {
            override fun onCallbackDied(callback: IRiftAppServiceCallback?, cookie: Any?) {
                super.onCallbackDied(callback, cookie)
            }
        }

        val callbackIdMap = mutableMapOf<IRiftAppServiceCallback, Int>()

        override val coroutineContext = Dispatchers.Main.immediate + Job()

        override fun getState(): Int = (data?.state ?: State.Idle).ordinal
        override fun getProfileName(): String = data?.proxy?.displayProfileName ?: "Idle"

        // 251 小部件 H5：实际成员 id。核心 active outbound tag
        // （TrafficLooper 每秒同源）反查 profileTagMap；反查不到时
        // 按组员 tag 解析兜底（链式 c-<链id>-<落地id> 取链 id，
        // 同 MainActivity failover 口径，272 前取最后一段会误认
        // 落地节点），单节点 tag "proxy" 靠 profileTagMap
        // 反查。查不到/核心未起（box lateinit 未初始化）回 0，
        // 调用方回落选中节点。顺带把 displayProfileName 跟到
        // 实际成员，getProfileName 的其它消费者也不再拿旧名。
        override fun getProfileId(): Long {
            val proxy = data?.proxy ?: return 0L
            val tag = runCatching { proxy.box.getActiveOutboundTag("") }
                .getOrNull()?.takeIf { it.isNotEmpty() } ?: return 0L
            val tagMap = runCatching { proxy.config.profileTagMap }.getOrNull()
                ?: return 0L
            val id = tagMap.entries.firstOrNull { it.value == tag }?.key
                ?: groupMemberTagProfileId(tag)?.takeIf { it > 0L }
                ?: return 0L
            runCatching {
                RiftDatabase.proxyDao.getById(id)?.let { ent ->
                    val title = ServiceNotification.genTitle(ent)
                    if (proxy.displayProfileName != title) {
                        proxy.displayProfileName = title
                    }
                }
            }
            return id
        }

        // -145：failover 成员变了，UI 进程推新的通知栏标题过来（锁屏/通知栏
        // 也显示实际在跑的成员）。Binder 是 CoroutineScope，postNotificationTitle
        // 是 suspend，用 launch 包起来。
        override fun setNotificationTitle(title: String) {
            launch { data?.notification?.postNotificationTitle(title) }
        }

        override fun registerCallback(cb: IRiftAppServiceCallback, id: Int) {
            if (id == RiftConnection.CONNECTION_ID_RESTART_BG) {
                Runtime.getRuntime().exit(0)
                return
            }
            if (!callbackIdMap.contains(cb)) {
                callbacks.register(cb)
            }
            callbackIdMap[cb] = id
        }

        private val broadcastMutex = Mutex()

        suspend fun broadcast(work: (IRiftAppServiceCallback) -> Unit) {
            broadcastMutex.withLock {
                val count = callbacks.beginBroadcast()
                try {
                    repeat(count) {
                        try {
                            work(callbacks.getBroadcastItem(it))
                        } catch (_: RemoteException) {
                        } catch (_: Exception) {
                        }
                    }
                } finally {
                    callbacks.finishBroadcast()
                }
            }
        }

        override fun unregisterCallback(cb: IRiftAppServiceCallback) {
            callbackIdMap.remove(cb)
            callbacks.unregister(cb)
        }

        override fun urlTest(): Int {
            // 判空后的值存局部变量：中间 Binder.close() 可把 data 置 null，
            // 再用 !! 取值会 NPE。
            val box = data?.proxy?.box ?: error("core not started")
            try {
                return Libcore.urlTest(
                    box, DataStore.connectionTestURL, 3000
                )
            } catch (e: Exception) {
                error(Protocols.genFriendlyMsg(e.readableMessage))
            }
        }

        override fun routeMatch(target: String, port: Int): String {
            // 与 urlTest 同理：判空后的值存局部变量再用，防 close() 竞态。
            val box = data?.proxy?.box ?: error("core not started")
            try {
                return Libcore.routeMatch(
                    box, target, port
                )
            } catch (e: Exception) {
                error(Protocols.genFriendlyMsg(e.readableMessage))
            }
        }

        // 243：测速异步化。oneway 立即返回，Go 调用跑在 Default
        // 线程池，不再堵 Binder 线程（原同步堵满预算、实测 26 秒，
        // 连带连接像掉线）。单飞守卫：重复发起直接回调错误，不排队
        // 不叠加。结果经 cbNetworkQualityResult 广播，恰有其一非空。
        private val networkQualityRunning =
            java.util.concurrent.atomic.AtomicBoolean(false)
        // 取消可能赶在 Go 注册 cancel 之前到（Default 调度窗口）：
        // 记下待取消的 requestId，测速协程进 Go 前先核对。
        private val networkQualityCancelId =
            java.util.concurrent.atomic.AtomicInteger(Int.MIN_VALUE)

        override fun networkQualityTest(
            requestId: Int,
            outboundTag: String,
            configURL: String,
            serial: Boolean,
            maxRuntimeSeconds: Int,
            useHTTP3: Boolean,
        ) {
            if (!networkQualityRunning.compareAndSet(false, true)) {
                launch {
                    broadcast {
                        it.cbNetworkQualityResult(
                            requestId, null, "network quality test already running"
                        )
                    }
                }
                return
            }
            runOnDefaultDispatcher {
                var resultJson: String? = null
                var errorText: String? = null
                try {
                    if (networkQualityCancelId.get() == requestId) {
                        errorText = "network quality test cancelled"
                    } else {
                        val box = data?.proxy?.box ?: error("core not started")
                        // 244：进度经 Go 回调广播给 UI。测速流量经
                        // 出站直拨、不进 Clash 统计，表盘只能靠它。
                        val progressCallback = object : NetworkQualityProgressCallback {
                            override fun onProgress(
                                phase: Int, capacityBps: Long, rpm: Int, elapsedMs: Long,
                            ) {
                                launch {
                                    broadcast {
                                        it.cbNetworkQualityProgress(
                                            requestId, phase, capacityBps, rpm, elapsedMs
                                        )
                                    }
                                }
                            }
                        }
                        resultJson = Libcore.networkQualityTest(
                            box, outboundTag, configURL, serial, maxRuntimeSeconds,
                            useHTTP3, progressCallback
                        )
                    }
                } catch (e: Throwable) {
                    // Error 也要兜（247 M4）：只 catch Exception 时
                    // Error 会跳过广播、单飞标志永不清，后续测速
                    // 全报 already running。
                    if (e is CancellationException) throw e
                    errorText = Protocols.genFriendlyMsg(e.readableMessage)
                } finally {
                    // 广播与清单飞标志进外层 finally（M4）：任何
                    // 路径都恰好回调一次、标志必清。先广播再清：
                    // 反过来放大迟到结果被下一轮误收的窗口
                    // （UI 另有 requestId 比对兜底）。
                    try {
                        withContext(NonCancellable) {
                            broadcast {
                                it.cbNetworkQualityResult(requestId, resultJson, errorText)
                            }
                        }
                    } finally {
                        networkQualityRunning.set(false)
                    }
                }
            }
        }

        override fun cancelNetworkQualityTest(requestId: Int) {
            // Go 侧 context 取消；还没进 Go 的由上面的待取消记录拦。
            // 结果回调仍会到（带取消错误），UI 按 requestId 丢弃。
            networkQualityCancelId.set(requestId)
            Libcore.cancelNetworkQualityTest()
        }

        override fun stunNATTest(server: String): String {
            val box = data?.proxy?.box ?: error("core not started")
            try {
                return Libcore.stunNATTest(box, "", server)
            } catch (e: Exception) {
                error(Protocols.genFriendlyMsg(e.readableMessage))
            }
        }

        // 241：本进程（:bg）CPU 累计毫秒与进程已运行毫秒。
        // getStartElapsedRealtime 是 API 24，老系统时长报 -1。
        override fun backendStats(): LongArray {
            val uptimeMs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                (SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime())
                    .coerceAtLeast(0L)
            } else {
                -1L
            }
            return longArrayOf(Process.getElapsedCpuTime(), uptimeMs, Process.myPid().toLong())
        }

        fun stateChanged(s: State, msg: String?) = launch {
            val profileName = profileName
            broadcast { it.stateChanged(s.ordinal, profileName, msg) }
        }

        // Auto speed test progress (step ②, 2026-11-25): oneway callback, a
        // failed push must never break the test round (broadcast swallows).
        fun broadcastTestProgress(profileId: Long, state: Int) = launch {
            broadcast { it.cbTestProgress(profileId, state) }
        }

        override fun close() {
            if (currentBinder == this) currentBinder = null
            callbacks.kill()
            cancel()
            // M15：服务销毁（VpnService/ProxyService onDestroy 都
            // 走这里）后小部件不能停在旧状态。先清 data 再请求
            // 刷新：provider bind 时要么连上新实例（Stopped）、
            // 要么报 UNKNOWN，不会读到已拆 binder 的旧状态；
            // requestRefresh 的去抖尾发也给销毁留了落定时间。
            val closingData = data
            data = null
            closingData?.requestWidgetRefresh()
        }
    }

    interface Interface {
        val data: Data
        val tag: String
        fun createNotification(profileName: String): ServiceNotification

        fun onBind(intent: Intent): IBinder? =
            if (intent.action == Action.SERVICE) data.binder else null

        // suspend：reload 体由 data.reloadMutex 串行化；两个调用点都在
        // Data.receiver 里，用 runOnMainDispatcher 包起来（与同一 receiver 里
        // RESET_UPSTREAM_CONNECTIONS 的写法一致）。除这两个调用点外没有其他
        // 直接调用者，外部触发都走 Action.RELOAD 广播，默认行为不变。
        // force=true 跳过 selector 快捷路径、做全量重建（唤醒
        // 路径与订阅接续重载用：运行中出站参数已过期时只重选
        // 不重建，选过去仍是旧参数）。
        suspend fun reload(
            force: Boolean = false,
            fromNetworkSwitch: Boolean = false,
        ) {
            data.reloadMutex.withLock {
                if (DataStore.selectedProxy == 0L) {
                    stopRunner(false, (this as Context).getString(R.string.profile_empty))
                    return@withLock
                }
                if (!force && canReloadSelector()) {
                    val proxy = data.proxy ?: return@withLock
                    val ent = RiftDatabase.proxyDao.getById(DataStore.selectedProxy)
                    val tag = proxy.config.profileTagMap[ent?.id] ?: ""
                    if (tag.isNotBlank() && ent != null) {
                        // 235：核心拒绝切换以前静默——SelectOutbound
                        // 拒绝时返回 false 不抛错（libcore/box.go），
                        // 返回值被丢弃后界面显示新节点、核心跑旧节点。
                        // 接住返回值：拒绝/异常都掉到全量重建，让切换
                        // 真正发生；重建再被核心拒绝走启动失败明示。
                        val switched = try {
                            // select from GUI
                            // or select from webui
                            // => selector_OnProxySelected
                            proxy.box.selectOutbound(tag)
                        } catch (e: Exception) {
                            Logs.w(e)
                            false
                        }
                        if (switched) {
                            // 快捷切换成功也落定 currentProfile：
                            // 只靠核心回调回写时，回调丢失/无界面
                            // 进程时它会停在旧节点（甚至已删 id）。
                            DataStore.currentProfile = ent.id
                            return@withLock
                        }
                        Logs.w("selector switch rejected by core, full reload")
                    }
                    // 2026-11-22 -58: tag 查不到就不能静默返回——否则核心还跑
                    // 旧节点、界面却显示新节点名，出口永远顶着旧 IP；掉到
                    // 下面走全量重建，让切换真正发生。
                }
                val s = data.state
                when {
                    s == State.Stopped -> startRunner()
                    s.canStop -> {
                        // 312 审核：全量重建真正执行才打点——
                        // 此前触发即 markReloaded，reload 被取消/
                        // 无节点停机/状态已变时没建却起 15 秒
                        // 幻影冷却，真切网被推迟假死。手动/唤醒
                        // 重建也记时刻，切网待触发任务据此跳过
                        // 重复建（已在最新网络上建过）。
                        val now = SystemClock.elapsedRealtime()
                        data.lastFullReloadAtMs = now
                        if (fromNetworkSwitch) {
                            data.networkSwitchTracker.markReloaded(now)
                        }
                        stopRunner(true)
                    }
                    else -> Logs.w("Illegal state $s when invoking use")
                }
            }
        }

        fun canReloadSelector(): Boolean {
            if ((data.proxy?.config?.selectorGroupId ?: -1L) < 0) return false
            val ent = RiftDatabase.proxyDao.getById(DataStore.selectedProxy) ?: return false
            val tmpBox = ProxyInstance(ent)
            try {
                tmpBox.buildConfigTmp()
            } catch (e: Exception) {
                // N6：旧/坏配置（如残留 WireGuard 节点）在建配置时抛
                // 错，只说明 selector 快捷路径不能用；记日志后返回
                // false，走全量重建，不让异常一路抛到 GlobalScope 里
                // 变成未捕获崩溃。
                Logs.w(e)
                return false
            }
            // 191 C⑭：分组出站模式变了也不能走快捷路径——只切节点
            // 不重建出站，failover/balancer 静默不生效。
            if (tmpBox.lastSelectorGroupId == data.proxy?.lastSelectorGroupId &&
                tmpBox.lastGroupOutboundModes == data.proxy?.lastGroupOutboundModes
            ) {
                return true
            }
            return false
        }

        suspend fun startProcesses() {
            data.proxy?.launch()
                ?: throw IllegalStateException("proxy is null when starting processes")
        }

        fun startRunner() {
            this as Context
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(Intent(this, javaClass))
            else startService(Intent(this, javaClass))
        }

        fun killProcesses() {
            // M-1：runOnDefaultDispatcher 的块是 CoroutineScope 接收者，块内 this
            // 是新建的协程 Scope，不是 service；先把 service 存到局部变量再传，
            // 否则 stop 的 key 对不上注册时的 key，监听器永远注销不掉。
            val self = this
            // M-2：每步清理各自 try/catch，任一步抛错都不能跳过后面的清理。
            try {
                data.proxy?.close()
            } catch (e: Exception) {
                Logs.w(e)
            }
            wakeLock?.apply {
                try {
                    release()
                } catch (e: Exception) {
                    Logs.w(e)
                }
                wakeLock = null
            }
            val generation = data.networkListenerGeneration
            runOnDefaultDispatcher {
                // 带代次注销：这条 stop 在线程池异步发，重启
                // 路径主线程可能先注册新监听，乱序到达时旧
                // stop 不能把新监听注销掉（312 审核）。
                DefaultNetworkListener.stop(self, generation)
            }
        }

        fun stopRunner(restart: Boolean = false, msg: String? = null) {
            // 235：失败原因先落盘再判 Stopping——撞上正在停止时
            // 直接 return 会把这次失败原因吞掉，主屏只剩未连接。
            if (!msg.isNullOrBlank()) {
                DataStore.lastServiceError = ServiceErrorText.forDisplay(msg)
            }
            // 2026-11-07：先查状态再置空。原来先把 DataStore.baseService /
            // vpnService 置 null 再查是否已在停止，一次无操作停止会清掉引用，
            // 之后启动因“无 VpnService”失败。
            if (data.state == State.Stopping) {
                // 312 审核：Stopping 窗口内的真停止（小部件/
                // 快捷方式 CLOSE、系统 revoke）此前直接 return
                // 被吞，异步重启照常把已断开的服务拉回来。
                // 记下意图，重启落定时改为真停；切网待触发
                // 任务一并取消、基线重置。
                if (!restart) {
                    data.networkSwitchJob?.cancel()
                    data.networkSwitchJob = null
                    data.networkSwitchTracker.reset()
                    data.networkBaselineResetPending = true
                    if (data.restartPending) data.stopAfterRestart = true
                }
                return
            }
            // 307：待触发的切网重建随真停止一并取消（用户手动
            // 断开后不能被它拉起来）。restart 路径不取消：切网
            // 重建正是经 reload→stopRunner(true) 执行的，取消会
            // 把正在跑的它自己掐掉；其它 reload 后它触发时
            // 靠 lastFullReloadAtMs 跳过重复建（312 审核）。
            data.restartPending = restart
            data.stopAfterRestart = false
            if (!restart) {
                data.networkSwitchJob?.cancel()
                data.networkSwitchJob = null
                // 真停止重置切网基线：实例被绑定不销毁时旧
                // 基线跨停启存活，换网新启动会被多建一次。
                // 窗口期事件可能重新种下基线，下次 preInit
                // 注册前再重置一次兜底（312 复核）。
                data.networkSwitchTracker.reset()
                data.networkBaselineResetPending = true
            }
            DataStore.baseService = null
            DataStore.vpnService = null

            data.notification?.destroy()
            data.notification = null
            this as Service

            data.changeState(State.Stopping)

            runOnMainDispatcher {
                data.connectingJob?.cancelAndJoin() // ensure stop connecting first
                // we use a coroutineScope here to allow clean-up in parallel
                coroutineScope {
                    // M-2：每步清理各自 try/catch，任一步抛错都不能跳过后面的
                    // 清理，否则服务卡在 Stopping，再也启动不了。
                    try {
                        killProcesses()
                    } catch (e: Exception) {
                        Logs.w(e)
                    }
                    val data = data
                    try {
                        if (data.closeReceiverRegistered) {
                            unregisterReceiver(data.receiver)
                            data.closeReceiverRegistered = false
                        }
                    } catch (e: Exception) {
                        Logs.w(e)
                    }
                    data.proxy = null
                }

                // change the state
                try {
                    data.changeState(State.Stopped, msg)
                } finally {
                    // stop the service if nothing has bound to it
                    val shouldRestart = restart && !data.stopAfterRestart
                    data.restartPending = false
                    data.stopAfterRestart = false
                    if (shouldRestart) startRunner() else {
                        stopSelf()
                    }
                }
            }
        }

        fun persistStats() {
            // TODO NEW save app stats?
        }

        // networks
        var upstreamInterfaceName: String?

        suspend fun preInit() {
            if (data.networkBaselineResetPending) {
                data.networkSwitchTracker.reset()
                data.networkBaselineResetPending = false
            }
            val generation = ++data.networkListenerGeneration
            DefaultNetworkListener.start(this, generation) { network ->
                if (network == null) {
                    // 默认网络丢失：先记状态，等新网络回来再判定，
                    // 不在无网时重建（建了也拨不出去）。
                    data.networkSwitchTracker.onLost()
                    return@start
                }
                val link = RiftApp.connectivity.getLinkProperties(network)
                RiftApp.underlyingNetwork = network
                DataStore.vpnService?.updateUnderlyingNetwork()
                // link 属性偶尔 momentarily 为空：底层网络照更新，
                // 但不喂判定——接口名 null→有值会被误判成切网，
                // 等紧随的能力变化回调带齐属性再判。
                val interfaceName = link?.interfaceName ?: return@start
                // 停止/已停期间的窗口事件不喂判定，防基线在
                // reset 后被旧网络重新种下（312 复核）。
                if (data.state == State.Stopping ||
                    data.state == State.Stopped
                ) return@start
                val oldName = upstreamInterfaceName
                upstreamInterfaceName = interfaceName
                // 307 切网无感：旧逻辑只在接口名变化时 resetAllConnections，
                // 只关连接救不回绑死旧接口的 Hy2/UDP 会话，WiFi↔移动
                // 切换后须手动重启。改为判定默认网络真变化（句柄/接口名/
                // 丢失后回来，见 NetworkSwitchTracker）后防抖全量重建，
                // 与切节点/唤醒重建同一条 reload(force=true) 路，使用者
                // 无感。开关仍是「网络切换时重置连接」，关掉则什么都不做。
                val handle = if (Build.VERSION.SDK_INT >= 23) {
                    network.networkHandle
                } else {
                    network.hashCode().toLong()
                }
                val eventAtMs = SystemClock.elapsedRealtime()
                val delayMs = data.networkSwitchTracker.onNetwork(
                    handle, interfaceName, eventAtMs
                ) ?: return@start
                Logs.d("Network changed: $oldName -> $upstreamInterfaceName")
                if (!DataStore.networkChangeResetConnections) return@start
                // 防抖：取消上一笔待重建，只建最后一次落定的网络。
                data.networkSwitchJob?.cancel()
                data.networkSwitchJob = runOnMainDispatcher {
                    delay(delayMs)
                    // 触发时再核状态：等待期间用户已手动断开/正在停止
                    // 就不重建，绝不把服务自己拉起来。canStop 只在
                    // Connecting/Connected 为真。
                    if (!data.state.canStop) return@runOnMainDispatcher
                    if (!DataStore.networkChangeResetConnections) {
                        return@runOnMainDispatcher
                    }
                    // 等待期间已有全量重建（手动切节点/唤醒）
                    // 落在新网络上，不再重复建一次断流。
                    if (data.lastFullReloadAtMs > eventAtMs) {
                        return@runOnMainDispatcher
                    }
                    Logs.d("Network switch: auto reload")
                    reload(force = true, fromNetworkSwitch = true)
                }
            }
        }

        var wakeLock: PowerManager.WakeLock?
        fun acquireWakeLock()

        suspend fun lateInit() {
            wakeLock?.apply {
                release()
                wakeLock = null
            }

            if (DataStore.acquireWakeLock) {
                acquireWakeLock()
                data.notification?.postNotificationWakeLockStatus(true)
            } else {
                data.notification?.postNotificationWakeLockStatus(false)
            }
        }

        fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
            DataStore.baseService = this

            val data = data
            if (data.state != State.Stopped) return Service.START_NOT_STICKY
            val profile = RiftDatabase.proxyDao.getById(DataStore.selectedProxy)
            this as Context
            if (profile == null) { // gracefully shutdown: https://stackoverflow.com/q/47337857/2245107
                data.notification = createNotification("")
                stopRunner(false, getString(R.string.profile_empty))
                return Service.START_NOT_STICKY
            }

            val proxy = ProxyInstance(profile, this)
            data.proxy = proxy
            BootReceiver.enabled = DataStore.persistAcrossReboot
            if (!data.closeReceiverRegistered) {
                val filter = IntentFilter().apply {
                    addAction(Action.RELOAD)
                    addAction(Intent.ACTION_SHUTDOWN)
                    addAction(Action.CLOSE)
                    // addAction(Action.SWITCH_WAKE_LOCK)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
                    }
                    addAction(Action.RESET_UPSTREAM_CONNECTIONS)
                    addAction(Action.CYCLE_ROUTE_MODE)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    registerReceiver(
                        data.receiver,
                        filter,
                        "$packageName.SERVICE",
                        null,
                        Context.RECEIVER_EXPORTED
                    )
                } else {
                    registerReceiver(
                        data.receiver,
                        filter,
                        "$packageName.SERVICE",
                        null
                    )
                }
                data.closeReceiverRegistered = true
            }

            data.changeState(State.Connecting)
            data.connectingJob = runOnMainDispatcher {
                try {
                    data.notification = createNotification(ServiceNotification.genTitle(profile))

                    preInit()
                    proxy.init()
                    DataStore.currentProfile = profile.id

                    startProcesses()
                    data.changeState(State.Connected)

                    lateInit()

                    // 规则自动更新（2026-12-07）：连上后若距上次检查超 24h，
                    // 后台跑一次；只发协程、不阻塞连接。
                    runOnDefaultDispatcher {
                        RuleAutoUpdater.checkOnConnected()
                    }
                    // 连后 DNS 自检（184）：独立协程，不与规则更新串行
                    // 等待；通过沉默，明确异常才通知（见 DnsSelfCheck）。
                    runOnDefaultDispatcher {
                        DnsSelfCheck.checkOnConnected()
                    }
                } catch (_: CancellationException) { // if the job was cancelled, it is canceller's responsibility to call stopRunner
                } catch (_: UnknownHostException) {
                    stopRunner(false, getString(R.string.invalid_server))
                } catch (exc: Throwable) {
                    if (exc.javaClass.name.endsWith("proxyerror")) {
                        // error from golang
                        Logs.w(exc.readableMessage)
                    } else {
                        Logs.w(exc)
                    }
                    val rawMsg = exc.readableMessage
                    // 端口死局：随机端口持久化后、起服务时被别的进程抢占，服务起不来，
                    // 而 mixedPort 已不是默认值、ensureInitialized 不再重选，下次启动
                    // 还是同一个坏端口。检测到 bind 冲突就把端口打回默认，下次启动
                    // 重新随机，破掉这个死局。但只对随机分配的端口自动重置：
                    // 用户手动改的端口绝不静默改掉（改了用户下次进设置才发现端口
                    // 变了）；且先确认冲突的确实是 mixed 端口——Clash API 的固定
                    // 9090 冲突时也报这句，重置 mixed 端口治不了它，还白改一个端口。
                    if (rawMsg.contains("address already in use", ignoreCase = true)) {
                        if (DataStore.mixedPortAuto && !SecurityHardening.isPortFree(DataStore.mixedPort)) {
                            Logs.i("mixed port ${DataStore.mixedPort} in use, reset to default ${DataStore.defaultMixedPort}")
                            DataStore.resetMixedPort()
                        } else {
                            Logs.i("bind conflict, mixed port ${DataStore.mixedPort} kept (auto=${DataStore.mixedPortAuto})")
                        }
                    }
                    val friendlyMsg = Protocols.genFriendlyMsg(rawMsg)
                    // 235：友好句 + 核心原文（脱敏截断）都留，主屏
                    // 状态卡常驻明示核心为什么拒绝，见 ServiceErrorText。
                    stopRunner(
                        false,
                        ServiceErrorText.format(
                            getString(R.string.service_failed).trimEnd() + " ",
                            friendlyMsg, rawMsg
                        )
                    )
                } finally {
                    // N2：只在仍是本次 job 时才置空——onStartCommand 重入
                    // （双击启动/系统重发）时，旧 job 的 finally 不能把
                    // 新 job 的引用清掉，否则 stopRunner 再也取消不掉
                    // 正在启动的协程，F4 的旧病以窄窗口复发。
                    // 注意：不能用局部变量存本次 job 再比较——Kotlin 里
                    // 局部 val 不能在自己的初始化 lambda 里引用自己
                    // （#73 的 job 撞 CoroutineContext.job、#74 的
                    // startJob 未解析，都是这个原因）；直接取当前协程
                    // 的 Job 比较即可。
                    if (data.connectingJob === coroutineContext[Job]) data.connectingJob = null
                }
            }
            return Service.START_NOT_STICKY
        }
    }

}