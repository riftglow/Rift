package light.rift.ui

import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import light.rift.RiftApp
import light.rift.core.utils.Socks5Tunnel
import light.rift.database.DataStore
import light.rift.ktx.Logs
import light.rift.ktx.readableMessage
import java.io.Closeable
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * UDP/QUIC 探测：回答「当前网络封不封 UDP 443、Hy2/TUIC 能不能放心用」。
 *
 * 两条路径分别测、分别明示，回答的是两个问题：
 * - 直连（当前网络）：App 自身流量不进 TUN，裸 UDP socket 本就走物理
 *   网络；再把 socket 绑到非 VPN 的底层网络（bindSocket），分应用模式
 *   把自家 uid 拉进 TUN 时也不串道。这条测物理网络封不封 UDP——Hy2/TUIC
 *   的包正是从这条路出去连服务器的。
 * - 节点出口：经 mixed 入站 SOCKS5 UDP ASSOCIATE（[Socks5Udp]），测
 *   当前节点出口的 UDP 通不通（节点不支持 UDP、出口封 443 都在这条现形）。
 *   未连接时不测、明示未连接，不拿直连结果冒充。
 *
 * 每条路径三件：QUIC 443（真 Initial，见 [QuicInitial]；1.1.1.1 与
 * 8.8.8.8 两目标各最多 3 发、单发等 900ms，任一应答即通）、NTP 123
 * 丢包（10 发、间隔 250ms、末发后等 1200ms，按 originate 时间戳对账）、
 * TCP 443 对照（1.1.1.1，3 秒）。丢包不用 DNS 53：经节点时 sing-box
 * 会 hijack-dns 本地应答，测出来是假绿；不用 STUN 3478：路由设置有
 * STUN 拦截开关，会污染节点路径。判定见 [judgeQuic]/[judgeLoss]，
 * 判不了报 UNKNOWN，不假绿。
 */
object UdpProbe {

    enum class PathKind { DIRECT, NODE }
    enum class State { OPEN, BLOCKED, UNKNOWN }

    /** 直连结论（Hy2/TUIC 能不能放心用），由 [summarize] 纯判定。 */
    enum class Summary {
        /** 443 通、丢包低：放心用。 */
        GOOD,

        /** 443 通、丢包偏高：能用，稳定性打折。 */
        LOSSY,

        /** 443 通但丢包测不出/很高：连得上，稳定性无法保证。 */
        UNSTABLE,

        /** UDP 通但 443 不通：换非 443 端口可用。 */
        QUIC443_BLOCKED_UDP_OK,

        /** UDP 整体不通（TCP 对照通）：Hy2/TUIC 在此网络连不上。 */
        UDP_BLOCKED,

        /** 判不了（网络本身不通/探测出错）。 */
        UNKNOWN,
    }

    data class PathResult(
        val kind: PathKind,
        val quicState: State,
        /** 应答的 QUIC 目标 IP，null = 两目标均无应答。 */
        val quicTarget: String?,
        val quicRttMs: Long?,
        val lossState: State,
        /** 丢包率百分比，null = 测不出（见 [judgeLoss]）。 */
        val lossPercent: Int?,
        val ntpSent: Int,
        val ntpReceived: Int,
        val ntpAvgRttMs: Long?,
        /** TCP 443 对照：true 通、false 不通、null 没测成（出错）。 */
        val tcpOk: Boolean?,
        /** 路径级错误（找不到物理网络/ASSOCIATE 失败等），有则整条 UNKNOWN。 */
        val error: String?,
    )

    data class Report(val direct: PathResult, val node: PathResult?)

    private data class QuicTarget(val ip: String, val serverName: String)

    private val QUIC_TARGETS = listOf(
        QuicTarget("1.1.1.1", "cloudflare-dns.com"),
        QuicTarget("8.8.8.8", "dns.google"),
    )
    private const val NTP_HOST = "162.159.200.1" // time.cloudflare.com anycast
    private const val NTP_PORT = 123
    private const val TCP_CONTROL_HOST = "1.1.1.1"
    private const val TCP_CONTROL_PORT = 443

