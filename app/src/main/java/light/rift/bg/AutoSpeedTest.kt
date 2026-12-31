package light.rift.bg

import android.content.Context
import android.net.NetworkCapabilities
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy.UPDATE
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkerParameters
import androidx.work.multiprocess.RemoteWorkManager
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import light.rift.R
import light.rift.RiftApp
import light.rift.bg.proto.UrlTest
import light.rift.database.DataStore
import light.rift.database.ProxyEntity
import light.rift.database.RiftDatabase
import light.rift.ktx.Logs
import light.rift.ktx.app
import light.rift.ktx.isIpAddress
import light.rift.ktx.readableMessage
import light.rift.ui.NodeFilter
import light.rift.ui.TcpTestVerdict
import light.rift.widget.RiftWidgetProvider

/**
 * Step ② (2026-11-25): auto speed test — periodically test every node in the
 * current group (URL by default, TCP optional) and sort the group by delay.
 *
 * Runs in the `:bg` process (WorkManager's default process is `:bg`, see
 * RiftApp.getWorkManagerConfiguration). Two hard rules from the -59/-66
 * lessons: (1) `:bg` DB writes never notify the main-process adapter, so live
 * per-node progress goes out over the AIDL `cbTestProgress` callback, not the
 * DB; (2) a background writer must re-read a row and touch only its own
 * columns — never write back a start-of-run entity.
 */
object AutoSpeedTest {

    const val WORK_NAME = "rift_auto_speed_test"

    /** Cross-process mutex (Room key): "auto:<ts>" / "manual:<ts>". */
    const val MUTEX_KEY = "autoSpeedTestRun"

    /** A stale mutex (worker killed mid-round) stops blocking after 10 min. */
    const val MUTEX_TTL_MS = 10 * 60 * 1000L

    // AIDL cbTestProgress states (must match the UI side).
    const val STATE_DONE = 0
    const val STATE_TESTING = 1
    const val STATE_QUEUED = 2
    const val ROUND_DONE_ID = -1L

    /** (Re)schedule the periodic worker from the current settings. */
    suspend fun reconfigure() {
        val wm = RemoteWorkManager.getInstance(app)
        if (!DataStore.autoSpeedTestEnabled) {
            wm.cancelUniqueWork(WORK_NAME)
            return
        }
        val interval = DataStore.autoSpeedTestInterval.coerceAtLeast(15).toLong()
        wm.enqueueUniquePeriodicWork(
            WORK_NAME,
            UPDATE,
            PeriodicWorkRequest.Builder(AutoSpeedTestWorker::class.java, interval, TimeUnit.MINUTES)
                .build()
        )
    }

    private fun broadcastProgress(profileId: Long, state: Int) {
        try {
            BaseService.currentBinder?.broadcastTestProgress(profileId, state)
        } catch (e: Exception) {
            // Oneway push must never break the test round.
            Logs.w(e)
        }
    }

    /** 只写测速结果（-79 B-I5）：定向 UPDATE 三列，不读-改-写整实体——
     * 读到写之间别的写入者（流量回写、订阅更新、用户改配置）会被整实体
     * 写回盖掉。行被删了则更新 0 行，直接返回。 */
    private fun writeResult(id: Long, status: Int, ping: Int, error: String?) {
        try {
            RiftDatabase.proxyDao.updateTestResult(id, status, ping, error)
        } catch (e: Exception) {
            Logs.w(e)
        }
        // 348：自动测速测到选中节点即刷小部件延时胶囊，
        // 与手动单测同口径；非选中不刷。
        if (id == DataStore.selectedProxy) {
            RiftWidgetProvider.requestRefresh(app)
        }
    }

    /**
     * 解析阶段失败（300）：落未知不标红。[errorRes] 为卡片
     * 文案——报错/超时保留域名不存在，池满没解析过用未知。
     */
    private class DnsUnknownException(val errorRes: Int) : Exception()

    /**
     * TCP dial, same logic as ConfigurationFragment.pingTest (kept as a
     * separate copy so the manual path is untouched). Returns ping in ms.
     * 解析与核心同源（CoreDnsResolver），3 秒预算；解析与连接
     * 一切失败落未知，判不可用只留 URL 测速。
     */
    private suspend fun tcpPing(profile: ProxyEntity): Int {
        val serverAddress = profile.requireBean().serverAddress
        var addresses = listOf(serverAddress)
        if (!serverAddress.isIpAddress()) {
            // 301：解析与核心同源（直连 DNS/按节点 DNS），
            // 不回退系统 DNS；失败落未知。
            val outcome = TestDnsResolver.resolve {
                CoreDnsResolver.resolve(profile.dnsServer, serverAddress)
            }
            if (outcome is TestDnsResolver.Outcome.Resolved) {
                addresses = outcome.addresses
            } else if (TestDnsResolver.fallsToUnknown(outcome)) {
                throw DnsUnknownException(
                    if (outcome is TestDnsResolver.Outcome.PoolFull) {
                        R.string.connection_test_unknown
                    } else {
                        R.string.connection_test_domain_not_found
                    }
                )
            }
        }
        return TcpDialer.dial(addresses, profile.requireBean().serverPort)
    }

