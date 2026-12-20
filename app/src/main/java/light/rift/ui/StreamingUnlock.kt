package light.rift.ui

import android.os.SystemClock
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import light.rift.core.utils.Socks5Tunnel
import light.rift.ktx.readableMessage
import java.net.URL

/**
 * 服务诊断（239 精致化，原流媒体解锁）：AI / 流媒体 / 常用三分类，
 * 状态码 + 特征串双判，判不了报 UNKNOWN（无法判断），不学 OwnBox
 * 「有响应=可用」的宽松报绿——Netflix/Disney+ 只在命中受限特征或
 * 403/451 时判受限，200 无特征也只报无法判断（片库解锁测不出来）。
 * 地区取服务响应本身（cdn-cgi/trace 的 loc、YouTube countryCode、
 * Gemini 地区标记），不拿缓存出口 IP 冒充。
 * 探测走手动 SOCKS5 隧道（Socks5Tunnel，经 mixed 入站）：App 自身
 * 流量不进 TUN，裸连会测成直连。并发 6、单服务超时 5 秒。
 * 服务与服务地图 21 家多有重叠（OpenAI/Netflix/Disney/Spotify/Google/
 * GitHub/Telegram/X/Reddit），诊断表按可判定性取舍，不硬凑。
 */
object StreamingUnlock {

    enum class Category { AI, STREAMING, COMMON }
    enum class State { AVAILABLE, RESTRICTED, UNAVAILABLE, UNKNOWN }
    enum class Verdict { NONE, PRIMARY_ISSUE, ADDRESS_UNREACHABLE }

    /** 判定方式：不同服务能拿到的真凭据不同，逐个写死。 */
    enum class Kind { TRACE, GEMINI, YOUTUBE, CATALOG, SPOTIFY, GENERIC }

    data class Service(
        val name: String,
        val category: Category,
        val kind: Kind,
        val url: String,
        val fallbackUrl: String? = null,
        /** 行首细线图标的单字/符号（黑白语言，不用品牌原图标）。 */
        val glyph: String = "·",
    )

    data class Result(
        val service: Service,
        val state: State,
        val latencyMs: Long,
        val detail: String,
        val region: String? = null,
        val verdict: Verdict = Verdict.NONE,
        val fallbackCode: Int = 0,
    )

    val SERVICES = listOf(
        // AI
        Service("ChatGPT", Category.AI, Kind.TRACE,
            "https://chat.openai.com/cdn-cgi/trace", glyph = "✦"),
        Service("Claude", Category.AI, Kind.TRACE,
            "https://claude.ai/cdn-cgi/trace", glyph = "✳"),
        Service("Gemini", Category.AI, Kind.GEMINI,
            "https://gemini.google.com/", glyph = "◆"),
        // 流媒体
        Service("YouTube", Category.STREAMING, Kind.YOUTUBE,
            "https://www.youtube.com/premium?hl=en", glyph = "▸"),
        Service("Netflix", Category.STREAMING, Kind.CATALOG,
            "https://www.netflix.com/", glyph = "N"),
        Service("Disney+", Category.STREAMING, Kind.CATALOG,
            "https://www.disneyplus.com/", glyph = "D"),
        Service("Spotify", Category.STREAMING, Kind.SPOTIFY,
            "https://open.spotify.com/", glyph = "♪"),
        // 常用
        Service("Google", Category.COMMON, Kind.GENERIC,
            "https://www.google.com/generate_204", glyph = "G"),
        Service("GitHub", Category.COMMON, Kind.GENERIC,
            "https://github.com/", "https://api.github.com/", glyph = "⌥"),
        Service("Telegram", Category.COMMON, Kind.GENERIC,
            "https://telegram.org/", "https://web.telegram.org/", glyph = "T"),
        Service("X", Category.COMMON, Kind.GENERIC,
            "https://x.com/", "https://twitter.com/", glyph = "X"),
        Service("Reddit", Category.COMMON, Kind.GENERIC,
            "https://www.reddit.com/", "https://sh.reddit.com/", glyph = "R"),
        Service("Wikipedia", Category.COMMON, Kind.GENERIC,
            "https://www.wikipedia.org/", "https://en.wikipedia.org/", glyph = "W"),
    )

