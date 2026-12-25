package light.rift.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Build.VERSION_CODES
import android.system.OsConstants
import androidx.annotation.RequiresApi
import light.rift.RiftApp
import light.rift.bg.ServiceNotification
import light.rift.database.DataStore
import light.rift.database.RiftDatabase
import light.rift.ktx.Logs
import light.rift.ktx.app
import light.rift.ktx.runOnDefaultDispatcher
import light.rift.utils.DefaultNetworkListener
import light.rift.utils.PackageCache
import light.rift.widget.RiftWidgetProvider
import kotlinx.coroutines.runBlocking
import libcore.BoxPlatformInterface
import libcore.InterfaceUpdateListener
import libcore.Libcore
import libcore.RiftInterface
import libcore.NetworkInterface as LibcoreNetworkInterface
import libcore.NetworkInterfaceIterator
import libcore.StringIterator
import java.net.Inet6Address
import java.net.InetSocketAddress
import java.net.InterfaceAddress
import java.net.NetworkInterface
import java.net.SocketException

class NativeInterface : BoxPlatformInterface, RiftInterface {

    //  libbox interface

    override fun autoDetectInterfaceControl(fd: Int) {
        DataStore.vpnService?.protect(fd)
    }

    override fun openTun(singTunOptionsJson: String, tunPlatformOptionsJson: String): Long {
        if (DataStore.vpnService == null) {
            throw Exception("no VpnService")
        }
        return DataStore.vpnService!!.startVpn(singTunOptionsJson, tunPlatformOptionsJson).toLong()
    }

    override fun useProcFS(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    override fun findConnectionOwner(
        ipProto: Int, srcIp: String, srcPort: Int, destIp: String, destPort: Int
    ): Int {
        return RiftApp.connectivity.getConnectionOwnerUid(
            ipProto, InetSocketAddress(srcIp, srcPort), InetSocketAddress(destIp, destPort)
        )
    }

    override fun packageNameByUid(uid: Int): String {
        PackageCache.awaitLoadSync()

        if (uid <= 1000L) {
            return "android"
        }

        val packageNames = PackageCache.uidMap[uid]
        if (!packageNames.isNullOrEmpty()) for (packageName in packageNames) {
            return packageName
        }

        error("unknown uid $uid")
    }

    override fun uidByPackageName(packageName: String): Int {
        PackageCache.awaitLoadSync()
        return PackageCache[packageName] ?: 0
    }

    // 官方 1.15 内核强制平台提供默认接口监视器与接口枚举（见 libcore/interface_monitor.go、
    // platform_java.go 新增的三个方法）。这里复用现成的 DefaultNetworkListener，
    // 不搬 OwnBox 的 ActiveOutboundTracker/缓存那套。
    // 种子与 tracker 回调的同步闸：两者都调
    // listener.updateDefaultInterface，顺序决定内核看到的
    // 最终默认接口。tracker 回调是权威源，种子只是抢在
    // onAvailable 之前的临时注入，绝不能在 tracker 已报过
    // 之后再覆盖（旧写法 notified 是裸 var，actor 线程写、
    // 调用线程读，无可见性保证，读到旧 false 就会拿种子
    // 覆盖 tracker 的新网络，之后无新回调纠正、内核卡在
    // 错接口）。闸内串行化「置位+上报」与「查位+种子上报」：
    // 种子先行时 tracker 回调随后上报权威值覆盖；tracker
    // 先行时种子查到位直接跳过。种子无法经 tracker actor
    // 注入（DefaultNetworkListener 未暴露 put），故用同步闸。
    private class SeedGate {
        var trackerNotified = false
    }

    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener?) {
        if (listener == null) return
        // 必须同步注册：内核拨号时 DefaultInterface()==nil 会报 no available network interface，
        // 所以 start 要等首次回调（Go 侧 updateDefaultInterface）完成才返回。
        val gate = SeedGate()
        runBlocking {
            DefaultNetworkListener.start(listener) { network ->
                synchronized(gate) {
                    gate.trackerNotified = true
                    reportDefaultInterface(listener, network)
                }
            }
        }
        // 329 启动竞态：本进程第一个监听者注册时 tracker 还不知道
        // 当前网络，onAvailable 回调经 mainHandler 异步到达，
        // start 先返回、内核随即拨号撞 missing default interface
        // （MASQUE endpoint 首拨直接失败）。注册后还没收到回调
        // 就同步把系统当前默认网络注入一次；稍后 onAvailable
        // 报同一接口时 Go 侧按 name+index 去重，不重复 Reset。
        seedCurrentDefaultInterface(listener, gate)
    }

