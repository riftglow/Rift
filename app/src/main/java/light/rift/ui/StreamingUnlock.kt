package light.rift.ui

import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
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
 * 「有响应=可用」的宽松报绿。Netflix/Disney+ 243 起查片库/落地
 * 重定向（跟 OwnBox/FlClash 的探针片，选经典不易下架的），但判定
 * 仍看状态码与特征：403 拦截页不报可用。
 * 地区取服务响应本身（cdn-cgi/trace 的 loc、YouTube countryCode、
 * Gemini 地区标记），不拿缓存出口 IP 冒充。
 * 探测走手动 SOCKS5 隧道（Socks5Tunnel，经 mixed 入站）：App 自身
 * 流量不进 TUN，裸连会测成直连。并发 6、单服务全程预算 8 秒。
 * 服务与服务地图 21 家多有重叠（OpenAI/Netflix/Disney/Spotify/Google/
 * GitHub/Telegram/X/Reddit），诊断表按可判定性取舍，不硬凑。
 */
object StreamingUnlock {

    enum class Category { AI, STREAMING, COMMON }
    enum class State { AVAILABLE, RESTRICTED, UNAVAILABLE, UNKNOWN }
    enum class Verdict { NONE, PRIMARY_ISSUE, ADDRESS_UNREACHABLE }

