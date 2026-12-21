package light.rift.ui

import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import kotlin.random.Random

/**
 * 原生 STUN 探针（-84 返工，替换上一批的隐藏 WebView 做法）：
 * 上一批用 WebView 跑本地 HTML 发 STUN 是错的——按应用绕过模式下 Rift 自身
 * 包名不在 allowed 列表，Android 自动把 VPN 应用自身的流量排除在隧道外
 * （NetworkFragment.kt:499 的注释：“App 自身流量默认不进 TUN”），WebView 的
 * STUN UDP 包走直连，拦截开关对它永远不起作用，检测会永远报泄露。
 * 所以检测流量必须进 sing-box 的路由：走本地 mixed 入站（127.0.0.1:mixedPort，
 * SOCKS5），和出口自检、URL Check 同一条路。ASSOCIATE 握手在 [Socks5Udp]，
 * 与 UDP/QUIC 探测共用。
 *
 * 做法：TCP 连 mixed 入站做 SOCKS5 握手 + UDP ASSOCIATE，拿 relay 地址；
 * 再用 UDP socket 经 relay 发 STUN Binding Request，解析 XOR-MAPPED-ADDRESS。
 * 域名用 ATYP 0x03 形式发，让 sing-box 侧解析；不在本地解析（系统解析会
 * 拿到 Fake-IP）。只取 IPv4（与检测页已定口径一致）。
 *
 * mixed 入站支持 UDP ASSOCIATE 的源码依据（sing-box 1.15，核实于 2026-11-30）：
 * protocol/mixed/inbound.go:63（UDP: true）与 :131-132（SOCKS4/5 交给
 * socks.HandleConnectionEx）；sagernet/sing v0.9.7-0.20261127131308
 * protocol/socks/handshake.go:230（case CommandUDPAssociate：监听 UDP 并
 * 在回复里用 Bind 带回 relay 地址）与 :251（NewAssociatePacketConn）。
 */
object StunProbe {

    /** 单个服务器的探测结果：srflxIp 为空 = 该路无公网候选；relayOk = 是否拿到 relay 并发出了请求。 */
    data class ServerResult(val server: String, val srflxIp: String?, val relayOk: Boolean)

    private data class Server(val key: String, val host: String, val port: Int)

    private val SERVERS = listOf(
        Server("google", "stun.l.google.com", 19302),
        // 3478 是标准 STUN 端口（上一批 HTML 误写成 19302，改掉）。
        Server("miwifi", "stun.miwifi.com", 3478),
    )

    private const val PER_SERVER_TIMEOUT_MS = 4000
    private const val TOTAL_TIMEOUT_MS = 10_000
    private const val MAX_SENDS = 3
    private const val RESEND_INTERVAL_MS = 1000

    /** 并行探两个服务器；返回顺序与 SERVERS 一致。单路失败只记 null，不抛异常。 */
    suspend fun probeAll(): List<ServerResult> = coroutineScope {
        SERVERS.map { server ->
            async(Dispatchers.IO) {
                withTimeoutOrNull(TOTAL_TIMEOUT_MS.toLong()) { probeOne(server) }
                    ?: ServerResult(server.key, null, false)
            }
        }.awaitAll()
    }

    private fun probeOne(server: Server): ServerResult {
        return try {
            stunViaSocks5(server)
        } catch (_: Exception) {
            // 握手/ASSOCIATE 失败（mixed 入站没起来等）：relay 没拿到，记 relayOk=false，
            // 调用方据此报“无响应”，不把“连不上 relay”硬说成干净。
            ServerResult(server.key, null, false)
        }
    }

    /**
     * 经 [Socks5Udp] 的 relay 发 STUN。TCP 控制连接在整个 UDP 交换期间
     * 保持打开（服务端在 TCP 断开时关 relay），跑完再关。
     */
    private fun stunViaSocks5(server: Server): ServerResult {
        Socks5Udp.open(PER_SERVER_TIMEOUT_MS).use { session ->
            val srflx = stunExchange(session, server)
            return ServerResult(server.key, srflx, true)
        }
    }

