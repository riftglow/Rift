package light.rift.ui

import android.os.Build
import kotlinx.coroutines.CancellationException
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
import light.rift.database.RiftDatabase
import light.rift.fmt.wireguard.WarpMetaIdentity
import light.rift.fmt.wireguard.WireGuardBean
import libcore.Libcore
import light.rift.ktx.Logs
import light.rift.ktx.validateBean
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.Collections
import kotlin.random.Random

/**
 * WARP 一键（2026-12-21 批，263 审核修复）：向 Cloudflare 注册
 * 免费账户生成 WireGuard 节点 + endpoint 优选扫描 + WARP+
 * license 自备绑定。注册/绑定/握手包构造在 libcore/warp.go
 * （wgcf v2.3.0 元组：路径版本/UA/CF-Client-Version/ClientHello
 * spec/请求体/头必须同代，改常量与 wgcf 同步）；错误靠 Go 侧
 * 前缀 + 操作分类明示，不回显凭据。注册元数据与节点身份绑定
 * （key_hash，见 WarpMetaIdentity），不进备份。
 */
object Warp {

    // wgcf v2.3.0 注册常量：路径版本、UA、CF-Client-Version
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
    private const val SCAN_CANDIDATES = 100
    private const val SCAN_PARALLEL = 20
    private const val SCAN_TIMEOUT_MS = 900
    private const val RETEST_TOP = 5
    private const val RETEST_ROUNDS = 3

    enum class ScanOutcome { FOUND, NONE, NOT_MEASURED }

    data class CreateResult(
        val profile: ProxyEntity,
        val scan: ScanOutcome,
        val groupName: String,
    )

    data class BindResult(
        val plus: Boolean,
        // 绑定后配置刷新没成（GET 失败/无可用字段/回写失败）：
        // 绑定本身成功，但节点配置可能还是旧的，文案须区分。
        val refreshFailed: Boolean,
        // 刷新回写真改了节点配置（运行中需重连才生效）。
        val configChanged: Boolean,
    )

    private data class ScanHit(val ip: String, val port: Int, val rttMs: Long)

    private data class ScanResult(
        val outcome: ScanOutcome,
        val ip: String = "",
        val port: Int = 0,
    )

    // 扫描 socket 登记：取消时统一 close，阻塞 receive 立即醒。
    private val activeSockets: MutableSet<DatagramSocket> =
        Collections.synchronizedSet(mutableSetOf())

    fun cancelActiveScan() {
        synchronized(activeSockets) {
            activeSockets.toList().forEach { runCatching { it.close() } }
        }
    }

    /** 失败分类 → 文案资源。Go 侧错误前缀约定见 libcore/warp.go。 */
    fun errorMessageRes(e: Throwable): Int {
        val msg = e.message ?: ""
        return when {
            msg.startsWith("warp_rate_limited") -> R.string.warp_error_rate_limited
            msg.startsWith("warp_tls") -> R.string.warp_error_tls
            msg.startsWith("warp_network") -> R.string.warp_error_network
            msg.startsWith("warp_license_invalid") -> R.string.warp_error_license_invalid
            msg.startsWith("warp_registration_invalid") ->
                R.string.warp_error_registration_invalid
            msg.startsWith("warp_api_changed") -> R.string.warp_error_api_changed
            msg.startsWith("warp_meta_mismatch") -> R.string.warp_error_meta_mismatch
            else -> R.string.warp_error_api
        }
    }

    /** 429 的 Retry-After（秒或 HTTP 日期原文），无则 null。 */
    fun retryAfter(e: Throwable): String? =
        Regex("""retry_after=(\S+)""").find(e.message ?: "")
            ?.groupValues?.get(1)

