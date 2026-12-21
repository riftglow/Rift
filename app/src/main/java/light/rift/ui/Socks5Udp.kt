package light.rift.ui

import light.rift.database.DataStore
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * 本地 mixed 入站的 SOCKS5 UDP ASSOCIATE 共用件（自 StunProbe 抽出，
 * UDP/QUIC 探测与 STUN 探针共用，别再各写一份握手）。
 *
 * 为什么必须走这里：App 自身流量不进 TUN，裸 UDP socket 测的是直连；
 * 要测隧道内（节点出口）的 UDP，只能经 mixed 入站（127.0.0.1:mixedPort）
 * 的 UDP ASSOCIATE，域名用 ATYP 0x03 发、让 sing-box 侧解析，不在本地
 * 解析（系统解析会拿到 Fake-IP）。源码依据见 StunProbe 头注释。
 */
object Socks5Udp {

    /** 已建立的 ASSOCIATE 会话：TCP 控制连接 + relay 地址，关会话即关 relay。 */
    class Session internal constructor(
        private val tcpSocket: Socket,
        val relay: InetSocketAddress,
    ) : Closeable {

        /** 给 UDP 载荷套 SOCKS5 UDP 头（RSV + FRAG + 域名地址 + 端口）。 */
        fun wrap(host: String, port: Int, payload: ByteArray): ByteArray {
            val hostBytes = host.toByteArray(Charsets.UTF_8)
            require(hostBytes.size <= 255) { "SOCKS host too long" }
            return ByteArrayOutputStream().apply {
                write(0x00)
                write(0x00) // RSV
                write(0x00) // FRAG：不支持分片
                write(0x03) // ATYP 域名：让 sing-box 侧解析
                write(hostBytes.size)
                write(hostBytes)
                write(port shr 8)
                write(port and 0xFF)
                write(payload)
            }.toByteArray()
        }

        override fun close() {
            try {
                tcpSocket.close()
            } catch (_: IOException) {
            }
        }
    }

    /** relay 回包拆头结果：来源主机（IP 字面量或域名）+ 端口 + 载荷。 */
    data class Unwrapped(val sourceHost: String, val sourcePort: Int, val payload: ByteArray) {
        // ByteArray 参与 equals/hashCode 须按内容比，data class 默认按引用。
        override fun equals(other: Any?): Boolean =
            other is Unwrapped && sourceHost == other.sourceHost &&
                sourcePort == other.sourcePort && payload.contentEquals(other.payload)

        override fun hashCode(): Int =
            31 * (31 * sourceHost.hashCode() + sourcePort) + payload.contentHashCode()
    }

    /**
     * TCP 连 mixed 入站做握手 + UDP ASSOCIATE。失败抛 [IOException]，
     * 调用方据此明示失败，不许吞成「无响应」。
     * TCP 连接须在整个 UDP 交换期间保持打开（服务端在 TCP 断开时关 relay）。
     */
    @Throws(IOException::class)
    fun open(
        timeoutMs: Int,
        onSocketCreated: ((Closeable) -> Unit)? = null,
    ): Session {
        val tcpSocket = Socket()
        // M23：握手开始前就把 TCP socket 交调用方登记——取消/页面销毁
        // 时 close 掉它，阻塞中的 connect/read 立即抛错；此前只在
        // ASSOCIATE 成功、通道建成后才登记，握手期取消覆盖不到，
        // 协程要熬满超时才停。
        onSocketCreated?.invoke(tcpSocket)
        try {
            // timeoutMs 是整段预算（connect + 握手 + ASSOCIATE），不是
            // per-read 上限：慢滴流也拖不过 deadline（247 H2 同款）。
            val deadlineAt = System.currentTimeMillis() + timeoutMs
            fun remainingMs(): Int {
                val remaining = deadlineAt - System.currentTimeMillis()
                if (remaining <= 0) throw SocketTimeoutException("SOCKS associate deadline")
                return remaining.toInt().coerceAtLeast(1)
            }
            tcpSocket.connect(
                InetSocketAddress("127.0.0.1", DataStore.mixedPort),
                remainingMs(),
            )
            val input = tcpSocket.getInputStream()
            val output = tcpSocket.getOutputStream()
            greetingAuth(input, output) { tcpSocket.soTimeout = remainingMs() }
            val relay = udpAssociate(input, output) { tcpSocket.soTimeout = remainingMs() }
            if (relay.port == 0) throw IOException("SOCKS UDP associate bad relay port")
            // 有的服务端 BND.ADDR 回 0.0.0.0（意为本机），照字面发
            // UDP 会发去无路由地址；mixed 入站就在本机，改写回环。
            val usableRelay = if (relay.address?.isAnyLocalAddress == true) {
                InetSocketAddress(InetAddress.getByName("127.0.0.1"), relay.port)
            } else {
                relay
            }
            return Session(tcpSocket, usableRelay)
        } catch (e: Exception) {
            try {
                tcpSocket.close()
            } catch (_: IOException) {
            }
            throw e
        }
    }