    private const val QUIC_ATTEMPTS_PER_TARGET = 3
    private const val QUIC_WAIT_MS = 900
    private const val NTP_SENDS = 10
    private const val NTP_INTERVAL_MS = 250L
    private const val NTP_TAIL_WAIT_MS = 1200L
    private const val TCP_TIMEOUT_MS = 3000
    private const val ASSOCIATE_TIMEOUT_MS = 4000

    private val random = SecureRandom()

    // 活跃 socket/会话登记表：页面销毁时逐个 close，阻塞中的 receive
    // 立即抛错退出，不靠超时慢慢熬（247 H3 同款）。
    private val activeCloseables: MutableSet<Closeable> =
        Collections.newSetFromMap(ConcurrentHashMap())

    fun closeActive() {
        for (closeable in activeCloseables) {
            try {
                closeable.close()
            } catch (_: IOException) {
            }
        }
        activeCloseables.clear()
    }

    private fun <T : Closeable> register(closeable: T): T {
        activeCloseables.add(closeable)
        return closeable
    }

    private fun unregister(closeable: Closeable) {
        activeCloseables.remove(closeable)
    }

    /** 两条路径并行测；未连接时 node 为 null（界面明示未连接）。 */
    suspend fun probeAll(): Report = coroutineScope {
        val direct = async(Dispatchers.IO) { probePath(PathKind.DIRECT) }
        val node = if (DataStore.serviceState.connected) {
            async(Dispatchers.IO) { probePath(PathKind.NODE) }
        } else {
            null
        }
        Report(direct.await(), node?.await())
    }

    // ---- 纯判定（单测覆盖） ----

    /**
     * QUIC 443 判定：有应答即通；无应答但其它流量（NTP 或 TCP 对照）
     * 证明路径活着，才判 443 不通；什么都不通判不了（可能是网络本身
     * 没网），不硬说封锁。
     */
    fun judgeQuic(replied: Boolean, otherUdpReplied: Boolean, tcpOk: Boolean?): State = when {
        replied -> State.OPEN
        otherUdpReplied || tcpOk == true -> State.BLOCKED
        else -> State.UNKNOWN
    }

    /**
     * 丢包判定：收到过回包才给丢包率；一包没回但 QUIC 通，说明 123
     * 可能被单独封，丢包测不出报 UNKNOWN 不报 100%；一包没回、QUIC
     * 也不通但 TCP 通，是 UDP 整体不通，报 BLOCKED 不给假丢包率。
     */
    fun judgeLoss(
        sent: Int,
        received: Int,
        quicOpen: Boolean,
        tcpOk: Boolean?,
    ): Pair<State, Int?> = when {
        sent <= 0 -> State.UNKNOWN to null
        received > 0 -> State.OPEN to ((sent - received) * 100 / sent)
        quicOpen -> State.UNKNOWN to null
        tcpOk == true -> State.BLOCKED to null
        else -> State.UNKNOWN to null
    }

    /** 直连结论：只看当前网络那条，节点出口不参与 Hy2/TUIC 能否用的判断。 */
    fun summarize(direct: PathResult): Summary = when (direct.quicState) {
        State.OPEN -> when {
            direct.lossPercent == null -> Summary.UNSTABLE
            direct.lossPercent <= 10 -> Summary.GOOD
            direct.lossPercent <= 40 -> Summary.LOSSY
            else -> Summary.UNSTABLE
        }
        State.BLOCKED ->
            if (direct.ntpReceived > 0) Summary.QUIC443_BLOCKED_UDP_OK
            else Summary.UDP_BLOCKED
        State.UNKNOWN -> Summary.UNKNOWN
    }

    // ---- 探测 ----

    /** 一条路径的 UDP 通道：直连裸 socket 或经 relay，收发统一口径。 */
    private interface UdpChannel : Closeable {
        fun send(host: String, port: Int, payload: ByteArray)

        /** 等一包，超时返回 null；来源主机/端口供调用方对账。 */
        fun receive(timeoutMs: Int): Socks5Udp.Unwrapped?
    }

    private class DirectChannel(private val socket: DatagramSocket) : UdpChannel {
        override fun send(host: String, port: Int, payload: ByteArray) {
            // 目标是 IP 字面量，getByName 不走 DNS 解析。
            val address = InetSocketAddress(InetAddress.getByName(host), port)
            socket.send(DatagramPacket(payload, payload.size, address))
        }