    /**
     * 节点是否有与身份匹配的 WARP 注册元数据（优选/license
     * 入口口径，263 审核 H-C2：只给有 meta 的 WARP 节点）。
     * 身份不符的 meta 当场清除；旧版 meta 无 key_hash 时按
     * 当前节点回填（同机存量；恢复路径已统一清无哈希 meta，
     * 不会把外来身份回填进来）。损坏 meta（非 JSON/缺
     * device_id/token）同样当场清除并判无——以前它也无
     * key_hash、走回填路，回填抛错被吞后仍判有 meta，
     * 优选/license 入口挂着却一用就错。
     */
    fun hasMeta(profile: ProxyEntity): Boolean {
        if (profile.type != ProxyEntity.TYPE_WG) return false
        val metaJson = DataStore.warpMeta(profile.id) ?: return false
        val bean = try {
            profile.requireBean() as? WireGuardBean
        } catch (e: Exception) {
            null
        } ?: return false
        val meta = try {
            JSONObject(metaJson).takeIf {
                WarpMetaIdentity.hasDeviceCredentials(metaJson) &&
                    it.optString("device_id").isNotBlank() &&
                    it.optString("token").isNotBlank()
            }
        } catch (e: Exception) {
            null
        }
        if (meta == null) {
            DataStore.setWarpMeta(profile.id, null)
            return false
        }
        if (WarpMetaIdentity.storedKeyHash(metaJson) == null) {
            runCatching {
                meta.put("key_hash", WarpMetaIdentity.keyHash(bean.privateKey))
                DataStore.setWarpMeta(profile.id, meta.toString())
            }.onFailure { Logs.w(it) }
            return true
        }
        if (!WarpMetaIdentity.matches(metaJson, bean.privateKey)) {
            DataStore.setWarpMeta(profile.id, null)
            return false
        }
        return true
    }

    fun licenseBound(profile: ProxyEntity): Boolean =
        hasMeta(profile) &&
            WarpMetaIdentity.licenseBound(DataStore.warpMeta(profile.id))

    /** 已有的一键 WARP 节点（重复生成先确认用），无则 null。 */
    fun existingWarpProfile(): ProxyEntity? =
        RiftDatabase.proxyDao.getAll().firstOrNull { hasMeta(it) }

    /**
     * 一键生成：注册 → 优选扫描（扫不到/没测成用注册给的
     * endpoint/兜底，不让生成失败，但结果明示区分）→ 落
     * [groupId]（点击时捕获的当前组）→ 存注册元数据。组在
     * 生成期间被删则回退未分组种子组。落库前拼好 meta 并
     * validateBean，meta 写失败删节点清选中，不留半成品
     * （原子补偿）。[isCancelled] 在扫描批次间与落盘前查，
     * 取消抛 CancellationException 且不落盘。
     */
    suspend fun createProfile(
        groupId: Long,
        isCancelled: () -> Boolean = { false },
    ): CreateResult = withContext(Dispatchers.IO) {
        val json = Libcore.warpRegister(
            API_VERSION, USER_AGENT, CLIENT_VERSION,
            // model 形参保留签名，Go 侧用 wgcf 固定元组值。
            Build.MODEL ?: "Android",
        )
        val reg = JSONObject(json)
        val ports = reg.optJSONArray("ports")?.let { arr ->
            (0 until arr.length()).map { arr.optInt(it) }
                .filter { it in 1..65535 }.distinct()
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
            // endpoint 已由 Go 归一裸地址；优先 v4，其次 host，
            // 再 v6，最后兜底。端口取 ports 首个（不用兜底
            // 端口常量与注册端口打架）。
            serverAddress = reg.optString("endpoint_v4")
                .ifBlank { reg.optString("endpoint_host") }
                .ifBlank { reg.optString("endpoint_v6") }
                .ifBlank { FALLBACK_ENDPOINT }
            serverPort = ports.first()
        }
        validateBean(bean)?.let { reason ->
            throw IllegalStateException("warp_api: invalid generated profile: $reason")
        }
        // meta 落库前拼好（含身份哈希），写失败补偿删节点。
        val meta = JSONObject()
            .put("device_id", reg.getString("device_id"))
            .put("token", reg.getString("token"))
            .put("license_bound", false)
            .put("key_hash", WarpMetaIdentity.keyHash(bean.privateKey))
            .toString()
        val scan = scanEndpoint(bean, ports, isCancelled)
        if (scan.outcome == ScanOutcome.FOUND) {
            bean.serverAddress = scan.ip
            bean.serverPort = scan.port
        }
        if (isCancelled()) throw CancellationException("warp create cancelled")
        // 274：落点击时捕获的当前组；生成期间组被删回退种子组。
        val group = RiftDatabase.groupDao.getById(groupId)
            ?: GroupManager.ensureUngroupedGroup()
        val profile = ProfileManager.createProfile(group.id, bean)
        try {
            DataStore.setWarpMeta(profile.id, meta)
            check(DataStore.warpMeta(profile.id) == meta) {
                "warp meta write failed"
            }
        } catch (e: Exception) {
            // 原子补偿：meta 没存上就删节点（含清选中/node keys），
            // 不留没有注册信息、绑不了 license 的半成品。
            runCatching { ProfileManager.deleteProfile2(group.id, profile.id) }
                .onFailure { Logs.w(it) }
            throw e
        }
        CreateResult(profile, scan.outcome, group.displayName())
    }

