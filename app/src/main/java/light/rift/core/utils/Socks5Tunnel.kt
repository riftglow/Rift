package light.rift.core.utils

import android.os.Build
import android.os.Looper
import android.os.SystemClock
import light.rift.database.DataStore
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * 手动 SOCKS5 隧道（0.2.29 -27）：
 * -26 的三处 OkHttp 诊断（URL 检查、流媒体解锁、出口测速）连着 VPN 时全灭，
 * 报错都是 "SOCKS : authentication failed"。根因：安卓的 SocksSocketImpl
 * 根本不认 java.net.socks.username / java.net.socks.password 这两个系统属性
 * （Android 28 源码的 authenticate() 只试 Authenticator，拿不到就用 user.name
 * 加空密码——等于拿错账号去认证，服务端必然拒绝；桌面 OpenJDK 才读这俩属性）。
 * 同一份账号密码走 libcore 的 Go 握手（TrySocks5Auth）就能通，实锤是这条路的问题。
 * 所以这三处不再走 OkHttp + 系统属性，改走这里的手动握手：直连 TCP 到
 * 127.0.0.1:mixedPort，自己发 greeting、RFC 1929 账号密码、CONNECT，拿到
 * 已连通的 socket 再包 TLS、发 HTTP。账号密码直接来自 DataStore，与生成
 * 配置的是同一份（ConfigBuilder 的 users），不会错配。
 * VPN 没连时直接连目标，不经过代理。
 */
object Socks5Tunnel {

    private const val CHROME_UA =
        "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

    /** 三段耗时：连接 / TLS / HTTP（只读状态行）。 */
    data class HttpsResult(
        val statusCode: Int,
        val connectMs: Long,
        val tlsMs: Long,
        val httpMs: Long,
    )

    /**
     * 活跃 socket 注册表（247 审核 H3）：诊断取消时逐个 close，
     * 阻塞中的 read 立即抛错退出，不靠 soTimeout 慢慢熬。调用方
     * 自己关掉的 socket 留在表里，下次 connect/close 时清掉
     * 已关闭的，不无限长。closeActiveSockets 会波及同时在跑的
     * 其它隧道探测（URL 检查等），它们会报错、可重测——比取消
     * 后线程与连接在后台空跑到超时好。
     */
    private val activeSockets: MutableSet<Socket> =
        java.util.Collections.newSetFromMap(ConcurrentHashMap())

    private fun register(socket: Socket) {
        activeSockets.removeAll { it.isClosed }
        activeSockets.add(socket)
    }

    fun closeActiveSockets() {
        // 272 真机闪退：诊断页 onDestroy 在主线程调这里，SSLSocket
        // close 会 drain 待发队列（发 close_notify），主线程网络
        // 操作被 StrictMode 抛 NetworkOnMainThreadException——它
        // 不是 IOException，旧 catch 兜不住，整个进程崩。主线程
        // 调用时转后台线程关（仍是立即关，阻塞 read 随即抛错）；
        // catch 放宽到 Exception，关 socket 失败绝不带崩调用方。
        if (Looper.myLooper() == Looper.getMainLooper()) {
            Thread({ closeActiveSocketsNow() }, "socks5-close").apply {
                isDaemon = true
                start()
            }
        } else {
            closeActiveSocketsNow()
        }
    }

    private fun closeActiveSocketsNow() {
        for (socket in activeSockets) {
            try { socket.close() } catch (_: Exception) { }
        }
        activeSockets.removeAll { it.isClosed }
    }

    /**
     * 绝对 deadline（247 审核 H2）：timeoutMs 是整段预算，不是
     * per-read 上限。每次 read 前按剩余时间重设 soTimeout，
     * 慢滴流（每读都有数据、就是不结束）也拖不过 deadline。
     */
    class Deadline(timeoutMs: Int) {
        private val endAt = SystemClock.elapsedRealtime() + timeoutMs
        private val perReadCap = timeoutMs

        fun remainingMs(): Long = endAt - SystemClock.elapsedRealtime()

        @Throws(IOException::class)
        fun arm(socket: Socket) {
            val remaining = remainingMs()
            if (remaining <= 0) throw SocketTimeoutException("deadline exceeded")
            socket.soTimeout = minOf(perReadCap.toLong(), remaining)
                .toInt().coerceAtLeast(1)
        }