    // ChatGPT / Claude 不开放地区（trace loc 命中即受限）。
    private val AI_BLOCKED = setOf("AF", "BY", "CN", "CU", "HK", "IR", "KP", "MO", "RU", "SY", "VE")
    // Gemini 不开放地区三字母码（标记扫到才判，扫不到报无法判断）。
    private val GEMINI_BLOCKED = setOf("CHN", "HKG", "MAC", "RUS", "BLR", "IRN", "PRK", "CUB", "SYR", "AFG")

    /** 节点活否：经隧道 HTTPS GET cp.cloudflare.com，200–399 即通。 */
    fun probeNodeAlive(): Boolean {
        return try {
            Socks5Tunnel.httpsGet("cp.cloudflare.com", "/", 4000).statusCode in 200..399
        } catch (_: Exception) {
            false
        }
    }

    /** 并发 6 探全部服务；返回顺序与 SERVICES 一致。 */
    suspend fun checkAll(): List<Result> {
        val gate = Semaphore(6)
        return coroutineScope {
            SERVICES.map { service ->
                async { gate.withPermit { probe(service) } }
            }.awaitAll()
        }
    }

    private fun probe(service: Service): Result {
        val start = SystemClock.elapsedRealtime()
        val primary = probeUrl(service, service.url, 5000)
        val ms = SystemClock.elapsedRealtime() - start
        // 只有 GENERIC（判通不通）才用备用地址复核；真判定类主地址
        // 结论已定，备用地址判不出地区/受限，复核只会误导。
        if (service.kind != Kind.GENERIC || primary.state != State.UNAVAILABLE) {
            return Result(service, primary.state, ms, primary.detail, primary.region)
        }
        val fallbackUrl = service.fallbackUrl
            ?: return Result(service, primary.state, ms, primary.detail, primary.region)
        val fallback = probeUrl(service, fallbackUrl, 3000)
        val totalMs = SystemClock.elapsedRealtime() - start
        return when (fallback.state) {
            State.AVAILABLE, State.RESTRICTED -> Result(
                service, fallback.state, totalMs, fallback.detail, fallback.region,
                Verdict.PRIMARY_ISSUE, fallback.statusCode,
            )
            else -> Result(
                service, State.UNAVAILABLE, ms, primary.detail, null,
                Verdict.ADDRESS_UNREACHABLE,
            )
        }
    }

    private data class Outcome(
        val state: State,
        val detail: String,
        val region: String? = null,
        val statusCode: Int = 0,
    )

    private fun probeUrl(service: Service, url: String, timeoutMs: Int): Outcome {
        return try {
            val parsed = URL(url)
            val path = buildString {
                append(parsed.path.ifBlank { "/" })
                if (!parsed.query.isNullOrBlank()) append('?').append(parsed.query)
            }
            if (service.kind == Kind.GENERIC) {
                val r = Socks5Tunnel.httpsGet(parsed.host, path, timeoutMs)
                val (state, detail) = judgeGeneric(r.statusCode)
                Outcome(state, detail, null, r.statusCode)
            } else {
                // 跟跳转（至多 3 跳）：YouTube /premium 先 302 到带
                // countryCode 的页面，不跟就永远无法判断（242 真机）。
                // Gemini/YouTube 页面大、地区标记埋得深，body 上限放宽
                // 到 1MB，256KB 截断会把标记切掉。
                val maxBytes = if (service.kind == Kind.GEMINI ||
                    service.kind == Kind.YOUTUBE
                ) 1024 * 1024 else 256 * 1024
                // 只有靠页面内容判地区的两家跟跳转，其余单请求不放大。
                val r = if (service.kind == Kind.GEMINI ||
                    service.kind == Kind.YOUTUBE
                ) {
                    fetchFollowingRedirects(url, timeoutMs, maxBytes)
                } else {
                    Socks5Tunnel.httpsGetBody(parsed.host, path, timeoutMs, maxBytes)
                }
                val judged = judge(service.kind, r.statusCode, r.body)
                Outcome(judged.first, judged.third, judged.second, r.statusCode)
            }
        } catch (e: Exception) {
            Outcome(State.UNAVAILABLE, e.readableMessage)
        }
    }

