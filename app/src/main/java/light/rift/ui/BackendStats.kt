package light.rift.ui

import android.app.ActivityManager
import android.content.Context
import android.os.SystemClock
import light.rift.database.DataStore
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL

/**
 * 流量页后台四格数据源（239）：后台 CPU / 内核内存 / 活跃连接 / 运行时长。
 * 核心跑在 :bg 进程。CPU 与运行时长由 :bg 经 binder 上报（241：
 * 跨进程读 /proc/<pid>/stat 被系统拦，239 版两格恒显「—」；内存走
 * getProcessMemoryInfo 的 PSS 不受影响）；活跃连接走 Clash API
 * /connections（与实时连接页同一通路，Bearer secret）。任一取不到
 * 就返回 null，界面显「—」，不造数。
 */
object BackendStats {

    data class Sample(
        /** 后台进程 CPU 占用（总算力口径 %），首次采样无差值时 null。 */
        val cpuPercent: Double?,
        /** :bg 进程 PSS（MB，含 sing-box 核心）。 */
        val memoryMb: Long?,
        val connections: Int?,
        val tcpCount: Int?,
        val udpCount: Int?,
        /** :bg 进程已运行毫秒（本次连接口径）。 */
        val uptimeMs: Long?,
    )

    private var lastCpuMs: Long = -1L
    private var lastSampleMs: Long = 0L
    private var lastPid: Long = -1L

    /**
     * @param reported :bg binder 上报的 [elapsedCpuTimeMs, uptimeMs, pid]，
     * 未连接/binder 已死时 null，时长项取不到为 -1。
     */
    @Synchronized
    fun sample(context: Context, reported: LongArray?): Sample {
        val pid = bgPid(context)
        var cpu: Double? = null
        var memoryMb: Long? = null
        var uptimeMs: Long? = null
        if (reported != null && reported.size >= 3) {
            val cpuMs = reported[0]
            val reportedPid = reported[2]
            val now = SystemClock.elapsedRealtime()
            // CPU 差值须同进程连续采样：cpuMs 变小说明 :bg 已重启，
            // 间隔太久（离开页面）也不算，免得把整段平均标成实时。
            // 按总算力归一（除核数），不出现 250% 这种没法理解的数。
            if (lastCpuMs >= 0 && reportedPid == lastPid && cpuMs >= lastCpuMs &&
                now > lastSampleMs &&
                now - lastSampleMs <= 10_000
            ) {
                val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
                cpu = ((cpuMs - lastCpuMs).toDouble() / (now - lastSampleMs) / cores * 100.0)
                    .coerceIn(0.0, 100.0)
            }
            lastCpuMs = cpuMs
            lastSampleMs = now
            lastPid = reportedPid
            uptimeMs = reported[1].takeIf { it >= 0 }
        } else {
            lastCpuMs = -1L
            lastSampleMs = 0L
            lastPid = -1L
        }
        // 四格同口径：未连接全显「—」，不留内存一格报空闲进程。
        if (pid != null && DataStore.serviceState.connected) {
            memoryMb = try {
                val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                val info = am.getProcessMemoryInfo(intArrayOf(pid)).firstOrNull()
                info?.let { it.totalPss / 1024L }
            } catch (_: Exception) {
                null
            }
        }
        val (total, tcp, udp) = connectionCounts()
        return Sample(cpu, memoryMb, total, tcp, udp, uptimeMs)
    }

    private fun bgPid(context: Context): Int? {
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val pkg = context.packageName
            am.runningAppProcesses
                ?.firstOrNull { it.processName == "$pkg:bg" }
                ?.pid
        } catch (_: Exception) {
            null
        }
    }

    private fun connectionCounts(): Triple<Int?, Int?, Int?> {
        // Clash API 没开就不请求：9090 上可能是别的本地应用，
        // 不能把 secret 发过去；界面按未开启明示。
        if (!DataStore.serviceState.connected || !DataStore.enableClashAPI) {
            return Triple(null, null, null)
        }
        return try {
            val url = URL("http://127.0.0.1:9090/connections")
            val conn = url.openConnection(Proxy.NO_PROXY) as HttpURLConnection
            conn.apply {
                requestMethod = "GET"
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Authorization", "Bearer ${DataStore.clashApiSecret}")
                connectTimeout = 2000
                readTimeout = 2000
            }
            val body = try {
                conn.inputStream.bufferedReader().readText()
            } finally {
                conn.disconnect()
            }
            val arr = JSONObject(body).optJSONArray("connections")
                ?: return Triple(null, null, null)
            var tcp = 0
            var udp = 0
            for (i in 0 until arr.length()) {
                val network = arr.optJSONObject(i)
                    ?.optJSONObject("metadata")
                    ?.optString("network")
                    ?.lowercase()
                when (network) {
                    "tcp" -> tcp++
                    "udp" -> udp++
                }
            }
            Triple(arr.length(), tcp, udp)
        } catch (_: Exception) {
            Triple(null, null, null)
        }
    }
}