    /**
     * 节点菜单「重新优选 endpoint」：只给有 meta 的 WARP 节点
     * （调用方菜单已按此显隐，这里再守一道）；重读库里最新
     * 实体、只改地址/端口、核更新行数，不拿过期实体整行盖回。
     */
    suspend fun rescanProfile(
        profile: ProxyEntity,
        isCancelled: () -> Boolean = { false },
    ): ScanOutcome = withContext(Dispatchers.IO) {
        val fresh = RiftDatabase.proxyDao.getById(profile.id)
            ?: throw IllegalStateException("warp_meta_mismatch: profile gone")
        if (!hasMeta(fresh)) {
            throw IllegalStateException("warp_meta_mismatch: no warp meta")
        }
        val bean = fresh.requireBean() as? WireGuardBean
            ?: throw IllegalStateException("warp_meta_mismatch: not wireguard")
        // 当前节点端口必须在候选里：注册端口可能是默认四口
        // 之外的（如 854/443，移动网只通高位/443 时正是它
        // 能连），只扫默认口会把能连的端口扫没、甚至判全不通。
        val scan = scanEndpoint(
            bean, warpRescanPorts(bean.serverPort, DEFAULT_PORTS), isCancelled,
        )
        if (scan.outcome != ScanOutcome.FOUND) return@withContext scan.outcome
        if (isCancelled()) throw CancellationException("warp rescan cancelled")
        // 写回前再重读：扫描期间用户可能改过节点，只动地址/端口。
        val latest = RiftDatabase.proxyDao.getById(profile.id)
            ?: throw IllegalStateException("warp_meta_mismatch: profile gone")
        val latestBean = latest.requireBean() as? WireGuardBean
            ?: throw IllegalStateException("warp_meta_mismatch: not wireguard")
        latestBean.serverAddress = scan.ip
        latestBean.serverPort = scan.port
        latest.putBean(latestBean)
        val rows = RiftDatabase.proxyDao.updateProxy(latest)
        check(rows == 1) { "warp rescan update rows=$rows" }
        ProfileManager.postUpdate(latest)
        AutoBackup.schedule()
        ScanOutcome.FOUND
    }

