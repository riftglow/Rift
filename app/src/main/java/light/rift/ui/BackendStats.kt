package light.rift.ui

import android.app.ActivityManager
import android.content.Context
import android.os.SystemClock
import light.rift.database.DataStore
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL

/**
 * 流量页后台四格数据源（239）：后台 CPU / 内核内存 / 活跃连接 / 运行时长。
 * 核心跑在 :bg 进程：同 uid 可读 /proc/<pid>/stat（CPU tick 与启动时刻）
 * 与 getProcessMemoryInfo 的 PSS；活跃连接走 Clash API /connections
 * （与实时连接页同一通路，Bearer secret）。任一取不到就返回 null，
 * 界面显「—」，不造数。
 */
object BackendStats {

    data class Sample(
        /** 后台进程 CPU 占用（单核口径 %），首次采样无差值时 null。 */
        val cpuPercent: Double?,
        /** :bg 进程 PSS（MB，含 sing-box 核心）。 */
        val memoryMb: Long?,
        val connections: Int?,
        val tcpCount: Int?,
        val udpCount: Int?,
        /** :bg 进程已运行毫秒（本次连接口径）。 */
        val uptimeMs: Long?,
    )

    private var lastTicks: Long = -1L
    private var lastSampleMs: Long = 0L
    private var lastPid: Int = -1

    fun sample(context: Context): Sample {
        val pid = bgPid(context)
        var cpu: Double? = null
        var memoryMb: Long? = null
        var uptimeMs: Long? = null
        if (pid != null) {
            val stat = readProcStat(pid)
            if (stat != null) {
                val now = SystemClock.elapsedRealtime()
                if (lastPid == pid && lastTicks >= 0 && now > lastSampleMs &&
                    now - lastSampleMs <= 10_000
                ) {
                    // USER_HZ=100：tick 差 / 10 = 占用毫秒；按总算力归一
                    // （除核数），不出现 250% 这种没法理解的数。间隔太久
                    // （离开页面）不算，免得把整段平均标成实时。
                    val busyMs = (stat.ticks - lastTicks) * 10.0
                    val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
                    cpu = (busyMs / (now - lastSampleMs) / cores * 100.0)
                        .coerceIn(0.0, 100.0)
                }
                lastPid = pid
                lastTicks = stat.ticks
                lastSampleMs = now
                // starttime 是开机后 tick 数，换算成 elapsedRealtime 时刻。
                uptimeMs = (now - stat.startTicks * 10L).coerceAtLeast(0L)
            }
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

    private data class ProcStat(val ticks: Long, val startTicks: Long)

    /** /proc/<pid>/stat：comm 可能含空格/括号，从最后一个 ')' 后切字段。 */
    private fun readProcStat(pid: Int): ProcStat? {
        return try {
            val raw = File("/proc/$pid/stat").readText()
            val rest = raw.substringAfterLast(')').trim().split(Regex("\\s+"))
            // rest[0]=state(字段3)，utime=字段14 -> rest[11]，stime=字段15 -> rest[12]，
            // starttime=字段22 -> rest[19]。
            val utime = rest.getOrNull(11)?.toLongOrNull() ?: return null
            val stime = rest.getOrNull(12)?.toLongOrNull() ?: return null
            val start = rest.getOrNull(19)?.toLongOrNull() ?: return null
            ProcStat(utime + stime, start)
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