        override fun receive(timeoutMs: Int): Socks5Udp.Unwrapped? {
            socket.soTimeout = timeoutMs.coerceAtLeast(1)
            val buf = ByteArray(2048)
            val packet = DatagramPacket(buf, buf.size)
            return try {
                socket.receive(packet)
                Socks5Udp.Unwrapped(
                    packet.address.hostAddress ?: "",
                    packet.port,
                    packet.data.copyOf(packet.length),
                )
            } catch (_: SocketTimeoutException) {
                null
            }
        }

        override fun close() = socket.close()
    }

    private class NodeChannel(
        private val session: Socks5Udp.Session,
        private val socket: DatagramSocket,
    ) : UdpChannel {
        override fun send(host: String, port: Int, payload: ByteArray) {
            val wrapped = session.wrap(host, port, payload)
            socket.send(DatagramPacket(wrapped, wrapped.size, session.relay))
        }

        override fun receive(timeoutMs: Int): Socks5Udp.Unwrapped? {
            socket.soTimeout = timeoutMs.coerceAtLeast(1)
            val buf = ByteArray(2048)
            val packet = DatagramPacket(buf, buf.size)
            return try {
                socket.receive(packet)
                Socks5Udp.unwrap(packet.data, packet.length)
            } catch (_: SocketTimeoutException) {
                null
            }
        }

        override fun close() {
            socket.close()
            session.close()
        }
    }

    private suspend fun probePath(kind: PathKind): PathResult = coroutineScope {
        // 直连先定底层网络，定不下来整条 UNKNOWN 明示，不裸发冒充直连。
        val underlying = if (kind == PathKind.DIRECT) underlyingNetwork() else null
        if (kind == PathKind.DIRECT && underlying == null) {
            return@coroutineScope unknownPath(kind, "no underlying network")
        }
        val quic = async(Dispatchers.IO) {
            try {
                runWithChannel(kind, underlying) { probeQuic(it) }
            } catch (e: Exception) {
                // 通道开不起来（ASSOCIATE 失败/绑网络失败）明示 error，
                // 不吞成无响应、更不让整页崩。
                Logs.w(e)
                QuicOutcome(null, null, e.readableMessage)
            }
        }
        val ntp = async(Dispatchers.IO) {
            try {
                runWithChannel(kind, underlying) { probeNtpLoss(it) }
            } catch (e: Exception) {
                Logs.w(e)
                NtpOutcome(0, 0, null, e.readableMessage)
            }
        }
        val tcp = async(Dispatchers.IO) { probeTcpControl(kind, underlying) }
        val quicResult = quic.await()
        val ntpResult = ntp.await()
        val tcpOk = tcp.await()

        val error = quicResult.error ?: ntpResult.error
        val quicState = if (error != null && quicResult.target == null) {
            State.UNKNOWN
        } else {
            judgeQuic(quicResult.target != null, ntpResult.received > 0, tcpOk)
        }
        val (lossState, lossPercent) = judgeLoss(
            ntpResult.sent, ntpResult.received, quicState == State.OPEN, tcpOk,
        )
        PathResult(
            kind = kind,
            quicState = quicState,
            quicTarget = quicResult.target,
            quicRttMs = quicResult.rttMs,
            lossState = lossState,
            lossPercent = lossPercent,
            ntpSent = ntpResult.sent,
            ntpReceived = ntpResult.received,
            ntpAvgRttMs = ntpResult.avgRttMs,
            tcpOk = tcpOk,
            error = error,
        )
    }

    private fun unknownPath(kind: PathKind, error: String) = PathResult(
        kind = kind,
        quicState = State.UNKNOWN,
        quicTarget = null,
        quicRttMs = null,
        lossState = State.UNKNOWN,
        lossPercent = null,
        ntpSent = 0,
        ntpReceived = 0,
        ntpAvgRttMs = null,
        tcpOk = null,
        error = error,
    )

    private class QuicOutcome(val target: String?, val rttMs: Long?, val error: String?)
    private class NtpOutcome(
        val sent: Int,
        val received: Int,
        val avgRttMs: Long?,
        val error: String?,
    )