    /**
     * WARP+ license 自备绑定：只绑用户自己的 license，不落盘
     * license 本身。绑定后 Go 侧 GET 刷新配置，这里回写
     * 地址/peer 公钥（绑定换账户可能换这两样，旧的会连不上）；
     * endpoint 不回写——优选结果比注册默认 endpoint 好，
     * 不拿默认值盖掉。[isCancelled] 在发请求前与写 meta
     * 前查：Go 调用阻塞不可中断、Job 取消也拦不住它，
     * 以前取消（进度弹窗/离开页面）后绑定照常落盘、结果
     * 还报成功。取消只拦本地落盘——请求已发出时服务端
     * 可能已绑上，重绑同一 license 幂等、本地状态随之
     * 对齐。写 meta 前再核节点身份与 meta 原样未变：
     * 绑定期间节点被删/换密钥/恢复清了 meta 时不把含
     * token 的 meta 写回去留孤儿凭据。
     */
    suspend fun bindLicense(
        profile: ProxyEntity,
        license: String,
        isCancelled: () -> Boolean = { false },
    ): BindResult = withContext(Dispatchers.IO) {
        val fresh = RiftDatabase.proxyDao.getById(profile.id)
            ?: throw IllegalStateException("warp_meta_mismatch: profile gone")
        if (!hasMeta(fresh)) {
            throw IllegalStateException("warp_meta_mismatch: no warp meta")
        }
        // hasMeta 可能刚回填 key_hash，原样以回填后为准。
        val originalMeta = DataStore.warpMeta(fresh.id)!!
        val meta = JSONObject(originalMeta)
        val deviceId = meta.optString("device_id")
        val token = meta.optString("token")
        if (deviceId.isBlank() || token.isBlank()) {
            DataStore.setWarpMeta(fresh.id, null)
            throw IllegalStateException("warp_meta_mismatch: meta incomplete")
        }
        if (isCancelled()) throw CancellationException("warp bind cancelled")
        val result = JSONObject(
            Libcore.warpBindLicense(
                API_VERSION, USER_AGENT, CLIENT_VERSION,
                deviceId, token, license.trim(),
            )
        )
        if (isCancelled()) throw CancellationException("warp bind cancelled")
        val latestForMeta = RiftDatabase.proxyDao.getById(profile.id)
        val latestBeanForMeta = latestForMeta?.let {
            try {
                it.requireBean() as? WireGuardBean
            } catch (e: Exception) {
                null
            }
        }
        if (!warpBindIdentityIntact(
                latestBeanForMeta?.privateKey,
                (fresh.requireBean() as WireGuardBean).privateKey,
                originalMeta,
                DataStore.warpMeta(profile.id),
            )
        ) {
            throw IllegalStateException(
                "warp_meta_mismatch: profile changed during bind"
            )
        }
        val plus = result.optBoolean("warp_plus", false)
        meta.put("license_bound", plus)
        meta.put("account_type", result.optString("account_type"))
        meta.put(
            "key_hash",
            WarpMetaIdentity.keyHash(latestBeanForMeta!!.privateKey),
        )
        DataStore.setWarpMeta(fresh.id, meta.toString())

        var changed = false
        val addressV4 = result.optString("address_v4")
        val addressV6 = result.optString("address_v6")
        val peerKey = result.optString("peer_public_key")
        // 部分刷新报失败：config_refreshed 是「v4 或 peer
        // 有一」口径，只回一样时另一项可能已随绑定换掉、
        // 节点留着旧值连不上——回写拿到的那部分，但结果
        // 明示刷新没成、让用户重绑，不假报全好。
        var refreshFailed = !result.optBoolean("config_refreshed", false) ||
            !warpRefreshComplete(addressV4, peerKey)
        if (addressV4.isNotBlank() || addressV6.isNotBlank() ||
            peerKey.isNotBlank()
        ) {
            val latest = RiftDatabase.proxyDao.getById(profile.id)
            val latestBean = latest?.requireBean() as? WireGuardBean
            if (latest != null && latestBean != null &&
                WarpMetaIdentity.matches(
                    DataStore.warpMeta(latest.id), latestBean.privateKey,
                )
            ) {
                var dirty = false
                if (addressV4.isNotBlank() || addressV6.isNotBlank()) {
                    // 逐族合并：刷新只回一族时另一族留现有，
                    // 不拿空盖掉（v6 单独回来以前直接被丢）。
                    val existing = latestBean.localAddress
                        .split('\n', ',', ';').map { it.trim() }
                        .filter { it.isNotEmpty() }
                    val existingV4 = existing.filter { ':' !in it }
                    val existingV6 = existing.filter { ':' in it }
                    val newLocal =
                        (if (addressV4.isNotBlank()) listOf(addressV4)
                        else existingV4) +
                            (if (addressV6.isNotBlank()) listOf(addressV6)
                            else existingV6)
                    val joined = newLocal.joinToString("\n")
                    if (joined != latestBean.localAddress) {
                        latestBean.localAddress = joined
                        dirty = true
                    }
                }
                if (peerKey.isNotBlank() && peerKey != latestBean.peerPublicKey) {
                    latestBean.peerPublicKey = peerKey
                    dirty = true
                }
                if (dirty) {
                    if (validateBean(latestBean) == null) {
                        latest.putBean(latestBean)
                        if (RiftDatabase.proxyDao.updateProxy(latest) == 1) {
                            ProfileManager.postUpdate(latest)
                            AutoBackup.schedule()
                            changed = true
                        } else {
                            refreshFailed = true
                        }
                    } else {
                        refreshFailed = true
                    }
                }
            } else {
                // 刷新数据在手却回写不了（节点没了/身份对不上）。
                refreshFailed = true
            }
        }
        BindResult(plus, refreshFailed, changed)
    }

