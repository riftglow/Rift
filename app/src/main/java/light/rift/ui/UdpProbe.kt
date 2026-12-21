package light.rift.ui

import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlin.coroutines.coroutineContext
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
 * - 经核心路由：经 mixed 入站 SOCKS5 UDP ASSOCIATE（[Socks5Udp]）进
 *   sing-box 路由。SOCKS5 协议与 mixed 入站都没有「指定出站」字段，
 *   钉不住当前节点（H6 核查结论）：规则模式下探针目标可能被分流规则
 *   改道直连/其它出站，结果只能归属「核心路由」，界面卡名与小字
 *   明示，不冒充节点出口；全局模式 final=主代理才必然经节点。
 *   直连模式（routeMode=2）final=直连、必然不经节点，整卡不测、
 *   明示未测报 UNKNOWN。未连接时同样不测、明示未连接。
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

    /** 整卡未测的原因（界面明示、状态 UNKNOWN，不拿别的结果冒充）。 */
    enum class SkipReason {
        /** 直连路由模式：核心路由必然不经节点，测了也是直连假归属（H6）。 */
        DIRECT_ROUTE_MODE,
    }

    /** 直连结论（Hy2/TUIC 能不能放心用），由 [summarize] 纯判定。 */
    enum class Summary {
        /** 443 通、丢包低：放心用。 */
        GOOD,

        /** 443 通、丢包偏高：能用，稳定性打折。 */
        LOSSY,

        /** 443 通但丢包测不出/很高：连得上，稳定性无法保证。 */
        UNSTABLE,

        /** UDP 通但 443 被封：443 端口的 Hy2/TUIC 节点用不了，非 443 端口节点不受影响。 */
        QUIC443_BLOCKED_UDP_OK,

        /** UDP 整体不通（TCP 对照通）：Hy2/TUIC 用不了，换 TCP 协议节点。 */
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
        /** QUIC 子探测错误（M25 分字段：一件失败不抹另一件的证据）。 */
        val quicError: String? = null,
        /** 丢包子探测错误，同上。 */
        val lossError: String? = null,
        /**
         * 应答目标自身发了几包才收到应答（1–3；无应答=总发数，
         * 0=没测成）。结论分档计成功率用（M21）：按应答目标自身
         * 发数计，不按两目标总发数——前一目标静默、后一目标首发
         * 即通是后者 1 包就通，不该被前者的 3 发拖进降档。
         */
        val quicAttempts: Int = 0,
        /** 非 null = 整卡未测（见 [SkipReason]），状态恒 UNKNOWN。 */
        val skipReason: SkipReason? = null,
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

    /** 末发尾随等待（M18）：迟到应答别在切目标/收尾时被丢掉。 */
    private const val QUIC_TAIL_WAIT_MS = 1500
    private const val NTP_SENDS = 10
    private const val NTP_INTERVAL_MS = 250L
    private const val NTP_TAIL_WAIT_MS = 1200L
    private const val TCP_TIMEOUT_MS = 3000
    private const val ASSOCIATE_TIMEOUT_MS = 4000

    private val random = SecureRandom()

    /**
     * 一轮探测的 socket/会话登记表（M23）：取消或页面销毁时逐个
     * close，阻塞中的 connect/receive 立即抛错退出，协程真停，
     * 不靠超时慢慢熬（247 H3 同款）。按轮次隔离：上一轮的取消
     * 不误关下一轮刚开的 socket。
     */
    private class Registry {
        private val closeables: MutableSet<Closeable> =
            Collections.newSetFromMap(ConcurrentHashMap())

        fun register(closeable: Closeable) {
            closeables.add(closeable)
        }

        fun unregister(closeable: Closeable) {
            closeables.remove(closeable)
        }

        fun closeAll() {
            for (closeable in closeables) {
                try {
                    closeable.close()
                } catch (_: Exception) {
                }
            }
            closeables.clear()
        }
    }

    private val activeRegistries: MutableSet<Registry> =
        Collections.newSetFromMap(ConcurrentHashMap())

    /** 页面销毁兜底：关掉所有在跑轮次的 socket。 */
    fun closeActive() {
        for (registry in activeRegistries) registry.closeAll()
    }

    private fun checkCancelled(job: Job?) {
        if (job?.isCancelled == true) throw CancellationException("udp probe cancelled")
    }

    /**
     * 两条路径并行测；未连接时 node 为 null（界面明示未连接）；
     * 直连路由模式 node 明示未测（H6，见类注释）。
     */
    suspend fun probeAll(): Report {
        val registry = Registry()
        activeRegistries.add(registry)
        val job = coroutineContext[Job]
        // 取消时关 socket（M23）。coroutines 1.6.4 的
        // invokeOnCompletion(onCancelling) 是 internal API 用不了；
        // 子探测 receive 均带超时并轮询 isCancelled，取消后会
        // 退出，completion 回调随即关掉残余 socket。
        val handle = job?.invokeOnCompletion { cause ->
            if (cause != null) registry.closeAll()
        }
        try {
            return coroutineScope {
                val direct = async(Dispatchers.IO) { probePath(PathKind.DIRECT, registry, job) }
                val node = when {
                    !DataStore.serviceState.connected -> null
                    DataStore.routeMode == 2 -> async(Dispatchers.IO) {
                        PathResult(
                            kind = PathKind.NODE,
                            quicState = State.UNKNOWN,
                            quicTarget = null,
                            quicRttMs = null,
                            lossState = State.UNKNOWN,
                            lossPercent = null,
                            ntpSent = 0,
                            ntpReceived = 0,
                            ntpAvgRttMs = null,
                            tcpOk = null,
                            skipReason = SkipReason.DIRECT_ROUTE_MODE,
                        )
                    }
                    else -> async(Dispatchers.IO) { probePath(PathKind.NODE, registry, job) }
                }
                Report(direct.await(), node?.await())
            }
        } finally {
            handle?.dispose()
            activeRegistries.remove(registry)
            registry.closeAll()
        }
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

    /**
     * 直连结论：只看当前网络那条，经核心路由那条不参与 Hy2/TUIC
     * 能否用的判断。分档计 QUIC 成功率（M21）：按应答目标自身
     * 发数计（见 [PathResult.quicAttempts]），第 1–2 发就应答
     * 不降档，第 3 发才应答（该目标成功率约 1/3）至少 LOSSY
     * ——443 本身就时通时不通，不能只看 NTP 丢包低就报「放心用」。
     * ≥5 档为防御保留（单目标发数上限调高时仍成立）。
     */
    fun summarize(direct: PathResult): Summary = when (direct.quicState) {
        State.OPEN -> {
            val byLoss = when {
                direct.lossPercent == null -> Summary.UNSTABLE
                direct.lossPercent <= 10 -> Summary.GOOD
                direct.lossPercent <= 40 -> Summary.LOSSY
                else -> Summary.UNSTABLE
            }
            val byQuicRate = when {
                direct.quicAttempts >= 5 -> Summary.UNSTABLE
                direct.quicAttempts >= 3 -> Summary.LOSSY
                else -> Summary.GOOD
            }
            // 两档取差者（GOOD < LOSSY < UNSTABLE）。
            if (byQuicRate.ordinal > byLoss.ordinal) byQuicRate else byLoss
        }
        State.BLOCKED ->
            if (direct.ntpReceived > 0) Summary.QUIC443_BLOCKED_UDP_OK
            else Summary.UDP_BLOCKED
        State.UNKNOWN -> Summary.UNKNOWN
    }

    /**
     * QUIC 子探测 error 带出口径：两目标都出错才带出（判 UNKNOWN，
     * 没测成）；单个目标出错（如 ICMP 不可达抛错）、另一目标干净
     * 无应答时不带——无应答本身就是证据，应走 judgeQuic 按其它
     * 流量判 BLOCKED/UNKNOWN，不能被单目标错误毒化成没测成。
     * [errors] 每目标一项，null = 该目标测完无错。
     */
    fun reportedQuicError(errors: List<String?>): String? =
        if (errors.isNotEmpty() && errors.all { it != null }) errors.first() else null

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
            // 8192：服务器 Initial 可与 Handshake 合并成大包，2048
            // 截断后长度字段自洽校验（M24）会把真应答误杀。
            val buf = ByteArray(8192)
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
            // 杂包/伪造包不结束等待：内部循环到 deadline，null 只
            // 表示真超时（调用方拿 null 当窗口结束，杂包若返 null
            // 会把本发等待提前截断、假红）。
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            while (true) {
                val remaining = (deadline - SystemClock.elapsedRealtime()).toInt()
                if (remaining <= 0) return null
                socket.soTimeout = remaining.coerceAtLeast(1)
                val buf = ByteArray(8192)
                val packet = DatagramPacket(buf, buf.size)
                try {
                    socket.receive(packet)
                } catch (_: SocketTimeoutException) {
                    return null
                }
                // 只认 relay 本身回的包：本机其它进程往这个临时端口
                // 塞伪造 SOCKS 头不计数（来源端口/地址对账）。
                if (packet.port != session.relay.port) continue
                val relayAddress = session.relay.address
                if (relayAddress != null && !relayAddress.isAnyLocalAddress &&
                    packet.address != relayAddress
                ) {
                    continue
                }
                Socks5Udp.unwrap(packet.data, packet.length)?.let { return it }
            }
        }

        override fun close() {
            socket.close()
            session.close()
        }
    }

    private suspend fun probePath(
        kind: PathKind,
        registry: Registry,
        job: Job?,
    ): PathResult = coroutineScope {
        // 直连先定底层网络，定不下来整条 UNKNOWN 明示，不裸发冒充直连。
        val underlying = if (kind == PathKind.DIRECT) underlyingNetwork() else null
        if (kind == PathKind.DIRECT && underlying == null) {
            return@coroutineScope unknownPath(kind, "no underlying network")
        }
        // 子探测按件隔离（M20）：一件通道开不起来/中途出错，只记
        // 它自己的 error 字段，另一件的证据原样保留参与判定。
        val quic = async(Dispatchers.IO) {
            try {
                runWithChannel(kind, underlying, registry) { probeQuic(it, job) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                checkCancelled(job)
                Logs.w(e)
                QuicOutcome(null, null, e.readableMessage, 0)
            }
        }
        val ntp = async(Dispatchers.IO) {
            try {
                runWithChannel(kind, underlying, registry) { probeNtpLoss(it, job) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                checkCancelled(job)
                Logs.w(e)
                NtpOutcome(0, 0, null, e.readableMessage)
            }
        }
        val tcp = async(Dispatchers.IO) { probeTcpControl(kind, underlying, registry, job) }
        val quicResult = quic.await()
        val ntpResult = ntp.await()
        val tcpOk = tcp.await()

        val quicState = if (quicResult.error != null && quicResult.target == null) {
            State.UNKNOWN
        } else {
            judgeQuic(quicResult.target != null, ntpResult.received > 0, tcpOk)
        }
        // 丢包子探测出错且一包没收到：是没测成，不是 UDP 不通。
        val (lossState, lossPercent) =
            if (ntpResult.error != null && ntpResult.received == 0) {
                State.UNKNOWN to null
            } else {
                judgeLoss(
                    ntpResult.sent, ntpResult.received, quicState == State.OPEN, tcpOk,
                )
            }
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
            quicError = quicResult.error,
            lossError = ntpResult.error,
            quicAttempts = quicResult.attempts,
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
        quicError = error,
        lossError = error,
    )

    private class QuicOutcome(
        val target: String?,
        val rttMs: Long?,
        val error: String?,
        val attempts: Int,
    )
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
        registry: Registry,
        block: (UdpChannel) -> T,
    ): T {
        val channel = openChannel(kind, underlying, registry)
        registry.register(channel)
        try {
            return block(channel)
        } finally {
            registry.unregister(channel)
            try {
                channel.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun openChannel(
        kind: PathKind,
        underlying: Network?,
        registry: Registry,
    ): UdpChannel = when (kind) {
        PathKind.DIRECT -> {
            val socket = DatagramSocket()
            registry.register(socket)
            if (!bindToUnderlying(socket, underlying)) {
                // 绑不上底层网络就不发：裸发可能串进 TUN，把隧道
                // 结果冒充直连（假归属）。明示 error、判 UNKNOWN。
                socket.close()
                throw IOException("bind underlying network failed")
            }
            DirectChannel(socket)
        }
        PathKind.NODE -> {
            // ASSOCIATE 握手期的 TCP socket 也登记（M23 取消覆盖）。
            val session = Socks5Udp.open(ASSOCIATE_TIMEOUT_MS) { registry.register(it) }
            val socket = try {
                DatagramSocket()
            } catch (e: Exception) {
                session.close()
                throw e
            }
            registry.register(socket)
            NodeChannel(session, socket)
        }
    }

    /**
     * 直连 socket 绑底层物理网络：VPN 开着、分应用把自家 uid 拉进 TUN
     * 时也不串道。API < 23 无 bindSocket，靠「自身流量不进 TUN」口径
     * 裸发（老设备取舍，报告注明）。绑失败返回 false（M25：调用方
     * 据此判没测成，不把 bind 异常算成目标不通）。
     */
    // WARP 批：endpoint 优选扫描复用同口径（定底层网络 + bindSocket，
    // 定不下/绑不上不明示裸发），故 internal 暴露给 Warp.kt。
    internal fun bindToUnderlying(socket: DatagramSocket, underlying: Network?): Boolean {
        if (underlying == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        return try {
            underlying.bindSocket(socket)
            true
        } catch (e: Exception) {
            Logs.w(e)
            false
        }
    }

    private fun bindToUnderlying(socket: Socket, underlying: Network?): Boolean {
        if (underlying == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        return try {
            underlying.bindSocket(socket)
            true
        } catch (e: Exception) {
            Logs.w(e)
            false
        }
    }

    /**
     * 底层物理网络（M17）：优先 [RiftApp.underlyingNetwork]——那是
     * DefaultNetworkListener 定的、VPN/sing-box 实际走的底层网络，
     * Hy2/TUIC 的包正是从它出去；此前按「已验证+WiFi 优先」自己挑，
     * 双网时可能挑到另一张网，测的不是节点实际走的路。它不可用
     * （空/VPN 传输/无 INTERNET）才退回旧排序。找不到返回 null。
     */
    internal fun underlyingNetwork(): Network? {
        return try {
            val cm = RiftApp.connectivity
            RiftApp.underlyingNetwork?.let { preferred ->
                val caps = cm.getNetworkCapabilities(preferred)
                if (caps != null &&
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                ) {
                    return preferred
                }
            }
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

    /** 已发目标的 CID 登记：迟到应答跨发/跨目标仍能对账（M18）。 */
    private class SentQuicTarget(
        val target: QuicTarget,
        val dcid: ByteArray,
        val scid: ByteArray,
        var lastSentAt: Long = 0,
        /** 本目标已发数：应答分档按它计，不按两目标总发数。 */
        var sends: Int = 0,
    )

    private fun probeQuic(channel: UdpChannel, job: Job?): QuicOutcome {
        var totalSends = 0
        // 每目标一项错误（null=测完无错），带出口径见 reportedQuicError。
        val targetErrors = mutableListOf<String?>()
        val sentTargets = mutableListOf<SentQuicTarget>()
        for (target in QUIC_TARGETS) {
            // 同目标同 CID 重发、PN 递增（M18）：此前每发换 CID，
            // 上一发的迟到应答对不上新 CID 被当杂包丢掉，假红。
            val sent = SentQuicTarget(
                target,
                ByteArray(8).also { random.nextBytes(it) },
                ByteArray(8).also { random.nextBytes(it) },
            )
            sentTargets.add(sent)
            var targetError: String? = null
            try {
                for (attempt in 0 until QUIC_ATTEMPTS_PER_TARGET) {
                    checkCancelled(job)
                    val packet = QuicInitial.buildInitial(
                        sent.dcid, sent.scid, target.serverName,
                        ByteArray(32).also { random.nextBytes(it) },
                        packetNumber = attempt.toLong(),
                    )
                    sent.lastSentAt = SystemClock.elapsedRealtime()
                    totalSends++
                    sent.sends++
                    channel.send(target.ip, 443, packet)
                    // 末发尾随等待更久（M18），给慢应答留窗口。
                    val waitMs = if (attempt == QUIC_ATTEMPTS_PER_TARGET - 1) {
                        QUIC_TAIL_WAIT_MS
                    } else {
                        QUIC_WAIT_MS
                    }
                    val deadline = sent.lastSentAt + waitMs
                    while (true) {
                        val remaining = (deadline - SystemClock.elapsedRealtime()).toInt()
                        if (remaining <= 0) break
                        val received = channel.receive(remaining) ?: break
                        if (received.sourcePort != 443) continue
                        // 对全部已发目标对账：前一目标的迟到应答
                        // 在后一目标窗口里到，也算通（归属前一目标）。
                        for (candidate in sentTargets) {
                            if (received.sourceHost != candidate.target.ip) continue
                            if (QuicInitial.isServerResponse(
                                    received.payload, received.payload.size,
                                    candidate.dcid, candidate.scid,
                                )
                            ) {
                                return QuicOutcome(
                                    candidate.target.ip,
                                    SystemClock.elapsedRealtime() - candidate.lastSentAt,
                                    null,
                                    // 分档按应答目标自身发数计（迟到应答
                                    // 归属前一目标时同理），不按总发数。
                                    candidate.sends,
                                )
                            }
                        }
                        // 杂包不计数，继续等到本发窗口结束。
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                checkCancelled(job)
                // 按目标隔离（M20）：一目标发送出错（如 ICMP 不可达
                // 抛错）不抹另一目标，继续测下一个；error 只在两
                // 目标都出错时带出（reportedQuicError），单目标出错
                // 不毒化另一目标干净无应答的判定。
                Logs.w(e)
                targetError = e.readableMessage
            }
            targetErrors.add(targetError)
        }
        return QuicOutcome(null, null, reportedQuicError(targetErrors), totalSends)
    }

    private fun probeNtpLoss(channel: UdpChannel, job: Job?): NtpOutcome {
        // 每发一个唯一 transmit 时间戳令牌，服务器原样抄进 originate 对账。
        val tokenSet = LinkedHashSet<Long>()
        while (tokenSet.size < NTP_SENDS) tokenSet.add(random.nextLong())
        val tokens = LongArray(NTP_SENDS) { tokenSet.elementAt(it) }
        val sentAt = LongArray(NTP_SENDS) { -1 }
        val rttMs = LongArray(NTP_SENDS) { -1 }
        var sends = 0

        // 中途出错也保留已发/已收证据（M20），不整件抹成 0/0。
        fun outcome(error: String?): NtpOutcome {
            val receivedCount = rttMs.count { it >= 0 }
            return NtpOutcome(
                sent = sends,
                received = receivedCount,
                avgRttMs = if (receivedCount > 0) {
                    rttMs.filter { it >= 0 }.average().toLong()
                } else {
                    null
                },
                error = error,
            )
        }

        return try {
            val startAt = SystemClock.elapsedRealtime()
            val endAt = startAt + (NTP_SENDS - 1) * NTP_INTERVAL_MS + NTP_TAIL_WAIT_MS
            while (SystemClock.elapsedRealtime() < endAt) {
                checkCancelled(job)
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
            outcome(null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            checkCancelled(job)
            Logs.w(e)
            outcome(e.readableMessage)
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
        // M24：LI=3（未同步）/ stratum 0（Kiss-o'-death）/ stratum>15
        // 都不是正常应答，不计数。
        if ((data[0].toInt() shr 6) and 0x03 == 3) return null
        val stratum = data[1].toInt() and 0xFF
        if (stratum !in 1..15) return null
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
    private fun probeTcpControl(
        kind: PathKind,
        underlying: Network?,
        registry: Registry,
        job: Job?,
    ): Boolean? {
        return try {
            when (kind) {
                PathKind.DIRECT -> {
                    val socket = Socket()
                    registry.register(socket)
                    try {
                        // bind 异常返 null（M25）：没测成，不能算 TCP
                        // 不通去污染 judgeQuic 的 BLOCKED 判定。
                        if (!bindToUnderlying(socket, underlying)) return null
                        socket.connect(
                            InetSocketAddress(
                                InetAddress.getByName(TCP_CONTROL_HOST),
                                TCP_CONTROL_PORT,
                            ),
                            TCP_TIMEOUT_MS,
                        )
                    } finally {
                        registry.unregister(socket)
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
                    registry.register(socket)
                    try {
                        socket.close()
                    } catch (_: IOException) {
                    } finally {
                        registry.unregister(socket)
                    }
                }
            }
            true
        } catch (e: IOException) {
            checkCancelled(job)
            // 连接被拒/超时都是「TCP 不通」的实据，不是判不了。
            Logs.w(e)
            false
        } catch (e: Exception) {
            checkCancelled(job)
            Logs.w(e)
            null
        }
    }
}