    /**
     * 拆 relay 回包的 SOCKS5 UDP 头。分片包、头截断、ATYP 不认都返回 null
     * （不是我们要的包，调用方继续等，不当响应计数）。
     */
    fun unwrap(data: ByteArray, length: Int): Unwrapped? {
        if (length < 4 || length > data.size) return null
        // RSV 两字节须为 0（M24），分片包不处理。
        if (data[0] != 0.toByte() || data[1] != 0.toByte() || data[2] != 0.toByte()) return null
        var off = 3 // RSV(2) + FRAG(1)
        val atyp = data[off++].toInt() and 0xFF
        val host: String = when (atyp) {
            0x01 -> {
                if (off + 4 > length) return null
                val addr = data.copyOfRange(off, off + 4)
                off += 4
                InetAddress.getByAddress(addr).hostAddress ?: return null
            }
            0x03 -> {
                if (off >= length) return null
                val len = data[off++].toInt() and 0xFF
                if (off + len > length) return null
                val name = data.copyOfRange(off, off + len).toString(Charsets.UTF_8)
                off += len
                name
            }
            0x04 -> {
                if (off + 16 > length) return null
                val addr = data.copyOfRange(off, off + 16)
                off += 16
                InetAddress.getByAddress(addr).hostAddress ?: return null
            }
            else -> return null
        }
        if (off + 2 > length) return null
        val port = ((data[off].toInt() and 0xFF) shl 8) or (data[off + 1].toInt() and 0xFF)
        off += 2
        if (off >= length) return null // 空载荷不是应答
        return Unwrapped(host, port, data.copyOfRange(off, length))
    }

    /**
     * SOCKS5 握手：照 Socks5Tunnel.connect 的写法抄（有认证报两种方式、无认证
     * 只报无认证；账号密码与生成配置的是同一份，不会错配）。两处改了同一份
     * 逻辑时要一起改。
     */
    private fun greetingAuth(input: InputStream, output: OutputStream, arm: () -> Unit) {
        val auth = DataStore.localProxyAuthEnabled
        if (auth) {
            output.write(byteArrayOf(0x05, 0x02, 0x00, 0x02))
        } else {
            output.write(byteArrayOf(0x05, 0x01, 0x00))
        }
        output.flush()
        val version = readByteOrThrow(input, arm)
        val method = readByteOrThrow(input, arm)
        if (version != 0x05) throw IOException("SOCKS bad version: $version")
        when (method) {
            0x00 -> Unit // 无认证
            0x02 -> {
                if (!auth) throw IOException("SOCKS server requires auth")
                val user = DataStore.mixedInboundUser.toByteArray(Charsets.UTF_8)
                val pass = DataStore.mixedInboundPass.toByteArray(Charsets.UTF_8)
                // RFC 1929 长度字段一字节，超长截断会把握手打坏，明示失败。
                if (user.size > 255 || pass.size > 255) {
                    throw IOException("SOCKS credentials too long")
                }
                val authReq = ByteArrayOutputStream().apply {
                    write(0x01)
                    write(user.size)
                    write(user)
                    write(pass.size)
                    write(pass)
                }
                output.write(authReq.toByteArray())
                output.flush()
                val authVersion = readByteOrThrow(input, arm)
                val status = readByteOrThrow(input, arm)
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
    private fun udpAssociate(
        input: InputStream,
        output: OutputStream,
        arm: () -> Unit,
    ): InetSocketAddress {
        output.write(byteArrayOf(0x05, 0x03, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00))
        output.flush()
        val replyVersion = readByteOrThrow(input, arm)
        val reply = readByteOrThrow(input, arm)
        if (replyVersion != 0x05 || reply != 0x00) {
            throw IOException("SOCKS UDP associate failed: $reply")
        }
        readByteOrThrow(input, arm) // RSV
        return when (val addressType = readByteOrThrow(input, arm)) {
            0x01 -> {
                val addr = ByteArray(4).also { readFully(input, it, arm) }
                val port = (readByteOrThrow(input, arm) shl 8) or readByteOrThrow(input, arm)
                InetSocketAddress(InetAddress.getByAddress(addr), port)
            }
            0x03 -> {
                val length = readByteOrThrow(input, arm)
                val host = ByteArray(length).also { readFully(input, it, arm) }
                    .toString(Charsets.UTF_8)
                val port = (readByteOrThrow(input, arm) shl 8) or readByteOrThrow(input, arm)
                InetSocketAddress(host, port)
            }
            0x04 -> {
                val addr = ByteArray(16).also { readFully(input, it, arm) }
                val port = (readByteOrThrow(input, arm) shl 8) or readByteOrThrow(input, arm)
                InetSocketAddress(InetAddress.getByAddress(addr), port)
            }
            else -> throw IOException("SOCKS bad address type: $addressType")
        }
    }

    private fun readByteOrThrow(input: InputStream, arm: () -> Unit): Int {
        arm()
        val b = input.read()
        if (b < 0) throw IOException("SOCKS unexpected EOF")
        return b
    }

    private fun readFully(input: InputStream, buf: ByteArray, arm: () -> Unit) {
        var off = 0
        while (off < buf.size) {
            arm()
            val n = input.read(buf, off, buf.size - off)
            if (n < 0) throw IOException("SOCKS unexpected EOF")
            off += n
        }
    }
}