    /** 判定方式：不同服务能拿到的真凭据不同，逐个写死。 */
    enum class Kind { TRACE, GEMINI, YOUTUBE, NETFLIX, DISNEY, SPOTIFY, GENERIC }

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
        // Netflix 探针片（FlClash/OwnBox 同款经典片，不易下架）：
        // 主探 81280792，404/403 时用 70143836 复核，地区取
        // 80018499 的重定向后缀。见 probeNetflix。
        Service("Netflix", Category.STREAMING, Kind.NETFLIX,
            "https://www.netflix.com/title/81280792", glyph = "N"),
        Service("Disney+", Category.STREAMING, Kind.DISNEY,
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

    // 并发闸进程级共享（247 H3）：每次 checkAll 新建 Semaphore
    // 时，取消后旧一轮阻塞线程与新一轮叠加，并发翻倍打节点。
    private val gate = Semaphore(6)

    /** 并发 6 探全部服务；返回顺序与 SERVICES 一致。 */
    suspend fun checkAll(): List<Result> {
        return coroutineScope {
            val jobs = SERVICES.map { service ->
                // 阻塞 socket IO 走 IO 线程池，不占 Default（H3）。
                async(Dispatchers.IO) { gate.withPermit { probe(service) } }
            }
            try {
                jobs.awaitAll()
            } catch (e: CancellationException) {
                // 取消不停阻塞 IO：逐个关活跃 socket，read 立即
                // 抛错、线程与并发闸随之释放（H3）。
                Socks5Tunnel.closeActiveSockets()
                throw e
            }
        }
    }

    private fun probe(service: Service): Result {
        if (service.kind == Kind.NETFLIX) return probeNetflix(service)
        val start = SystemClock.elapsedRealtime()
        // 预算是连接+TLS+body 全程（247 H2 绝对 deadline），慢节点
        // 给足 8 秒防假红；备用复核同理 5 秒。
        val primary = probeUrl(service, service.url, 8000)
        val ms = SystemClock.elapsedRealtime() - start
        // 只有 GENERIC（判通不通）才用备用地址复核；真判定类主地址
        // 结论已定，备用地址判不出地区/受限，复核只会误导。
        if (service.kind != Kind.GENERIC || primary.state != State.UNAVAILABLE) {
            return Result(service, primary.state, ms, primary.detail, primary.region)
        }
        val fallbackUrl = service.fallbackUrl
            ?: return Result(service, primary.state, ms, primary.detail, primary.region)
        val fallback = probeUrl(service, fallbackUrl, 5000)
        val totalMs = SystemClock.elapsedRealtime() - start
        return when (fallback.state) {
            State.AVAILABLE, State.RESTRICTED -> Result(
                service, fallback.state, totalMs, fallback.detail, fallback.region,
                Verdict.PRIMARY_ISSUE, fallback.statusCode,
            )
            // 备用地址无法判断（如 429）不吞成不可达（247 H1）。
            State.UNKNOWN -> Result(
                service, State.UNKNOWN, totalMs, fallback.detail, null,
            )
            else -> Result(
                service, State.UNAVAILABLE, totalMs, primary.detail, null,
                Verdict.ADDRESS_UNREACHABLE,
            )
        }
    }

    /**
     * Netflix 查片库（243，跟 OwnBox/FlClash 探针片）：主探片名页
     * 200/3xx 即片库可达，再取第三片重定向后缀作地区；主探
     * 404/403 时用第二片复核，两片都 404 是片库受限（仅自制）、
     * 403 是 IP 被判代理/地区不支持。OwnBox 只看有无响应，403
     * 拦截页也报可用；这里状态码 + 受限特征双判。
     */
    private fun probeNetflix(service: Service): Result {
        val start = SystemClock.elapsedRealtime()
        // 总预算 15 秒封顶：单次 httpsGetBody 超时是 per-read 的，
        // 慢节点下三请求串行能拖住整页渲染。按剩余分配单跳超时。
        val deadline = start + 15_000
        fun fetchTitle(id: String, maxBytes: Int = 256 * 1024): Socks5Tunnel.HttpsBodyResult {
            val remaining = (deadline - SystemClock.elapsedRealtime()).toInt()
            if (remaining <= 0) throw java.io.IOException("timeout")
            return Socks5Tunnel.httpsGetBody(
                "www.netflix.com", "/title/$id", minOf(5000, remaining), maxBytes
            )
        }
        fun fetchRegion(): String? = try {
            // 只要 Location，body 少读。
            parseNetflixRegion(fetchTitle("80018499", 16 * 1024).location)
        } catch (_: Exception) {
            null
        }
        return try {
            val first = fetchTitle("81280792")
            val firstJudged = judgeNetflix(
                first.statusCode, first.body, null, null, first.location, null,
                first.complete, true,
            )
            if (firstJudged.first == State.AVAILABLE) {
                val region = fetchRegion()
                val ms = SystemClock.elapsedRealtime() - start
                return Result(service, State.AVAILABLE, ms, region ?: firstJudged.third, region)
            }
            if (first.statusCode == 429 || first.statusCode >= 500) {
                val ms = SystemClock.elapsedRealtime() - start
                return Result(service, firstJudged.first, ms, firstJudged.third, null)
            }
            val second = try {
                fetchTitle("70143836")
            } catch (e: Exception) {
                // 复核失败不吞第一片证据：403 已定受限，404 证据不足。
                val ms = SystemClock.elapsedRealtime() - start
                val state = if (first.statusCode == 403 || first.statusCode == 451) {
                    State.RESTRICTED
                } else {
                    State.UNKNOWN
                }
                return Result(service, state, ms, "HTTP ${first.statusCode}")
            }
            val judged = judgeNetflix(
                first.statusCode, first.body, second.statusCode, second.body,
                first.location, second.location, first.complete, second.complete,
            )
            val region = if (judged.first == State.AVAILABLE) fetchRegion() else null
            val ms = SystemClock.elapsedRealtime() - start
            Result(service, judged.first, ms, region ?: judged.third, region)
        } catch (e: Exception) {
            val ms = SystemClock.elapsedRealtime() - start
            Result(service, State.UNAVAILABLE, ms, e.readableMessage)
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
                val judged = judge(service.kind, r.statusCode, r.body, r.location, r.complete)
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

    fun judge(
        kind: Kind, status: Int, body: String, location: String? = null,
        complete: Boolean = true,
    ): Triple<State, String?, String> {
        val judged = when (kind) {
            Kind.TRACE -> judgeTrace(status, body)
            Kind.GEMINI -> judgeGemini(status, body)
            Kind.YOUTUBE -> judgeYouTube(status, body)
            // Netflix 走 probeNetflix 多请求判定，单请求入口只作兜底。
            Kind.NETFLIX -> judgeNetflix(status, body, null, null)
            Kind.DISNEY -> judgeDisney(status, body, location)
            Kind.SPOTIFY -> judgeSpotify(status, body)
            Kind.GENERIC -> {
                val (state, detail) = judgeGeneric(status)
                Triple(state, null, detail)
            }
        }
        // 截断 body（247 H5）：受限实锤与带地区的正面标记保留；
        // 靠「没看到受限文案」报的可用降为无法判断。
        if (!complete && judged.first == State.AVAILABLE && judged.second == null) {
            return Triple(State.UNKNOWN, null, judged.third)
        }
        return judged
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

    private val RESTRICTED_MARKERS = listOf(
        "not available in your country",
        "isn't available in your country",
        "not available in your region",
        "isn't available in your region",
        "unavailable in your country",
        "unavailable in your region",
    )

    private fun hasRestrictedMarker(body: String): Boolean {
        val lower = body.lowercase()
        return RESTRICTED_MARKERS.any { it in lower }
    }

    private data class Probe(
        val status: Int, val body: String,
        val location: String?, val complete: Boolean,
    )

    /**
     * Netflix 片名页判定（243）：任一探针片 200/3xx 且无受限特征
     * 即片库可达；两片都 404 是片库受限（该地区只有自制或片子
     * 不在本地库）；403/451 是 IP 被判代理或地区不支持；429 限流
     * 报无法判断。second 为 null 表示主探已定论、未复核。
     */
    fun judgeNetflix(
        firstStatus: Int, firstBody: String,
        secondStatus: Int?, secondBody: String?,
        firstLocation: String? = null, secondLocation: String? = null,
        firstComplete: Boolean = true, secondComplete: Boolean = true,
    ): Triple<State, String?, String> {
        val probes = buildList {
            add(Probe(firstStatus, firstBody, firstLocation, firstComplete))
            if (secondStatus != null) {
                add(Probe(secondStatus, secondBody ?: "", secondLocation, secondComplete))
            }
        }
        if (probes.any { it.status == 429 }) {
            return Triple(State.UNKNOWN, null, "HTTP 429")
        }
        // 可达证据：200 无受限特征，或 3xx 仍跳片名页（地区后缀
        // 变体）。302 到 /login、首页、unavailable 不是片库可达，
        // 任意 3xx 报可用是误报绿主通道。
        fun accessible(p: Probe): Boolean = when {
            // 200 须有正面标记（247 H5）：空 200/截断 body 无
            // 受限文案不等于片库可达，与 Disney 同口径。
            p.status in 200..299 -> p.complete &&
                !hasRestrictedMarker(p.body) &&
                "netflix" in p.body.lowercase()
            p.status in 300..399 -> {
                val location = p.location?.lowercase()
                location?.contains("/title/") == true &&
                    location.contains("unavailable") != true
            }
            else -> false
        }
        if (probes.any { accessible(it) }) {
            val code = probes.first { accessible(it) }.status
            return Triple(State.AVAILABLE, null, "HTTP $code")
        }
        if (probes.any {
                it.status in 200..399 &&
                    (hasRestrictedMarker(it.body) ||
                        it.location?.lowercase()?.contains("unavailable") == true)
            }
        ) {
            // 200 带受限文案或跳 unavailable：地区受限，不是片库。
            return Triple(State.RESTRICTED, null, "HTTP 200")
        }
        if (probes.any { it.status in 200..299 }) {
            // 200 但无正面标记或 body 截断：证据不足（H5）。
            val code = probes.first { it.status in 200..299 }.status
            return Triple(State.UNKNOWN, null, "HTTP $code")
        }
        if (probes.any { it.status in 300..399 }) {
            // 跳去别处（登录页等）：证据不足，不下结论。
            val code = probes.first { it.status in 300..399 }.status
            return Triple(State.UNKNOWN, null, "HTTP $code")
        }
        if (probes.all { it.status == 404 }) {
            return Triple(State.RESTRICTED, null, "HTTP 404")
        }
        if (probes.any { it.status == 403 || it.status == 451 }) {
            val code = probes.first { it.status == 403 || it.status == 451 }.status
            return Triple(State.RESTRICTED, null, "HTTP $code")
        }
        if (probes.any { it.status == 404 }) {
            // 一片 404、另一片异常：证据不足，不下结论。
            return Triple(State.UNKNOWN, null, "HTTP 404")
        }
        return Triple(State.UNAVAILABLE, null, "HTTP $firstStatus")
    }

    /** Netflix 地区：第三片重定向 Location 带 -xx 后缀（FlClash 同法）。 */
    fun parseNetflixRegion(location: String?): String? {
        if (location.isNullOrBlank()) return null
        val path = try {
            URL(location).path
        } catch (_: Exception) {
            location
        }
        return Regex("""80018499-([a-z]{2})(?:[/?#]|$)""").find(path)
            ?.groupValues?.get(1)?.uppercase()
    }

    /**
     * Disney+ 落地判定（243）：不支持地区重定向到
     * /welcome/unavailable（或 preview…unavailable）；重定向到
     * /xx-xx/ 语言区或落地页 200 即地区门已过。登录/播放时的
     * IP 风控匿名测不到，与 Netflix 片名页同一局限，detail 显
     * 状态码不冒充全解锁。200 带 inSupportedLocation:false 或
     * 受限文案判受限。
     */
    fun judgeDisney(
        status: Int, body: String, location: String?,
    ): Triple<State, String?, String> {
        if (status == 429) return Triple(State.UNKNOWN, null, "HTTP $status")
        if (status >= 500) return Triple(State.UNAVAILABLE, null, "HTTP $status")
        if (!location.isNullOrBlank() &&
            location.lowercase().contains("unavailable")
        ) {
            return Triple(State.RESTRICTED, null, "HTTP $status")
        }
        if (status == 403 || status == 451) {
            return Triple(State.RESTRICTED, null, "HTTP $status")
        }
        if (status in 300..399) {
            val locale = location?.let {
                Regex("""/[a-z]{2}-([a-z]{2})(?:/|$)""").find(it.lowercase())
                    ?.groupValues?.get(1)?.uppercase()
            }
            return if (locale != null) {
                Triple(State.AVAILABLE, locale, locale)
            } else {
                Triple(State.UNKNOWN, null, "HTTP $status")
            }
        }
        if (status !in 200..299) return Triple(State.UNAVAILABLE, null, "HTTP $status")
        val lower = body.lowercase()
        if (Regex(""""insupportedlocation"\s*:\s*false""").containsMatchIn(lower) ||
            hasRestrictedMarker(body)
        ) {
            return Triple(State.RESTRICTED, null, "HTTP $status")
        }
        val region = Regex(""""countryCode"\s*:\s*"([A-Z]{2})"""")
            .find(body)?.groupValues?.get(1)
        // plain 200 不报绿：挑战/拦截插页也常是 200。须有正面
        // 标记（支持地区标记、countryCode、品牌串）才判可用。
        val positive = region != null ||
            Regex(""""insupportedlocation"\s*:\s*true""").containsMatchIn(lower) ||
            "disneyplus" in lower || "disney+" in lower
        return if (positive) {
            Triple(State.AVAILABLE, region, region ?: "HTTP $status")
        } else {
            Triple(State.UNKNOWN, null, "HTTP $status")
        }
    }

    /** Spotify：受限地区首页带明确文案；200 须有正面标记才判可用（247 H5，空 200 不报绿）。 */
    fun judgeSpotify(status: Int, body: String): Triple<State, String?, String> {
        val lower = body.lowercase()
        if ("not available in your country" in lower ||
            Regex(""""isservicerestricted"\s*:\s*true""").containsMatchIn(lower)
        ) {
            return Triple(State.RESTRICTED, null, "HTTP $status")
        }
        return when {
            status in 200..299 && ("spotify" in lower ||
                Regex(""""isservicerestricted"\s*:\s*false""").containsMatchIn(lower)) ->
                Triple(State.AVAILABLE, null, "HTTP $status")
            status in 200..299 -> Triple(State.UNKNOWN, null, "HTTP $status")
            status in 300..399 -> Triple(State.AVAILABLE, null, "HTTP $status")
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
