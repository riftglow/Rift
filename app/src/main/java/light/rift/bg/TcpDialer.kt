package light.rift.bg

import android.os.SystemClock
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Collections
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import light.rift.RiftApp
import okhttp3.internal.closeQuietly

/**
 * 301：TCP 测速多 IP 拨号。域名常返回多个 A/AAAA，旧路只拨
 * 第一个，第一个死就判超时。同行三家也只拨一个；这里按核心
 * 并行拨号回退的路子错峰起拨（250ms 间隔），先通者胜，延迟
 * 只算胜出那次 connect（解析不计入，与同行口径一致）。
 */
object TcpDialer {

    private const val TOTAL_TIMEOUT_MS = 3000L
    private const val STAGGER_MS = 250L

    /** 拨 [addresses] 的 [port]，返回胜出连接的握手延迟 ms。 */
    suspend fun dial(addresses: List<String>, port: Int): Int = coroutineScope {
        require(addresses.isNotEmpty()) { "no address to dial" }
        val sockets = Collections.synchronizedList(mutableListOf<Socket>())
        val winner = CompletableDeferred<Int>()
        var lastError: Exception? = null
        val jobs = addresses.take(8).mapIndexed { index, address ->
            launch(Dispatchers.IO) {
                if (index > 0) delay(STAGGER_MS * index)
                if (winner.isCompleted) return@launch
                val socket = RiftApp.underlyingNetwork?.socketFactory?.createSocket()
                    ?: Socket()
                sockets += socket
                try {
                    socket.soTimeout = TOTAL_TIMEOUT_MS.toInt()
                    socket.bind(InetSocketAddress(0))
                    val start = SystemClock.elapsedRealtime()
                    socket.connect(
                        InetSocketAddress(address, port),
                        TOTAL_TIMEOUT_MS.toInt()
                    )
                    val elapsed = (SystemClock.elapsedRealtime() - start).toInt()
                    winner.complete(elapsed)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    synchronized(this@TcpDialer) { lastError = e }
                } finally {
                    socket.closeQuietly()
                }
            }
        }
        try {
            val result = withTimeoutOrNull(TOTAL_TIMEOUT_MS + STAGGER_MS) {
                // 全部失败时不等满超时：等所有 job 结束或胜出。
                launch {
                    jobs.forEach { it.join() }
                    if (!winner.isCompleted) {
                        winner.completeExceptionally(
                            lastError ?: IllegalStateException("dial failed")
                        )
                    }
                }
                winner.await()
            }
            result ?: throw (lastError
                ?: IllegalStateException("connect timed out"))
        } finally {
            jobs.forEach { it.cancel() }
            synchronized(sockets) { sockets.forEach { it.closeQuietly() } }
        }
    }
}
