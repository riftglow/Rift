package light.rift.bg

import android.net.Network
import android.os.Build
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SNIHostName
import javax.net.ssl.SNIServerName
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.HttpsURLConnection
import light.rift.IPv6Mode
import light.rift.RiftApp
import light.rift.database.DataStore
import light.rift.ktx.isIpAddress
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * 301 根源修复：TCP 测速解析与核心同源。
 *
 * 核心拨号解析节点域名走 default_domain_resolver=dns-direct
 * （默认 DoH 223.5.5.5 直连；配了按节点 DNS 的走 dns-node-<id>），
 * 而 TCP 测速旧路走底层网络系统 DNS——两边给的 IP 不同：系统
 * DNS 给就近 CDN 边缘（个位数 ms 假低）或解析失败/死 IP（可用
 * 节点标超时）。同行 NekoBox/husi/OwnBox 都是系统 DNS 同一毛病，
 * Throne 干脆删了 TCPing；Rift 保留 TCP，就把解析对齐核心：
 * 经底层网络直连查用户直连 DNS / 按节点 DNS，不回退系统 DNS
 * （回退把假低带回来），解析失败落未知（301 口径）。
 * 支持 https/http(DoH)、udp/裸地址、tcp、tls(DoT)、local；
 * h3/quic 无客户端实现，落未知不冒充。
 */
object CoreDnsResolver {

    private const val TYPE_A = 1
    private const val TYPE_AAAA = 28
    private const val CACHE_TTL_MS = 60_000L

    private data class CacheEntry(val addresses: List<String>, val atMs: Long)
    private val cache = ConcurrentHashMap<String, CacheEntry>()

    @Volatile
    private var dohClient: OkHttpClient? = null

    @Volatile
    private var dohNetwork: Network? = null

    /** 选解析服务器：按节点 DNS 优先，否则直连 DNS 第一行。 */
    fun chooseServer(nodeDnsServer: String, directDns: String): String {
        val node = nodeDnsServer.trim()
        if (node.isNotEmpty() && !node.startsWith("#")) return node
        return directDns.lineSequence().map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
            ?: "https://223.5.5.5/dns-query"
    }

    /** 查询类型顺序：与核心 domain_strategy 对齐（默认 ipv4_only）。 */
    fun queryTypes(ipv6Mode: Int): List<Int> = when (ipv6Mode) {
        IPv6Mode.ONLY -> listOf(TYPE_AAAA)
        IPv6Mode.PREFER -> listOf(TYPE_AAAA, TYPE_A)
        IPv6Mode.ENABLE -> listOf(TYPE_A, TYPE_AAAA)
        else -> listOf(TYPE_A)
    }

    /**
     * 解析 [domain] 为 IP 列表（已按策略排序）。抛异常=解析失败，
     * 调用方落未知。阻塞调用，须在 TestDnsResolver 预算池里跑。
     */
    fun resolve(nodeDnsServer: String, domain: String): List<String> {
        val server = chooseServer(nodeDnsServer, DataStore.directDns)
        val types = queryTypes(DataStore.ipv6Mode)
        val key = "$server|$domain|${types.joinToString(",")}"
        cache[key]?.let {
            if (System.currentTimeMillis() - it.atMs < CACHE_TTL_MS) {
                return it.addresses
            }
        }
        val out = mutableListOf<String>()
        var lastError: Exception? = null
        for (type in types) {
            try {
                // 两家族都查、按策略序合并，拨号错峰回退，
                // 与核心 prefer_ipv4/ipv6 一致。
                out += query(server, domain, type)
            } catch (e: Exception) {
                lastError = e
            }
        }
        if (out.isEmpty()) {
            throw lastError ?: IllegalStateException("no address for $domain")
        }
        val result = out.distinct()
        cache[key] = CacheEntry(result, System.currentTimeMillis())
        return result
    }

