package light.rift.ui

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.SystemClock
import androidx.appcompat.app.AlertDialog
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import light.rift.R
import light.rift.aidl.IRiftAppService
import light.rift.bg.BaseService
import light.rift.bg.RiftConnection
import light.rift.database.DataStore
import light.rift.database.RiftDatabase
import light.rift.databinding.LayoutNetworkQualityBinding
import light.rift.fmt.TAG_PROXY
import light.rift.ktx.applyRiftGlass
import light.rift.ktx.onMainDispatcher
import light.rift.ktx.readableMessage
import light.rift.core.utils.Socks5Tunnel
import light.rift.ktx.RiftAlertDialogBuilder
import light.rift.ktx.runOnDefaultDispatcher
import kotlin.math.sqrt
import org.json.JSONObject
import java.util.Locale

/**
 * Network quality screen (A7): runs [IRiftAppService.networkQualityTest]
 * (async since 243, result via callback) against the current node
 * through the bound service and shows idle
 * latency, up/down capacity, up/down RPM and accuracy.
 * Defaults: serial, 20 s, Apple default config, no HTTP/3, current node
 * only (empty outbound tag). No history in v1 — only this run's result.
 * The activity binds the service itself (RiftConnection, same pattern as
 * the launcher shortcuts): a standalone activity cannot reach
 * MainActivity's forwarders.
 */
class NetworkQualityActivity : ThemedActivity(), RiftConnection.Callback {

    private lateinit var binding: LayoutNetworkQualityBinding
    private val serviceLink = RiftConnection(RiftConnection.CONNECTION_ID_NETWORK_QUALITY)
    private var service: IRiftAppService? = null
    private var testing = false
    private var startMs = 0L
    private var shownElapsedMs = 0L
    private var ticker: Job? = null
    // 243：测速异步化后结果经回调回来。代次号丢弃超时/退出后的
    // 迟到结果；抖动先测完存这里，结果回来再合并。
    private var testGeneration = 0
    private var pendingJitterMs: Int? = null
    private var timeoutJob: Job? = null

    companion object {
        private const val MAX_RUNTIME_SECONDS = 20
        private const val MAX_RUNTIME_MS = MAX_RUNTIME_SECONDS * 1000L
        // UI 兜底超时：抖动探针（至多 ~20 秒）+ 测速预算 20 秒 +
        // Go 侧 10 秒宽限之上再留余量；到点主动取消并明示，
        // 不让界面无限转圈。正常路径 Go 侧先超时回调。
        private const val TEST_TIMEOUT_MS = 60_000L
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = LayoutNetworkQualityBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.apply {
            setTitle(R.string.speed_test_title)
            setDisplayHomeAsUpEnabled(true)
            setHomeAsUpIndicator(R.drawable.baseline_arrow_back_24)
        }
        binding.nqTest.setOnClickListener { confirmAndTest() }
        binding.nqEndpointRow.setOnClickListener { pickEndpoint() }
        updateEndpointLabel()
        updateStatus()
        serviceLink.connect(this, this)
    }

    // 测速点（243）：自动 = Apple mensura Anycast；Cloudflare /
    // Cloudflare HTTP/3 = speed.cloudflare.com 端点（Go 侧合成
    // config）。选择持久化，下次进页保留。
    private val endpointValues = listOf("", "cloudflare", "cloudflare-h3")

    private fun endpointLabels(): Array<String> = arrayOf(
        getString(R.string.speed_endpoint_auto),
        getString(R.string.speed_endpoint_cloudflare),
        getString(R.string.speed_endpoint_cloudflare_h3),
    )

    // 备份恢复可能带入未知值，统一回落自动，不把脏值传给 Go。
    private fun currentEndpoint(): String =
        DataStore.speedEndpoint.takeIf { it in endpointValues } ?: ""

    private fun updateEndpointLabel() {
        val index = endpointValues.indexOf(currentEndpoint())
        binding.nqEndpoint.text = endpointLabels()[index]
    }

