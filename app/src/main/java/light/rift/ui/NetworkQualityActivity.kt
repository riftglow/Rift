package light.rift.ui

import android.os.Bundle
import android.os.SystemClock
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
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
import light.rift.ktx.runOnDefaultDispatcher
import org.json.JSONObject
import java.util.Locale

/**
 * Network quality screen (A7): runs [IRiftAppService.networkQualityTest]
 * against the current node through the bound service and shows idle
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

    companion object {
        private const val MAX_RUNTIME_SECONDS = 20
        private const val MAX_RUNTIME_MS = MAX_RUNTIME_SECONDS * 1000L
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = LayoutNetworkQualityBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.apply {
            setTitle(R.string.network_quality_test)
            setDisplayHomeAsUpEnabled(true)
            setHomeAsUpIndicator(R.drawable.baseline_arrow_back_24)
        }
        binding.nqTest.setOnClickListener { doTest() }
        updateStatus()
        serviceLink.connect(this, this)
    }

    override fun onDestroy() {
        ticker?.cancel()
        serviceLink.disconnect(this)
        super.onDestroy()
    }

    override fun onServiceConnected(service: IRiftAppService) {
        this.service = service
    }

    override fun onServiceDisconnected() {
        service = null
    }

    override fun stateChanged(state: BaseService.State, profileName: String?, msg: String?) {
        // Service state is already mirrored into DataStore by RiftConnection.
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
        startMs = SystemClock.elapsedRealtime()
        shownElapsedMs = 0L
        binding.nqTest.isEnabled = false
        binding.nqTest.alpha = 0.5f
        binding.waitLayout.isVisible = true
        clearResults()
        updateStatus()
        ticker = runOnDefaultDispatcher {
            while (testing) {
                delay(500)
                onMainDispatcher { updateStatus() }
            }
        }
        runOnDefaultDispatcher {
            val outcome = runProbe(service)
            onMainDispatcher { finishTest(outcome) }
        }
    }

    /** Run the probe synchronously; failures come back as a failed [Result]. */
    private fun runProbe(service: IRiftAppService): Result<JSONObject> {
        return try {
            Result.success(
                JSONObject(
                    service.networkQualityTest("", "", true, MAX_RUNTIME_SECONDS, false)
                )
            )
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun finishTest(outcome: Result<JSONObject>) {
        testing = false
        ticker?.cancel()
        ticker = null
        binding.nqTest.isEnabled = true
        binding.nqTest.alpha = 1f
        binding.waitLayout.isVisible = false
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
    }

    private fun fillResults(obj: JSONObject) {
        binding.nqProfile.text = outboundDisplayName(obj.optString("outbound_tag"))
        binding.nqIdleLatency.text =
            getString(R.string.network_quality_ms, obj.optInt("idle_latency_ms"))
        binding.nqDownloadCapacity.text = formatMbps(obj.optLong("download_capacity_bps"))
        binding.nqUploadCapacity.text = formatMbps(obj.optLong("upload_capacity_bps"))
        binding.nqDownloadRpm.text = obj.optInt("download_rpm").toString()
        binding.nqUploadRpm.text = obj.optInt("upload_rpm").toString()
        binding.nqAccuracy.text = listOf(
            accuracyText(obj.optInt("download_capacity_accuracy")),
            accuracyText(obj.optInt("upload_capacity_accuracy")),
            accuracyText(obj.optInt("download_rpm_accuracy")),
            accuracyText(obj.optInt("upload_rpm_accuracy")),
        ).joinToString(" / ")
    }

    private fun accuracyText(value: Int): String = getString(
        when (value) {
            2 -> R.string.network_quality_accuracy_high
            1 -> R.string.network_quality_accuracy_medium
            else -> R.string.network_quality_accuracy_low
        }
    )

    private fun formatMbps(bps: Long): String =
        String.format(Locale.US, "%.2f Mbps", bps / 1_000_000.0)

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