    /** 开通道跑一件子探测，跑完关通道；开不起来抛给调用方记 error。 */
    private fun <T> runWithChannel(
        kind: PathKind,
        underlying: Network?,
        block: (UdpChannel) -> T,
    ): T {
        val channel = openChannel(kind, underlying)
        register(channel)
        try {
            return block(channel)
        } finally {
            unregister(channel)
            try {
                channel.close()
            } catch (_: IOException) {
            }
        }
    }

    private fun openChannel(kind: PathKind, underlying: Network?): UdpChannel = when (kind) {
        PathKind.DIRECT -> {
            val socket = DatagramSocket()
            try {
                bindToUnderlying(socket, underlying)
            } catch (e: Exception) {
                socket.close()
                throw e
            }
            DirectChannel(socket)
        }
        PathKind.NODE -> {
            val session = Socks5Udp.open(ASSOCIATE_TIMEOUT_MS)
            NodeChannel(session, DatagramSocket())
        }
    }

    /**
     * 直连 socket 绑底层物理网络：VPN 开着、分应用把自家 uid 拉进 TUN
     * 时也不串道。API < 23 无 bindSocket，靠「自身流量不进 TUN」口径
     * 裸发（老设备取舍，报告注明）。
     */
    private fun bindToUnderlying(socket: DatagramSocket, underlying: Network?) {
        if (underlying != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            underlying.bindSocket(socket)
        }
    }

    private fun bindToUnderlying(socket: Socket, underlying: Network?) {
        if (underlying != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            underlying.bindSocket(socket)
        }
    }