    /** Same error mapping as pingTest's catch block. 301：TCP
     * 一切失败落未知（4），文案保留，判不可用只留 URL。 */
    private fun mapTcpError(e: Exception): Pair<Int, String?> {
        if (e is UnknownHostException) {
            // 防御：解析失败一律未知（300），不标不可用。
            // 正常路径解析失败已由 DnsUnknownException 先接住。
            return TcpTestVerdict.failureStatus() to
                app.getString(R.string.connection_test_domain_not_found)
        }
        val message = e.readableMessage
        val text = when (TcpTestVerdict.failureKind(message)) {
            TcpTestVerdict.FailureKind.TIMEOUT ->
                app.getString(R.string.connection_test_timeout)
            TcpTestVerdict.FailureKind.REFUSED ->
                app.getString(R.string.connection_test_refused)
            TcpTestVerdict.FailureKind.UNREACHABLE ->
                app.getString(R.string.connection_test_unreachable)
            TcpTestVerdict.FailureKind.OTHER -> message
        }
        return TcpTestVerdict.failureStatus() to text
    }

    /**
     * A4 (-116): test every node of [groupId] once and return id -> fresh
     * status (1 = ok, 4 = unknown; TCP mode only ever writes 1/4,
     * URL mode writes 1/3, network-suspect failures 4).
     * [mode] is "url" or "tcp" — the subscription pipeline always passes
     * "url": TCP dials the server directly and cannot prove a node dead,
     * so a TCP round must never feed the prune step. [broadcast] false
     * suppresses the per-node AIDL progress pushes (the pipeline runs
     * right after a subscription update, not a test round). Bad records
     * are skipped one by one; CancellationException propagates.
     * Runs against any group, not just the current one — the worker
     * passes the current group, the pipeline passes the updated group.
     */
    suspend fun runRoundForGroup(
        groupId: Long,
        mode: String = "url",
        broadcast: Boolean = true,
    ): Map<Long, Int> {
        val profilesList = RiftDatabase.proxyDao.getByGroup(groupId).let { list ->
            if (mode == "tcp") {
                list.filter {
                    // -79 B-I4：坏记录逐条跳过。原先 requireBean()
                    // 在 try 外面，一条坏记录抛异常就杀死整轮、
                    // 连 ROUND_DONE 都不发，UI 永远卡在“测试中”。
                    runCatching { it.requireBean().canTCPing() }
                        .onFailure { Logs.w(it) }
                        .getOrDefault(false)
                }
            } else {
                list
            }
        }
        if (profilesList.isEmpty()) return emptyMap()
        // 298：轮次开始的物理网络快照。失败时网络已断/未验证/
        // 切网的，标未知（4）不标不可用，清理与流水线 prune
        // 都跳过未知，不误杀。
        val netStart = TestNetworkGuard.capture()
        fun failureStatus(mapped: Int): Int =
            if (TestNetworkGuard.networkSuspect(netStart, TestNetworkGuard.capture())) {
                4
            } else {
                mapped
            }
        val results = ConcurrentHashMap<Long, Int>()
        if (broadcast) profilesList.forEach { broadcastProgress(it.id, STATE_QUEUED) }
        val queue = ConcurrentLinkedQueue(profilesList)
        coroutineScope {
            repeat(DataStore.connectionTestConcurrent) {
                launch(Dispatchers.IO) {
                    val urlTest = UrlTest()
                    while (isActive) {
                        val profile = queue.poll() ?: break
                        if (broadcast) broadcastProgress(profile.id, STATE_TESTING)
                        if (mode == "tcp") {
                            try {
                                val ping = tcpPing(profile)
                                writeResult(profile.id, 1, ping, null)
                                results[profile.id] = 1
                            } catch (e: CancellationException) {
                                // -79 B-I2：取消不是失败。原先这里被
                                // catch (e: Exception) 吞掉、写成一
                                // 条失败结果，把好的延迟清成 0。
                                throw e
                            } catch (e: DnsUnknownException) {
                                // 300：解析阶段失败落未知（4），
                                // 不走网络判据也未知，prune/清理
                                // 跳过，只重测失败捞回。
                                writeResult(
                                    profile.id, 4, 0,
                                    app.getString(e.errorRes)
                                )
                                results[profile.id] = 4
                            } catch (e: Exception) {
                                // 301：mapped 恒未知，文案保留
                                // （超时/域名不存在），不覆盖成未知。
                                val (mapped, err) = mapTcpError(e)
                                val status = failureStatus(mapped)
                                writeResult(profile.id, status, 0, err)
                                results[profile.id] = status
                            }
                        } else {
                            try {
                                val ping = urlTest.doTest(profile)
                                writeResult(profile.id, 1, ping, null)
                                results[profile.id] = 1
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                // 370：endpoint 未就绪落未知
                                // 不判死（见 NodeFilter）。
                                val notReady = NodeFilter
                                    .isEndpointNotReady(
                                        e.readableMessage
                                    )
                                val status = if (notReady) {
                                    NodeFilter.STATUS_UNKNOWN
                                } else {
                                    failureStatus(3)
                                }
                                writeResult(
                                    profile.id, status, 0,
                                    when {
                                        notReady -> app.getString(
                                            R.string
                                                .connection_test_tunnel_establishing
                                        )
                                        status == 4 -> app.getString(
                                            R.string
                                                .connection_test_unknown
                                        )
                                        else -> e.readableMessage
                                    }
                                )
                                results[profile.id] = status
                            }
                        }
                        if (broadcast) broadcastProgress(profile.id, STATE_DONE)
                    }
                }
            }
        }
        return results
    }

