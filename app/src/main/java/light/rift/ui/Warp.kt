package light.rift.ui

import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import light.rift.R
import light.rift.database.DataStore
import light.rift.database.GroupManager
import light.rift.database.ProfileManager
import light.rift.database.ProxyEntity
import light.rift.fmt.wireguard.WireGuardBean
import libcore.Libcore
import light.rift.ktx.Logs
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import kotlin.random.Random

/**
 * WARP 一键（2026-12-21 批）：向 Cloudflare 注册免费账户生成
 * WireGuard 节点 + endpoint 优选扫描 + WARP+ license 自备绑定。
 * 注册/绑定/握手包构造在 libcore/warp.go（wgcf 现行常量，TLS
 * 指纹模仿官方 Android 客户端）；常量集中在此，API 变更时改
 * 这里跟 wgcf 同步。错误靠 Go 侧前缀分类明示，不回显凭据。
 */
object Warp {

    // wgcf 现行注册常量（v2.3.x）：路径版本、UA、CF-Client-Version
    // 三者必须同代，2026 年已变两次、每次打挂一片客户端。
    private const val API_VERSION = "v0a5641"
    private const val USER_AGENT = "1.1.1.1/6.38.9-5641 (Android 16.0.0)"
    private const val CLIENT_VERSION = "a-6.38.9-5641"

    private val DEFAULT_PORTS = listOf(2408, 500, 1701, 4500)

    // endpoint 优选网段池（借勇哥 warp-yg 的池子）：v4 三段 +
    // 188.114.96–99，随机抽样握手测速。
    private val V4_POOLS = listOf(
        "162.159.192.", "162.159.193.", "162.159.195.",
        "188.114.96.", "188.114.97.", "188.114.98.", "188.114.99.",
    )

    private const val FALLBACK_ENDPOINT = "162.159.193.10"
    private const val FALLBACK_PORT = 1701
    private const val SCAN_CANDIDATES = 100
    private const val SCAN_PARALLEL = 20
    private const val SCAN_TIMEOUT_MS = 900

    /** 失败分类 → 文案资源。Go 侧错误前缀约定见 libcore/warp.go。 */
    fun errorMessageRes(e: Throwable): Int {
        val msg = e.message ?: ""
        return when {
            msg.startsWith("warp_rate_limited") -> R.string.warp_error_rate_limited
            msg.startsWith("warp_network") -> R.string.warp_error_network
            else -> R.string.warp_error_api
        }
    }

    /**
     * 一键生成：注册 → 优选扫描（扫不到用注册给的 endpoint/
     * 兜底，不让生成失败）→ 落未分组 → 存注册元数据。
     * 返回节点与是否扫到可用 endpoint。
     */
    suspend fun createProfile(): Pair<ProxyEntity, Boolean> =
        withContext(Dispatchers.IO) {
            val json = Libcore.warpRegister(
                API_VERSION, USER_AGENT, CLIENT_VERSION,
                Build.MODEL ?: "Android",
            )
            val reg = JSONObject(json)
            val ports = reg.optJSONArray("ports")?.let { arr ->
                (0 until arr.length()).map { arr.optInt(it) }.filter { it > 0 }
            }?.takeIf { it.isNotEmpty() } ?: DEFAULT_PORTS
            val bean = WireGuardBean().apply {
                name = "WARP"
                privateKey = reg.getString("private_key")
                peerPublicKey = reg.getString("peer_public_key")
                reserved = reg.getString("client_id")
                localAddress = listOf(
                    reg.optString("address_v4"), reg.optString("address_v6"),
                ).filter { it.isNotBlank() }.joinToString("\n")
                mtu = 1280
                serverAddress = reg.optString("endpoint_v4")
                    .ifBlank { FALLBACK_ENDPOINT }
                serverPort = ports.first()
            }
            val scanned = scanEndpoint(bean, ports)
            if (scanned != null) {
                bean.serverAddress = scanned.first
                bean.serverPort = scanned.second
            }
            val group = GroupManager.ensureUngroupedGroup()
            val profile = ProfileManager.createProfile(group.id, bean)
            val meta = JSONObject()
                .put("device_id", reg.getString("device_id"))
                .put("token", reg.getString("token"))
                .put("license_bound", false)
            DataStore.setWarpMeta(profile.id, meta.toString())
            profile to (scanned != null)
        }

