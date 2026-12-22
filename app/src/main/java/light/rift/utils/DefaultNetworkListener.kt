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
 * - [get] with no listeners fails that one request instead of
 *   throwing into the serial context;
 * - [get] while no network is known parks until the next [put];
 * - update/lost only count when they name the current network;
 * - a throwing listener is reported and skipped, never fatal.
 */
class DefaultNetworkTracker<T>(
    private val register: () -> Unit,
    private val unregister: () -> Unit,
    private val onListenerError: (Exception) -> Unit,
) {
    private val listeners = mutableMapOf<Any, (T?) -> Unit>()
    private var current: T? = null
    private val pendingGets = mutableListOf<CompletableDeferred<T>>()

    private fun notifyOne(listener: (T?) -> Unit, network: T?) {
        try {
            listener(network)
        } catch (e: Exception) {
            onListenerError(e)
        }
    }

    private fun notifyAll(network: T?) = listeners.values.forEach { notifyOne(it, network) }

    fun start(key: Any, listener: (T?) -> Unit) {
        if (listeners.isEmpty()) register()
        listeners[key] = listener
        current?.let { notifyOne(listener, it) }
    }

    fun get(response: CompletableDeferred<T>) {
        when {
            listeners.isEmpty() -> response.completeExceptionally(
                UnknownHostException("Getting network without any listeners is not supported")
            )
            current != null -> response.complete(current!!)
            else -> pendingGets += response
        }
    }

    fun stop(key: Any) {
        if (listeners.remove(key) != null && listeners.isEmpty()) {
            current = null
            unregister()
        }
    }

    fun put(network: T) {
        current = network
        pendingGets.forEach { it.complete(network) }
        pendingGets.clear()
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
        class Start(val key: Any, val listener: (Network?) -> Unit) : Message
        class Get(val response: CompletableDeferred<Network>) : Message
        class Stop(val key: Any) : Message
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
            is Message.Start -> tracker.start(message.key, message.listener)
            is Message.Get -> tracker.get(message.response)
            is Message.Stop -> tracker.stop(message.key)
            is Message.Put -> tracker.put(message.network)
            is Message.Update -> tracker.update(message.network)
            is Message.Lost -> tracker.lost(message.network)
        }
    }

    suspend fun start(key: Any, listener: (Network?) -> Unit) =
        actor.send(Message.Start(key, listener))

    suspend fun get(): Network = if (fallback) @TargetApi(23) {
        RiftApp.connectivity.activeNetwork
            ?: throw UnknownHostException() // registration failed; best effort current network
    } else {
        val response = CompletableDeferred<Network>()
        actor.send(Message.Get(response))
        response.await()
    }

    suspend fun stop(key: Any) = actor.send(Message.Stop(key))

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

    private var fallback = false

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
     * Any failure flips to [fallback]: get() then reads the active
     * network directly and listeners simply never fire.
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
            fallback = true
        }
    }

    private fun unregister() {
        // If register() failed into fallback the callback was never
        // registered and this throws; log and move on either way.
        try {
            RiftApp.connectivity.unregisterNetworkCallback(Callback)
        } catch (e: Exception) {
            Logs.w(e)
        }
    }
}
