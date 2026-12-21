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
import light.rift.ktx.RiftAlertDialogBuilder
import light.rift.ktx.runOnDefaultDispatcher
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
    // 迟到结果。抖动 245 起由 Go 侧与空闲延迟同批探针测出，
    // 随结果 JSON 回来，不再本地先测。
    private var testGeneration = 0
    private var timeoutJob: Job? = null
    // 244：真实阶段来自 Go 进度回调（0 空闲探针/1 下载/2 上传/
    // 3 完成），-1 = 还在空闲探针/拉配置的准备期。原按墙钟一半
    // 猜阶段 + 读 Clash 累计差值：测速流量经出站直拨不进
    // Clash 统计，数字恒 0.0、阶段也错位（实测截图）。
    private var progressPhase = -1

    companion object {
        // 代次号进程级单调：服务层待取消记录只写不清，实例级
        // 计数重进页面首测恒为 1，会撞上上次退出时的 cancel(1)
        // 被误判已取消（245 复核）。
        // 随机种子（247 M3）：进程重启后计数从 0 重来会撞上
        // :bg 侧残留的待取消记录/迟到回调，随机起点把串话
        // 概率压到可忽略（不重构取消协议的便宜缓解）。
        private val generationCounter =
            java.util.concurrent.atomic.AtomicInteger(
                java.util.concurrent.ThreadLocalRandom.current().nextInt(1, 1_000_000_000)
            )
        private const val MAX_RUNTIME_SECONDS = 20
        // UI 兜底超时：Go 侧空闲探针（至多 10 秒）+ 测速预算
        // 20 秒 + 健康探针 7 秒 + 10 秒宽限之上再留余量；到点取消并明示，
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
        // binder 未连上前禁用开始（247 M5）：连上前点开始只会
        // 误报未连接。onServiceConnected 里放开。
        binding.nqTest.isEnabled = false
        binding.nqTest.alpha = 0.5f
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
            Result.success(JSONObject(resultJson))
        } catch (e: Exception) {
            Result.failure(e)
        }
        finishTest(outcome)
    }

    override fun cbNetworkQualityProgress(
        requestId: Int, phase: Int, capacityBps: Long, rpm: Int, elapsedMs: Long,
    ) {
        if (!testing || requestId != testGeneration) return
        progressPhase = phase
        updateStatus()
        // 阶段切换首帧容量为 0，只切文案不塌表盘。
        if ((phase == 1 || phase == 2) && capacityBps > 0) {
            val mbps = capacityBps / 1_000_000.0
            binding.nqDial.setFraction((mbps / (mbps + 50.0)).toFloat())
            binding.nqSpeedValue.text = String.format(Locale.US, "%.1f", mbps)
            binding.nqSpeedUnit.text = "Mbps · " + getString(
                if (phase == 1) {
                    R.string.network_quality_phase_download
                } else {
                    R.string.network_quality_phase_upload
                }
            )
        }
    }

    override fun onServiceConnected(service: IRiftAppService) {
        this.service = service
        if (!testing) {
            binding.nqTest.isEnabled = true
            binding.nqTest.alpha = 1f
        }
    }

    override fun onServiceDisconnected() {
        service = null
        binding.nqTest.isEnabled = false
        binding.nqTest.alpha = 0.5f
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
        // 只看活动网络的传输类型（VPN 活动网络的 caps 带底层
        // 传输，与 ConfigurationFragment.isWifiConnected 同口径）。原写法
        // allNetworks.any{蜂窝} 是虚假提示：WiFi 在线时蜂窝网络
        // 也常驻待命，any 恒真、开着 WiFi 也弹移动数据确认
        // （2026-12-20 真机）。蜂窝且无 WiFi/以太网才算移动数据。
        val caps = cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        val activeHasUnderlying = caps != null && (
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            )
        val onCellular = if (activeHasUnderlying) {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        } else {
            // 活动网络 caps 不带底层传输时回落：已验证的非 VPN
            // 网络里有蜂窝、且无 WiFi/以太网，才算移动数据
            // （待命蜂窝无 VALIDATED，不误报）。
            val validated = cm?.allNetworks?.mapNotNull {
                cm.getNetworkCapabilities(it)
            }?.filter {
                !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    it.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            }.orEmpty()
            validated.any {
                it.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
            } && validated.none {
                it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    it.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            }
        }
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
        val generation = generationCounter.incrementAndGet()
        testGeneration = generation
        startMs = SystemClock.elapsedRealtime()
        shownElapsedMs = 0L
        binding.nqTest.isEnabled = false
        binding.nqTest.alpha = 0.5f
        progressPhase = -1
        clearResults()
        updateStatus()
        // 节点名开测就显，不等结果回来（原测速中一直显 —）。
        binding.nqProfile.text = outboundDisplayName("")
        ticker = runOnDefaultDispatcher {
            // 只刷已用秒数；指针与实时 Mbps 由 Go 进度回调驱动
            // （244，见 cbNetworkQualityProgress）。
            while (testing) {
                delay(500)
                onMainDispatcher { updateStatus() }
            }
        }
        // 243：异步发起，oneway 不堵 Binder，结果经
        // cbNetworkQualityResult 回来。空闲/抖动探针在 Go 侧
        // 测速前先跑（245，复用连接往返口径）。
        try {
            val endpoint = currentEndpoint()
            service.networkQualityTest(
                generation, "", endpoint, true, MAX_RUNTIME_SECONDS,
                endpoint == "cloudflare-h3",
            )
        } catch (e: Exception) {
            finishTest(Result.failure(e))
            return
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

    private fun finishTest(outcome: Result<JSONObject>) {
        testing = false
        testGeneration++
        ticker?.cancel()
        ticker = null
        timeoutJob?.cancel()
        timeoutJob = null
        // binder 已断开时不放开开始按钮（247 M5）。
        binding.nqTest.isEnabled = service != null
        binding.nqTest.alpha = if (service != null) 1f else 0.5f
        updateStatus()
        val obj = outcome.getOrNull()
        if (obj == null) {
            binding.nqSpeedUnit.text = "Mbps"
            showError(outcome.exceptionOrNull() ?: Exception("unknown error"))
            return
        }
        fillResults(obj)
    }

    /** 阶段文案按 Go 进度回调的真实阶段（244），不按墙钟猜。 */
    private fun updateStatus() {
        if (testing) shownElapsedMs = SystemClock.elapsedRealtime() - startMs
        val phase = when {
            !testing && startMs == 0L -> getString(R.string.network_quality_phase_idle)
            !testing -> getString(R.string.network_quality_phase_done)
            progressPhase == 1 -> getString(R.string.network_quality_phase_download)
            progressPhase == 2 -> getString(R.string.network_quality_phase_upload)
            progressPhase == 4 -> getString(R.string.network_quality_phase_checking)
            progressPhase == 3 -> getString(R.string.network_quality_phase_done)
            else -> getString(R.string.network_quality_phase_preparing)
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
        binding.nqSpeedUnit.text = "Mbps"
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
        // 246：测速后出口健康检查不通明示，不让用户以为软件断线
        // （SS 节点被服务端限流时核心活着、重启没用、换节点就好）。
        if (obj.has("exit_healthy") && !obj.optBoolean("exit_healthy", true)) {
            runCatching {
                RiftAlertDialogBuilder(this)
                    .setTitle(R.string.network_quality_exit_unhealthy_title)
                    .setMessage(R.string.network_quality_exit_unhealthy)
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            }
        }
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
        // 253：原始英文错误（fetch config: context canceled 等）
        // 用户看不懂，映射成明示文案；原始错误已由 Go 侧
        // NetworkQualityTrace 留日志。
        val raw = error.readableMessage
        val message = if (
            raw.contains("context canceled") || raw.contains("fetch config")
        ) {
            getString(R.string.network_quality_unreachable)
        } else {
            raw
        }
        RiftAlertDialogBuilder(this@NetworkQualityActivity)
            .setTitle(R.string.error_title)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .runCatching { show().also { it.applyRiftGlass() } }
    }

}