    /** 节点菜单「重新优选 endpoint」：换网络后重扫，扫到才写回。 */
    suspend fun rescanProfile(profile: ProxyEntity): Boolean =
        withContext(Dispatchers.IO) {
            val bean = profile.requireBean() as? WireGuardBean
                ?: return@withContext false
            val scanned = scanEndpoint(bean, DEFAULT_PORTS)
                ?: return@withContext false
            bean.serverAddress = scanned.first
            bean.serverPort = scanned.second
            profile.putBean(bean)
            ProfileManager.updateProfile(profile)
            true
        }

    /** WARP+ license 自备绑定：只绑用户自己的 license，不落盘。 */
    suspend fun bindLicense(profile: ProxyEntity, license: String): Boolean =
        withContext(Dispatchers.IO) {
            val metaJson = DataStore.warpMeta(profile.id)
                ?: throw IllegalStateException("warp_api: no warp meta")
            val meta = JSONObject(metaJson)
            val result = JSONObject(
                Libcore.warpBindLicense(
                    API_VERSION, USER_AGENT, CLIENT_VERSION,
                    meta.getString("device_id"), meta.getString("token"),
                    license.trim(),
                )
            )
            val plus = result.optBoolean("warp_plus", false)
            if (plus) {
                meta.put("license_bound", true)
                DataStore.setWarpMeta(profile.id, meta.toString())
            }
            plus
        }

    fun hasMeta(profileId: Long): Boolean = DataStore.warpMeta(profileId) != null

    /**
     * endpoint 优选：随机抽 [SCAN_CANDIDATES] 个候选 IP × 端口
     * 轮换，并行发 WG handshake initiation（直连绑底层网络，
     * 同 UdpProbe 口径，不串 TUN），收到 handshake response
     * （type 2）或 cookie reply（type 3）即通，取 RTT 最小。
     * 全不通返回 null，调用方明示/兜底，不假报成功。
     */
    private suspend fun scanEndpoint(
        bean: WireGuardBean,
        ports: List<Int>,
    ): Pair<String, Int>? {
        val packet = try {
            Libcore.warpBuildInitiation(
                bean.privateKey, bean.peerPublicKey, bean.reserved,
            )
        } catch (e: Exception) {
            Logs.w(e)
            return null
        }
        val underlying = UdpProbe.underlyingNetwork()
        val candidates = (0 until SCAN_CANDIDATES).map { i ->
            val pool = V4_POOLS[Random.nextInt(V4_POOLS.size)]
            val ip = pool + Random.nextInt(1, 255)
            ip to ports[i % ports.size]
        }.distinct()
        val results = coroutineScope {
            candidates.chunked(SCAN_PARALLEL).flatMap { batch ->
                batch.map { (ip, port) ->
                    async(Dispatchers.IO) {
                        probeEndpoint(packet, ip, port, underlying)
                            ?.let { rtt -> Triple(ip, port, rtt) }
                    }
                }.awaitAll()
            }
        }
        return results.filterNotNull().minByOrNull { it.third }
            ?.let { it.first to it.second }
    }

    private fun probeEndpoint(
        packet: ByteArray,
        ip: String,
        port: Int,
        underlying: android.net.Network?,
    ): Long? {
        var socket: DatagramSocket? = null
        return try {
            socket = DatagramSocket()
            if (!UdpProbe.bindToUnderlying(socket, underlying)) return null
            socket.soTimeout = SCAN_TIMEOUT_MS
            val address = InetSocketAddress(InetAddress.getByName(ip), port)
            val start = System.nanoTime()
            socket.send(DatagramPacket(packet, packet.size, address))
            val buf = ByteArray(256)
            val reply = DatagramPacket(buf, buf.size)
            socket.receive(reply)
            val type = if (reply.length > 0) buf[0].toInt() else -1
            if (type == 2 || type == 3) {
                (System.nanoTime() - start) / 1_000_000
            } else {
                null
            }
        } catch (e: SocketTimeoutException) {
            null
        } catch (e: Exception) {
            null
        } finally {
            socket?.close()
        }
    }
}