    private fun pickEndpoint() {
        if (testing) return
        val current = endpointValues.indexOf(currentEndpoint())
        RiftAlertDialogBuilder(this)
            .setTitle(R.string.speed_endpoint)
            .setSingleChoiceItems(endpointLabels(), current) { dialog, which ->
                DataStore.speedEndpoint = endpointValues[which]
                updateEndpointLabel()
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    override fun onDestroy() {
        // 退出页面就停测速，不让它在后台继续占节点带宽。
        if (testing) {
            try {
                service?.cancelNetworkQualityTest(testGeneration)
            } catch (_: Exception) {
            }
            testGeneration++
            testing = false
        }
        ticker?.cancel()
        timeoutJob?.cancel()
        serviceLink.disconnect(this)
        super.onDestroy()
    }

    override fun cbNetworkQualityResult(requestId: Int, resultJson: String?, error: String?) {
        // RiftConnection 已切主线程。requestId 不是本轮代次的
        // （超时/退出后迟到、重复发起的错误）一律丢弃，不误收。
        if (!testing || requestId != testGeneration) return
        if (error != null || resultJson == null) {
            finishTest(Result.failure(Exception(error ?: "unknown error")))
            return
        }
        val outcome = try {
            val obj = JSONObject(resultJson)
            pendingJitterMs?.let { obj.put("jitter_ms", it) }
            Result.success(obj)
        } catch (e: Exception) {
            Result.failure(e)
        }
        finishTest(outcome)
    }

    override fun onServiceConnected(service: IRiftAppService) {
        this.service = service
    }

    override fun onServiceDisconnected() {
        service = null
        // :bg 挂掉/重启时快速失败，不转满 60 秒兜底超时。
        if (testing) {
            finishTest(Result.failure(Exception(getString(R.string.route_query_not_connected))))
        }
    }

    override fun stateChanged(state: BaseService.State, profileName: String?, msg: String?) {
        // Service state is already mirrored into DataStore by RiftConnection.
    }

    /** 移动数据先确认（测速耗流量，沿用下载测速的警告口径）。 */
    private fun confirmAndTest() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        // VPN 模式下活动网络是 VPN 本身（setMetered(false)），
        // isActiveNetworkMetered 永远 false；看底层非 VPN 网络是不是蜂窝。
        val onCellular = cm?.allNetworks?.any { network ->
            val caps = cm.getNetworkCapabilities(network)
            caps != null &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        } == true
        if (onCellular) {
            RiftAlertDialogBuilder(this)
                .setTitle(R.string.confirm)
                .setMessage(R.string.speed_mobile_data)
                .setPositiveButton(R.string.yes) { _, _ -> doTest() }
                .setNegativeButton(R.string.no, null)
                .show()
            return
        }
        doTest()
    }

    /** Start one test on a background thread; the button stays disabled until it ends. */
    fun doTest() {
        if (testing) return
        val service = service
        if (service == null || !DataStore.serviceState.connected) {
            showError(Exception(getString(R.string.route_query_not_connected)))
            return
        }
        testing = true
        val generation = ++testGeneration
        pendingJitterMs = null
        startMs = SystemClock.elapsedRealtime()
        shownElapsedMs = 0L
        binding.nqTest.isEnabled = false
        binding.nqTest.alpha = 0.5f
        clearResults()
        updateStatus()
        ticker = runOnDefaultDispatcher {
            // 指针按真实流量动（242）：Clash API /connections 的累计
            // 上下行差值算实时 Mbps，下载段看下行、上传段看上行。
            // API 没开/取不到就退回耗时扫弧 + 秒数，不造速度。
            var lastTotals: Pair<Long, Long>? = null
            var lastAtMs = 0L
            var liveEstablished = false
            while (testing) {
                delay(500)
                val totals = fetchTrafficTotals()
                val nowMs = SystemClock.elapsedRealtime()
                var liveMbps: Double? = null
                if (totals != null && lastTotals != null && nowMs > lastAtMs) {
                    val downloadPhase = shownElapsedMs < MAX_RUNTIME_MS / 2
                    val delta = if (downloadPhase) {
                        totals.first - lastTotals!!.first
                    } else {
                        totals.second - lastTotals!!.second
                    }
                    if (delta >= 0) {
                        liveMbps = delta * 8.0 / (nowMs - lastAtMs) / 1000.0
                    }
                }
                if (totals != null) {
                    lastTotals = totals
                    lastAtMs = nowMs
                }
                onMainDispatcher {
                    updateStatus()
                    if (!testing) return@onMainDispatcher
                    val phase = getString(
                        if (shownElapsedMs < MAX_RUNTIME_MS / 2) {
                            R.string.network_quality_phase_download
                        } else {
                            R.string.network_quality_phase_upload
                        }
                    )
                    if (liveMbps != null) liveEstablished = true
                    if (liveMbps != null) {
                        binding.nqDial.setFraction(
                            (liveMbps / (liveMbps + 50.0)).toFloat()
                        )
                        binding.nqSpeedValue.text =
                            String.format(Locale.US, "%.1f", liveMbps)
                        binding.nqSpeedUnit.text = "Mbps · $phase"
                    } else if (!liveEstablished) {
                        // 实时模式已建立后偶发取不到就保持上一帧，
                        // 不在 Mbps 与秒数间闪烁。
                        binding.nqDial.setFraction(
                            (shownElapsedMs.toFloat() / MAX_RUNTIME_MS).coerceIn(0f, 1f)
                        )
                        binding.nqSpeedValue.text = (shownElapsedMs / 1000).toString()
                        binding.nqSpeedUnit.text = phase
                    }
                }
            }
        }
        // 243：异步发起。抖动先测（测速刚跑完链路队列未排空，
        // 数值会系统性偏大），再 oneway 发起测速，结果经
        // cbNetworkQualityResult 回来；不再同步堵 Binder。
        runOnDefaultDispatcher {
            val jitter = measureJitterMs()
            onMainDispatcher {
                if (!testing || generation != testGeneration) return@onMainDispatcher
                pendingJitterMs = jitter
                try {
                    val endpoint = currentEndpoint()
                    service.networkQualityTest(
                        generation, "", endpoint, true, MAX_RUNTIME_SECONDS,
                        endpoint == "cloudflare-h3",
                    )
                } catch (e: Exception) {
                    finishTest(Result.failure(e))
                }
            }
        }
        timeoutJob = runOnDefaultDispatcher {
            delay(TEST_TIMEOUT_MS)
            onMainDispatcher {
                if (!testing || generation != testGeneration) return@onMainDispatcher
                try {
                    service.cancelNetworkQualityTest(generation)
                } catch (_: Exception) {
                }
                finishTest(
                    Result.failure(Exception(getString(R.string.network_quality_timeout)))
                )
            }
        }
    }

    /**
     * Clash API 累计流量 (downloadTotal, uploadTotal)；API 没开就不
     * 请求（9090 上可能是别的本地应用，不能把 secret 发过去，
     * 与 BackendStats 同一规矩），取不到返回 null。
     */
    private fun fetchTrafficTotals(): Pair<Long, Long>? {
        if (!DataStore.serviceState.connected || !DataStore.enableClashAPI) return null
        return try {
            val conn = java.net.URL("http://127.0.0.1:9090/connections")
                .openConnection(java.net.Proxy.NO_PROXY) as java.net.HttpURLConnection
            conn.apply {
                requestMethod = "GET"
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Authorization", "Bearer ${DataStore.clashApiSecret}")
                connectTimeout = 1500
                readTimeout = 1500
            }
            val body = try {
                conn.inputStream.bufferedReader().readText()
            } finally {
                conn.disconnect()
            }
            val obj = JSONObject(body)
            if (!obj.has("downloadTotal") || !obj.has("uploadTotal")) return null
            obj.optLong("downloadTotal") to obj.optLong("uploadTotal")
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 抖动：经隧道对 cp.cloudflare.com 连探 5 次取耗时标准差。
     * 探不到就返回 null，界面显「—」，不造数。
     */
    private fun measureJitterMs(): Int? {
        val samples = ArrayList<Long>()
        // 总时限封顶 10 秒：httpsGet 每段（SOCKS/TLS/状态行）各有
        // 独立超时，节点不通时 5 次能拖 40 秒+，会吃掉测速兜底
        // 超时余量。样本够 3 个且已耗 6 秒就停。
        val deadline = SystemClock.elapsedRealtime() + 10_000
        repeat(5) {
            val remaining = (deadline - SystemClock.elapsedRealtime()).toInt()
            if (remaining <= 0) return@repeat
            if (samples.size >= 3 && remaining < 4000) return@repeat
            val start = SystemClock.elapsedRealtime()
            try {
                Socks5Tunnel.httpsGet("cp.cloudflare.com", "/", minOf(4000, remaining))
                samples.add(SystemClock.elapsedRealtime() - start)
            } catch (_: Exception) {
                // 单次失败跳过，样本不够整项放弃。
            }
        }
        if (samples.size < 3) return null
        val mean = samples.average()
        val variance = samples.sumOf { (it - mean) * (it - mean) } / samples.size
        return sqrt(variance).toInt()
    }

    private fun finishTest(outcome: Result<JSONObject>) {
        testing = false
        testGeneration++
        ticker?.cancel()
        ticker = null
        timeoutJob?.cancel()
        timeoutJob = null
        binding.nqTest.isEnabled = true
        binding.nqTest.alpha = 1f
        updateStatus()
        val obj = outcome.getOrNull()
        if (obj == null) {
            showError(outcome.exceptionOrNull() ?: Exception("unknown error"))
            return
        }
        fillResults(obj)
    }

    /**
     * Phase label. v1 has no progress callback (Go side runs OnProgress=nil),
     * so the running phase is estimated from elapsed time: serial mode
     * splits the 20 s budget in half — download first, upload second.
     * The short idle probe at the start is folded into Download.
     */
    private fun updateStatus() {
        if (testing) shownElapsedMs = SystemClock.elapsedRealtime() - startMs
        val phase = when {
            !testing && startMs == 0L -> getString(R.string.network_quality_phase_idle)
            !testing -> getString(R.string.network_quality_phase_done)
            shownElapsedMs < MAX_RUNTIME_MS / 2 -> getString(R.string.network_quality_phase_download)
            else -> getString(R.string.network_quality_phase_upload)
        }
        binding.nqStatus.text =
            getString(R.string.network_quality_status, phase, shownElapsedMs / 1000)
    }

    private fun clearResults() {
        binding.nqProfile.text = "—"
        binding.nqIdleLatency.text = "—"
        binding.nqDownloadCapacity.text = "—"
        binding.nqUploadCapacity.text = "—"
        binding.nqDownloadRpm.text = "—"
        binding.nqUploadRpm.text = "—"
        binding.nqAccuracy.text = "—"
        binding.nqJitter.text = "—"
        binding.nqSpeedValue.text = "—"
        binding.nqDial.setFraction(0f)
    }

    private fun fillResults(obj: JSONObject) {
        binding.nqProfile.text = outboundDisplayName(obj.optString("outbound_tag"))
        // 四格卡片只显数字，单位是布局里的静态小字（243 设计图）。
        binding.nqIdleLatency.text = obj.optInt("idle_latency_ms").toString()
        binding.nqDownloadCapacity.text = formatMbps(obj.optLong("download_capacity_bps"))
        binding.nqUploadCapacity.text = formatMbps(obj.optLong("upload_capacity_bps"))
        // RPM=0 是探针全失败（H3/UDP 不通时常见），显 — 不冒充真数。
        binding.nqDownloadRpm.text = formatRpm(obj.optInt("download_rpm"))
        binding.nqUploadRpm.text = formatRpm(obj.optInt("upload_rpm"))
        val downloadMbps = obj.optLong("download_capacity_bps") / 1_000_000.0
        binding.nqSpeedValue.text = String.format(Locale.US, "%.1f", downloadMbps)
        binding.nqSpeedUnit.text = "Mbps"
        // 表盘弧按对数感缩放：50 Mbps 约半程，快慢都看得出差别。
        binding.nqDial.setFraction((downloadMbps / (downloadMbps + 50.0)).toFloat())
        binding.nqJitter.text = if (obj.has("jitter_ms")) {
            obj.optInt("jitter_ms").toString()
        } else "—"
        // 准确度综合取四项平均四舍五入，不造百分比（设计图
        // 98% 无数据来源）；取最低档会常年显低、误导。
        val accuracyAverage = listOf(
            obj.optInt("download_capacity_accuracy"),
            obj.optInt("upload_capacity_accuracy"),
            obj.optInt("download_rpm_accuracy"),
            obj.optInt("upload_rpm_accuracy"),
        ).average()
        binding.nqAccuracy.text = accuracyText(kotlin.math.round(accuracyAverage).toInt())
    }

    private fun accuracyText(value: Int): String = getString(
        when (value) {
            2 -> R.string.network_quality_accuracy_high
            1 -> R.string.network_quality_accuracy_medium
            else -> R.string.network_quality_accuracy_low
        }
    )

    private fun formatRpm(rpm: Int): String =
        if (rpm > 0) String.format(Locale.US, "%,d RPM", rpm) else "—"

    private fun formatMbps(bps: Long): String {
        val mbps = bps / 1_000_000.0
        return String.format(Locale.US, if (mbps >= 10) "%.1f" else "%.2f", mbps)
    }

    /**
     * An outbound tag is not a display name: the single-chain main node's
     * tag is "proxy", selector mode tags already are node display names,
     * and chained tags (c-…/g-…) cannot be resolved — show the tag as-is.
     */
    private fun outboundDisplayName(tag: String): String {
        if (tag == TAG_PROXY) {
            return try {
                RiftDatabase.proxyDao.getById(DataStore.currentProfile)?.displayName()
            } catch (_: Exception) {
                null
            } ?: tag
        }
        return tag.ifBlank {
            try {
                RiftDatabase.proxyDao.getById(DataStore.currentProfile)?.displayName()
            } catch (_: Exception) {
                null
            } ?: "—"
        }
    }

    private fun showError(error: Throwable) {
        AlertDialog.Builder(this@NetworkQualityActivity)
            .setTitle(R.string.error_title)
            .setMessage(error.readableMessage)
            .setPositiveButton(android.R.string.ok, null)
            .runCatching { show().also { it.applyRiftGlass() } }
    }

}