    /**
     * 底层物理网络：非 VPN、带 INTERNET，优先已验证、优先 WiFi/以太网
     * （与 NetworkQualityActivity 的蜂窝判定同口径，待命蜂窝无
     * VALIDATED 不抢）。找不到返回 null。
     */
    private fun underlyingNetwork(): Network? {
        return try {
            val cm = RiftApp.connectivity
            cm.allNetworks
                .mapNotNull { network ->
                    val caps = cm.getNetworkCapabilities(network) ?: return@mapNotNull null
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                        return@mapNotNull null
                    }
                    if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                        return@mapNotNull null
                    }
                    network to caps
                }
                .sortedWith(
                    compareByDescending<Pair<Network, NetworkCapabilities>> {
                        it.second.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    }.thenByDescending {
                        it.second.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                            it.second.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                    },
                )
                .firstOrNull()?.first
        } catch (e: Exception) {
            Logs.w(e)
            null
        }
    }

    private fun probeQuic(channel: UdpChannel): QuicOutcome {
        return try {
            for (target in QUIC_TARGETS) {
                repeat(QUIC_ATTEMPTS_PER_TARGET) {
                    val dcid = ByteArray(8).also { random.nextBytes(it) }
                    val scid = ByteArray(8).also { random.nextBytes(it) }
                    val packet = QuicInitial.buildInitial(
                        dcid, scid, target.serverName,
                        ByteArray(64).also { random.nextBytes(it) },
                    )
                    val sentAt = SystemClock.elapsedRealtime()
                    channel.send(target.ip, 443, packet)
                    val deadline = sentAt + QUIC_WAIT_MS
                    while (true) {
                        val remaining = (deadline - SystemClock.elapsedRealtime()).toInt()
                        if (remaining <= 0) break
                        val received = channel.receive(remaining) ?: break
                        if (received.sourcePort != 443) continue
                        if (received.sourceHost != target.ip) continue
                        if (QuicInitial.isServerResponse(
                                received.payload, received.payload.size, dcid, scid,
                            )
                        ) {
                            return QuicOutcome(
                                target.ip,
                                SystemClock.elapsedRealtime() - sentAt,
                                null,
                            )
                        }
                        // 杂包不计数，继续等到本发窗口结束。
                    }
                }
            }
            QuicOutcome(null, null, null)
        } catch (e: Exception) {
            Logs.w(e)
            QuicOutcome(null, null, e.readableMessage)
        }
    }

    private fun probeNtpLoss(channel: UdpChannel): NtpOutcome {
        return try {
            // 每发一个唯一 transmit 时间戳令牌，服务器原样抄进 originate 对账。
            val tokens = LongArray(NTP_SENDS) { random.nextLong() }
            val sentAt = LongArray(NTP_SENDS) { -1 }
            val rttMs = LongArray(NTP_SENDS) { -1 }
            var sends = 0
            val startAt = SystemClock.elapsedRealtime()
            val endAt = startAt + (NTP_SENDS - 1) * NTP_INTERVAL_MS + NTP_TAIL_WAIT_MS
            while (SystemClock.elapsedRealtime() < endAt) {
                val now = SystemClock.elapsedRealtime()
                if (sends < NTP_SENDS && now >= startAt + sends * NTP_INTERVAL_MS) {
                    channel.send(NTP_HOST, NTP_PORT, buildNtpRequest(tokens[sends]))
                    sentAt[sends] = SystemClock.elapsedRealtime()
                    sends++
                    continue
                }
                val nextSendAt = if (sends < NTP_SENDS) {
                    startAt + sends * NTP_INTERVAL_MS
                } else {
                    endAt
                }
                val waitMs = minOf(nextSendAt, endAt) - now
                if (waitMs <= 0) continue
                val received = channel.receive(waitMs.toInt()) ?: continue
                if (received.sourcePort != NTP_PORT || received.sourceHost != NTP_HOST) continue
                val index = parseNtpReply(received.payload, tokens) ?: continue
                if (rttMs[index] < 0 && sentAt[index] >= 0) {
                    rttMs[index] = SystemClock.elapsedRealtime() - sentAt[index]
                }
            }
            val receivedCount = rttMs.count { it >= 0 }
            NtpOutcome(
                sent = sends,
                received = receivedCount,
                avgRttMs = if (receivedCount > 0) {
                    rttMs.filter { it >= 0 }.average().toLong()
                } else {
                    null
                },
                error = null,
            )
        } catch (e: Exception) {
            Logs.w(e)
            NtpOutcome(0, 0, null, e.readableMessage)
        }
    }

    /** NTP 客户端请求 48 字节：VN4 client，transmit 时间戳放令牌。 */
    private fun buildNtpRequest(token: Long): ByteArray {
        val packet = ByteArray(48)
        packet[0] = 0x23 // LI=0, VN=4, Mode=3 (client)
        for (i in 0 until 8) {
            packet[40 + i] = (token shr (56 - 8 * i)).toByte()
        }
        return packet
    }

    /** NTP 应答对账：mode 4/5 且 originate 时间戳等于某发的令牌，返回下标。 */
    private fun parseNtpReply(data: ByteArray, tokens: LongArray): Int? {
        if (data.size < 48) return null
        val mode = data[0].toInt() and 0x07
        if (mode != 4 && mode != 5) return null
        var originate = 0L
        for (i in 0 until 8) {
            originate = (originate shl 8) or (data[24 + i].toLong() and 0xFF)
        }
        val index = tokens.indexOf(originate)
        return if (index >= 0) index else null
    }

    /**
     * TCP 443 对照：直连绑底层网络裸连，节点经 Socks5Tunnel（只在已
     * 连接时调用，它未连接会直连——节点路径只在连接时测，不会串）。
     * 连不上返回 false，出错到分不清返回 null。
     */
    private fun probeTcpControl(kind: PathKind, underlying: Network?): Boolean? {
        return try {
            when (kind) {
                PathKind.DIRECT -> {
                    val socket = Socket()
                    register(socket)
                    try {
                        bindToUnderlying(socket, underlying)
                        socket.connect(
                            InetSocketAddress(
                                InetAddress.getByName(TCP_CONTROL_HOST),
                                TCP_CONTROL_PORT,
                            ),
                            TCP_TIMEOUT_MS,
                        )
                    } finally {
                        unregister(socket)
                        try {
                            socket.close()
                        } catch (_: IOException) {
                        }
                    }
                }
                PathKind.NODE -> {
                    val socket = Socks5Tunnel.connect(
                        TCP_CONTROL_HOST, TCP_CONTROL_PORT, TCP_TIMEOUT_MS,
                    )
                    try {
                        socket.close()
                    } catch (_: IOException) {
                    }
                }
            }
            true
        } catch (e: IOException) {
            // 连接被拒/超时都是「TCP 不通」的实据，不是判不了。
            Logs.w(e)
            false
        } catch (e: Exception) {
            Logs.w(e)
            null
        }
    }
}
