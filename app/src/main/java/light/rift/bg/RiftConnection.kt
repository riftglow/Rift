package light.rift.bg

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.RemoteException
import light.rift.Action
import light.rift.Key
import light.rift.aidl.IRiftAppService
import light.rift.aidl.IRiftAppServiceCallback
import light.rift.aidl.SpeedDisplayData
import light.rift.aidl.TrafficData
import light.rift.database.DataStore
import light.rift.ktx.runOnMainDispatcher
import light.rift.widget.RiftWidgetProvider

class RiftConnection(
    private var connectionId: Int,
    private var listenForDeath: Boolean = false
) : ServiceConnection, IBinder.DeathRecipient {

    companion object {
        val serviceClass
            get() = when (DataStore.serviceMode) {
                Key.MODE_PROXY -> ProxyService::class
                Key.MODE_VPN -> VpnService::class
                else -> throw UnknownError()
            }.java

        const val CONNECTION_ID_SHORTCUT = 0
        const val CONNECTION_ID_TILE = 1
        const val CONNECTION_ID_MAIN_ACTIVITY_FOREGROUND = 2
        const val CONNECTION_ID_MAIN_ACTIVITY_BACKGROUND = 3
        const val CONNECTION_ID_RESTART_BG = 4
        const val CONNECTION_ID_NETWORK_QUALITY = 5
        const val CONNECTION_ID_WIDGET = 6

        var restartingApp = false
    }

    interface Callback {
        // smaller IRiftAppServiceCallback

        fun cbSpeedUpdate(stats: SpeedDisplayData) {}
        fun cbTrafficUpdate(data: TrafficData) {}
        fun cbSelectorUpdate(id: Long) {}
        // Auto speed test progress (step ②): 1 testing / 2 queued / 0 done; -1 = round finished.
        fun cbTestProgress(profileId: Long, state: Int) {}
        // 243：测速异步结果，恰有其一非空。
        fun cbNetworkQualityResult(requestId: Int, resultJson: String?, error: String?) {}
        // 244：测速实时进度（phase/capacityBps 见 AIDL）。
        fun cbNetworkQualityProgress(
            requestId: Int, phase: Int, capacityBps: Long, rpm: Int, elapsedMs: Long,
        ) {}

        fun stateChanged(state: BaseService.State, profileName: String?, msg: String?)

        fun onServiceConnected(service: IRiftAppService)

        /**
         * Different from Android framework, this method will be called even when you call `detachService`.
         */
        fun onServiceDisconnected() {}
        fun onBinderDied() {}
    }

    private var connectionActive = false
    private var callbackRegistered = false
    private var callback: Callback? = null

    /** 没接回调时直接丢弃；接了就切到主线程再调，避免跨进程回调跑在 binder 线程。 */
    private inline fun postCallback(crossinline call: Callback.() -> Unit) {
        val callback = callback ?: return
        runOnMainDispatcher {
            callback.call()
        }
    }

    private val serviceCallback = object : IRiftAppServiceCallback.Stub() {

        override fun stateChanged(state: Int, profileName: String?, msg: String?) {
            if (state < 0) return // skip private
            // ordinal 越界（:bg 是更新的版本、State 多了值）丢弃
            // 这帧，不让 values()[state] 在 binder 线程抛错。
            val s = BaseService.State.values().getOrNull(state) ?: return
            DataStore.serviceState = s
            postCallback { stateChanged(s, profileName, msg) }
        }

        override fun cbSpeedUpdate(stats: SpeedDisplayData) {
            postCallback { cbSpeedUpdate(stats) }
        }

        override fun cbTrafficUpdate(stats: TrafficData) {
            postCallback { cbTrafficUpdate(stats) }
        }

        override fun cbSelectorUpdate(id: Long) {
            postCallback { cbSelectorUpdate(id) }
        }

        override fun cbTestProgress(profileId: Long, state: Int) {
            postCallback { cbTestProgress(profileId, state) }
        }

        override fun cbNetworkQualityResult(requestId: Int, resultJson: String?, error: String?) {
            postCallback { cbNetworkQualityResult(requestId, resultJson, error) }
        }

        override fun cbNetworkQualityProgress(
            requestId: Int, phase: Int, capacityBps: Long, rpm: Int, elapsedMs: Long,
        ) {
            postCallback {
                cbNetworkQualityProgress(requestId, phase, capacityBps, rpm, elapsedMs)
            }
        }

    }

    private var binder: IBinder? = null

    var service: IRiftAppService? = null

    fun updateConnectionId(id: Int) {
        connectionId = id
        try {
            service?.registerCallback(serviceCallback, id)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    override fun onServiceConnected(name: ComponentName?, binder: IBinder) {
        this.binder = binder
        val service = IRiftAppService.Stub.asInterface(binder)!!
        this.service = service
        try {
            if (listenForDeath) binder.linkToDeath(this, 0)
            check(!callbackRegistered)
            service.registerCallback(serviceCallback, connectionId)
            callbackRegistered = true
        } catch (e: RemoteException) {
            e.printStackTrace()
        }
        callback?.onServiceConnected(service)
    }

    override fun onServiceDisconnected(name: ComponentName?) {
        unregisterCallback()
        callback?.onServiceDisconnected()
        service = null
        binder = null
    }

    override fun binderDied() {
        service = null
        callbackRegistered = false
        if (!restartingApp) {
            postCallback { onBinderDied() }
        }
        // H4：:bg 被杀没有任何 changeState 钩子能响，桌面小部件
        // 会停在“已连接”假报。死亡一到就请求重画，provider
        // bind 问真实状态（新实例 Stopped 或 UNKNOWN）。重启
        // 模式切换时也刷：新服务起来后 changeState 会再跟一帧。
        // 没放小部件时 requestRefresh 查完 ids 直接返回。
        appContext?.let { RiftWidgetProvider.requestRefresh(it) }
    }

    private fun unregisterCallback() {
        val service = service
        if (service != null && callbackRegistered) try {
            service.unregisterCallback(serviceCallback)
        } catch (_: RemoteException) {
        }
        callbackRegistered = false
    }

    // binderDied 时没有 Context 参数，connect 时留一份
    // applicationContext（进程级单例，不泄漏 Activity）。
    // disconnect 不清：死亡回调可能赶在 disconnect 之后到，
    // 小部件刷新仍要用。
    @Volatile
    private var appContext: Context? = null

    /**
     * @return bindService 的结果。false 表示系统没接受绑定
     * （服务类被禁用等），不会再有 onServiceConnected——
     * 小部件据此立即报 UNKNOWN（M16），其余调用方忽略返回值
     * 行为不变。已连接状态下重复 connect 返回 true（无事发生）。
     */
    fun connect(context: Context, callback: Callback?): Boolean {
        if (connectionActive) return true
        connectionActive = true
        check(this.callback == null)
        this.callback = callback
        appContext = context.applicationContext
        val intent = Intent(context, serviceClass).setAction(Action.SERVICE)
        return context.bindService(intent, this, Context.BIND_AUTO_CREATE)
    }

    fun disconnect(context: Context) {
        unregisterCallback()
        if (connectionActive) try {
            context.unbindService(this)
        } catch (_: IllegalArgumentException) {
        }   // ignore
        connectionActive = false
        if (listenForDeath) try {
            binder?.unlinkToDeath(this, 0)
        } catch (_: NoSuchElementException) {
        }
        binder = null
        service = null
        callback = null
    }
}
