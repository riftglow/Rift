package light.rift.bg.proto

import light.rift.database.DataStore
import light.rift.database.ProxyEntity
import org.json.JSONObject

/**
 * One-shot download-speed probe: spins a throwaway core up for the given
 * profile (same [TestInstance] as [UrlTest]), GETs the configured test file
 * through the node's default outbound and measures throughput. The Go side
 * ([Libcore.downloadTest]) caps bytes and seconds; hitting the time cap
 * still returns the partial result instead of an error.
 */
class DownloadTest {

    /** Probe target, read from the data store at construction time. */
    val link: String = DataStore.downloadTestURL

    /** Per-node byte cap, from settings (MB). */
    private val maxBytes: Long = DataStore.downloadTestMaxMB * 1024L * 1024L

    /** Per-node time cap in seconds, from settings. */
    private val maxSeconds: Int = DataStore.downloadTestMaxSeconds

    /** Result of one probe: raw counters plus the derived average speed. */
    data class Result(
        val bytes: Long,
        val ms: Long,
        val mbps: Double,
        val timeout: Boolean,
    ) {
        /** Average download speed in bytes/s, from measured bytes and time. */
        val bytesPerSecond: Long get() = if (ms > 0) bytes * 1000L / ms else 0L
    }

    /** Run the probe for [profile]; throws on failure like [UrlTest.doTest]. */
    suspend fun doTest(profile: ProxyEntity): Result {
        // Constructor timeout 只供 doTest() 用；下载走自己的 maxBytes/maxSeconds。
        val json = TestInstance(profile, link, maxSeconds * 1000)
            .doDownloadTest(link, maxBytes, maxSeconds)
        val obj = JSONObject(json)
        return Result(
            bytes = obj.optLong("bytes"),
            ms = obj.optLong("ms"),
            mbps = obj.optDouble("mbps"),
            timeout = obj.optBoolean("timeout"),
        )
    }

}