        @Throws(IOException::class)
        fun connectTimeoutMs(): Int {
            val remaining = remainingMs()
            if (remaining <= 0) throw SocketTimeoutException("deadline exceeded")
            return minOf(perReadCap.toLong(), remaining).toInt().coerceAtLeast(1)
        }
    }

    /**
     * 连到 host:port。VPN 连着时走本地 mixed 入站 SOCKS5（带认证），
     * 否则直连。返回已连通的 TCP socket（握手已完成）。
     * [timeoutMs] 是整段绝对预算（连接 + SOCKS 握手）。
     */
    @Throws(IOException::class)
    fun connect(host: String, port: Int, timeoutMs: Int = 10000): Socket =
        connect(host, port, Deadline(timeoutMs))

    @Throws(IOException::class)
    fun connect(host: String, port: Int, deadline: Deadline): Socket {
        if (!DataStore.serviceState.connected) {
            val direct = Socket()
            register(direct)
            try {
                direct.connect(InetSocketAddress(host, port), deadline.connectTimeoutMs())
                deadline.arm(direct)
            } catch (e: IOException) {
                // connect 失败也要关 socket，否则每次失败都漏一个。
                try { direct.close() } catch (_: IOException) { }
                throw e
            }
            return direct
        }
        // 握手任一步失败都要关 socket：socks5 握手 throw 的地方有 6 处，
        // 之前只在成功时返回，失败路径全漏 socket。
        val socket = Socket()
        register(socket)
        try {
            socket.connect(
                InetSocketAddress("127.0.0.1", DataStore.mixedPort),
                deadline.connectTimeoutMs(),
            )
            val input = socket.getInputStream()
            val output = socket.getOutputStream()
            fun readByte(): Int {
                deadline.arm(socket)
                return input.read()
            }
            val auth = DataStore.localProxyAuthEnabled
            // greeting：有认证就同时报无认证和账号密码两种方式，没认证只报无认证。
            if (auth) {
                output.write(byteArrayOf(0x05, 0x02, 0x00, 0x02))
            } else {
                output.write(byteArrayOf(0x05, 0x01, 0x00))
            }
            output.flush()
            val version = readByte()
            val method = readByte()
            if (version != 0x05) throw IOException("SOCKS bad version: $version")
            when (method) {
                0x00 -> Unit // 无认证，直接发 CONNECT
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
                    val authVersion = readByte()
                    val status = readByte()
                    if (authVersion != 0x01 || status != 0x00) {
                        throw IOException("SOCKS authentication failed")
                    }
                }
                else -> throw IOException("SOCKS no acceptable methods: $method")
            }
            // CONNECT：域名形式（ATYP 0x03），让节点侧解析域名。
            val hostBytes = host.toByteArray(Charsets.UTF_8)
            val connectReq = ByteArrayOutputStream().apply {
                write(0x05)
                write(0x01)
                write(0x00)
                write(0x03)
                write(hostBytes.size)
                write(hostBytes)
                write(port shr 8)
                write(port and 0xFF)
            }
            output.write(connectReq.toByteArray())
            output.flush()
            val replyVersion = readByte()
            val reply = readByte()
            if (replyVersion != 0x05 || reply != 0x00) {
                throw IOException("SOCKS connect failed: $reply")
            }
            readByte() // RSV
            when (val addressType = readByte()) {
                0x01 -> repeat(4) { readByte() }
                0x03 -> {
                    val length = readByte()
                    if (length < 0) throw IOException("SOCKS truncated reply")
                    repeat(length) { readByte() }
                }
                0x04 -> repeat(16) { readByte() }
                else -> throw IOException("SOCKS bad address type: $addressType")
            }
            readByte()
            readByte() // BND.PORT
        } catch (e: IOException) {
            try { socket.close() } catch (_: IOException) { }
            throw e
        }
        return socket
    }

    /** 在已连通的 socket 上做 TLS 握手（SNI 取 host）。 */
    @Throws(IOException::class)
    fun startTls(socket: Socket, host: String, port: Int, timeoutMs: Int = 10000): SSLSocket =
        startTls(socket, host, port, Deadline(timeoutMs))

    @Throws(IOException::class)
    fun startTls(socket: Socket, host: String, port: Int, deadline: Deadline): SSLSocket {
        // getDefault() 的声明返回类型是 SocketFactory（没有 4 参那个重载），
        // 必须先转成 SSLSocketFactory 才能调 createSocket(Socket, host, port, autoClose)。
        val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val ssl = factory.createSocket(socket, host, port, true) as SSLSocket
        register(ssl)
        // 主机名校验（247 审核 H4）：createSocket 带 host 只设 SNI，
        // 不验对端证书是否属于 host，出口节点可 MITM 伪造响应。
        // API 24+ 握手前设 endpointIdentificationAlgorithm，握手时按
        // HTTPS 规则验主机名，证书不对名直接握手失败；该 setter 是
        // API 24 才有的，minSdk 21 的老设备调了会 NoSuchMethodError，
        // 21–23 改握手后用默认 HostnameVerifier 手工验 session。
        if (Build.VERSION.SDK_INT >= 24) {
            val params = ssl.sslParameters
            params.endpointIdentificationAlgorithm = "HTTPS"
            ssl.sslParameters = params
        }
        deadline.arm(ssl)
        ssl.startHandshake()
        if (Build.VERSION.SDK_INT < 24 &&
            !HttpsURLConnection.getDefaultHostnameVerifier().verify(host, ssl.session)
        ) {
            try { ssl.close() } catch (_: IOException) { }
            throw SSLPeerUnverifiedException("hostname verification failed: $host")
        }
        return ssl
    }

    /** 发 GET，只读状态行，返回状态码（不读 body，用完直接关 socket）。 */
    @Throws(IOException::class)
    fun getStatus(sslSocket: SSLSocket, host: String, path: String): Int =
        getStatus(sslSocket, host, path, Deadline(10000))

    @Throws(IOException::class)
    fun getStatus(
        sslSocket: SSLSocket, host: String, path: String, deadline: Deadline,
    ): Int {
        val output = sslSocket.outputStream
        output.write(
            ("GET $path HTTP/1.1\r\nHost: $host\r\nUser-Agent: $CHROME_UA\r\nConnection: close\r\n\r\n")
                .toByteArray(Charsets.UTF_8)
        )
        output.flush()
        // 逐字节读状态行、每字节重设 soTimeout：BufferedReader
        // 一次 arm 后慢滴流可把状态行拖过 deadline（H2）。
        val statusLine = readLine(sslSocket.inputStream, sslSocket, deadline)
            ?: throw IOException("empty response")
        val parts = statusLine.split(" ")
        return parts.getOrNull(1)?.toIntOrNull()
            ?: throw IOException("bad status line: $statusLine")
    }

    /** 发 GET，读完 body，返回 body 字节数（处理 Content-Length 与 chunked）。 */
    @Throws(IOException::class)
    fun downloadBytes(sslSocket: SSLSocket, host: String, path: String, timeoutMs: Int = 30000): Long {
        val deadline = Deadline(timeoutMs)
        val input = sslSocket.inputStream
        val output = sslSocket.outputStream
        output.write(
            ("GET $path HTTP/1.1\r\nHost: $host\r\nUser-Agent: $CHROME_UA\r\nConnection: close\r\n\r\n")
                .toByteArray(Charsets.UTF_8)
        )
        output.flush()
        val (headers, headersComplete) = readHeaders(input, sslSocket, deadline)
        val statusLine = headers.firstOrNull() ?: throw IOException("empty response")
        if (!headersComplete) throw IOException("truncated response headers")
        val status = statusLine.split(" ").getOrNull(1)?.toIntOrNull()
            ?: throw IOException("bad status line: $statusLine")
        if (status !in 200..299) throw IOException("HTTP $status")
        val headerMap = headers.drop(1).mapNotNull {
            val colon = it.indexOf(':')
            if (colon > 0) it.substring(0, colon).trim().lowercase() to it.substring(colon + 1).trim() else null
        }.toMap()
        if (headerMap["transfer-encoding"]?.contains("chunked") == true) {
            var bytes = 0L
            while (true) {
                val sizeLine = readLine(input, sslSocket, deadline)
                    ?: throw IOException("truncated chunked body")
                val size = sizeLine.substringBefore(';').trim().toLongOrNull(16)
                    ?: throw IOException("bad chunk size: $sizeLine")
                if (size == 0L) {
                    // 尾块：读到空行（trailer 结束）。
                    while (true) {
                        val trailer = readLine(input, sslSocket, deadline)
                            ?: throw IOException("truncated chunked trailer")
                        if (trailer.isEmpty()) break
                    }
                    break
                }
                val got = readExact(input, size, sslSocket, deadline)
                bytes += got
                if (got < size) throw IOException("truncated chunked body")
                readLine(input, sslSocket, deadline) // 块后的 CRLF
                    ?: throw IOException("truncated chunked body")
            }
            return bytes
        }
        val length = headerMap["content-length"]?.toLongOrNull() ?: -1L
        if (length >= 0) {
            val got = readExact(input, length, sslSocket, deadline)
            if (got < length) throw IOException("truncated body")
            return got
        }
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            deadline.arm(sslSocket)
            val n = input.read(buf)
            if (n < 0) break
            total += n
        }
        return total
    }

    /** 一站式：连通 + TLS + GET 状态码，附带三段耗时。整段共用一个 deadline。 */
    @Throws(IOException::class)
    fun httpsGet(host: String, path: String, timeoutMs: Int = 10000): HttpsResult {
        val deadline = Deadline(timeoutMs)
        val connectStart = SystemClock.elapsedRealtime()
        val socket = connect(host, 443, deadline)
        val connectMs = SystemClock.elapsedRealtime() - connectStart
        socket.use {
            val tlsStart = SystemClock.elapsedRealtime()
            val ssl = startTls(it, host, 443, deadline)
            val tlsMs = SystemClock.elapsedRealtime() - tlsStart
            ssl.use { s ->
                val httpStart = SystemClock.elapsedRealtime()
                val code = getStatus(s, host, path, deadline)
                val httpMs = SystemClock.elapsedRealtime() - httpStart
                return HttpsResult(code, connectMs, tlsMs, httpMs)
            }
        }
    }

    /**
     * 状态码 + 限量 body（服务诊断特征串判定用）。
     * [complete] 为 false 表示 body 异常截断（响应头未结束、chunk
     * 解析失败/EOF、Content-Length 未读满、deadline 到期）：截断
     * body 不能当完整响应用，判定层据此报 UNKNOWN（247 H5）。
     * 主动按 maxBytes 截断不算异常——判定层各家都要求正面标记，
     * 标记在上限之外只会判 UNKNOWN，不会误报绿。
     */
    data class HttpsBodyResult(
        val statusCode: Int,
        val body: String,
        val location: String? = null,
        val complete: Boolean = true,
    )

    /**
     * 一站式：连通 + TLS + GET，读至多 [maxBytes] 字节 body。
     * [timeoutMs] 是整段绝对预算。声明 Accept-Encoding: identity，
     * 避免 gzip 后特征串匹配不上；chunked / Content-Length /
     * 关连接三种收尾都处理，超限即截断关 socket。
     */
    @Throws(IOException::class)
    fun httpsGetBody(
        host: String,
        path: String,
        timeoutMs: Int = 5000,
        maxBytes: Int = 256 * 1024,
    ): HttpsBodyResult {
        val deadline = Deadline(timeoutMs)
        val socket = connect(host, 443, deadline)
        socket.use {
            val ssl = startTls(it, host, 443, deadline)
            ssl.use { s ->
                val output = s.outputStream
                output.write(
                    ("GET $path HTTP/1.1\r\nHost: $host\r\nUser-Agent: $CHROME_UA\r\n" +
                        "Accept-Encoding: identity\r\nConnection: close\r\n\r\n")
                        .toByteArray(Charsets.UTF_8)
                )
                output.flush()
                val input = s.inputStream
                val (headers, headersComplete) = readHeaders(input, s, deadline)
                val statusLine = headers.firstOrNull() ?: throw IOException("empty response")
                val status = statusLine.split(" ").getOrNull(1)?.toIntOrNull()
                    ?: throw IOException("bad status line: $statusLine")
                val headerMap = headers.drop(1).mapNotNull { line ->
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        line.substring(0, colon).trim().lowercase() to
                            line.substring(colon + 1).trim()
                    } else null
                }.toMap()
                val bodyBytes = ByteArrayOutputStream()
                var complete = headersComplete
                try {
                    if (headerMap["transfer-encoding"]?.contains("chunked") == true) {
                        while (bodyBytes.size() < maxBytes) {
                            val sizeLine = readLine(input, s, deadline)
                            if (sizeLine == null) { complete = false; break }
                            val size = sizeLine.substringBefore(';').trim()
                                .toLongOrNull(16)
                            if (size == null) { complete = false; break }
                            if (size == 0L) break
                            val want = minOf(size, (maxBytes - bodyBytes.size()).toLong())
                            val chunk = readExactBytes(input, want, s, deadline)
                            bodyBytes.write(chunk)
                            if (chunk.size.toLong() < want) { complete = false; break }
                            if (want < size) break // 主动截断，非异常
                            if (readLine(input, s, deadline) == null) {
                                complete = false; break
                            }
                        }
                    } else {
                        val length = headerMap["content-length"]?.toLongOrNull() ?: -1L
                        if (length >= 0) {
                            val want = minOf(length, maxBytes.toLong())
                            val data = readExactBytes(input, want, s, deadline)
                            bodyBytes.write(data)
                            if (data.size.toLong() < want) complete = false
                        } else {
                            val buf = ByteArray(16 * 1024)
                            while (bodyBytes.size() < maxBytes) {
                                deadline.arm(s)
                                val n = input.read(
                                    buf, 0, minOf(buf.size, maxBytes - bodyBytes.size())
                                )
                                if (n < 0) break
                                bodyBytes.write(buf, 0, n)
                            }
                        }
                    }
                } catch (e: SocketTimeoutException) {
                    // deadline 到期且已拿到状态行：body 截断，交判定层
                    // 报 UNKNOWN，不整单失败也不当完整响应用（H5）。
                    complete = false
                }
                return HttpsBodyResult(
                    status, bodyBytes.toString(Charsets.UTF_8.name()),
                    headerMap["location"], complete,
                )
            }
        }
    }

    /** 读至多 n 字节并返回（对端提前关连接就返回已读到的）。 */
    private fun readExactBytes(
        input: InputStream, n: Long, socket: Socket, deadline: Deadline,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var remaining = n
        while (remaining > 0) {
            deadline.arm(socket)
            val read = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
            if (read < 0) break
            out.write(buf, 0, read)
            remaining -= read
        }
        return out.toByteArray()
    }

    /**
     * 从原始流读响应头（逐字节读到空行），返回每行（不含 CRLF）
     * 与是否正常结束（读到空行才算完整，EOF/超限截断为 false）。
     */
    private fun readHeaders(
        input: InputStream, socket: Socket, deadline: Deadline,
    ): Pair<List<String>, Boolean> {
        val lines = mutableListOf<String>()
        var total = 0
        while (lines.size < 200 && total < 64 * 1024) {
            val line = readLine(input, socket, deadline)
                ?: return lines to false
            if (line.isEmpty()) return lines to true
            total += line.length
            lines.add(line)
        }
        return lines to false
    }

    /** 读一行（以 LF 结束，去掉尾部 CR）；每字节按 deadline 重设 soTimeout。 */
    private fun readLine(
        input: InputStream, socket: Socket, deadline: Deadline,
    ): String? {
        val buf = ByteArrayOutputStream()
        while (true) {
            deadline.arm(socket)
            val b = input.read()
            if (b < 0) return if (buf.size() == 0) null else String(buf.toByteArray(), Charsets.UTF_8)
            if (b == 10) break // LF
            if (b != 13) buf.write(b) // 丢掉 CR
        }
        return String(buf.toByteArray(), Charsets.UTF_8)
    }

    /** 读满 n 字节（丢弃内容，只计数），返回实际读到的字节数。 */
    private fun readExact(
        input: InputStream, n: Long, socket: Socket, deadline: Deadline,
    ): Long {
        val buf = ByteArray(64 * 1024)
        var remaining = n
        var total = 0L
        while (remaining > 0) {
            deadline.arm(socket)
            val want = minOf(buf.size.toLong(), remaining).toInt()
            val read = input.read(buf, 0, want)
            if (read < 0) break
            total += read
            remaining -= read
        }
        return total
    }
}