    /**
     * endpoint 优选：随机抽 [SCAN_CANDIDATES] 个候选 IP × 端口
     * 轮换，并行发 WG handshake initiation（直连绑底层网络，
     * 同 UdpProbe 口径，不串 TUN）。底层网络定不下（API≥23）
     * 判没测成不明示裸发；回包严格校验（长度/reserved/
     * receiver index/来源地址，见 WarpScan）；每批换新
     * initiation 包；前几名复测取中位，单次侥幸/伪造回包
     * 不算数。全不通返回 NONE，调用方明示/兜底，不假报成功。
     */
    private suspend fun scanEndpoint(
        bean: WireGuardBean,
        ports: List<Int>,
        isCancelled: () -> Boolean,
    ): ScanResult {
        val underlying = UdpProbe.underlyingNetwork()
        if (underlying == null &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
        ) {
            return ScanResult(ScanOutcome.NOT_MEASURED)
        }
        val candidates = (0 until SCAN_CANDIDATES).map { i ->
            val pool = V4_POOLS[Random.nextInt(V4_POOLS.size)]
            val ip = pool + Random.nextInt(1, 255)
            ip to ports[i % ports.size]
        }.distinct()
        val hits = mutableListOf<ScanHit>()
        var bindFailed = false
        for (batch in candidates.chunked(SCAN_PARALLEL)) {
            if (isCancelled()) throw CancellationException("warp scan cancelled")
            val packet = buildInitiation(bean)
                ?: return ScanResult(ScanOutcome.NOT_MEASURED)
            val batchResults = coroutineScope {
                batch.map { (ip, port) ->
                    async(Dispatchers.IO) {
                        probeEndpoint(packet, ip, port, underlying)
                    }
                }.awaitAll()
            }
            // 取消时 socket 被 close、整批快速返回空：批次后查
            // 标志抛取消，不把取消误报成「全不通」（263 复核 M3）。
            if (isCancelled()) throw CancellationException("warp scan cancelled")
            if (batchResults.any { it.bindFailed }) bindFailed = true
            hits += batchResults.mapNotNull { result ->
                result.rttMs?.let { ScanHit(result.ip, result.port, it) }
            }
        }
        if (hits.isEmpty()) {
            // 绑不上底层网络时一个包都没真发出去，判没测成，
            // 不冒充「全不通」。
            return ScanResult(
                if (bindFailed) ScanOutcome.NOT_MEASURED
                else ScanOutcome.NONE
            )
        }
        // 前几名复测：每轮换新包，每名测 RETEST_ROUNDS 次取
        // 中位；复测全失败的淘汰（首轮可能是伪造/串包）。
        val finalists = hits.sortedBy { it.rttMs }.take(RETEST_TOP)
        val retestSamples = mutableListOf<ScanHit>()
        var retestBindFailed = false
        for (round in 0 until RETEST_ROUNDS) {
            if (isCancelled()) throw CancellationException("warp scan cancelled")
            // 复测建包失败是没测成，不是复测全灭判 NONE。
            val packet = buildInitiation(bean)
                ?: return ScanResult(ScanOutcome.NOT_MEASURED)
            val roundResults = coroutineScope {
                finalists.map { hit ->
                    async(Dispatchers.IO) {
                        probeEndpoint(packet, hit.ip, hit.port, underlying)
                    }
                }.awaitAll()
            }
            if (isCancelled()) throw CancellationException("warp scan cancelled")
            if (roundResults.any { it.bindFailed }) retestBindFailed = true
            retestSamples += roundResults.mapNotNull { result ->
                result.rttMs?.let { ScanHit(result.ip, result.port, it) }
            }
        }
        if (retestSamples.isEmpty() && retestBindFailed) {
            return ScanResult(ScanOutcome.NOT_MEASURED)
        }
        // 夺冠须复测样本 ≥2（全员 <2 才放宽），单次极低
        // RTT 不许压过稳定回包的候选，见 WarpScan。
        val winner = WarpScan.pickRetestWinner(
            retestSamples.map { (it.ip to it.port) to it.rttMs }
        )?.let { (key, median) -> ScanHit(key.first, key.second, median) }
            ?: return ScanResult(ScanOutcome.NONE)
        return ScanResult(ScanOutcome.FOUND, winner.ip, winner.port)
    }