    /**
     * 经 relay 发 STUN Binding Request、收响应。UDP 可能丢包：没回包就重发，
     * 最多 3 次，4 秒总预算内没拿到有效响应即该路无公网候选（返回 null，
     * 不抛异常——STUN 被拦时服务器本就不回包）。
     */
    private fun stunExchange(session: Socks5Udp.Session, server: Server): String? {
        val transactionId = Random.Default.nextBytes(12)
        val request = buildStunRequest(transactionId)
        val packet = session.wrap(server.host, server.port, request)
        DatagramSocket().use { udp ->
            val deadline = SystemClock.elapsedRealtime() + PER_SERVER_TIMEOUT_MS.toLong()
            var sends = 0
            while (sends < MAX_SENDS) {
                val remaining = (deadline - SystemClock.elapsedRealtime()).toInt()
                if (remaining <= 0) return null
                udp.send(DatagramPacket(packet, packet.size, session.relay))
                sends++
                // 本发窗口内持续收：杂包/对不上 transaction ID 的包
                // 不烧掉一次重发机会，等到窗口结束才重发。
                val windowEnd = minOf(
                    SystemClock.elapsedRealtime() + RESEND_INTERVAL_MS,
                    deadline,
                )
                while (true) {
                    val waitMs = (windowEnd - SystemClock.elapsedRealtime()).toInt()
                    if (waitMs <= 0) break
                    udp.soTimeout = waitMs.coerceAtLeast(1)
                    val buf = ByteArray(2048)
                    val recv = DatagramPacket(buf, buf.size)
                    try {
                        udp.receive(recv)
                    } catch (_: SocketTimeoutException) {
                        break // 没回包就重发一遍，到 3 次或超时为止
                    }
                    // 只认 relay 回的包，伪造 SOCKS 头不计数。
                    if (recv.port != session.relay.port) continue
                    val payload = Socks5Udp.unwrap(recv.data, recv.length)?.payload
                        ?: continue
                    parseStunResponse(payload, transactionId)?.let { return it }
                }
            }
            return null
        }
    }

    /** STUN Binding Request（20 字节）：type 0x0001、length 0、magic cookie、12 字节随机 ID。 */
    private fun buildStunRequest(transactionId: ByteArray): ByteArray {
        return ByteArrayOutputStream().apply {
            write(0x00)
            write(0x01) // Binding Request
            write(0x00)
            write(0x00) // length 0
            write(0x21)
            write(0x12)
            write(0xA4)
            write(0x42) // magic cookie 0x2112A442
            write(transactionId)
        }.toByteArray()
    }

    /**
     * 解析 STUN 响应载荷（SOCKS5 UDP 头已由 [Socks5Udp.unwrap] 拆掉）。
     * 只认 Binding Success（0x0101）且 transaction ID 对得上的；
     * 取 XOR-MAPPED-ADDRESS（0x0020），MAPPED-ADDRESS（0x0001）
     * 作后备；只取 IPv4。解析不上返回 null。
     */
    private fun parseStunResponse(data: ByteArray, transactionId: ByteArray): String? {
        val length = data.size
        if (length < 20) return null
        val type = ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
        if (type != 0x0101) return null
        val msgLen = ((data[2].toInt() and 0xFF) shl 8) or (data[3].toInt() and 0xFF)
        val cookie = ((data[4].toLong() and 0xFF) shl 24) or
            ((data[5].toLong() and 0xFF) shl 16) or
            ((data[6].toLong() and 0xFF) shl 8) or
            (data[7].toLong() and 0xFF)
        if (cookie != 0x2112A442L) return null
        if (!data.copyOfRange(8, 20).contentEquals(transactionId)) return null
        var mapped: String? = null
        var p = 20
        val end = minOf(20 + msgLen, length)
        while (p + 4 <= end) {
            val attrType = ((data[p].toInt() and 0xFF) shl 8) or (data[p + 1].toInt() and 0xFF)
            val attrLen = ((data[p + 2].toInt() and 0xFF) shl 8) or (data[p + 3].toInt() and 0xFF)
            val v = p + 4
            if (v + attrLen > end) break
            if (attrLen >= 8 && data[v + 1] == 0x01.toByte()) { // IPv4
                if (attrType == 0x0020) {
                    // XOR-MAPPED-ADDRESS：端口 XOR 0x2112，地址 XOR magic cookie。
                    val xIp = ByteArray(4) { i ->
                        (data[v + 4 + i].toInt() xor ((0x2112A442 shr (24 - 8 * i)) and 0xFF)).toByte()
                    }
                    return InetAddress.getByAddress(xIp).hostAddress
                }
                if (attrType == 0x0001 && mapped == null) {
                    mapped = InetAddress.getByAddress(data.copyOfRange(v + 4, v + 8)).hostAddress
                }
            }
            p = v + ((attrLen + 3) / 4) * 4
        }
        return mapped
    }
}