    private fun query(server: String, domain: String, type: Int): List<String> {
        val trimmed = server.trim()
        if (trimmed == "local" || trimmed == "hosts") {
            // 核心 dns-local 就是系统解析，同源照走。
            return (RiftApp.underlyingNetwork?.getAllByName(domain)
                ?: InetAddress.getAllByName(domain))
                .filterNotNull().mapNotNull { it.hostAddress }
                .filter { (type == TYPE_AAAA) == it.contains(':') }
        }
        val wire = DnsWire.encodeQuery(domain, type)
        val response = when {
            trimmed.startsWith("https://", true) ||
                trimmed.startsWith("http://", true) -> dohQuery(trimmed, wire)
            trimmed.startsWith("tls://", true) ->
                streamQuery(trimmed, 853, wire, tls = true)
            trimmed.startsWith("tcp://", true) ->
                streamQuery(trimmed, 53, wire, tls = false)
            trimmed.startsWith("h3://", true) ||
                trimmed.startsWith("quic://", true) ->
                throw IllegalStateException("unsupported DNS transport: $trimmed")
            else -> {
                val resp = udpQuery(trimmed, wire)
                // TC 截断：改 TCP 重查，与核心一致。
                if (resp.size >= 3 && resp[2].toInt() and 0x02 != 0) {
                    streamQuery(trimmed, 53, wire, tls = false)
                } else {
                    resp
                }
            }
        }
        return DnsWire.decodeAnswers(response, type)
    }

    private fun dohQuery(rawUrl: String, wire: ByteArray): ByteArray {
        // 与核心一致：http 当 https 下发，无 path 补 /dns-query。
        var url = rawUrl
        if (url.startsWith("http://", true)) {
            url = "https://" + url.substring(7)
        }
        val uri = runCatching { URI(url) }.getOrNull()
        if (uri != null && uri.rawPath.isNullOrEmpty()) {
            url = url.trimEnd('/') + "/dns-query"
        }
        val network = RiftApp.underlyingNetwork
        val client = synchronized(this) {
            val existing = dohClient
            if (existing != null && dohNetwork == network) {
                existing
            } else {
                OkHttpClient.Builder()
                    .connectTimeout(1400, TimeUnit.MILLISECONDS)
                    .readTimeout(1400, TimeUnit.MILLISECONDS)
                    .apply {
                        if (network != null) socketFactory(network.socketFactory)
                    }
                    .build().also {
                        dohClient = it
                        dohNetwork = network
                    }
            }
        }
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/dns-message")
            .post(wire.toRequestBody("application/dns-message".toMediaType()))
            .build()
        client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("DoH HTTP ${resp.code}")
            }
            return resp.body?.bytes()
                ?: throw IllegalStateException("DoH empty body")
        }
    }

    internal fun serverHostPort(server: String, defaultPort: Int): Pair<String, Int> {
        val raw = server.substringAfter("://", server).substringBefore("/")
        // 裸 IPv6（无括号无端口）：整串就是 host。
        if (raw.count { it == ':' } >= 2 && !raw.startsWith("[")) {
            return raw to defaultPort
        }
        val uri = runCatching { URI("dns://$raw") }.getOrNull()
        val host = uri?.host ?: raw.substringBefore(":").trim('[', ']')
        val port = uri?.port?.takeIf { it in 1..65535 } ?: defaultPort
        return host to port
    }

    private fun serverAddress(host: String, port: Int): InetSocketAddress {
        val ip = if (host.isIpAddress()) {
            InetAddress.getByName(host)
        } else {
            // DNS 服务器自身是域名时核心用 dns-local 解，同路。
            (RiftApp.underlyingNetwork?.getAllByName(host)
                ?: InetAddress.getAllByName(host)).firstOrNull()
                ?: throw IllegalStateException("cannot resolve DNS server $host")
        }
        return InetSocketAddress(ip, port)
    }

    private fun bindUnderlying(socket: Socket) {
        val network = RiftApp.underlyingNetwork ?: return
        if (Build.VERSION.SDK_INT >= 23) {
            runCatching { network.bindSocket(socket) }
        }
    }

    private fun udpQuery(server: String, wire: ByteArray): ByteArray {
        val (host, port) = serverHostPort(server, 53)
        val target = serverAddress(host, port)
        DatagramSocket().use { socket ->
            val network = RiftApp.underlyingNetwork
            if (network != null && Build.VERSION.SDK_INT >= 23) {
                runCatching { network.bindSocket(socket) }
            }
            socket.soTimeout = 1400
            socket.connect(target)
            socket.send(DatagramPacket(wire, wire.size, target))
            val buf = ByteArray(4096)
            val packet = DatagramPacket(buf, buf.size)
            socket.receive(packet)
            return buf.copyOf(packet.length)
        }
    }

    private fun streamQuery(
        server: String,
        defaultPort: Int,
        wire: ByteArray,
        tls: Boolean,
    ): ByteArray {
        val (host, port) = serverHostPort(server, defaultPort)
        val target = serverAddress(host, port)
        val plain = Socket()
        bindUnderlying(plain)
        plain.connect(target, 1400)
        val socket: Socket = if (tls) {
            try {
                val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
                val ssl = factory.createSocket(plain, host, port, true) as SSLSocket
                // 握手前设超时，防对端不回 ServerHello 永久占名额。
                ssl.soTimeout = 1400
                if (Build.VERSION.SDK_INT >= 24) {
                    ssl.sslParameters = SSLParameters().apply {
                        if (!host.isIpAddress()) {
                            serverNames =
                                mutableListOf<SNIServerName>(SNIHostName(host))
                        }
                        endpointIdentificationAlgorithm = "HTTPS"
                        if (Build.VERSION.SDK_INT >= 29) {
                            applicationProtocols = arrayOf("dot")
                        }
                    }
                }
                ssl.startHandshake()
                if (Build.VERSION.SDK_INT < 24 &&
                    !HttpsURLConnection.getDefaultHostnameVerifier()
                        .verify(host, ssl.session)
                ) {
                    ssl.close()
                    throw SSLPeerUnverifiedException(
                        "hostname verification failed: $host"
                    )
                }
                ssl
            } catch (e: Exception) {
                runCatching { plain.close() }
                throw e
            }
        } else {
            plain
        }
        socket.use {
            it.soTimeout = 1400
            val out = DataOutputStream(it.getOutputStream())
            out.writeShort(wire.size)
            out.write(wire)
            out.flush()
            val input = DataInputStream(it.getInputStream())
            val len = input.readUnsignedShort()
            val buf = ByteArray(len)
            input.readFully(buf)
            return buf
        }
    }
}

