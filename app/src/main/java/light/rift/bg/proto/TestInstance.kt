package light.rift.bg.proto

import light.rift.BuildConfig
import light.rift.database.ProxyEntity
import light.rift.fmt.buildConfig
import light.rift.ktx.Logs
import light.rift.ktx.runOnDefaultDispatcher
import light.rift.ktx.tryResume
import light.rift.ktx.tryResumeWithException
import libcore.Libcore
import light.rift.core.net.LocalResolverImpl
import kotlin.coroutines.suspendCoroutine

/**
 * A throwaway core used for one latency probe: it builds a test-only
 * config for [profile], starts the core, runs [Libcore.urlTest] against
 * [link], and tears everything down. Nothing here touches the running
 * service instance.
 */
class TestInstance(
    profile: ProxyEntity,
    val link: String,
    private val timeout: Int,
) : BoxInstance(profile) {

    /** Run the probe and return the measured latency in milliseconds. */
    suspend fun doTest(): Int = runProbe { Libcore.urlTest(it, link, timeout) }

    /**
     * Run the download probe: GET [link] through this core's default
     * outbound, at most [maxBytes] bytes / [maxSeconds] seconds. Returns the
     * raw JSON from Libcore.downloadTest (bytes/ms/mbps/timeout). The
     * constructor [timeout] is only for [doTest]; the download uses its own
     * caps passed here.
     */
    suspend fun doDownloadTest(link: String, maxBytes: Long, maxSeconds: Int): String =
        runProbe { Libcore.downloadTest(it, link, maxBytes, maxSeconds) }

    private suspend fun <T> runProbe(probe: (libcore.BoxInstance) -> T): T =
        suspendCoroutine { continuation ->
            runOnDefaultDispatcher {
                use {
                    try {
                        init()
                        launch()
                        continuation.tryResume(probe(box))
                    } catch (e: Exception) {
                        continuation.tryResumeWithException(e)
                    }
                }
            }
        }

    override fun buildConfig() {
        config = buildConfig(profile, true)
    }

    override suspend fun loadConfig() {
        // Deliberately no destroyAllJsi call here.
        if (BuildConfig.DEBUG) Logs.d(config.config)
        // 358 优化第二批：走测速专用入口（不注册 PlatformLogWriter），
        // 核心便不再强制建 CacheFile/trafficManager/clashMode——
        // 此前每测一个节点建+删一份 bbolt 临时缓存、ensureYacd 同步
        // IO 串行排队、还覆盖主实例的全局日志级别。已知边缘：整份
        // 自定义配置或 customConfigJson 写了 clash_mode 路由的，
        // 测速时该规则不匹配（无 clashMode manager），出口可能与
        // 正式连接不同；生成配置不受影响。测速核心日志被丢弃，
        // debug 级别只有 URLTestTrace 回来。
        box = Libcore.newTestSingBoxInstance(config.config, LocalResolverImpl)
    }

}
