package light.rift.utils

import android.annotation.TargetApi
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import light.rift.RiftApp
import light.rift.ktx.Logs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.channels.actor
import kotlinx.coroutines.runBlocking
import java.net.UnknownHostException

object DefaultNetworkListener {
    private sealed class NetworkMessage {
        class Start(val key: Any, val listener: (Network?) -> Unit) : NetworkMessage()
        class Get : NetworkMessage() {
            val response = CompletableDeferred<Network>()
        }

        class Stop(val key: Any) : NetworkMessage()

        class Put(val network: Network) : NetworkMessage()
        class Update(val network: Network) : NetworkMessage()
        class Lost(val network: Network) : NetworkMessage()
    }

    private val networkActor = GlobalScope.actor<NetworkMessage>(Dispatchers.Unconfined) {
        val listeners = mutableMapOf<Any, (Network?) -> Unit>()
        var network: Network? = null
        val pendingRequests = arrayListOf<NetworkMessage.Get>()

        // M-3：listener 回调无 try/catch，任一抛错会沿 channel 上抛杀死整个
        // actor，此后所有 send 抛 ClosedSendChannelException 且无重建路径。
        // 每个回调各自 try/catch，记日志后继续下一个。
        fun notifyListener(listener: (Network?) -> Unit, net: Network?) {
            try {
                listener(net)
            } catch (e: Exception) {
                Logs.w(e)
            }
        }

        fun notifyAllListeners(net: Network?) {
            listeners.values.forEach { notifyListener(it, net) }
        }

        fun onStart(message: NetworkMessage.Start) {
            if (listeners.isEmpty()) register()
            listeners[message.key] = message.listener
            if (network != null) notifyListener(message.listener, network)
        }

        fun onGet(message: NetworkMessage.Get) {
            // 无监听器时不 check 抛错：check 会沿 channel 上抛杀死整个
            // actor，此后所有 send 抛 ClosedSendChannelException 且无重建
            // 路径。改走业务异常完成该次请求，只影响本次 get() 调用方。
            if (listeners.isEmpty()) {
                message.response.completeExceptionally(
                    UnknownHostException("Getting network without any listeners is not supported")
                )
                return
            }
            val currentNetwork = network
            if (currentNetwork == null) pendingRequests += message
            else message.response.complete(currentNetwork)
        }

        fun onStop(message: NetworkMessage.Stop) {
            if (listeners.isNotEmpty() && // was not empty
                listeners.remove(message.key) != null && listeners.isEmpty()
            ) {
                network = null
                unregister()
            }
        }

        fun onPut(message: NetworkMessage.Put) {
            network = message.network
            pendingRequests.forEach { it.response.complete(message.network) }
            pendingRequests.clear()
            notifyAllListeners(network)
        }

        fun onUpdate(message: NetworkMessage.Update) {
            if (network == message.network) notifyAllListeners(network)
        }

        fun onLost(message: NetworkMessage.Lost) {
            if (network == message.network) {
                network = null
                notifyAllListeners(null)
            }
        }

        for (message in channel) when (message) {
            is NetworkMessage.Start -> onStart(message)
            is NetworkMessage.Get -> onGet(message)
            is NetworkMessage.Stop -> onStop(message)
            is NetworkMessage.Put -> onPut(message)
            is NetworkMessage.Update -> onUpdate(message)
            is NetworkMessage.Lost -> onLost(message)
        }
    }

    suspend fun start(key: Any, listener: (Network?) -> Unit) =
        networkActor.send(NetworkMessage.Start(key, listener))

    suspend fun get() = if (fallback) @TargetApi(23) {
        RiftApp.connectivity.activeNetwork
            ?: throw UnknownHostException() // failed to listen, return current if available
    } else NetworkMessage.Get().run {
        networkActor.send(this)
        response.await()
    }

    suspend fun stop(key: Any) = networkActor.send(NetworkMessage.Stop(key))

    // NB: this runs in ConnectivityThread, and this behavior cannot be changed until API 26
    private object Callback : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) =
            runBlocking { networkActor.send(NetworkMessage.Put(network)) }

        override fun onCapabilitiesChanged(
            network: Network, networkCapabilities: NetworkCapabilities
        ) { // it's a good idea to refresh capabilities
            runBlocking { networkActor.send(NetworkMessage.Update(network)) }
        }

        override fun onLost(network: Network) =
            runBlocking { networkActor.send(NetworkMessage.Lost(network)) }
    }

    private var fallback = false
    private val request = NetworkRequest.Builder().apply {
        addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
        if (Build.VERSION.SDK_INT == 23) {  // workarounds for OEM bugs
            removeCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            removeCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
        }
    }.build()
    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * Unfortunately registerDefaultNetworkCallback is going to return VPN interface since Android P DP1:
     * https://android.googlesource.com/platform/frameworks/base/+/dda156ab0c5d66ad82bdcf76cda07cbc0a9c8a2e
     *
     * This makes doing a requestNetwork with REQUEST necessary so that we don't get ALL possible networks that
     * satisfies default network capabilities but only THE default network. Unfortunately, we need to have
     * android.permission.CHANGE_NETWORK_STATE to be able to call requestNetwork.
     *
     * Source: https://android.googlesource.com/platform/frameworks/base/+/2df4c7d/services/core/java/com/android/server/ConnectivityService.java#887
     */
    private fun register() {
        try {
            fallback = false
            when (Build.VERSION.SDK_INT) {
                in 31..Int.MAX_VALUE -> @TargetApi(31) {
                    RiftApp.connectivity.registerBestMatchingNetworkCallback(
                        request, Callback, mainHandler
                    )
                }
                in 28 until 31 -> @TargetApi(28) {  // we want REQUEST here instead of LISTEN
                    RiftApp.connectivity.requestNetwork(request, Callback, mainHandler)
                }
                in 26 until 28 -> @TargetApi(26) {
                    RiftApp.connectivity.registerDefaultNetworkCallback(Callback, mainHandler)
                }
                in 24 until 26 -> @TargetApi(24) {
                    RiftApp.connectivity.registerDefaultNetworkCallback(Callback)
                }
                else -> {
                    RiftApp.connectivity.requestNetwork(request, Callback)
                    // known bug on API 23: https://stackoverflow.com/a/33509180/2245107
                }
            }
        } catch (e: Exception) {
            Logs.w(e)
            fallback = true
        }
    }

    private fun unregister() {
        // register() 曾抛错走 fallback 时回调根本没注册上，unregister 会抛
        // IllegalArgumentException 进 actor 杀死它；包住只记日志。
        try {
            RiftApp.connectivity.unregisterNetworkCallback(Callback)
        } catch (e: Exception) {
            Logs.w(e)
        }
    }
}