    private fun buildInitiation(bean: WireGuardBean): ByteArray? = try {
        Libcore.warpBuildInitiation(
            bean.privateKey, bean.peerPublicKey, bean.reserved,
        )
    } catch (e: Exception) {
        Logs.w(e)
        null
    }

    private data class ProbeResult(
        val ip: String,
        val port: Int,
        val rttMs: Long? = null,
        // 绑不上底层网络：包没发出去，与「发了没回」分开记，
        // 上层判 NOT_MEASURED 而非 NONE。
        val bindFailed: Boolean = false,
    )

    private fun probeEndpoint(
        packet: ByteArray,
        ip: String,
        port: Int,
        underlying: android.net.Network?,
    ): ProbeResult {
        var socket: DatagramSocket? = null
        return try {
            socket = DatagramSocket()
            activeSockets.add(socket)
            if (!UdpProbe.bindToUnderlying(socket, underlying)) {
                return ProbeResult(ip, port, bindFailed = true)
            }
            socket.soTimeout = SCAN_TIMEOUT_MS
            val target = InetAddress.getByName(ip)
            val address = InetSocketAddress(target, port)
            val start = System.nanoTime()
            socket.send(DatagramPacket(packet, packet.size, address))
            val buf = ByteArray(256)
            val reply = DatagramPacket(buf, buf.size)
            socket.receive(reply)
            val fromTarget = reply.address == target && reply.port == port
            if (fromTarget && WarpScan.isValidReply(packet, buf, reply.length)) {
                ProbeResult(ip, port, (System.nanoTime() - start) / 1_000_000)
            } else {
                ProbeResult(ip, port)
            }
        } catch (e: SocketTimeoutException) {
            ProbeResult(ip, port)
        } catch (e: Exception) {
            // 取消时 socket 被 close，receive 抛 SocketException，
            // 按没测到处理，取消由批次后标志统一抛。
            ProbeResult(ip, port)
        } finally {
            socket?.let {
                activeSockets.remove(it)
                runCatching { it.close() }
            }
        }
    }
}

/**
 * 重新优选的候选端口：当前节点端口排第一（它至少曾经能连），
 * 再跟默认口，去重并滤非法值。纯函数，单测覆盖。
 */
internal fun warpRescanPorts(currentPort: Int, defaults: List<Int>): List<Int> =
    (listOf(currentPort) + defaults)
        .filter { it in 1..65535 }
        .distinct()

/**
 * 绑 license 后配置刷新是否完整：地址 v4 与 peer 公钥缺一
 * 就是部分刷新（Go 侧 config_refreshed 是「或」口径，只回
 * 一样也算刷新），报失败让用户重绑，不假报全好。v6 可缺
 * （账户可能没 v6），不计。纯函数，单测覆盖。
 */
internal fun warpRefreshComplete(addressV4: String, peerPublicKey: String): Boolean =
    addressV4.isNotBlank() && peerPublicKey.isNotBlank()

/**
 * 绑 license 写 meta 前的身份门：节点还在（[latestPrivateKey]
 * 非空）、其密钥仍是绑定开始时那把（[originalPrivateKey]，
 * 按归一哈希比，写法变体算同一把）、meta 身份与之匹配
 * （旧 meta 无 key_hash 且回填没写上时靠密钥比对兜）、
 * 且库里 meta 原样未变（没被删节点/换密钥/备份恢复清掉
 * 或换掉）。任一不成立就不写——把含 token 的 meta 写回
 * 已删/已换身份的节点 id 上会留孤儿凭据。纯函数，单测覆盖。
 */
internal fun warpBindIdentityIntact(
    latestPrivateKey: String?,
    originalPrivateKey: String,
    originalMeta: String?,
    currentMeta: String?,
): Boolean =
    latestPrivateKey != null &&
        WarpMetaIdentity.keyHash(latestPrivateKey) ==
        WarpMetaIdentity.keyHash(originalPrivateKey) &&
        currentMeta != null &&
        currentMeta == originalMeta &&
        (WarpMetaIdentity.storedKeyHash(originalMeta) == null ||
            WarpMetaIdentity.matches(originalMeta, latestPrivateKey))
