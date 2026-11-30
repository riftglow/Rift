package light.rift.ui

import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import light.rift.database.DataStore
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import kotlin.random.Random

/**
 * 原生 STUN 探针（-84 返工，替换上一批的隐藏 WebView 做法）：
 * 上一批用 WebView 跑本地 HTML 发 STUN 是错的——按应用绕过模式下 Rift 自身
 * 包名不在 allowed 列表，Android 自动把 VPN 应用自身的流量排除在隧道外
 * （NetworkFragment.kt:499 的注释：“App 自身流量默认不进 TUN”），WebView 的
 * STUN UDP 包走直连，拦截开关对它永远不起作用，检测会永远报泄露。
 * 所以检测流量必须进 sing-box 的路由：走本地 mixed 入站（127.0.0.1:mixedPort，
 * SOCKS5），和出口自检、URL Check 同一条路。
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
     * TCP 连 mixed 入站做握手 + UDP ASSOCIATE，拿 relay 地址；再用 UDP socket
     * 经 relay 发 STUN。TCP 连接在整个 UDP 交换期间保持打开（服务端在 TCP
     * 断开时关 relay），跑完再关。
     */
    private fun stunViaSocks5(server: Server): ServerResult {
        val tcpSocket = Socket()
        try {
            tcpSocket.connect(
                InetSocketAddress("127.0.0.1", DataStore.mixedPort),
                PER_SERVER_TIMEOUT_MS,
            )
            tcpSocket.soTimeout = PER_SERVER_TIMEOUT_MS
            val input = tcpSocket.getInputStream()
            val output = tcpSocket.getOutputStream()
            socks5GreetingAuth(input, output)
            val relay = socks5UdpAssociate(input, output)
            val srflx = stunExchange(relay, server)
            return ServerResult(server.key, srflx, true)
        } finally {
            try {
                tcpSocket.close()
            } catch (_: IOException) {
            }
        }
    }

    /**
     * SOCKS5 握手：照 Socks5Tunnel.connect 的写法抄（有认证报两种方式、无认证
     * 只报无认证；账号密码与生成配置的是同一份，不会错配）。两处改了同一份
     * 逻辑时要一起改。
     */
    private fun socks5GreetingAuth(input: InputStream, output: OutputStream) {
        val auth = DataStore.localProxyAuthEnabled
        if (auth) {
            output.write(byteArrayOf(0x05, 0x02, 0x00, 0x02))
        } else {
            output.write(byteArrayOf(0x05, 0x01, 0x00))
        }
        output.flush()
        val version = readByteOrThrow(input)
        val method = readByteOrThrow(input)
        if (version != 0x05) throw IOException("SOCKS bad version: $version")
        when (method) {
            0x00 -> Unit // 无认证
            0x02 -> {
                if (!auth) throw IOException("SOCKS server requires auth")
                val user = DataStore.mixedInboundUser.toByteArray(Charsets.UTF_8)
                val pass = DataStore.mixedInboundPass.toByteArray(Charsets.UTF_8)
                val authReq = ByteArrayOutputStream().apply {
                    write(0x01)
                    write(user.size)
                    write(user)
                    write(pass.size)
                    write(pass)
                }
                output.write(authReq.toByteArray())
                output.flush()
                val authVersion = readByteOrThrow(input)
                val status = readByteOrThrow(input)
                if (authVersion != 0x01 || status != 0x00) {
                    throw IOException("SOCKS authentication failed")
                }
            }
            else -> throw IOException("SOCKS no acceptable methods: $method")
        }
    }

    /**
     * UDP ASSOCIATE（CMD 0x03）：目标地址按 RFC 1928 填 0.0.0.0:0，服务器
     * 在回复的 BND.ADDR/BND.PORT 里给 relay 地址。
     */
    private fun socks5UdpAssociate(input: InputStream, output: OutputStream): InetSocketAddress {
        output.write(byteArrayOf(0x05, 0x03, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00))
        output.flush()
        val replyVersion = readByteOrThrow(input)
        val reply = readByteOrThrow(input)
        if (replyVersion != 0x05 || reply != 0x00) {
            throw IOException("SOCKS UDP associate failed: $reply")
        }
        readByteOrThrow(input) // RSV
        return when (val addressType = readByteOrThrow(input)) {
            0x01 -> {
                val addr = ByteArray(4).also { readFully(input, it) }
                val port = (readByteOrThrow(input) shl 8) or readByteOrThrow(input)
                InetSocketAddress(InetAddress.getByAddress(addr), port)
            }
            0x03 -> {
                val length = readByteOrThrow(input)
                val host = ByteArray(length).also { readFully(input, it) }
                    .toString(Charsets.UTF_8)
                val port = (readByteOrThrow(input) shl 8) or readByteOrThrow(input)
                InetSocketAddress(host, port)
            }
            0x04 -> {
                val addr = ByteArray(16).also { readFully(input, it) }
                val port = (readByteOrThrow(input) shl 8) or readByteOrThrow(input)
                InetSocketAddress(InetAddress.getByAddress(addr), port)
            }
            else -> throw IOException("SOCKS bad address type: $addressType")
        }
    }

    /**
     * 经 relay 发 STUN Binding Request、收响应。UDP 可能丢包：没回包就重发，
     * 最多 3 次，4 秒总预算内没拿到有效响应即该路无公网候选（返回 null，
     * 不抛异常——STUN 被拦时服务器本就不回包）。
     */
    private fun stunExchange(relay: InetSocketAddress, server: Server): String? {
        val transactionId = Random.Default.nextBytes(12)
        val request = buildStunRequest(transactionId)
        val hostBytes = server.host.toByteArray(Charsets.UTF_8)
        val packet = ByteArrayOutputStream().apply {
            write(0x00)
            write(0x00) // RSV
            write(0x00) // FRAG：不支持分片
            write(0x03) // ATYP 域名：让 sing-box 侧解析
            write(hostBytes.size)
            write(hostBytes)
            write(server.port shr 8)
            write(server.port and 0xFF)
            write(request)
        }.toByteArray()
        DatagramSocket().use { udp ->
            val deadline = SystemClock.elapsedRealtime() + PER_SERVER_TIMEOUT_MS.toLong()
            var sends = 0
            while (sends < MAX_SENDS) {
                val remaining = (deadline - SystemClock.elapsedRealtime()).toInt()
                if (remaining <= 0) return null
                udp.send(DatagramPacket(packet, packet.size, relay))
                sends++
                udp.soTimeout = minOf(RESEND_INTERVAL_MS, remaining)
                val buf = ByteArray(2048)
                val recv = DatagramPacket(buf, buf.size)
                try {
                    udp.receive(recv)
                } catch (_: SocketTimeoutException) {
                    continue // 没回包就重发一遍，到 3 次或超时为止
                }
                parseStunResponse(recv.data, recv.length, transactionId)?.let { return it }
                // 不是我们要的响应（transaction ID 对不上等）：继续等，算在同一次超时里。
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
     * 解析 relay 回来的包：先跳过 SOCKS5 UDP 头（RSV + FRAG + 地址 + 端口），
     * 再解析 STUN 响应。只认 Binding Success（0x0101）且 transaction ID
     * 对得上的；取 XOR-MAPPED-ADDRESS（0x0020），MAPPED-ADDRESS（0x0001）
     * 作后备；只取 IPv4。解析不上返回 null。
     */
    private fun parseStunResponse(data: ByteArray, length: Int, transactionId: ByteArray): String? {
        if (length < 4) return null
        if (data[2] != 0.toByte()) return null // 分片包不处理
        var off = 3 // RSV(2) + FRAG(1)
        val atyp = data[off++].toInt() and 0xFF
        val addrLen = when (atyp) {
            0x01 -> 4
            0x03 -> {
                if (off >= length) return null
                data[off++].toInt() and 0xFF
            }
            0x04 -> 16
            else -> return null
        }
        off += addrLen + 2 // 地址 + 端口
        if (off + 20 > length) return null
        val type = ((data[off].toInt() and 0xFF) shl 8) or (data[off + 1].toInt() and 0xFF)
        if (type != 0x0101) return null
        val msgLen = ((data[off + 2].toInt() and 0xFF) shl 8) or (data[off + 3].toInt() and 0xFF)
        val cookie = ((data[off + 4].toLong() and 0xFF) shl 24) or
            ((data[off + 5].toLong() and 0xFF) shl 16) or
            ((data[off + 6].toLong() and 0xFF) shl 8) or
            (data[off + 7].toLong() and 0xFF)
        if (cookie != 0x2112A442L) return null
        if (!data.copyOfRange(off + 8, off + 20).contentEquals(transactionId)) return null
        var mapped: String? = null
        var p = off + 20
        val end = minOf(off + 20 + msgLen, length)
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

    private fun readByteOrThrow(input: InputStream): Int {
        val b = input.read()
        if (b < 0) throw IOException("SOCKS unexpected EOF")
        return b
    }

    private fun readFully(input: InputStream, buf: ByteArray) {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n < 0) throw IOException("SOCKS unexpected EOF")
            off += n
        }
    }
}
