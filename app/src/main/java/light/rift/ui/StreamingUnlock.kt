package light.rift.ui

import android.os.SystemClock
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import light.rift.core.utils.Socks5Tunnel
import light.rift.ktx.readableMessage
import java.net.URL

/**
 * 流媒体/AI/社交解锁检测（0.2.29 -26，第二批）：
 * OwnBox 的做法是 36 个服务、5 类、每服务手写分支（Netflix 两探针、
 * YouTube premium countryCode 正则、Disney+ HEAD 头……），表会随网站改版而烂，
 * 要长期维护。Rift 只做小表（11 个），且只判“能不能通”——对这些服务来说，
 * 通不通就是解锁问题本身（它们按出口地区直接封或直接放行）。
 * Netflix、Disney+ 不在表里：它们的解锁要查目录/片库（不是通不通），
 * 简单 GET 会误报“可用”，不列比列错好。
 * 探测走手动 SOCKS5 隧道（Socks5Tunnel）：-26 用的 OkHttp + java.net.socks.*
 * 系统属性在安卓上根本不起作用（SocksSocketImpl 不读这俩属性，拿 user.name
 * 加空密码去认证，全被服务端拒绝），11 个服务全报 "SOCKS : authentication failed"。
 * 这里直接发握手、账号密码、CONNECT，账号密码与配置里同一份。
 */
object StreamingUnlock {
    data class Service(val name: String, val url: String, val fallbackUrl: String? = null)
    enum class State { AVAILABLE, RESTRICTED, UNAVAILABLE }
    /** 备用复核的结论：NONE=主地址一次定结论；PRIMARY_ISSUE=主地址不通、备用地址通；
     * ADDRESS_UNREACHABLE=主备都不通（节点已事先探活，见 probeNodeAlive）。 */
    enum class Verdict { NONE, PRIMARY_ISSUE, ADDRESS_UNREACHABLE }
    data class Result(
        val service: Service,
        val state: State,
        val latencyMs: Long,
        val detail: String,
        val verdict: Verdict = Verdict.NONE,
        val fallbackCode: Int = 0,
    )

    // 备用地址 2026-12-02 逐个 curl 核实过（直连，HTTP 状态码）：
    // chat.openai.com 308、bard.google.com 301、claude.com 200、youtu.be 303、
    // www.spotify.com 301、m.bilibili.com 302、twitter.com 301、api.github.com 200、
    // sh.reddit.com 301（old.reddit.com 直连即 403，api.reddit.com 亦 403，不可用）、
    // web.telegram.org 200、en.wikipedia.org 301。
    // 注：部分备用地址 3xx 跳回主站，探针只读状态行不跟跳——备用站本身回包即证明
    // 隧道通、该服务的基础设施可达，判“主地址问题”成立。
    val SERVICES = listOf(
        // AI
        Service("ChatGPT", "https://chatgpt.com/", "https://chat.openai.com/"),
        Service("Gemini", "https://gemini.google.com/", "https://bard.google.com/"),
        Service("Claude", "https://claude.ai/", "https://claude.com/"),
        // 流媒体
        Service("YouTube", "https://www.youtube.com/", "https://youtu.be/"),
        Service("Spotify", "https://open.spotify.com/", "https://www.spotify.com/"),
        Service("Bilibili", "https://www.bilibili.com/", "https://m.bilibili.com/"),
        // 社交/开发
        Service("X", "https://x.com/", "https://twitter.com/"),
        Service("GitHub", "https://github.com/", "https://api.github.com/"),
        Service("Reddit", "https://www.reddit.com/", "https://sh.reddit.com/"),
        Service("Telegram", "https://telegram.org/", "https://web.telegram.org/"),
        Service("Wikipedia", "https://www.wikipedia.org/", "https://en.wikipedia.org/"),
    )

    /** 节点活否：经隧道 HTTPS GET cp.cloudflare.com（与 URL 测速同一目标），
     * 200–399 即通。cp.cloudflare.com 的 HTTPS 已核实（直连 curl 回 204）。
     * 返回 false 只说明“经隧道连不上这个地址”，调用方只在 VPN 连着时用它判节点。 */
    fun probeNodeAlive(): Boolean {
        return try {
            Socks5Tunnel.httpsGet("cp.cloudflare.com", "/", 4000).statusCode in 200..399
        } catch (_: Exception) {
            false
        }
    }

    /** 并行探全部服务；返回顺序与 SERVICES 一致。 */
    suspend fun checkAll(): List<Result> {
        return coroutineScope {
            SERVICES.map { service ->
                async { probe(service) }
            }.awaitAll()
        }
    }

    /** 单个服务：隧道 + TLS + GET，只读状态行。
     * 主地址判 UNAVAILABLE（连不上或 5xx 等）时，用备用地址复核一次：
     * 备用通（200–399）→ 主地址问题；备用也受限（403/429/451）→ 受限；
     * 备用也不通 → 节点可用但测试地址打不开（节点活否由 probeNodeAlive 事先探过）。
     * 主地址已是 AVAILABLE / RESTRICTED 时结论已定，不复核。 */
    private fun probe(service: Service): Result {
        val primary = probeUrl(service.url)
        if (primary.state != State.UNAVAILABLE) {
            return Result(service, primary.state, primary.latencyMs, primary.detail)
        }
        val fallbackUrl = service.fallbackUrl
            ?: return Result(service, primary.state, primary.latencyMs, primary.detail)
        val fallback = probeUrl(fallbackUrl)
        return when (fallback.state) {
            State.AVAILABLE, State.RESTRICTED -> Result(
                service, fallback.state, fallback.latencyMs, fallback.detail,
                Verdict.PRIMARY_ISSUE, fallback.statusCode,
            )
            State.UNAVAILABLE -> Result(
                service, State.UNAVAILABLE, primary.latencyMs, primary.detail,
                Verdict.ADDRESS_UNREACHABLE,
            )
        }
    }

    private data class ProbeOutcome(
        val state: State,
        val latencyMs: Long,
        val detail: String,
        val statusCode: Int,
    )

    /** 单个地址：隧道 + TLS + GET，只读状态行。 */
    private fun probeUrl(url: String): ProbeOutcome {
        val start = SystemClock.elapsedRealtime()
        return try {
            // GET（不用 HEAD：有些站对 HEAD 回 405）；只读响应头就关掉，不下载整页。
            val parsed = URL(url)
            val result = Socks5Tunnel.httpsGet(parsed.host, parsed.path.ifBlank { "/" }, 4000)
            val ms = SystemClock.elapsedRealtime() - start
            when (result.statusCode) {
                in 200..399 -> ProbeOutcome(State.AVAILABLE, ms, "HTTP ${result.statusCode}", result.statusCode)
                // 403/451 往往是地区封锁（不是连不上）；429 是被限流，也算受限。
                403, 429, 451 -> ProbeOutcome(State.RESTRICTED, ms, "HTTP ${result.statusCode}", result.statusCode)
                else -> ProbeOutcome(State.UNAVAILABLE, ms, "HTTP ${result.statusCode}", result.statusCode)
            }
        } catch (e: Exception) {
            ProbeOutcome(State.UNAVAILABLE, SystemClock.elapsedRealtime() - start, e.readableMessage, 0)
        }
    }
}
