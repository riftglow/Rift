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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.channels.actor
import kotlinx.coroutines.runBlocking

/**
 * Pure state machine behind [DefaultNetworkListener] (de-NekoBox
 * stage 3), generic over the network token so it is unit-testable
 * without Android. All methods must be called from one serial
 * context (the actor below); side effects go through the three
 * callbacks. Semantics pinned by tests:
 *
 * - first listener registers, last listener leaving unregisters and
 *   forgets the current network;
 * - a listener joining while a network is known is told immediately;
 * - update/lost only count when they name the current network;
 * - a put arriving after the last listener stopped (late callback
 *   racing unregister) is ignored, not stored for the next listener;
 * - a throwing listener is reported and skipped, never fatal;
 * - start/stop carry a generation: a stop sent asynchronously for
 *   an older registration must not remove a newer one under the
 *   same key (312 audit: killProcesses stops on a pool thread
 *   while restart re-registers on main, sends can reorder).
 */
class DefaultNetworkTracker<T>(
    private val register: () -> Unit,
    private val unregister: () -> Unit,
    private val onListenerError: (Exception) -> Unit,
) {
    private val listeners = mutableMapOf<Any, Pair<Long, (T?) -> Unit>>()
    private var current: T? = null

    private fun notifyOne(listener: (T?) -> Unit, network: T?) {
        try {
            listener(network)
        } catch (e: Exception) {
            onListenerError(e)
        }
    }

    private fun notifyAll(network: T?) =
        listeners.values.forEach { notifyOne(it.second, network) }

    // listener 最后，保尾随 lambda 调用方（同 DefaultNetworkListener.start）。
    fun start(key: Any, generation: Long = 0L, listener: (T?) -> Unit) {
        if (listeners.isEmpty()) register()
        listeners[key] = generation to listener
        current?.let { notifyOne(listener, it) }
    }

    fun stop(key: Any, generation: Long = 0L) {
        // 代次不符 = 这条 stop 是给旧注册的，新注册已顶上，
        // 不能把新监听一起注销（整场切网判定静默失效）。
        val existing = listeners[key] ?: return
        if (existing.first != generation) return
        if (listeners.remove(key) != null && listeners.isEmpty()) {
            current = null
            unregister()
        }
    }

    fun put(network: T) {
        // 无监听者时 put 只可能是注销后迟到的回调（或注册前
        // 的误报）：存下来会让下一个监听者一加入就收到已失效
        // 的旧网络，直接忽略。
        if (listeners.isEmpty()) return
        current = network
        notifyAll(network)
    }

    fun update(network: T) {
        if (current == network) notifyAll(current)
    }

    fun lost(network: T) {
        if (current == network) {
            current = null
            notifyAll(null)
        }
    }
}

/**
 * Tracks the device's default (underlying, non-VPN) network for the
 * running service. Registration strategy per API level is in
 * [register]; everything else is [DefaultNetworkTracker] driven
 * serially through an actor so callbacks from the connectivity
 * thread cannot race listener registration.
 */
object DefaultNetworkListener {

    private sealed interface Message {
        class Start(
            val key: Any,
            val listener: (Network?) -> Unit,
            val generation: Long,
        ) : Message
        class Stop(val key: Any, val generation: Long) : Message
        class Put(val network: Network) : Message
        class Update(val network: Network) : Message
        class Lost(val network: Network) : Message
    }

    private val actor = GlobalScope.actor<Message>(Dispatchers.Unconfined) {
        val tracker = DefaultNetworkTracker<Network>(
            register = { register() },
            unregister = { unregister() },
            onListenerError = { Logs.w(it) },
        )
        for (message in channel) when (message) {
            is Message.Start -> tracker.start(
                message.key, message.generation, message.listener,
            )
            is Message.Stop -> tracker.stop(message.key, message.generation)
            is Message.Put -> tracker.put(message.network)
            is Message.Update -> tracker.update(message.network)
            is Message.Lost -> tracker.lost(message.network)
        }
    }

    // listener 放最后：既有调用方用尾随 lambda，代次参数
    // 插在它前面，否则尾随 lambda 会绑到 Long 上编不过。
    suspend fun start(
        key: Any,
        generation: Long = 0L,
        listener: (Network?) -> Unit,
    ) = actor.send(Message.Start(key, listener, generation))

    suspend fun stop(key: Any, generation: Long = 0L) =
        actor.send(Message.Stop(key, generation))

    // Runs on the connectivity thread; that cannot change before API 26.
    private object Callback : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) =
            runBlocking { actor.send(Message.Put(network)) }

        override fun onCapabilitiesChanged(
            network: Network, networkCapabilities: NetworkCapabilities
        ) = runBlocking { actor.send(Message.Update(network)) }

        override fun onLost(network: Network) =
            runBlocking { actor.send(Message.Lost(network)) }
    }

    private val request = NetworkRequest.Builder().apply {
        addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
        if (Build.VERSION.SDK_INT == 23) { // OEM bug workaround
            removeCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            removeCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
        }
    }.build()

    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * registerDefaultNetworkCallback returns the VPN interface since
     * Android P, so the request-based registrations below are used
     * where available to track only the real default network.
     * Any failure is logged and listeners simply never fire.
     */
    private fun register() {
        try {
            when (Build.VERSION.SDK_INT) {
                in 31..Int.MAX_VALUE -> @TargetApi(31) {
                    RiftApp.connectivity.registerBestMatchingNetworkCallback(
                        request, Callback, mainHandler
                    )
                }
                in 28 until 31 -> @TargetApi(28) {
                    RiftApp.connectivity.requestNetwork(request, Callback, mainHandler)
                }
                in 26 until 28 -> @TargetApi(26) {
                    RiftApp.connectivity.registerDefaultNetworkCallback(Callback, mainHandler)
                }
                in 24 until 26 -> @TargetApi(24) {
                    RiftApp.connectivity.registerDefaultNetworkCallback(Callback)
                }
                else -> RiftApp.connectivity.requestNetwork(request, Callback)
            }
        } catch (e: Exception) {
            Logs.w(e)
        }
    }

    private fun unregister() {
        // If register() failed the callback was never registered
        // and this throws; log and move on either way.
        try {
            RiftApp.connectivity.unregisterNetworkCallback(Callback)
        } catch (e: Exception) {
            Logs.w(e)
        }
    }
}