/** DNS wire 编解码（纯逻辑可单测）：只查 A/AAAA，解答案段地址。 */
internal object DnsWire {

    fun encodeQuery(domain: String, type: Int, id: Int = 0x5246): ByteArray {
        val out = ByteArrayOutputStream()
        fun short(v: Int) {
            out.write(v shr 8 and 0xFF)
            out.write(v and 0xFF)
        }
        short(id)
        short(0x0100) // RD
        short(1) // QDCOUNT
        short(0)
        short(0)
        short(1) // ARCOUNT: EDNS0 OPT，避免 UDP 512 截断
        for (label in domain.trimEnd('.').split('.')) {
            val bytes = label.toByteArray(Charsets.UTF_8)
            require(bytes.size in 1..63) { "invalid DNS label" }
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0)
        short(type)
        short(1) // IN
        out.write(0) // OPT root name
        short(41) // OPT
        short(1232) // UDP payload size
        short(0); short(0) // TTL
        short(0) // RDLEN
        return out.toByteArray()
    }

    fun decodeAnswers(response: ByteArray, type: Int): List<String> {
        require(response.size >= 12) { "short DNS response" }
        fun u16(off: Int): Int =
            (response[off].toInt() and 0xFF shl 8) or (response[off + 1].toInt() and 0xFF)
        val rcode = response[3].toInt() and 0x0F
        require(rcode == 0) { "DNS rcode $rcode" }
        val qd = u16(4)
        val an = u16(6)
        var off = 12
        fun skipName(start: Int): Int {
            var i = start
            while (i < response.size) {
                val len = response[i].toInt() and 0xFF
                if (len == 0) return i + 1
                if (len and 0xC0 == 0xC0) return i + 2
                i += 1 + len
            }
            throw IllegalStateException("truncated DNS name")
        }
        repeat(qd) {
            off = skipName(off) + 4
        }
        val out = mutableListOf<String>()
        repeat(an) {
            off = skipName(off)
            require(off + 10 <= response.size) { "truncated DNS answer" }
            val rtype = u16(off)
            val rdlen = u16(off + 8)
            val rdata = off + 10
            require(rdata + rdlen <= response.size) { "truncated DNS rdata" }
            if (rtype == type && (rdlen == 4 || rdlen == 16)) {
                val addr = InetAddress.getByAddress(
                    response.copyOfRange(rdata, rdata + rdlen)
                ).hostAddress
                if (addr != null) out += addr
            }
            off = rdata + rdlen
        }
        return out
    }
}