    /** 同步注入当前默认（非 VPN）网络，见 startDefaultInterfaceMonitor。 */
    private fun seedCurrentDefaultInterface(
        listener: InterfaceUpdateListener,
        gate: SeedGate,
    ) {
        // 种子只是抢跑的临时注入（审核 C2）：读系统网络/上报任一步
        // 抛错（网络切换竞态下 SecurityException 等）只记日志吞掉，
        // 降级等 tracker 的 onAvailable 权威回调，不让异常沿
        // startDefaultInterfaceMonitor 上抛打断内核启动。闸逻辑不变。
        runCatching {
            synchronized(gate) {
                // tracker 已报过（含报无网络）：种子不覆盖。
                if (!gate.trackerNotified) {
                    seedCurrentDefaultInterfaceLocked(listener)
                }
            }
        }.onFailure { Logs.w(it) }
    }

    private fun seedCurrentDefaultInterfaceLocked(
        listener: InterfaceUpdateListener
    ) {
        val connectivity = RiftApp.connectivity
        // 候选口径与 tracker 的 NetworkRequest 对齐：只要求
        // INTERNET + NOT_RESTRICTED，不排除 captive portal
        // 网——tracker 的 request 没要求非门户网，只有门户
        // 网时它照样把门户网报为默认网；种子若排除，内核在
        // tracker 回调到达前无默认接口、首拨直接失败。门户
        // 网只在排序上垫底：有非门户候选时不选它。
        @Suppress("DEPRECATION") val candidates = connectivity.allNetworks.filter { network ->
            val capabilities = connectivity.getNetworkCapabilities(network)
            capabilities != null &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED) &&
                !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }
        fun isCaptivePortal(network: Network): Boolean =
            connectivity.getNetworkCapabilities(network)
                ?.hasCapability(
                    NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL
                ) == true
        val hasNonCaptive = candidates.any { !isCaptivePortal(it) }
        // 系统默认优先（VPN 未起时 activeNetwork 就是底层网；
        // 已起时它是 VPN 网、不在候选里），但系统默认是门户
        // 网而另有非门户候选时不抢先注入门户网；否则按
        // 非门户、已验证、非计量挑最像默认网的一个。
        val best = connectivity.activeNetwork?.takeIf { network ->
            network in candidates &&
                !(hasNonCaptive && isCaptivePortal(network))
        } ?: candidates.maxByOrNull { network ->
            val capabilities = connectivity.getNetworkCapabilities(network)
            var score = 0
            if (capabilities?.hasCapability(
                    NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL
                ) != true
            ) score += 4
            if (capabilities?.hasCapability(
                    NetworkCapabilities.NET_CAPABILITY_VALIDATED
                ) == true
            ) score += 2
            if (capabilities?.hasCapability(
                    NetworkCapabilities.NET_CAPABILITY_NOT_METERED
                ) == true
            ) score += 1
            score
        }
        if (best != null) reportDefaultInterface(listener, best)
    }

    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener?) {
        if (listener == null) return
        runBlocking {
            DefaultNetworkListener.stop(listener)
        }
    }

    private fun reportDefaultInterface(listener: InterfaceUpdateListener, network: Network?) {
        if (network == null) {
            listener.updateDefaultInterface("", -1)
            return
        }
        val name = RiftApp.connectivity.getLinkProperties(network)?.interfaceName ?: run {
            listener.updateDefaultInterface("", -1)
            return
        }
        // M-3：getByName 声明抛 SocketException；接口刚消失的网络切换竞态下
        // 正是最可能抛的点。抛错不能沿监听器回调上抛杀死 DefaultNetworkListener
        // 的 actor，失败时按无默认接口处理。
        val index = try {
            NetworkInterface.getByName(name)?.index ?: -1
        } catch (e: SocketException) {
            Logs.w(e)
            listener.updateDefaultInterface("", -1)
            return
        }
        listener.updateDefaultInterface(name, index)
    }

    override fun getInterfaces(): NetworkInterfaceIterator {
        @Suppress("DEPRECATION") val networks = RiftApp.connectivity.allNetworks
        val networkInterfaces = NetworkInterface.getNetworkInterfaces().toList()
        val interfaces = mutableListOf<LibcoreNetworkInterface>()
        for (network in networks) {
            val linkProperties = RiftApp.connectivity.getLinkProperties(network) ?: continue
            val networkCapabilities = RiftApp.connectivity.getNetworkCapabilities(network) ?: continue
            val boxInterface = LibcoreNetworkInterface()
            boxInterface.name = linkProperties.interfaceName
            val networkInterface = networkInterfaces.find { it.name == boxInterface.name } ?: continue
            boxInterface.dnsServer = linkProperties.dnsServers.mapNotNull { it.hostAddress }
                .let { it.toStringIterator(it.size) }
            boxInterface.type = when {
                networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Libcore.InterfaceTypeWIFI
                networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Libcore.InterfaceTypeCellular
                networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Libcore.InterfaceTypeEthernet
                else -> Libcore.InterfaceTypeOther
            }
            boxInterface.index = networkInterface.index
            runCatching { boxInterface.mtu = networkInterface.mtu }
                .onFailure { Logs.w("failed to get mtu for interface ${boxInterface.name}: $it") }
            boxInterface.addresses = networkInterface.interfaceAddresses.map { it.toPrefix() }
                .let { it.toStringIterator(it.size) }
            var dumpFlags = 0
            if (networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                dumpFlags = OsConstants.IFF_UP or OsConstants.IFF_RUNNING
            }
            if (networkInterface.isLoopback) dumpFlags = dumpFlags or OsConstants.IFF_LOOPBACK
            if (networkInterface.isPointToPoint) dumpFlags = dumpFlags or OsConstants.IFF_POINTOPOINT
            if (networkInterface.supportsMulticast()) dumpFlags = dumpFlags or OsConstants.IFF_MULTICAST
            boxInterface.flags = dumpFlags
            boxInterface.metered =
                !networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            interfaces.add(boxInterface)
        }
        return InterfaceArray(interfaces.iterator(), interfaces.size)
    }

    private class InterfaceArray(
        private val iterator: Iterator<LibcoreNetworkInterface>,
        private val size: Int,
    ) : NetworkInterfaceIterator {
        override fun hasNext(): Boolean = iterator.hasNext()
        override fun next(): LibcoreNetworkInterface = iterator.next()
        override fun length(): Int = size
    }

    // TODO: 'getter for connectionInfo: WifiInfo!' is deprecated
    override fun wifiState(): String {
        val wifiManager =
            app.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val connectionInfo = wifiManager.connectionInfo
        return "${connectionInfo.ssid},${connectionInfo.bssid}"
    }

    // core interface

    override fun selector_OnProxySelected(selectorTag: String, tag: String) {
        if (selectorTag != "proxy") {
            Logs.d("other selector: $selectorTag")
            return
        }
        Libcore.resetAllConnections(true)
        DataStore.baseService?.apply {
            runOnDefaultDispatcher {
                // 2026-11-07：后台线程里 data.proxy 可能在停止与切换竞态中
                // 被置 null，先取本地引用、为空直接 return，不再用 data.proxy!!。
                val proxy = data.proxy ?: return@runOnDefaultDispatcher
                val id = proxy.config.profileTagMap
                    .filterValues { it == tag }.keys.firstOrNull()
                if (id == null) {
                    // 未知 tag：以前静默 return，标题更新被丢掉也不留痕；
                    // 现在记 Logs.w 再返回。
                    Logs.w("selector_OnProxySelected: unknown tag $tag")
                    return@runOnDefaultDispatcher
                }
                val ent = RiftDatabase.proxyDao.getById(id) ?: run {
                    Logs.w("selector_OnProxySelected: no profile for id $id (tag $tag)")
                    return@runOnDefaultDispatcher
                }
                // traffic & title
                proxy.apply {
                    looper?.selectMain(id)
                    displayProfileName = ServiceNotification.genTitle(ent)
                    data.notification?.postNotificationTitle(displayProfileName)
                }
                // post binder
                data.binder.broadcast { b ->
                    b.cbSelectorUpdate(id)
                }
                // 桌面小部件：selector 切了节点、状态没变，
                // changeState 钩子不会响，这里补一次重画，
                // 节点名才跟得上（没小部件时直接返回）。
                RiftWidgetProvider.requestRefresh(app)
            }
        }
    }

}

private fun Iterable<String>.toStringIterator(size: Int): StringIterator {
    return object : StringIterator {
        private val it = iterator()
        override fun hasNext(): Boolean = it.hasNext()
        override fun next(): String = it.next()
        override fun length(): Int = size
    }
}

private fun InterfaceAddress.toPrefix(): String {
    return if (address is Inet6Address) {
        "${Inet6Address.getByAddress(address.address).hostAddress}/${networkPrefixLength}"
    } else {
        "${address.hostAddress}/${networkPrefixLength}"
    }
}