    private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)

    /**
     * 跟至多 3 跳 https 跳转；无 Location / 非 https / 超跳数就停在
     * 当前响应。总预算封顶（单跳超时按剩余给），不让一家拖住整页；
     * 后跳失败时退回前跳响应判定（302 空 body 判无法判断），
     * 不把已连通的服务误报不可用。
     */
    private fun fetchFollowingRedirects(
        url: String, timeoutMs: Int, maxBytes: Int,
    ): Socks5Tunnel.HttpsBodyResult {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs * 2L
        var current = url
        var hops = 0
        var last: Socks5Tunnel.HttpsBodyResult? = null
        while (true) {
            val u = URL(current)
            val path = buildString {
                append(u.path.ifBlank { "/" })
                if (!u.query.isNullOrBlank()) append('?').append(u.query)
            }
            val remaining = (deadline - SystemClock.elapsedRealtime()).toInt()
            if (remaining <= 0) {
                last?.let { return it }
                throw java.io.IOException("timeout")
            }
            val r = try {
                Socks5Tunnel.httpsGetBody(
                    u.host, path, minOf(timeoutMs, remaining), maxBytes
                )
            } catch (e: Exception) {
                last?.let { return it }
                throw e
            }
            last = r
            val next = if (r.statusCode in REDIRECT_CODES && hops < 3) {
                resolveRedirect(current, r.location)
            } else null
            if (next == null) return r
            current = next
            hops++
        }
    }

    /** Location 解析（纯函数，单测覆盖）：相对路径按当前 URL 补全，只跟 https。 */
    fun resolveRedirect(current: String, location: String?): String? {
        if (location.isNullOrBlank()) return null
        val resolved = try {
            URL(URL(current), location.trim())
        } catch (_: Exception) {
            return null
        }
        if (resolved.protocol != "https") return null
        // 隧道只连 443：显式非 443 端口、含空格的畸形 Location 不跟。
        if (resolved.port != -1 && resolved.port != 443) return null
        if (location.any { it == ' ' || it == '\r' || it == '\n' }) return null
        return resolved.toString()
    }

    // ---- 纯判定（单测覆盖）：返回 (状态, 地区, 说明) ----

    fun judge(kind: Kind, status: Int, body: String): Triple<State, String?, String> =
        when (kind) {
            Kind.TRACE -> judgeTrace(status, body)
            Kind.GEMINI -> judgeGemini(status, body)
            Kind.YOUTUBE -> judgeYouTube(status, body)
            Kind.CATALOG -> judgeCatalog(status, body)
            Kind.SPOTIFY -> judgeSpotify(status, body)
            Kind.GENERIC -> {
                val (state, detail) = judgeGeneric(status)
                Triple(state, null, detail)
            }
        }

    /** cdn-cgi/trace：loc=XX 是 Cloudflare 按出口判的地区，比 IP 库准。 */
    fun judgeTrace(status: Int, body: String): Triple<State, String?, String> {
        if (status == 451) return Triple(State.RESTRICTED, null, "HTTP $status")
        if (status == 403 || status == 429) {
            // 403 可能是人机校验、429 是限流，都不是地区结论。
            return Triple(State.UNKNOWN, null, "HTTP $status")
        }
        if (status !in 200..399) return Triple(State.UNAVAILABLE, null, "HTTP $status")
        val loc = Regex("""(?m)^loc=([A-Z]{2})$""").find(body)?.groupValues?.get(1)
            ?: return Triple(State.UNKNOWN, null, "HTTP $status")
        return if (loc in AI_BLOCKED) {
            Triple(State.RESTRICTED, loc, loc)
        } else {
            Triple(State.AVAILABLE, loc, loc)
        }
    }

    /** Gemini 首页地区标记 ,2,1,200,"XXX"；扫不到不报绿（OwnBox 默认可用是误报源）。 */
    fun judgeGemini(status: Int, body: String): Triple<State, String?, String> {
        if (status == 403 || status == 451) {
            return Triple(State.RESTRICTED, null, "HTTP $status")
        }
        if (status !in 200..399) return Triple(State.UNAVAILABLE, null, "HTTP $status")
        // 标记容忍空白变体；仍扫不到就无法判断，不默认报绿。
        val code = Regex(""",\s*2\s*,\s*1\s*,\s*200\s*,\s*"([A-Z]{3})"""")
            .find(body)?.groupValues?.get(1)
            ?: return Triple(State.UNKNOWN, null, "HTTP $status")
        return if (code in GEMINI_BLOCKED) {
            Triple(State.RESTRICTED, code, code)
        } else {
            Triple(State.AVAILABLE, code, code)
        }
    }

    /** YouTube Premium 页 countryCode；测的是 Premium 地区口径。 */
    fun judgeYouTube(status: Int, body: String): Triple<State, String?, String> {
        if (status == 429) return Triple(State.UNKNOWN, null, "HTTP $status")
        if (status !in 200..399) return Triple(State.UNAVAILABLE, null, "HTTP $status")
        val lower = body.lowercase()
        if ("premium is not available" in lower ||
            "not available in your country/region" in lower ||
            "not available in your country" in lower
        ) {
            return Triple(State.RESTRICTED, null, "HTTP $status")
        }
        val country = Regex(""""countryCode"\s*:\s*"([A-Z]{2})"""").find(body)
            ?.groupValues?.get(1)
            ?: Regex("""GL["']?\s*[:=]\s*["']([A-Z]{2})["']""").find(body)?.groupValues?.get(1)
            ?: return Triple(State.UNKNOWN, null, "HTTP $status")
        return Triple(State.AVAILABLE, country, country)
    }

    /**
     * Netflix / Disney+：片库解锁简单 GET 测不出来。命中受限特征或
     * 403/451 判受限；200 无特征只报无法判断，绝不报可用。
     */
    fun judgeCatalog(status: Int, body: String): Triple<State, String?, String> {
        if (status == 429) return Triple(State.UNKNOWN, null, "HTTP $status")
        if (status == 403 || status == 451) {
            return Triple(State.RESTRICTED, null, "HTTP $status")
        }
        if (status !in 200..399) return Triple(State.UNAVAILABLE, null, "HTTP $status")
        val lower = body.lowercase()
        val restrictedMarkers = listOf(
            "not available in your country",
            "isn't available in your country",
            "not available in your region",
            "isn't available in your region",
            "unavailable in your country",
            "unavailable in your region",
        )
        if (restrictedMarkers.any { it in lower }) {
            return Triple(State.RESTRICTED, null, "HTTP $status")
        }
        return Triple(State.UNKNOWN, null, "HTTP $status")
    }

    /** Spotify：受限地区首页带明确文案；200 且无文案判可用。 */
    fun judgeSpotify(status: Int, body: String): Triple<State, String?, String> {
        val lower = body.lowercase()
        if ("not available in your country" in lower ||
            Regex(""""isservicerestricted"\s*:\s*true""").containsMatchIn(lower)
        ) {
            return Triple(State.RESTRICTED, null, "HTTP $status")
        }
        return when {
            status in 200..399 -> Triple(State.AVAILABLE, null, "HTTP $status")
            status == 403 || status == 451 ->
                Triple(State.RESTRICTED, null, "HTTP $status")
            status == 429 -> Triple(State.UNKNOWN, null, "HTTP $status")
            else -> Triple(State.UNAVAILABLE, null, "HTTP $status")
        }
    }

    /** 通用通断：200–399 可用，403/429/451 受限，其余不可用。 */
    fun judgeGeneric(status: Int): Pair<State, String> = when (status) {
        in 200..399 -> State.AVAILABLE to "HTTP $status"
        403, 451 -> State.RESTRICTED to "HTTP $status"
        429 -> State.UNKNOWN to "HTTP $status"
        else -> State.UNAVAILABLE to "HTTP $status"
    }
}
