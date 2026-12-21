package light.rift.bg

import android.annotation.SuppressLint
import android.app.Service
import android.content.Intent
import android.os.PowerManager
import light.rift.RiftApp

class ProxyService : Service(), BaseService.Interface {
    override val data = BaseService.Data(this)
    override val tag: String get() = "RiftAppProxyService"
    override fun createNotification(profileName: String): ServiceNotification =
        ServiceNotification(this, profileName, "service-proxy", true)

    override var wakeLock: PowerManager.WakeLock? = null
    override var upstreamInterfaceName: String? = null

    @SuppressLint("WakelockTimeout")
    override fun acquireWakeLock() {
        wakeLock = RiftApp.power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "rift:proxy")
            .apply { acquire() }
    }

    override fun onBind(intent: Intent) = super.onBind(intent)
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int =
        super<BaseService.Interface>.onStartCommand(intent, flags, startId)

    // M15：与 VpnService.onDestroy 对齐。旧版 ProxyService 没有
    // onDestroy，binder 不 close：currentBinder 残留指向已拆
    // 服务、小部件也不刷新，停在销毁前的状态。Binder.close()
    // 内部清 currentBinder/callbacks 并请求小部件重画。
    override fun onDestroy() {
        super.onDestroy()
        data.binder.close()
    }
}