    class AutoSpeedTestWorker(
        appContext: Context, params: WorkerParameters
    ) : CoroutineWorker(appContext, params) {

        override suspend fun doWork(): Result {
            // Gate 1: switch on.
            if (!DataStore.autoSpeedTestEnabled) return Result.success()
            // Gate 2: VPN connected (accurate in :bg — BaseService writes it).
            if (!DataStore.serviceState.connected) return Result.success()
            // Gate 3: network. No active network -> skip; WiFi-only -> skip on cellular.
            if (!networkOk()) return Result.success()
            // Mutex: a manual batch running in the main process blocks this round.
            // -79 B-I3：原子抢占（读-判-写包在一个 SQLite 写事务里），
            // 不再先读再写——两个进程同时读到空键会双双开跑。
            val now = System.currentTimeMillis()
            if (!DataStore.configurationStore.tryAcquireTestMutex(
                    MUTEX_KEY, "auto:$now", "manual:", now, MUTEX_TTL_MS
                )
            ) return Result.success()
            try {
                runRound()
            } finally {
                // Only clear our own key — a manual batch may have taken it over.
                val cur = DataStore.configurationStore.getString(MUTEX_KEY, "") ?: ""
                if (cur == "auto:$now") DataStore.configurationStore.putString(MUTEX_KEY, "")
            }
            return Result.success()
        }

        private fun networkOk(): Boolean {
            val cm = RiftApp.connectivity
            val network = cm.activeNetwork ?: return false
            if (!DataStore.autoSpeedTestWifiOnly) return true
            val caps = cm.getNetworkCapabilities(network) ?: return false
            return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        }

        private suspend fun runRound() {
            // Snapshot the group now — a mid-round group switch must not split
            // the round across two groups.
            val group = DataStore.currentGroup()
            val mode = DataStore.autoSpeedTestMode
            try {
                // A4 (-116): the round itself lives in runRoundForGroup now
                // (shared with the subscription pipeline); the worker only
                // adds the lastTime stamp and the ROUND_DONE broadcast.
                // Empty group (or all records untestable in TCP mode) still
                // skips lastTime, as the old early return did.
                if (runRoundForGroup(group.id, mode).isEmpty()) return
                // -79 B-G8：自动轮次只更新延迟，不动 group.order。以前这里
                // 把分组强制改成按延迟排，改了用户自选的排序。按延迟排的
                // 分组照样在轮次结束时重排（B-I1 的 ROUND_DONE reload 从
                // 库里按 group.order 读）；手动顺序的分组保持不动。
                DataStore.autoSpeedTestLastTime = System.currentTimeMillis()
            } finally {
                // Round over (or killed): let the UI clear its transient states
                // and reload once with whatever results landed.
                broadcastProgress(ROUND_DONE_ID, STATE_DONE)
            }
        }
    }
}
