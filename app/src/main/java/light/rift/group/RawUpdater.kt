package light.rift.group

import android.annotation.SuppressLint
import light.rift.R
import light.rift.SubscriptionFetchMode
import light.rift.database.*
import light.rift.fmt.AbstractBean
import light.rift.fmt.http.HttpBean
import light.rift.fmt.hysteria.HysteriaBean
import light.rift.fmt.shadowsocks.ShadowsocksBean
import light.rift.fmt.shadowsocks.parseShadowsocks
import light.rift.fmt.socks.SOCKSBean
import light.rift.fmt.snell.parseClashSnell
import light.rift.fmt.naive.parseClashNaive
import light.rift.fmt.sudoku.parseClashSudoku
import light.rift.fmt.sudoku.parseSingBoxSudoku
import light.rift.fmt.trojan.TrojanBean
import light.rift.fmt.tuic.TuicBean
import light.rift.fmt.v2ray.StandardV2RayBean
import light.rift.fmt.v2ray.VMessBean
import light.rift.fmt.v2ray.XhttpExtraConverter
import light.rift.fmt.v2ray.isTLS
import light.rift.fmt.v2ray.setTLS
import light.rift.fmt.masque.MasqueBean
import light.rift.fmt.wireguard.WireGuardBean
import light.rift.ktx.*
import libcore.Libcore
import light.rift.core.Protocols
import light.rift.core.proxy.anytls.AnyTLSBean
import light.rift.core.proxy.config.ConfigBean
import light.rift.core.proxy.shadowtls.ShadowTLSBean
import light.rift.core.utils.Util
import light.rift.ui.AutoBackup
import org.ini4j.Ini
import org.ini4j.Profile
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.AbstractConstruct
import org.yaml.snakeyaml.constructor.Construct
import org.yaml.snakeyaml.constructor.SafeConstructor
import org.yaml.snakeyaml.error.MarkedYAMLException
import org.yaml.snakeyaml.error.YAMLException
import org.yaml.snakeyaml.nodes.MappingNode
import org.yaml.snakeyaml.nodes.Node
import org.yaml.snakeyaml.nodes.ScalarNode
import org.yaml.snakeyaml.nodes.SequenceNode
import java.io.StringReader
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException

/**
 * 一次 parseRaw 的全部记账（审核 #22）：节点、跳过清单、前置链接、
 * 全零原因提示。以前这四样挂在 RawUpdater 的全局可变字段上
 * （lastSkipped/lastFrontLinks/lastFailureHint），两组并发更新或
 * 更新与剪贴板导入并发时互相串账——A 组的跳过清单报到 B 组、
 * 前置链接按错组的 bean 解析。改随返回值走，调用方各拿各的。
 */
data class RawParseResult(
    val proxies: List<AbstractBean>,
    val skipped: List<String> = emptyList(),
    val frontLinks: List<FrontLink> = emptyList(),
    val failureHint: String? = null,
    // 235：Clash YAML 里被忽略的段（rules/proxy-groups/dns 等），
    // 调用方在导入/订阅结果里明示，不静默丢弃。见 ClashYamlSections。
    val ignoredSections: List<String> = emptyList(),
)

/**
 * 236 复核 M3 认领过渡纯判定：hy2 证书指纹在认领时是否兼容。
 * 236 起 Clash YAML 的 fingerprint 才被读进 certificateSha256，
 * 此前导入的旧节点指纹为空；机场同时改名时，认领键带指纹就对
 * 不上——旧节点被当下架、新节点当新增，id/覆写/前置/DNS 全丢。
 * 故一空一有时忽略指纹差异认领（其余连接参数仍须全同，见认领
 * 键）；反之（旧有新空，订阅撤掉指纹）同理。两边都有且不同
 * 是两张证书、可能不是同一台服务器，不认领，宁可留重复。
 */
internal fun hy2FingerprintClaimCompatible(
    oldFingerprint: String,
    newFingerprint: String,
): Boolean = oldFingerprint.isBlank() || newFingerprint.isBlank() ||
    oldFingerprint.trim() == newFingerprint.trim()

/**
 * ShadowTLS 合成过渡（327 审核）：旧兄弟前置是否正是合成层
 * 本身——host（兄弟的 sni）/password/version 三项全一致才
 * 算同一层，才允许清 front / 不继承 / 清理兄弟。任一不同
 * 都是用户手设的另一层前置，断边会把手设丢掉、或删掉仍
 * 在用的兄弟节点。host 大小写不敏感，密码精确比。
 */
internal fun shadowTlsLayerMatches(
    front: ShadowTLSBean,
    merged: ShadowsocksBean,
): Boolean {
    val host = front.sni?.trim().orEmpty()
    return host.isNotEmpty() &&
        host.equals(
            merged.shadowTlsHost?.trim().orEmpty(), ignoreCase = true
        ) &&
        (front.password ?: "") == (merged.shadowTlsPassword ?: "") &&
        front.version == merged.shadowTlsVersion
}

/**
 * 链式成员里的旧兄弟 id 迁到合成 SS id：链里已有合成 SS
 * 时只删兄弟位（旧双节点显式成链，合成后一份就够，替换
 * 会让 SS 在链里出现两次）；没有时原位替换。结果去相邻
 * 重复，保序。
 */
internal fun migrateChainIds(
    chainIds: List<Long>,
    siblingId: Long,
    mergedId: Long,
): List<Long> {
    if (siblingId !in chainIds) return chainIds
    val mapped = if (mergedId in chainIds) {
        chainIds.filter { it != siblingId }
    } else {
        chainIds.map { if (it == siblingId) mergedId else it }
    }
    return mapped.fold(mutableListOf<Long>()) { acc, id ->
        if (acc.lastOrNull() != id) acc.add(id)
        acc
    }
}

/**
 * MASQUE version 解析：缺省/0 = 核心默认 3，1–3 原样，
 * 其余（含 2.5 这类浮点）非法返回 null 由调用方点名跳过。
 * 浮点不许 toInt 截断成合法值静默导入——2.5 截成 2 是
 * 另一个协议版本，连不上还查不出原因。
 */
internal fun parseMasqueVersion(raw: Any?): Int? {
    val value = when (raw) {
        null -> return 3
        is Number -> {
            val d = raw.toDouble()
            if (d % 1.0 != 0.0) return null
            d.toInt()
        }
        is String -> raw.trim().toIntOrNull() ?: return null
        else -> return null
    }
    return when (value) {
        0 -> 3
        in 1..3 -> value
        else -> null
    }
}

@Suppress("EXPERIMENTAL_API_USAGE")
object RawUpdater : GroupUpdater() {

    /**
     * 全零结果的报错文案：通用「未找到节点」后带上具体原因——HTML
     * 判定提示优先，其次 skipped 首条+总数。原因只剩日志、弹窗只有
     * 通用句时用户无从自救（191 审计 B⑧）。
     */
    private fun noProxiesMessage(baseRes: Int, result: RawParseResult?): String {
        val base = app.getString(baseRes)
        result?.failureHint?.let { return "$base\n$it" }
        val skipped = result?.skipped.orEmpty()
        val first = skipped.firstOrNull() ?: return base
        return base + "\n" + app.getString(
            R.string.no_proxies_skipped_reason, first, skipped.size
        )
    }

    @SuppressLint("Recycle")
    override suspend fun doUpdate(
        proxyGroup: ProxyGroup,
        subscription: SubscriptionBean,
        userInterface: GroupManager.Interface?,
        byUser: Boolean
    ): Boolean {

        val link = subscription.link
        // 多镜像循环内赋值，编译器定值分析认不出必赋值；空表起步，
        // 全部来源失败在汇合前已抛错，不会带着空表往下走。
        var proxies: List<AbstractBean> = emptyList()
        // 审核 #22：本次解析的记账全走本地变量，不再读全局
        // lastSkipped/lastFrontLinks，两组并发更新不串账。
        var parseResult: RawParseResult? = null
        var skipped: List<String> = emptyList()
        var frontLinks: List<FrontLink> = emptyList()
        // I15：200 的校验头先只记在这里，parseRaw 成功且入库事务提交
        // 之后再存 DataStore（见事务后的落盘）；解析/入库失败时不存。
        var newEtag = ""
        var newLastModified = ""
        var gotValidators = false
        // M1：成功来源序号与校验头同规矩——先只记本地，入库事务
        // 提交后才写旁路。抓取成功就记的话，后面过滤/写库失败时
        // lastGoodSource 已指向新来源、校验头还属于旧来源，下次
        // 自动更新拿旧头问新来源可能假 304，节点永远不刷新。
        var pendingSourceIndex = -1
        // 250：服务商入口头同规矩，本地暂存、事务后落盘。
        // M2：按字段记 present，缺失字段落盘时保留旧值。
        var pendingProviderUpdate: SubscriptionExtras.ProviderHeaderUpdate? = null
        // 201 第 2 批：更新过程明示行（镜像切换、过滤计数），
        // 随 onUpdateSuccess 弹窗，不静默。
        val notices = mutableListOf<String>()
        if (link.startsWith("content://", ignoreCase = true)) {
            val contentText = app.contentResolver.openInputStream(link.toUri())
                ?.use { it.bufferedReader().readText() }

            // contentText 为 null 是文件读不出，没跑过解析，不能拿上次的
            // skipped/hint 拼原因（191 B⑧ 的记账只对本次解析有效）。
            if (contentText == null) {
                error(app.getString(R.string.no_proxies_found_in_subscription))
            }
            parseResult = parseRaw(contentText, inSubscription = true)
            proxies = parseResult.proxies
            skipped = parseResult.skipped
            frontLinks = parseResult.frontLinks
            // M7：本地文件订阅配了镜像也不走镜像（candidateLinks
            // 只收 http(s)），此前静默无效、用户以为有兜底。更新
            // 结果里明示，不静默。
            if (SubscriptionExtras.mirrorLinks(proxyGroup.id).isNotEmpty()) {
                notices.add(
                    app.getString(R.string.subscription_mirror_local_ignored)
                )
            }
            if (proxies.isEmpty()) {
                error(
                    noProxiesMessage(
                        R.string.no_proxies_found_in_subscription, parseResult
                    )
                )
            }
        } else {

            // S-B3: the libcore HTTP client now carries a 30s default
            // timeout (plus SetTimeout for callers that need a
            // different bound); the H3-direct path has its own 10s
            // deadline. The client must still be closed: Close()
            // releases its transport. Close only after the body and
            // headers are read.
            val client = Libcore.newHttpClient().apply {
                // 订阅更新连接方式三档（2026-12-02）：
                // 0 优先代理（默认，现状语义）：先走 SOCKS5 隧道，只有 VPN
                //   没连时才回退 H3 直连；VPN 连着但 mixed 端口挂了则大声失败。
                // 1 仅代理：只走 SOCKS5，不置 H3 直连；VPN 没连时更新直接失败。
                // 2 仅直连：不调 trySocks5，只置 H3 直连（Execute 的
                //   tryH3Direct && !trySocks5 分支直接走直连）。
                when (DataStore.subscriptionFetchMode) {
                    SubscriptionFetchMode.DIRECT_ONLY -> tryH3Direct()
                    else -> {
                        // 本地代理认证（0.2.29 -26）：mixed 入口开了 users 就得带账号密码。
                        if (DataStore.localProxyAuthEnabled) {
                            trySocks5Auth(DataStore.mixedPort, DataStore.mixedInboundUser, DataStore.mixedInboundPass)
                        } else {
                            trySocks5(DataStore.mixedPort)
                        }
                        // H10: H3-direct is only a fallback when the VPN is
                        // down. When it is up but the mixed port is dead, the
                        // update must fail loudly, not silently fetch direct.
                        if (DataStore.subscriptionFetchMode == SubscriptionFetchMode.PROXY_FIRST
                            && !DataStore.serviceState.connected) tryH3Direct()
                    }
                }
                when (DataStore.appTLSVersion) {
                    "1.3" -> restrictedTLS()
                }
            }
            try {
                // 201 第 2 批多镜像：候选 = 主链接 + 镜像（JSON 旁路），
                // 依次尝试；抓取失败或解析出空节点都切下一个（镜像回
                // 登录页/空内容同样算失败），全部失败抛最后一个错误，
                // 失败弹窗文案与单链接时一致。成功来源记进旁路
                // lastGoodSource 并在更新结果里明示（用了镜像才报）。
                // 校验头属于上次成功来源，条件请求只发给那个来源，
                // 免得拿主链接的 ETag 去问镜像得假 304。
                val candidates = SubscriptionExtras.candidateLinks(
                    subscription.link,
                    SubscriptionExtras.mirrorLinks(proxyGroup.id)
                ).ifEmpty { listOf(subscription.link) }
                val lastGoodSource =
                    SubscriptionExtras.lastGoodSource(proxyGroup.id)
                // UA 回退：订阅端以 403/429 拒默认 UA 时，用浏览器 UA 再试一次。
                // 自定义 UA 不参与回退；传输层失败（超时/DNS）换 UA 也无用，不重试。
                // libcore Execute() 在 HTTP >= 400 时抛错，错误串为 "HTTP <状态>: <正文片段>"，故可据此判定。
                val userAgents = if (subscription.customUserAgent.isBlank()) {
                    listOf(USER_AGENT, SUBSCRIPTION_FALLBACK_USER_AGENT)
                } else {
                    listOf(subscription.customUserAgent)
                }
                var lastFailure: Exception? = null
                var fetched = false
                for ((sourceIndex, candidate) in candidates.withIndex()) {
                    try {
                        var body = ""
                        var userinfo = ""
                        var disposition = ""
                        var statusCode = 0L
                        for ((index, ua) in userAgents.withIndex()) {
                            try {
                                val response = client.newRequest().apply {
                                    if (DataStore.allowInsecureOnRequest) {
                                        allowInsecure()
                                    }
                                    setURL(candidate)
                                    setUserAgent(ua)
                                    // -100 订阅条件请求：带上上次存的校验头；304 时跳过解析。
                                    // 191 审计 B⑥：手动更新（byUser）不带校验头。手删节点后
                                    // 点更新若得 304 报「无变化」，节点永远回不来、用户无自救
                                    // 路径；手动点更新就是要全量对账，整份重拉走 diff 即可，
                                    // 部分删节点也能恢复。自动更新仍带校验头省流量。
                                    // 201：校验头只发给上次成功来源（序号对得上才发）。
                                    if (!byUser && sourceIndex == lastGoodSource) {
                                        DataStore.subEtag(proxyGroup.id)?.let { setHeader("If-None-Match", it) }
                                        DataStore.subLastModified(proxyGroup.id)?.let { setHeader("If-Modified-Since", it) }
                                    }
                                    // -114 A1：HWID 订阅设备绑定（Remna.st 规范，x-hwid 头，
                                    // 随安装生成的 UUID）。开关默认关；只在开着时发，UUID
                                    // 第一次发时才生成落盘；备份不带此 ID。
                                    if (DataStore.subscriptionHwidEnabled) {
                                        setHeader("X-HWID", DataStore.subscriptionHwidUuid)
                                    }
                                }.execute()
                                statusCode = response.statusCode
                                body = Util.getStringBox(response.contentString)
                                userinfo = Util.getStringBox(response.getHeader("Subscription-Userinfo"))
                                disposition = Util.getStringBox(response.getHeader("content-disposition"))
                                // 250：服务商入口头（官网/客服/套餐名）。
                                val webPage = Util.getStringBox(response.getHeader("profile-web-page-url"))
                                val support = Util.getStringBox(response.getHeader("support-url"))
                                val plan = Util.getStringBox(response.getHeader("plan-name"))
                                pendingProviderUpdate =
                                    SubscriptionExtras.providerUpdateFromHeaders(webPage, support, plan)
                                // 190 诊断日志：抓取元信息（状态/类型/长度），
                                // 不记链接与正文，导出脱敏免疫。source 只记序号。
                                Logs.d(
                                    "subfetch source=${sourceIndex + 1}/${candidates.size} " +
                                        "status=$statusCode len=${body.length} " +
                                        "ctype=${Util.getStringBox(response.getHeader("Content-Type")).take(64)} " +
                                        "userinfo=${userinfo.isNotBlank()} " +
                                        "disposition=${disposition.isNotBlank()}"
                                )
                                // 200 才记下校验头（不立即存；无头记空串，落盘时清掉旧值）。
                                if (statusCode == 200L) {
                                    newEtag = Util.getStringBox(response.getHeader("ETag"))
                                    newLastModified = Util.getStringBox(response.getHeader("Last-Modified"))
                                    gotValidators = true
                                }
                                break
                            } catch (e: Exception) {
                                val retryable = index < userAgents.lastIndex &&
                                    (e.message?.contains("HTTP 403") == true || e.message?.contains("HTTP 429") == true)
                                if (!retryable) throw e
                                Logs.w("Subscription fetch rejected, retrying with fallback UA: ${e.readableMessage}")
                            }
                        }
                        // -100：304 = 订阅未变。保留旧节点，只更新检查时间；不碰节点、不改
                        // userinfo、不触发自动备份。手动更新走 onUpdateSuccess 的 changed=0
                        // 分支（无变化 snackbar），自动更新静默。
                        if (statusCode == 304L) {
                            // I16：304 响应头里新鲜的 Subscription-Userinfo 也落盘
                            // （流量/过期提醒不被冻住）；无头时不写，避免把旧值清空。
                            if (userinfo.isNotBlank()) {
                                subscription.subscriptionUserinfo = userinfo
                            }
                            subscription.lastUpdated = (System.currentTimeMillis() / 1000).toInt()
                            RiftDatabase.groupDao.updateGroup(proxyGroup)
                            SubscriptionExtras.recordLastGoodSource(
                                proxyGroup.id, sourceIndex
                            )
                            pendingProviderUpdate?.let {
                                SubscriptionExtras.recordProviderInfo(proxyGroup.id, it)
                            }
                            finishUpdate(proxyGroup)
                            userInterface?.onUpdateSuccess(
                                proxyGroup, 0, emptyList(), emptyMap(), emptyList(), emptyList(), byUser, emptyList(), emptyList()
                            )
                            // 304 内容没变，不做核心校验（235）：
                            // 存量配置问题不该借一次无变化更新停机。
                            return false
                        }
                        parseResult = parseRaw(body, inSubscription = true)
                        proxies = parseResult.proxies
                        skipped = parseResult.skipped
                        frontLinks = parseResult.frontLinks
                        if (proxies.isEmpty()) {
                            error(noProxiesMessage(R.string.no_proxies_found, parseResult))
                        }

                        subscription.subscriptionUserinfo = userinfo

                        // 修改默认名字
                        if (proxyGroup.name?.startsWith("Subscription #") == true) {
                            var remoteName = disposition
                            if (remoteName.isNotBlank()) {
                                remoteName = Util.decodeFilename(remoteName)
                                if (remoteName.isNotBlank()) {
                                    proxyGroup.name = remoteName
                                }
                            }
                        }
                        // M1：不立即记来源，入库事务后与校验头
                        // 一起落盘（见事务后）。
                        pendingSourceIndex = sourceIndex
                        if (sourceIndex > 0) {
                            notices.add(
                                app.getString(
                                    R.string.subscription_mirror_used, sourceIndex
                                )
                            )
                        }
                        fetched = true
                        break
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        lastFailure = e
                        // 本来源记下的校验头作废，免得下个来源成功后
                        // 把失败来源的 ETag 落盘配错来源。
                        gotValidators = false
                        newEtag = ""
                        newLastModified = ""
                        pendingSourceIndex = -1
                        pendingProviderUpdate = null
                        if (sourceIndex < candidates.lastIndex) {
                            Logs.w(
                                "Subscription source ${sourceIndex + 1}/" +
                                    "${candidates.size} failed, trying next: " +
                                    e.readableMessage
                            )
                        }
                    }
                }
                if (!fetched) {
                    throw lastFailure
                        ?: IllegalStateException("subscription fetch failed")
                }
            } finally {
                client.close()
            }
        }

        // 过滤（正则/不安全/去重）本次实际砍掉过节点才算激活：
        // 下方熔断据此放行用户主动收缩；开关开着但没砍掉时，
        // 新列表骤减仍按机场抽风熔断。
        var filterRemoved = false
        val preFilterSize = proxies.size
        val filteredNames = HashSet<String>()
        // 186 订阅过滤正则：在同名去重之前按原始节点名排除，
        // 两条取数分支（HTTP/本地文件）都在此汇合，一处覆盖。
        // 非法正则视为无过滤、过滤结果为空保留全部，都只记日志
        // 不让更新失败——手滑写错正则不许清空订阅。
        val excludePattern = subscription.excludeRegex.trim()
        if (excludePattern.isNotEmpty()) {
            // 188 ReDoS 防护：java.util.regex 回溯无上限，(.+)+$ 类模式对
            // 不匹配的长节点名可满核死循环且协程取消无效。限模式长 +
            // 全程 deadline（CharSequence 包装查时抛错）+ 捕获
            // StackOverflowError，超时/溢出同非法正则处理：无过滤+日志。
            val regex = try {
                if (excludePattern.length > 512) {
                    error("pattern too long (${excludePattern.length} > 512)")
                }
                Regex(excludePattern)
            } catch (e: Exception) {
                Logs.w("Invalid subscription exclude regex, ignored: ${e.readableMessage}")
                null
            }
            if (regex != null) {
                val deadline = System.nanoTime() + 2_000_000_000L
                val kept = try {
                    proxies.filterNot {
                        regex.containsMatchIn(
                            DeadlineCharSequence(it.displayName().take(256), deadline)
                        )
                    }
                } catch (e: Exception) {
                    Logs.w("Subscription exclude regex aborted, ignored: ${e.readableMessage}")
                    null
                } catch (e: StackOverflowError) {
                    Logs.w("Subscription exclude regex stack overflow, ignored")
                    null
                }
                if (kept != null) {
                if (kept.isEmpty()) {
                    Logs.w(
                        "Subscription exclude regex matched all ${proxies.size} " +
                            "profiles, keeping all"
                    )
                    notices.add(
                        app.getString(
                            R.string.subscription_regex_all_kept, proxies.size
                        )
                    )
                } else {
                    if (kept.size != proxies.size) {
                        filterRemoved = true
                        filteredNames.addAll(
                            proxies.map { it.displayName() } -
                                kept.map { it.displayName() }.toSet()
                        )
                        Logs.i(
                            "Subscription exclude regex removed " +
                                "${proxies.size - kept.size} profiles"
                        )
                        // 201：过滤计数进更新结果明示，不只留日志。
                        notices.add(
                            app.getString(
                                R.string.subscription_regex_filtered,
                                proxies.size - kept.size
                            )
                        )
                        // 源节点被过滤的前置链接一并剔除，免得每轮更新
                        // 都在 diff 里报 node not imported。
                        val keptSet = java.util.Collections.newSetFromMap(
                            java.util.IdentityHashMap<AbstractBean, Boolean>()
                        ).apply { addAll(kept) }
                        frontLinks = frontLinks.filter { it.bean in keptSet }
                    }
                    proxies = kept
                }
                }
            }
        }

        // 201 第 2 批不安全节点一键过滤（开关存 JSON 旁路）：口径
        // 与列表红色徽标完全一致——AbstractBean.insecureReason()
        // 非空即不安全（SOCKS 全算、SS method 为 none/plain/空、
        // VLESS 无 TLS/Reality、HTTP 非 TLS）。正则之后、同名去重
        // 之前执行，两条取数分支一处覆盖。跳过计数进更新结果
        // 明示；全部不安全时与正则同规矩：保留全部并明示，不让
        // 一次更新清空订阅。
        // M3：过滤只挡本次拉取不够——已入库的旧不安全节点（开
        // 开关前入库的、机场已下架被 retained 保留的）还在列表
        // 里，提示说已过滤、列表却没变。过滤生效（非全不安全
        // 保留全部）时，下方 diff 一并删掉组内旧不安全节点。
        var unsafeFilterActive = false
        if (SubscriptionExtras.filterUnsafe(proxyGroup.id)) {
            val kept = proxies.filter { it.insecureReason() == null }
            val removed = proxies.size - kept.size
            unsafeFilterActive = kept.isNotEmpty()
            if (removed > 0) {
                if (kept.isEmpty()) {
                    Logs.w(
                        "Subscription unsafe filter matched all " +
                            "${proxies.size} profiles, keeping all"
                    )
                    notices.add(
                        app.getString(
                            R.string.subscription_unsafe_all_kept, proxies.size
                        )
                    )
                } else {
                    filterRemoved = true
                    filteredNames.addAll(
                        proxies.filter { it.insecureReason() != null }
                            .map { it.displayName() }
                    )
                    Logs.i(
                        "Subscription unsafe filter removed $removed profiles"
                    )
                    notices.add(
                        app.getString(
                            R.string.subscription_unsafe_filtered, removed
                        )
                    )
                    val keptSet = java.util.Collections.newSetFromMap(
                        java.util.IdentityHashMap<AbstractBean, Boolean>()
                    ).apply { addAll(kept) }
                    frontLinks = frontLinks.filter { it.bean in keptSet }
                    proxies = kept
                }
            }
        }

        val proxiesMap = LinkedHashMap<String, AbstractBean>()
        for (proxy in proxies) {
            var index = 0
            var name = proxy.displayName()
            while (proxiesMap.containsKey(name)) {
                println("Exists name: $name")
                index++
                name = name.replace(" (${index - 1})", "")
                name = "$name ($index)"
                proxy.name = name
            }
            proxiesMap[proxy.displayName()] = proxy
        }
        proxies = proxiesMap.values.toList()

        // 空订阅当更新失败处理：解析出空列表（订阅返回空、节点全被校验跳过等）
        // 不得走到后面的删除逻辑，否则一次更新会删光该组全部节点且无确认。
        if (proxies.isEmpty()) {
            error(noProxiesMessage(R.string.no_proxies_found, parseResult))
        }

        if (subscription.forceResolve) forceResolve(proxies, proxyGroup.id)

        // 325：手动导入/新建进订阅组的节点（manualProfile_ 标记）
        // 不归订阅管——不进认领/覆盖/清理池，熔断分母也不算它，
        // 更新后原样保留（顺序在下方重排到订阅节点之后）。
        val (manualProfiles, exists) = SubscriptionPrune.partitionManual(
            RiftDatabase.proxyDao.getByGroup(proxyGroup.id)
        ) { DataStore.isManualProfile(it.id) }
        val duplicate = ArrayList<String>()
        if (subscription.deduplication) {
            Logs.d("Before deduplication: ${proxies.size}")
            // 审核 #20：Map 化——旧写法重复分支对 LinkedHashSet 做
            // indexOf 线性扫描，每次比较还重新 Kryo 序列化两边 bean，
            // 大订阅多重复时百万级序列化。现在键字节构造时算一次，
            // 位置与首现名字都存 Map，重复分支 O(1)。
            // 审核 #9：前置（dialer-proxy/detour 按名）入键，仅前置
            // 不同的同 bean 节点不判重复。
            val frontKeys = frontKeyByBean(frontLinks)
            val uniqueIndex = LinkedHashMap<Protocols.Deduplication, Int>()
            val uniqueNames = HashMap<Protocols.Deduplication, String>()
            val kept = ArrayList<AbstractBean>()
            for (_proxy in proxies) {
                val proxy = Protocols.Deduplication(
                    _proxy, _proxy.javaClass.toString(),
                    frontKey = frontKeys[_proxy] ?: ""
                )
                val index = uniqueIndex[proxy]
                if (index != null) {
                    if (uniqueNames.containsKey(proxy)) {
                        val name = uniqueNames[proxy]!!.replace(" ($index)", "")
                        if (name.isNotBlank()) {
                            duplicate.add("$name ($index)")
                            uniqueNames[proxy] = ""
                        }
                    }
                    duplicate.add(_proxy.displayName() + " ($index)")
                } else {
                    uniqueIndex[proxy] = kept.size
                    uniqueNames[proxy] = _proxy.displayName()
                    kept.add(_proxy)
                }
            }
            if (kept.size != proxies.size) {
                filterRemoved = true
                filteredNames.addAll(
                    proxies.map { it.displayName() } -
                        kept.map { it.displayName() }.toSet()
                )
            }
            proxies = kept
            // 被去重掉的副本的前置链接一并剔除：保留下来的那份已有
            // 同名同前置的链接，副本的链接只会在 applyFrontLinks
            // 里报一条假的 node not imported。
            val keptSet = java.util.Collections.newSetFromMap(
                java.util.IdentityHashMap<AbstractBean, Boolean>()
            ).apply { addAll(kept) }
            frontLinks = frontLinks.filter { it.bean in keptSet }
        }

        Logs.d("New profiles: ${proxies.size}")

        val nameMap = proxies.associateBy { bean ->
            bean.displayName()
        }

        Logs.d("Unique profiles: ${nameMap.size}")

        // B2(b)：上次更新缺失、本次又回来的节点就是“恢复了”。
        val lastMissing = DataStore.subLastMissing(proxyGroup.id)

        // 同行逻辑（2026-12-19 改）：没对上的旧节点默认删除
        // （NekoBox 原版/OwnBox 皆然），熔断与引用保护见下方
        // SubscriptionPrune。此前全保留（旧 S-B1）导致机场改名
        // 又改参数时旧节点积压、删重复清不掉。toReplace 只映射
        // 两边同名的，认领再补一轮，剩下的是删除候选。
        val toReplace = exists.mapNotNull { entity ->
            // 旧 bean 读不出名字的实体不匹配、留候选池走保护
            // 判定，不让一份坏数据拖垮整轮更新。
            val name = runCatching { entity.displayName() }
                .getOrNull() ?: return@mapNotNull null
            if (nameMap.contains(name)) name to entity else null
        }.toMap()

        // 201 第 5 批：机场给节点名批量加 1/2 后缀时，只按名匹配会
        // 把旧节点全保留、新名又全插入，订阅一夜翻倍（0.2.35 实测
        // 66→129）。第二轮认领：没按名对上的新节点，按不含名字的
        // 连接参数一对一认领没对上的旧节点——复用旧 entity，id、
        // 自定义覆写、前置（frontProxyId）、按节点 DNS（dnsServer）
        // 全保留，只换新名字；认领不到的才是真正新增，旧池里剩下
        // 的才是真正下架（下方默认删除，熔断/保护除外）。
        // 认领键复用去重键（序列化不含 name），但键里含自定义覆写
        // 两字段：旧节点带覆写、新节点空白时键对不上，所以算键前
        // 先把两边覆写临时置空、算完还原（Deduplication 构造时就
        // 把键字节算死了，还原不影响已算好的键）。
        // 236 复核 M3：hy2 指纹同样临时置空进键——一空一有的过渡
        // （旧节点导入时还没读 fingerprint、新订阅带上了，或反之）
        // 不该挡认领；指纹本身单独记下，组内再按
        // hy2FingerprintClaimCompatible 判：两边都有且不同不认领。
        // 其余连接参数仍全在键里，须全同才进同一组。
        fun claimKey(bean: AbstractBean): Protocols.Deduplication {
            val outbound = bean.customOutboundJson
            val config = bean.customConfigJson
            val hy2 = bean as? HysteriaBean
            // 377：通用 TLS pin 同 hy2 指纹口径临时置空。
            val standard = bean as? StandardV2RayBean
            val anyTls = bean as? AnyTLSBean
            val fingerprint = hy2?.certificateSha256
                ?: standard?.pinnedCertSha256
                ?: anyTls?.pinnedCertSha256
            bean.customOutboundJson = ""
            bean.customConfigJson = ""
            if (hy2 != null) hy2.certificateSha256 = ""
            if (standard != null) standard.pinnedCertSha256 = ""
            if (anyTls != null) anyTls.pinnedCertSha256 = ""
            try {
                return Protocols.Deduplication(bean, bean.javaClass.toString())
            } finally {
                bean.customOutboundJson = outbound
                bean.customConfigJson = config
                if (fingerprint != null) {
                    if (hy2 != null) hy2.certificateSha256 = fingerprint
                    if (standard != null) {
                        standard.pinnedCertSha256 = fingerprint
                    }
                    if (anyTls != null) {
                        anyTls.pinnedCertSha256 = fingerprint
                    }
                }
            }
        }
        fun claimFingerprint(bean: AbstractBean): String =
            (bean as? HysteriaBean)?.certificateSha256
                ?: (bean as? StandardV2RayBean)?.pinnedCertSha256
                ?: (bean as? AnyTLSBean)?.pinnedCertSha256 ?: ""
        val nameMatched = java.util.Collections.newSetFromMap(
            java.util.IdentityHashMap<ProxyEntity, Boolean>()
        ).apply { addAll(toReplace.values) }
        // M4：认领键只有连接参数时，同参数、仅前置/按节点 DNS
        // 不同的多个旧节点改名换序会按库里顺序乱认领——id、覆
        // 写、前置、DNS 串到另一个节点身上。消歧规则：
        // - 该参数下旧、新各只有一个：无歧义，直接认领（手设
        //   前置/DNS 的单节点改名照常保留，不因新节点没带这两
        //   项就误判成新节点、留一份重复）；
        // - 多对多：再按（前置， DNS）精确对上才认领。旧前置
        //   是 id、解析成当前名字与新节点的前置名比（前置本身
        //   也被改名时对不上，宁可不认领留重复，不串身份）；
        //   新节点不带按节点 DNS（那是用户在 entity 上设的），
        //   带 DNS 的旧节点在多对多时对不上、保留不动。
        // 旧 bean 读不出的不进池（照常保留）。
        val newFrontKeys = frontKeyByBean(frontLinks)
        fun oldFrontKey(entity: ProxyEntity): String =
            if (entity.frontProxyId == 0L) ""
            else "name:" + (runCatching {
                RiftDatabase.proxyDao
                    .getById(entity.frontProxyId)?.displayName()
            }.getOrNull() ?: "id:${entity.frontProxyId}")
        // 池里连 hy2 指纹一起记（非 hy2 恒 ""）：认领键已把指纹
        // 置空分组，兼容判定在组内做（M3）。
        val oldByKey = LinkedHashMap<
            Protocols.Deduplication, MutableList<Pair<ProxyEntity, String>>>()
        for (entity in exists) {
            if (entity in nameMatched) continue
            val bean = runCatching { entity.requireBean() }.getOrNull()
                ?: continue
            val key = runCatching { claimKey(bean) }.getOrNull()
                ?: continue
            oldByKey.getOrPut(key) { mutableListOf() }
                .add(entity to claimFingerprint(bean))
        }
        val newByKey = LinkedHashMap<
            Protocols.Deduplication,
            MutableList<Triple<String, AbstractBean, String>>>()
        for ((name, bean) in nameMap.entries) {
            if (toReplace.contains(name)) continue
            newByKey.getOrPut(claimKey(bean)) { mutableListOf() }
                .add(Triple(name, bean, claimFingerprint(bean)))
        }
        val claimed = LinkedHashMap<String, ProxyEntity>()
        for ((key, news) in newByKey) {
            val olds = oldByKey[key] ?: continue
            if (olds.size == 1 && news.size == 1) {
                // M3：一空一有忽略指纹认领；两边都有且不同不认领。
                if (hy2FingerprintClaimCompatible(
                        olds[0].second, news[0].third
                    )
                ) {
                    claimed[news[0].first] = olds[0].first
                }
                continue
            }
            // 多对多第一轮：M4 的（前置， DNS）再加指纹全同精确对。
            val remainingOlds = olds.toMutableList()
            val remainingNews =
                mutableListOf<Triple<String, AbstractBean, String>>()
            val subPool = HashMap<
                Triple<String, String, String>,
                ArrayDeque<Pair<ProxyEntity, String>>>()
            for (old in olds) {
                val entity = old.first
                subPool.getOrPut(
                    Triple(
                        oldFrontKey(entity),
                        entity.dnsServer.trim(),
                        old.second.trim()
                    )
                ) { ArrayDeque() }.addLast(old)
            }
            for (new in news) {
                val (name, bean, fingerprint) = new
                val queue = subPool[
                    Triple(newFrontKeys[bean] ?: "", "", fingerprint.trim())
                ]
                if (queue.isNullOrEmpty()) {
                    remainingNews.add(new)
                } else {
                    val old = queue.removeFirst()
                    claimed[name] = old.first
                    // 按 identity 移出，防等值旧节点移错一份、已认领的
                    // 又在第二轮被重复认领。
                    remainingOlds.removeAll { it.first === old.first }
                }
            }
            // 多对多第二轮（M3 过渡）：剩下的按（前置， DNS）分桶，
            // 桶内旧、新各一且指纹兼容（一空一有）才认领；桶内
            // 多对多分不清谁是谁，宁可不认领留重复，不串身份。
            val oldBuckets = remainingOlds.groupBy { (entity, _) ->
                oldFrontKey(entity) to entity.dnsServer.trim()
            }
            val newBuckets = remainingNews.groupBy { (_, bean, _) ->
                (newFrontKeys[bean] ?: "") to ""
            }
            for ((bucket, bucketNews) in newBuckets) {
                val bucketOlds = oldBuckets[bucket] ?: continue
                if (bucketOlds.size == 1 && bucketNews.size == 1 &&
                    hy2FingerprintClaimCompatible(
                        bucketOlds[0].second, bucketNews[0].third
                    )
                ) {
                    claimed[bucketNews[0].first] = bucketOlds[0].first
                }
            }
        }
        // 本次对上的全部旧 entity（按名 + 认领），下面算保留/缺失
        // 都按 identity 判，不按名字——同名重复旧节点里没对上的那
        // 份仍算保留，不会被同名误判成已对上。
        val matched = java.util.Collections.newSetFromMap(
            java.util.IdentityHashMap<ProxyEntity, Boolean>()
        ).apply {
            addAll(toReplace.values)
            addAll(claimed.values)
        }
        // 删除判定（同行逻辑）：没对上的旧节点默认删。例外：
        // ① 熔断——新列表不足旧的 70% 疑似机场抽风，先保留并
        // 明示，连续两次更新仍缺失才确认删（SubscriptionPrune）；
        // 熔断期间旧不安全节点仍删（M3 原义，过滤是用户主动开的）。
        // ② 引用保护——选中/正在连接/主节点/规则/分组前后置/
        // 前置/链式（传递）引用的不删，带用户手设（前置/按节点
        // DNS/自定义覆写）的也不删，保留并明示计数。
        val candidates = exists.filter { it !in matched }
        val unsafeCandidateIds: Set<Long> = if (!unsafeFilterActive) {
            emptySet()
        } else {
            candidates.filter { entity ->
                runCatching {
                    entity.requireBean().insecureReason() != null
                }.getOrDefault(false)
            }.map { it.id }.toSet()
        }
        val missingNames = candidates.mapNotNull {
            runCatching { it.displayName() }.getOrNull()
        }.toSet()
        val shrinkBreaker = SubscriptionPrune.shrunkTooMuch(
            exists.size, proxies.size, filterRemoved, preFilterSize
        )
        // 已连续缺失两轮的名字熔断确认删除；新缺失的留一轮。
        val confirmedNames = if (shrinkBreaker) {
            SubscriptionPrune.confirmedMissing(missingNames, lastMissing)
        } else {
            emptySet()
        }
        // 298 自动接续：选中/正在运行的旧节点没对上时，新列表
        // 有同名+同类型唯一继任者就接续过去（入库后改选中并
        // 重载），旧节点无其它引用保护时照常删除；无唯一继任
        // 者保留旧节点并明示，绝不连错出口。
        val successorByOldId = mutableMapOf<Long, ProxyEntity>()
        // 接续手设迁移计划（旧 id → 计划），入库前按计划把
        // 前置/DNS/自定义覆写整套迁到继任者；冲突放弃并明示。
        val successorSettingsPlans =
            mutableMapOf<Long, SubscriptionPrune.SuccessorSettingsPlan>()
        val inUseCandidates = mutableListOf<Pair<Long, String>>()
        // ShadowTLS 合成过渡的兄弟引用迁移计划（327 审核）：
        // 兄弟是本轮候选、被选中/规则/链/主节点引用时，引用
        // 迁到合成 SS 后兄弟照常清理；迁不了的（分组前后置/
        // 其它节点前置/手设/多目标歧义）保留并明示。计划在
        // 保护判定里算出，执行在入库事务内外（见下方）。
        data class ShadowTlsSiblingMigration(
            val siblingId: Long,
            val siblingName: String,
            val mergedId: Long,
            val mergedName: String,
            val ruleCount: Int,
            val chainIds: List<Long>,
            val wasSelected: Boolean,
            val wasCurrent: Boolean,
            val wasPrimary: Boolean,
            val wasFailoverPreferred: Boolean,
        ) {
            val hasRefs: Boolean
                get() = ruleCount > 0 || chainIds.isNotEmpty() ||
                    wasSelected || wasCurrent || wasPrimary ||
                    wasFailoverPreferred
        }
        val shadowTlsMigrations =
            mutableListOf<ShadowTlsSiblingMigration>()
        // 本轮过渡涉及的候选兄弟（siblingId to 兄弟名/合成名），
        // 保留下来时逐个明示，不只报一个引用计数。
        val shadowTlsTransitionSiblings =
            mutableListOf<Triple<Long, String, String>>()
        var shadowTlsReloadPending = false
        val protectedIds: Set<Long> = if (candidates.isEmpty()) {
            emptySet()
        } else {
            val candidateIds = candidates.map { it.id }.toSet()
            // 298 审核 H1：选中/运行种子与其它保护理由分开记——
            // 接续放行删除时只能去掉前者，主节点/规则/手设等
            // 其它理由必须继续保护，不能一并抹掉。
            val inUseSeeds = HashSet<Long>()
            inUseSeeds.add(DataStore.selectedProxy)
            if (DataStore.serviceState.started) {
                inUseSeeds.add(DataStore.currentProfile)
            }
            // direct 分两类：分组前后置等不可迁引用；主节点/
            // 故障切换优先/规则 outbound 对 ShadowTLS 兄弟
            // 可迁到合成 SS（见下方迁移计划），最终保护判定
            // 时只对计划内的兄弟摘掉这一类种子。
            val direct = HashSet<Long>()
            val migratableDirect = HashSet<Long>()
            val primaryId = DataStore.groupPrimaryProfile(proxyGroup.id)
            val failoverPreferredId =
                DataStore.groupFailoverPreferred(proxyGroup.id)
            migratableDirect.add(primaryId)
            migratableDirect.add(failoverPreferredId)
            val allRules = RiftDatabase.rulesDao.allRules()
            allRules.forEach { migratableDirect.add(it.outbound) }
            RiftDatabase.groupDao.allGroups().forEach { group ->
                direct.add(group.frontProxy)
                direct.add(group.landingProxy)
            }
            // 带用户手设（前置/按节点 DNS/自定义覆写）的候选不删：
            // 没对上照删会把手设一起丢。bean 读不出时无法确认有无
            // 覆写，宁可保留不误删。手设种子与其它直接种子分开记：
            // 接续迁移成功后手设已搬到继任者，旧节点只剩手设这一
            // 条保护理由时可放行删除（见下方放行判定）。
            val handSettingIds = HashSet<Long>()
            candidates.forEach { entity ->
                val keep = runCatching {
                    val bean = entity.requireBean()
                    SubscriptionPrune.hasUserSettings(
                        entity.frontProxyId,
                        entity.dnsServer,
                        bean.customOutboundJson,
                        bean.customConfigJson
                    )
                }.getOrDefault(true)
                if (keep) handSettingIds.add(entity.id)
            }
            // 本次新节点的前置链接按名指向的旧节点：删了链接就
            // 解析不到，保护之（applyFrontLinks 在入库后按名解析）。
            val frontTargetNames = frontLinks.mapNotNull { link ->
                when (val target = link.target) {
                    is FrontTarget.ByName -> target.name
                    is FrontTarget.Sibling -> runCatching {
                        target.bean.displayName()
                    }.getOrNull()
                }
            }.toSet()
            candidates.forEach { entity ->
                val name = runCatching { entity.displayName() }
                    .getOrNull() ?: return@forEach
                // 目标名已在新列表：前置挂新节点，旧同名副本不保护；
                // 目标被过滤砍掉：不许借前置链接复活被过滤节点。
                if (name in frontTargetNames && name !in nameMap &&
                    name !in filteredNames
                ) {
                    direct.add(entity.id)
                }
            }
            val directAll = direct + migratableDirect
            // ShadowTLS 合成单节点（327 审核）：断边只限本组
            // 本轮匹配上的 SS（按名/认领对上合成新节点、旧
            // bean 未启用合成层），且兄弟前置的 host/password/
            // version 与合成层全一致才断——同名手动/它组节点、
            // 参数不同的手设前置一律不动，兄弟不被误清。断边
            // 后兄弟不再受这条前置引用保护，本轮按未匹配清理
            // （其它引用走下方迁移/保留判定）。
            val allEntities = RiftDatabase.proxyDao.getAll()
            val entityById = allEntities.associateBy { it.id }
            fun frontBeanOf(entity: ProxyEntity): AbstractBean? =
                entityById[entity.frontProxyId]?.let {
                    runCatching { it.requireBean() }.getOrNull()
                }
            // 本轮匹配实体 id → 合成新 bean（仅过渡形态）。
            val matchedMergedByEntityId =
                HashMap<Long, ShadowsocksBean>()
            for ((name, entity) in toReplace + claimed) {
                val newBean = nameMap[name] as? ShadowsocksBean
                    ?: continue
                if (!newBean.shadowTlsEnabled) continue
                val oldBean = runCatching { entity.requireBean() }
                    .getOrNull() as? ShadowsocksBean ?: continue
                if (!oldBean.shadowTlsEnabled) {
                    matchedMergedByEntityId[entity.id] = newBean
                }
            }
            fun isTransitionEdge(entity: ProxyEntity): Boolean {
                val merged = matchedMergedByEntityId[entity.id]
                    ?: return false
                val frontBean = frontBeanOf(entity)
                return frontBean is ShadowTLSBean &&
                    shadowTlsLayerMatches(frontBean, merged)
            }
            val refs = allEntities.map { entity ->
                SubscriptionPrune.Ref(
                    entity.id,
                    if (isTransitionEdge(entity)) 0L
                    else entity.frontProxyId,
                    entity.chainBean?.proxies ?: emptyList()
                )
            }
            // 接续判定：只看选中/正在运行的候选。继任者在新列表
            // proxies 里数同名+同类型，唯一才接；继任实体是按名
            // 对上的那份（toReplace）。旧节点除选中/运行外还有
            // 其它保护（规则/链引用等）时不删旧的，只改选中
            // 接续，旧副本留待以后清理；手设整套迁移到继任者
            // （冲突则放弃迁移、旧节点保留并明示，见计划判定）。
            val inUseIds = inUseSeeds
            val protectedWithoutInUse = SubscriptionPrune.protectedIds(
                candidateIds, refs, directAll + handSettingIds
            )
            val newNames = proxies.map {
                runCatching { it.displayName() }.getOrDefault("")
            }
            val newTypes = proxies.map { it.javaClass.name }
            for (entity in candidates) {
                if (entity.id !in inUseIds) continue
                val entityName = runCatching { entity.displayName() }
                    .getOrDefault("?")
                inUseCandidates.add(entity.id to entityName)
                val oldBean = runCatching { entity.requireBean() }
                    .getOrNull() ?: continue
                val index = SubscriptionPrune.successorIndex(
                    entityName, oldBean.javaClass.name,
                    newNames, newTypes
                )
                if (index < 0) continue
                val successor = toReplace[newNames[index]] ?: continue
                if (successor.id == entity.id) continue
                successorByOldId[entity.id] = successor
                val successorBean = runCatching {
                    successor.requireBean()
                }.getOrNull()
                successorSettingsPlans[entity.id] = if (successorBean == null) {
                    // 继任者 bean 读不出：无法核对它的手设，
                    // 按冲突放弃迁移，不盲迁覆盖。
                    SubscriptionPrune.SuccessorSettingsPlan.CONFLICT
                } else {
                    SubscriptionPrune.successorSettingsPlan(
                        oldId = entity.id,
                        successorId = successor.id,
                        old = SubscriptionPrune.UserSettings(
                            entity.frontProxyId, entity.dnsServer,
                            oldBean.customOutboundJson,
                            oldBean.customConfigJson
                        ),
                        successor = SubscriptionPrune.UserSettings(
                            successor.frontProxyId, successor.dnsServer,
                            successorBean.customOutboundJson,
                            successorBean.customConfigJson
                        ),
                        // 订阅给继任者指定了前置链接：入库后
                        // applyFrontLinks 会覆盖迁移的前置。
                        subscriptionFrontForSuccessor = frontLinks.any {
                            it.bean === nameMap[newNames[index]]
                        },
                    )
                }
            }
            // 选中与正在运行是两份同名旧副本、接续到同一继任
            // 者时，两套手设往一处迁会拼成混合态：带手设的一律
            // 按冲突放弃，旧副本保留明示，不拼。
            successorByOldId.entries
                .groupBy { it.value.id }
                .values.filter { it.size > 1 }
                .flatMap { it.map { entry -> entry.key } }
                .forEach { oldId ->
                    if (successorSettingsPlans[oldId] ==
                        SubscriptionPrune.SuccessorSettingsPlan.MIGRATE
                    ) {
                        successorSettingsPlans[oldId] =
                            SubscriptionPrune.SuccessorSettingsPlan.CONFLICT
                    }
                }
            // ShadowTLS 过渡清单：匹配 SS 与接续旧 SS 两类来源，
            // 兄弟参数与合成层全一致才算。兄弟本轮匹配上/是
            // 手动节点时不在候选里，只靠清 front/不继承防双套，
            // 不进迁移/清理清单。
            data class ShadowTlsTransition(
                val sourceId: Long,
                val mergedId: Long,
                val mergedName: String,
                val siblingId: Long,
                val successorOld: Boolean,
            )
            val transitions = mutableListOf<ShadowTlsTransition>()
            for ((entityId, merged) in matchedMergedByEntityId) {
                val entity = entityById[entityId] ?: continue
                if (entity.frontProxyId == 0L ||
                    !isTransitionEdge(entity)
                ) {
                    continue
                }
                transitions.add(
                    ShadowTlsTransition(
                        entityId, entityId,
                        runCatching { merged.displayName() }
                            .getOrDefault("?"),
                        entity.frontProxyId, successorOld = false,
                    )
                )
            }
            val successorTransitionOldIds = HashSet<Long>()
            for ((oldId, successor) in successorByOldId) {
                val old = candidates.firstOrNull { it.id == oldId }
                    ?: continue
                val mergedName = toReplace.entries
                    .firstOrNull { it.value.id == successor.id }
                    ?.key ?: continue
                val merged = nameMap[mergedName]
                    as? ShadowsocksBean ?: continue
                if (!merged.shadowTlsEnabled ||
                    old.frontProxyId == 0L
                ) {
                    continue
                }
                val frontBean = frontBeanOf(old)
                if (frontBean !is ShadowTLSBean ||
                    !shadowTlsLayerMatches(frontBean, merged)
                ) {
                    continue
                }
                // 接续手设迁移不会继承这条前置（下方 C 处同
                // 判定），引用表也按不继承算。
                successorTransitionOldIds.add(oldId)
                // 继任者自己的前置正指兄弟且本轮不清（旧 bean
                // 已是合成节点）：删兄弟会让继任者前置悬空，
                // 不做迁移计划，兄弟保留并明示。
                val successorClears = transitions.any {
                    it.sourceId == successor.id &&
                        it.siblingId == old.frontProxyId
                }
                if (successor.frontProxyId == old.frontProxyId &&
                    !successorClears
                ) {
                    if (old.frontProxyId in candidateIds) {
                        val sibling = entityById[old.frontProxyId]
                        shadowTlsTransitionSiblings.add(
                            Triple(
                                old.frontProxyId,
                                sibling?.let {
                                    runCatching { it.displayName() }
                                        .getOrDefault("?")
                                } ?: "?",
                                mergedName,
                            )
                        )
                    }
                    continue
                }
                transitions.add(
                    ShadowTlsTransition(
                        oldId, successor.id, mergedName,
                        old.frontProxyId, successorOld = true,
                    )
                )
            }
            // 候选兄弟的引用迁移计划：一个兄弟只迁到一个合成
            // SS，多目标歧义不迁、保留明示；兄弟自己有接续者
            // （订阅仍在下发同名 shadowtls）时不迁，接续机制
            // 处理。选中/当前/主节点/优先/规则/链都可迁，
            // 其余引用（分组前后置、其它节点前置、手设）仍
            // 在最终保护判定里保留兄弟。
            transitions.filter { it.siblingId in candidateIds }
                .groupBy { it.siblingId }
                .forEach { (siblingId, siblingTransitions) ->
                    val siblingName = entityById[siblingId]?.let {
                        runCatching { it.displayName() }
                            .getOrDefault("?")
                    } ?: "?"
                    val mergedIds = siblingTransitions
                        .map { it.mergedId }.distinct()
                    shadowTlsTransitionSiblings.add(
                        Triple(
                            siblingId, siblingName,
                            siblingTransitions.map { it.mergedName }
                                .distinct().joinToString("/"),
                        )
                    )
                    if (mergedIds.size != 1 ||
                        siblingId in successorByOldId
                    ) {
                        return@forEach
                    }
                    val mergedId = mergedIds[0]
                    shadowTlsMigrations.add(
                        ShadowTlsSiblingMigration(
                            siblingId = siblingId,
                            siblingName = siblingName,
                            mergedId = mergedId,
                            mergedName = siblingTransitions
                                .first { it.mergedId == mergedId }
                                .mergedName,
                            ruleCount = allRules.count {
                                it.outbound == siblingId
                            },
                            chainIds = allEntities.filter { entity ->
                                entity.chainBean?.proxies
                                    ?.contains(siblingId) == true
                            }.map { it.id },
                            wasSelected =
                                DataStore.selectedProxy == siblingId,
                            wasCurrent =
                                DataStore.currentProfile == siblingId,
                            wasPrimary = primaryId == siblingId,
                            wasFailoverPreferred =
                                failoverPreferredId == siblingId,
                        )
                    )
                }
            // 迁移成功后继任者的前置边指向旧前置：放行判定的
            // 引用表先按迁移后形态算，旧前置若是候选仍受
            // 存活继任者引用保护，不随旧节点一起被删悬空。
            // ShadowTLS 过渡的旧前置不继承，例外。
            val refsAfterMigration = refs.map { ref ->
                val migratedFront = successorByOldId.entries
                    .firstOrNull { (oldId, successor) ->
                        successor.id == ref.id &&
                            successorSettingsPlans[oldId] ==
                            SubscriptionPrune.SuccessorSettingsPlan.MIGRATE
                    }?.let { (oldId, _) ->
                        if (oldId in successorTransitionOldIds) {
                            0L
                        } else {
                            candidates.firstOrNull { it.id == oldId }
                                ?.frontProxyId ?: 0L
                        }
                    } ?: 0L
                if (migratedFront != 0L) {
                    ref.copy(frontId = migratedFront)
                } else {
                    ref
                }
            }
            val protectedWithoutInUseAndHand =
                SubscriptionPrune.protectedIds(
                    candidateIds, refsAfterMigration, directAll
                )
            // 接续成功的旧节点放行删除：无其它保护，或只剩
            // 手设保护且手设已整套迁移（NONE 时本无手设种子，
            // 前一条已覆盖）。冲突/其它引用保护的留在
            // 最终保护集里不删。
            val successorReleased = successorByOldId.keys
                .filter { oldId ->
                    oldId !in protectedWithoutInUse ||
                        (successorSettingsPlans[oldId] ==
                            SubscriptionPrune.SuccessorSettingsPlan.MIGRATE &&
                            oldId !in protectedWithoutInUseAndHand)
                }.toSet()
            // 最终保护判定按迁移后形态算：计划内兄弟的可迁
            // 种子摘掉、链引用改指合成 SS、已放行删除的接续
            // 旧 SS 的兄弟边断掉；不可迁引用照常保护兄弟。
            val plannedSiblingToMerged = shadowTlsMigrations
                .associate { it.siblingId to it.mergedId }
            val refsFinal = refs.map { ref ->
                var frontId = ref.frontId
                if (ref.id in successorReleased &&
                    transitions.any {
                        it.successorOld && it.sourceId == ref.id &&
                            it.siblingId == frontId
                    }
                ) {
                    frontId = 0L
                }
                val chainIds = plannedSiblingToMerged.entries
                    .fold(ref.chainIds) { acc, (siblingId, mergedId) ->
                        migrateChainIds(acc, siblingId, mergedId)
                    }
                ref.copy(frontId = frontId, chainIds = chainIds)
            }
            val plannedSiblingIds = plannedSiblingToMerged.keys
            val seedsFinal = direct + handSettingIds +
                (inUseSeeds - plannedSiblingIds) +
                (migratableDirect - plannedSiblingIds)
            SubscriptionPrune.protectedIds(
                candidateIds, refsFinal, seedsFinal
            ) - successorReleased
        }
        val toDelete = candidates.filter { entity ->
            entity.id !in protectedIds &&
                // 接续成功的旧副本熔断下也删：同名继任者就在
                // 新列表里、在用已切换，删的只是重复旧份，
                // 不是熔断要防的「机场抽风误删缺失节点」。
                // 留着还会把名字记进缺失名单误报恢复。
                (!shrinkBreaker || entity.id in unsafeCandidateIds ||
                    entity.id in successorByOldId ||
                    // ShadowTLS 兄弟消失是合成过渡的预期结果，
                    // 合成 SS 就在新列表里，引用随删除迁移，
                    // 不受熔断保留（同接续旧副本口径）。
                    shadowTlsMigrations.any {
                        it.siblingId == entity.id
                    } ||
                    runCatching { entity.displayName() }
                        .getOrNull() in confirmedNames)
        }
        val toDeleteIds = toDelete.map { it.id }.toSet()
        // 迁移执行以兄弟真删为门：兄弟仍被不可迁引用保护
        // 保留时，引用一律不迁（迁走等于把仍在用的兄弟的
        // 选中/规则/链/主节点全摘掉），也不报「已迁移」与
        // 下面的「仍被引用已保留」自相矛盾。计划本身照算，
        // 它是保护判定里摘可迁种子的依据。
        val shadowTlsExecutableMigrations = shadowTlsMigrations
            .filter { it.siblingId in toDeleteIds }
        val retainedEntities = candidates.filter { it.id !in toDeleteIds }
        // ShadowTLS 兄弟迁不了/仍被不可迁引用保护时逐个明示
        // 保留（名字+合成节点），不只报引用计数。
        shadowTlsTransitionSiblings
            .distinctBy { it.first }
            .filter { (siblingId, _, _) ->
                retainedEntities.any { it.id == siblingId }
            }
            .forEach { (_, siblingName, mergedName) ->
                notices.add(
                    "ShadowTLS 旧兄弟节点「$siblingName」仍被引用，" +
                        "已保留未删除（合成节点「$mergedName」）"
                )
                Logs.w(
                    "ShadowTLS sibling retained: $siblingName " +
                        "(merged: $mergedName)"
                )
            }
        val retained = retainedEntities.size
        val protectedCount = candidates.count { it.id in protectedIds }
        if (protectedCount > 0) {
            Logs.w(
                "Subscription prune kept $protectedCount referenced profiles"
            )
            notices.add(
                app.getString(
                    R.string.subscription_prune_kept_referenced,
                    protectedCount
                )
            )
        }
        val breakerKept = if (shrinkBreaker) {
            retainedEntities.count { it.id !in protectedIds }
        } else {
            0
        }
        if (breakerKept > 0) {
            Logs.w(
                "Subscription prune circuit breaker: exists=${exists.size}, " +
                    "fetched=${proxies.size}, kept $breakerKept profiles"
            )
            notices.add(
                app.getString(
                    R.string.subscription_prune_shrink_kept, breakerKept
                )
            )
        }
        // 恢复判定：按名回来的看新名，认领回来的看旧名（新名是机
        // 场刚改的，不在上次缺失名单里）。
        val restored = (nameMap.keys.filter { it in lastMissing } +
            claimed.entries
                .filter {
                    runCatching { it.value.displayName() }
                        .getOrNull() in lastMissing
                }
                .map { it.key }).distinct()

        Logs.d("toReplace profiles: ${toReplace.size}")
        Logs.d("Claimed profiles: ${claimed.size}")
        Logs.d("Retained profiles: $retained")

        val toUpdate = ArrayList<ProxyEntity>()
        val toAdd = ArrayList<ProxyEntity>()
        val added = mutableListOf<String>()
        val updated = mutableMapOf<String, String>()

        var userOrder = 1L
        var changed = 0
        // 263 复核 M6：订阅更新把 WG 节点换了 privateKey（或换
        // 成非 WG）时，旧 warpMeta（token/license 绑定）即时清，
        // 不等下次 hasMeta 懒清——旧 token 不能挂新密钥头上。
        val warpMetaClearIds = mutableSetOf<Long>()
        for ((name, bean) in nameMap.entries) {
            // 按名对上或按连接参数认领对上，都走同一条更新路：复用
            // 旧 entity，putBean 只换 bean，前置与按节点 DNS 在
            // entity 列上不动。
            val matchedEntity = toReplace[name] ?: claimed[name]
            if (matchedEntity != null) {
                val entity = matchedEntity
                val oldName = entity.displayName()
                val existsBean = entity.requireBean()
                // 更新订阅，保留自定义覆写设置
                bean.customOutboundJson = existsBean.customOutboundJson
                bean.customConfigJson = existsBean.customConfigJson
                // ShadowTLS 合成单节点（327 审核）：本组本轮
                // 匹配的旧双节点过渡到合成层时，兄弟前置的
                // host/password/version 与合成层全一致才清
                // front 防双套——兄弟本轮也匹配上或是手动节点
                // 时同样清（它留作独立节点，不再挂在本节点
                // 前面）；参数不同是手设的另一层，不动。已是
                // 合成节点时手设前置不动（existsBean 已启用）。
                var frontCleared = false
                if (bean is ShadowsocksBean && bean.shadowTlsEnabled &&
                    existsBean is ShadowsocksBean &&
                    !existsBean.shadowTlsEnabled &&
                    entity.frontProxyId != 0L
                ) {
                    val frontBean = runCatching {
                        RiftDatabase.proxyDao
                            .getById(entity.frontProxyId)
                            ?.requireBean()
                    }.getOrNull()
                    if (frontBean is ShadowTLSBean &&
                        shadowTlsLayerMatches(frontBean, bean)
                    ) {
                        entity.frontProxyId = 0L
                        frontCleared = true
                    }
                }
                when {
                    existsBean != bean -> {
                        changed++
                        if (existsBean is WireGuardBean &&
                            (bean !is WireGuardBean ||
                                bean.privateKey != existsBean.privateKey)
                        ) {
                            warpMetaClearIds.add(entity.id)
                        }
                        // A11：连接字段变了（身份已变），旧测速结果已
                        // 过期，清零再写库；未变节点不走这条路，延迟
                        // 照常保留。字段默认值见 ProxyEntity。
                        entity.ping = 0
                        entity.downloadSpeed = 0L
                        entity.status = 0
                        entity.error = null
                        entity.putBean(bean)
                        toUpdate.add(entity)
                        updated[oldName] = name

                        Logs.d("Updated profile: $name")
                    }

                    // 认领对上但连接参数没变、只是机场改了名：equals
                    // 不含 name 会判相等，不单开这条路新名永远写不进
                    // 库。只换名不动测速结果（节点还是那个节点）。
                    oldName != name -> {
                        changed++
                        entity.putBean(bean)
                        entity.userOrder = userOrder
                        toUpdate.add(entity)
                        updated[oldName] = name

                        Logs.d("Renamed profile: $oldName => $name")
                    }

                    entity.userOrder != userOrder -> {
                        entity.putBean(bean)
                        toUpdate.add(entity)
                        entity.userOrder = userOrder

                        Logs.d("Reordered profile: $name")
                    }

                    else -> {
                        Logs.d("Ignored profile: $name")
                    }
                }
                // front 已清但节点本身没进 toUpdate（参数未变
                // 被 Ignored 等）时补进去，否则清边只改内存
                // 不落库，下轮又双套。
                if (frontCleared &&
                    toUpdate.none { it.id == entity.id }
                ) {
                    entity.putBean(bean)
                    toUpdate.add(entity)
                }
            } else {
                changed++
                toAdd.add(
                    ProxyEntity(
                        groupId = proxyGroup.id, userOrder = userOrder
                    ).apply {
                        putBean(bean)
                    })
                added.add(name)
                Logs.d("Inserted profile: $name")
            }
            userOrder++
        }

        // 接续手设迁移（计划 MIGRATE）：在上面的更新循环之后、
        // 入库事务之前整套搬到继任者——循环已把继任者自己的
        // 自定义覆写带进新 bean，这里只补它为空的项（冲突已
        // 在计划判定整套放弃，不会走到这里覆盖）。继任者本轮
        // 未进 toUpdate（参数未变被 Ignored）时补进去，否则
        // 迁移只改内存不落库。
        for ((oldId, successor) in successorByOldId) {
            if (successorSettingsPlans[oldId] !=
                SubscriptionPrune.SuccessorSettingsPlan.MIGRATE
            ) {
                continue
            }
            val old = candidates.firstOrNull { it.id == oldId } ?: continue
            val oldBean = runCatching { old.requireBean() }.getOrNull()
                ?: continue
            if (old.frontProxyId != 0L) {
                // ShadowTLS 合成单节点（327 审核）：旧双节点的
                // 兄弟前置已被继任者的合成层取代，再继承
                // frontProxyId 会双套两层。兄弟按 id 查库（本轮
                // 匹配上/手动/它组的兄弟不在候选池里，旧写法
                // 只查候选会漏掉照样继承双套），且 host/
                // password/version 与合成层全一致才不继承；
                // 参数不同的手设前置照常继承。
                val successorBean0 = runCatching {
                    successor.requireBean()
                }.getOrNull()
                val oldFrontBean = runCatching {
                    RiftDatabase.proxyDao
                        .getById(old.frontProxyId)
                        ?.requireBean()
                }.getOrNull()
                val replacedByMergedLayer =
                    oldFrontBean is ShadowTLSBean &&
                        successorBean0 is ShadowsocksBean &&
                        successorBean0.shadowTlsEnabled &&
                        shadowTlsLayerMatches(
                            oldFrontBean, successorBean0
                        )
                if (!replacedByMergedLayer) {
                    successor.frontProxyId = old.frontProxyId
                }
            }
            if (old.dnsServer.isNotBlank()) {
                successor.dnsServer = old.dnsServer
            }
            val successorBean = successor.requireBean()
            if (oldBean.customOutboundJson.isNotBlank()) {
                successorBean.customOutboundJson =
                    oldBean.customOutboundJson
            }
            if (oldBean.customConfigJson.isNotBlank()) {
                successorBean.customConfigJson = oldBean.customConfigJson
            }
            successor.putBean(successorBean)
            if (toUpdate.none { it.id == successor.id }) {
                toUpdate.add(successor)
                changed++
            }
            Logs.i(
                "Subscription successor settings migrated: " +
                    "$oldId -> ${successor.id}"
            )
        }

        // N4：保留节点仍用旧 userOrder，会与新列表的 1..N 编号撞车，
        // 同一组内 order 重复、列表顺序由 SQLite 平局决定。把保留节
        // 点重排到新列表之后，保持顺序确定。
        // 保留下来的缺失节点（熔断/保护）重排到新列表之后；
        // newMissing 只记真正缺失的名字——已删的不记，接续成功
        // 的旧副本与名字仍在新列表的保留副本也不记（记了下次
        // 误报「恢复」、熔断确认拿假缺失当证据）。熔断确认靠
        // 这份名单。
        val newMissing = SubscriptionPrune.recordedMissingNames(
            retained = retainedEntities.mapNotNull { entity ->
                runCatching { entity.displayName() }.getOrNull()
                    ?.let { entity.id to it }
            },
            successorOldIds = successorByOldId.keys,
            liveNames = nameMap.keys,
        )
        for (entity in retainedEntities) {
            entity.userOrder = userOrder++
            toUpdate.add(entity)
        }
        // 325：手动节点同样重排到订阅节点之后，免得旧 userOrder
        // 与新列表 1..N 撞车、顺序由 SQLite 平局决定。
        for (entity in manualProfiles) {
            entity.userOrder = userOrder++
            toUpdate.add(entity)
        }
        // 删除计入 changed 并进 deleted 明示清单（弹窗「删除：」
        // 段，含不安全删除、同名去重），不静默删。
        val deleted = toDelete.map {
            runCatching { it.displayName() }.getOrDefault("?")
        }.distinct()
        if (toDelete.isNotEmpty()) {
            changed += toDelete.size
            Logs.i("Subscription prune deleted ${toDelete.size} profiles")
        }

        // ShadowTLS 兄弟引用迁移的落库准备（327 审核）：规则
        // outbound 与链式成员改指合成 SS，与删除同一事务，
        // 崩溃不留悬空引用。只执行兄弟真删的迁移（见
        // shadowTlsExecutableMigrations）；兄弟保留时引用
        // 原样不动。链实体优先改 toUpdate 里那份实例
        // （保留/手动重排已在里面），不在的才查库取，
        // 不拿旧实例整实体写回盖掉本轮更新。
        val shadowTlsRuleUpdates = mutableListOf<RuleEntity>()
        val shadowTlsChainUpdates = mutableListOf<ProxyEntity>()
        for (migration in shadowTlsExecutableMigrations) {
            if (migration.ruleCount > 0) {
                RiftDatabase.rulesDao
                    .getByOutbound(migration.siblingId)
                    .forEach { rule ->
                        rule.outbound = migration.mergedId
                        shadowTlsRuleUpdates.add(rule)
                    }
            }
            for (chainId in migration.chainIds) {
                val entity = toUpdate.firstOrNull { it.id == chainId }
                    ?: shadowTlsChainUpdates
                        .firstOrNull { it.id == chainId }
                    ?: RiftDatabase.proxyDao.getById(chainId)
                    ?: continue
                val chainBean = entity.chainBean ?: continue
                val newIds = migrateChainIds(
                    chainBean.proxies,
                    migration.siblingId, migration.mergedId
                )
                if (newIds != chainBean.proxies) {
                    chainBean.proxies = newIds
                    entity.putBean(chainBean)
                    if (toUpdate.none { it.id == chainId } &&
                        shadowTlsChainUpdates.none { it.id == chainId }
                    ) {
                        shadowTlsChainUpdates.add(entity)
                    }
                }
            }
        }

        // S-B2: the whole write — inserts, updates and the group's
        // lastUpdated — goes through one Room transaction, so a
        // crash mid-update cannot leave a half-new, half-old group.
        subscription.lastUpdated = (System.currentTimeMillis() / 1000).toInt()
        var orphanedRules = 0
        RiftDatabase.instance.runInTransaction {
            if (toAdd.isNotEmpty()) RiftDatabase.proxyDao.insert(toAdd)
            if (toUpdate.isNotEmpty()) RiftDatabase.proxyDao.updateProxy(toUpdate)
            if (shadowTlsChainUpdates.isNotEmpty()) {
                RiftDatabase.proxyDao
                    .updateProxy(shadowTlsChainUpdates)
            }
            if (shadowTlsRuleUpdates.isNotEmpty()) {
                RiftDatabase.rulesDao
                    .updateRules(shadowTlsRuleUpdates)
            }
            // 删除与本次写入同一事务，崩溃不留半截。规则引用的
            // 已被保护不删，orphanedRules 理论为 0，仍统计兜底
            // （判定与事务之间规则被改的竞态）。
            if (toDelete.isNotEmpty()) {
                orphanedRules = toDeleteIds.sumOf {
                    RiftDatabase.rulesDao.countByOutbound(it)
                }
                RiftDatabase.proxyDao.deleteProxy(toDelete)
            }
            RiftDatabase.groupDao.updateGroup(proxyGroup)
        }
        // M6：入库事务提交后即时清换密钥节点的 warpMeta。
        warpMetaClearIds.forEach { DataStore.setWarpMeta(it, null) }
        // ShadowTLS 兄弟引用迁移执行（327 审核）：选中/当前/
        // 主节点/故障切换优先改指合成 SS，正在运行的是兄弟
        // 时排重载（与接续同路，核心校验后统一发）。在自动
        // 选首节点之前改，免得选中先被兜底逻辑换掉。只执行
        // 兄弟真删的迁移；保留的兄弟引用不动、只报保留。
        for (migration in shadowTlsExecutableMigrations) {
            if (!migration.hasRefs) continue
            if (DataStore.selectedProxy == migration.siblingId) {
                DataStore.selectedProxy = migration.mergedId
            }
            if (DataStore.currentProfile == migration.siblingId) {
                if (DataStore.serviceState.started) {
                    shadowTlsReloadPending = true
                }
                DataStore.currentProfile = migration.mergedId
            }
            if (DataStore.groupPrimaryProfile(proxyGroup.id) ==
                migration.siblingId
            ) {
                DataStore.setGroupPrimaryProfile(
                    proxyGroup.id, migration.mergedId
                )
            }
            if (DataStore.groupFailoverPreferred(proxyGroup.id) ==
                migration.siblingId
            ) {
                DataStore.setGroupFailoverPreferred(
                    proxyGroup.id, migration.mergedId
                )
            }
            notices.add(
                "ShadowTLS 旧兄弟节点「${migration.siblingName}」" +
                    "的引用已迁移到合成节点「${migration.mergedName}」"
            )
            Logs.i(
                "ShadowTLS sibling references migrated: " +
                    "${migration.siblingId} -> ${migration.mergedId}"
            )
        }
        if (shadowTlsRuleUpdates.isNotEmpty()) {
            ProfileManager.ruleIterator {
                shadowTlsRuleUpdates.forEach { onUpdated(it) }
            }
        }
        // 298 接续执行：入库事务已提交，改选中到继任者；正在
        // 运行的旧节点被接续时重载服务换到新节点参数。无唯一
        // 继任者的在用候选明示保留旧节点，不静默、不连错。
        var successorReloadPending = false
        val successorNotices = mutableListOf<String>()
        if (inUseCandidates.isNotEmpty()) {
            for ((oldId, successor) in successorByOldId) {
                // 文案分情形：正在运行被接续（要重载）与仅选中
                // 被接续（下次连接生效）是两回事，不能都报
                // 「正在用的已下架」。
                val wasSelected = DataStore.selectedProxy == oldId
                val wasRunning = DataStore.serviceState.started &&
                    DataStore.currentProfile == oldId
                if (wasSelected) {
                    DataStore.selectedProxy = successor.id
                }
                if (DataStore.currentProfile == oldId) {
                    // 旧节点可能已随事务删除：currentProfile
                    // 立即跟到继任者，不等重载落定，免得悬空
                    // 指向已删 id（重载失败/服务已停时也一样）。
                    DataStore.currentProfile = successor.id
                }
                if (wasRunning) {
                    successorReloadPending = true
                }
                successorNotices.add(
                    app.getString(
                        when (SubscriptionPrune.successorNoticeKind(
                            wasSelected, wasRunning
                        )) {
                            SubscriptionPrune.SuccessorNoticeKind.RUNNING ->
                                R.string.subscription_successor_connected
                            SubscriptionPrune.SuccessorNoticeKind.SELECTED_ONLY ->
                                R.string.subscription_successor_selected
                        },
                        successor.displayName()
                    )
                )
                when (successorSettingsPlans[oldId]) {
                    SubscriptionPrune.SuccessorSettingsPlan.MIGRATE ->
                        successorNotices.add(
                            app.getString(
                                R.string.subscription_successor_settings_migrated,
                                successor.displayName()
                            )
                        )
                    SubscriptionPrune.SuccessorSettingsPlan.CONFLICT ->
                        successorNotices.add(
                            app.getString(
                                R.string.subscription_successor_settings_conflict,
                                successor.displayName()
                            )
                        )
                    else -> Unit
                }
                // 旧节点因其它引用保护未删时明示保留，免得用户
                // 以为接续后旧副本已清掉（冲突文案已含保留，
                // 不重复报）。
                if (oldId !in toDeleteIds &&
                    successorSettingsPlans[oldId] !=
                    SubscriptionPrune.SuccessorSettingsPlan.CONFLICT
                ) {
                    successorNotices.add(
                        app.getString(
                            R.string.subscription_successor_old_kept,
                            successor.displayName()
                        )
                    )
                }
                Logs.i(
                    "Subscription successor: $oldId -> ${successor.id} " +
                        successor.displayName()
                )
            }
            // 无唯一继任者保留旧节点：同样分正在运行/仅选中，
            // 同名两份情形不同时各报一条不合并。
            val keptNotices = inUseCandidates
                .filter { (oldId, _) ->
                    oldId !in successorByOldId &&
                        // ShadowTLS 兄弟真删且引用已迁到合成
                        // SS，不再报「保留旧节点」；兄弟保留
                        // 时引用没迁，照常报保留。
                        shadowTlsExecutableMigrations.none {
                            it.siblingId == oldId && it.hasRefs
                        }
                }
                .map { (oldId, name) ->
                    val wasRunning = DataStore.serviceState.started &&
                        DataStore.currentProfile == oldId
                    app.getString(
                        if (wasRunning) {
                            R.string.subscription_successor_kept_old
                        } else {
                            R.string.subscription_successor_kept_selected
                        },
                        name
                    )
                }.distinct()
            successorNotices.addAll(keptNotices)
            notices.addAll(successorNotices)
            // 自动更新无界面时 notices 会丢：接续是主动换出口，
            // 补一条 Toast 明示，不静默。
            if (userInterface == null && successorNotices.isNotEmpty()) {
                val text = successorNotices.distinct().joinToString("\n")
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    android.widget.Toast.makeText(
                        app, text, android.widget.Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
        if (toDelete.isNotEmpty()) {
            // 与手动删节点同清理：节点动态 key、本组主节点 key。
            // 选中/主节点已被保护不删，这里是兜底清理。
            toDeleteIds.forEach { DataStore.removeNodeKeys(it) }
            if (DataStore.groupPrimaryProfile(proxyGroup.id) in toDeleteIds) {
                DataStore.clearGroupPrimaryProfile(proxyGroup.id)
            }
            ProfileManager.toastOrphanedRules(orphanedRules)
        }
        // I15：parseRaw 成功且入库事务已提交，才把 200 的校验头存下；
        // 解析失败/空订阅/事务失败都在前面抛错，走不到这里，下次更新
        // 仍全量拉取，不会 304 假成功。
        // M1：成功来源序号同理，事务后才记，与校验头配同一来源。
        // 熔断保留待确认时不存新校验头，且必须清掉已存的旧校验
        // 头：只不存新的话，旧头还在，下轮自动更新带旧头得 304
        // 早退，确认删除永远等不到。传空即删除（DataStore 语义）。
        if (breakerKept > 0) {
            DataStore.setSubEtag(proxyGroup.id, "")
            DataStore.setSubLastModified(proxyGroup.id, "")
        } else if (gotValidators) {
            DataStore.setSubEtag(proxyGroup.id, newEtag)
            DataStore.setSubLastModified(proxyGroup.id, newLastModified)
        }
        if (pendingSourceIndex >= 0) {
            SubscriptionExtras.recordLastGoodSource(
                proxyGroup.id, pendingSourceIndex
            )
        }
        pendingProviderUpdate?.let {
            SubscriptionExtras.recordProviderInfo(proxyGroup.id, it)
        }
        Logs.d("Inserted profiles: ${toAdd.size}")
        Logs.d("Updated profiles: ${toUpdate.size}")

        // 188：订阅入库后无有效选中时自动选本组第一个（187 自动选中
        // 只挂单节点导入，首启导订阅后仍无选中连不上）。有效选中不覆盖。
        run {
            val selected = DataStore.selectedProxy
            val valid = selected != 0L &&
                RiftDatabase.proxyDao.getAll().any { it.id == selected }
            if (!valid) {
                RiftDatabase.proxyDao.getByGroup(proxyGroup.id)
                    .firstOrNull()?.let { DataStore.selectedProxy = it.id }
            }
        }

        // ShadowTLS Tier 2：订阅解析时记下的前置链接（Clash dialer-proxy /
        // sing-box detour / ss:// shadow-tls 插件），入库后按名解析成 id；
        // 解析不到的并进跳过清单，不静默丢。名字在 nameMap 里唯一，入库后
        // 按名反查 id；putBean 不动 frontProxyId，已有节点的前置保留。
        // 325 审核：手动同名节点排在订阅节点之后，旧写法后写
        // 覆盖 beanToId，前置会写到手动副本上、订阅节点挂不上。
        // 手动节点不进 beanToId，已有映射不被同名保留副本覆盖
        // （先到先得，订阅新节点 userOrder 在最前）。
        val manualIds = manualProfiles.map { it.id }.toSet()
        val beanToId = java.util.IdentityHashMap<AbstractBean, Long>()
        RiftDatabase.proxyDao.getByGroup(proxyGroup.id).forEach { entity ->
            if (entity.id in manualIds) return@forEach
            val entityName = runCatching { entity.displayName() }
                .getOrNull() ?: return@forEach
            nameMap[entityName]?.let { bean ->
                if (!beanToId.containsKey(bean)) {
                    beanToId[bean] = entity.id
                }
            }
        }
        val linkSkipped = ProfileManager.applyFrontLinks(
            proxyGroup.id, frontLinks, beanToId, manualIds
        )
        if (linkSkipped.isNotEmpty()) {
            skipped = (skipped + linkSkipped).take(20)
        }

        // 把本次保留的缺失节点名存下来：供下次判断“恢复”与熔断确认。
        DataStore.setSubLastMissing(proxyGroup.id, newMissing)

        val existCount = RiftDatabase.proxyDao.countByGroup(proxyGroup.id).toInt()

        // 期望计数 = 新列表 + 保留的缺失节点（熔断/保护）+
        // 手动节点（325：手动节点在组内但不归订阅管，漏算
        // 会每次更新都误报计数对不上）。
        if (existCount != proxies.size + retained +
            manualProfiles.size
        ) {
            Logs.e(
                "Exist profiles: $existCount, new profiles: " +
                    "${proxies.size}, retained: $retained, " +
                    "manual: ${manualProfiles.size}"
            )
        }

        finishUpdate(proxyGroup)

        // 235：Clash YAML 的 rules/proxy-groups/dns 等段未导入，
        // 随更新结果明示（计数用过滤去重后的最终节点数）。只在
        // 手动更新或真有变化时给——Clash 订阅几乎必带这些段，
        // 每次自动更新都弹 diff 弹窗是骚扰，无变化时口径也错。
        if (byUser || changed > 0) {
            parseResult?.ignoredSections?.takeIf { it.isNotEmpty() }?.let { sections ->
                notices.add(
                    app.getString(
                        R.string.clash_yaml_sections_ignored,
                        proxies.size, sections.joinToString("/")
                    )
                )
            }
        }

        // 235：核心校验（LxBox 模式）。当前节点在本组时用一次性
        // 核心实例校验；238 起分两级（CoreConfigValidator）：只有
        // 坏配置真进当前连接（组模式成员在用，或选中节点/链式
        // 成员本身被拒）才停连接（无条件发 CLOSE 广播：自动更新
        // 冷进程 serviceState 是 Idle，靠它判断会停不掉；接收器
        // 只在服务运行时注册，停着发无害）、原因持久化主屏明示。
        // 坏的只是非在用成员时只并入 notices 提示，不停机、不写
        // lastServiceError，也不跳过更新后流水线（返回值只在
        // 停机级为 true，GroupUpdater 据此跳过测速/排序）。
        var coreRejected = false
        val selected = RiftDatabase.proxyDao.getById(DataStore.selectedProxy)
        if (selected != null && selected.groupId == proxyGroup.id) {
            val result = light.rift.bg.proto.CoreConfigValidator.validate(selected)
            val rejection = result.rejection
            if (rejection != null) {
                val detail = light.rift.bg.ServiceErrorText.format(
                    "", Protocols.genFriendlyMsg(rejection), rejection
                )
                if (result.verdict ==
                    light.rift.bg.proto.CoreValidationVerdict.IN_USE_REJECTED
                ) {
                    coreRejected = true
                    val message = app.getString(
                        R.string.subscription_core_rejected, detail
                    )
                    DataStore.lastServiceError =
                        light.rift.bg.ServiceErrorText.forDisplay(message)
                    light.rift.RiftApp.stopService()
                    notices.add(message)
                } else {
                    notices.add(
                        app.getString(
                            R.string.subscription_core_rejected_unused, detail
                        )
                    )
                }
            }
        }

        // 298：接续重载等前置链接解析与核心校验都过完再发；
        // 继任者被核心拒绝停机时不重载，避免广播竞态。必须
        // 强制全量重建：selector 快捷路径只在运行中配置里
        // 重选出站，继任者那份出站还是更新前参数，选过去
        // 等于没接续；全量重建才按新参数建配置并落定
        // currentProfile。
        if ((successorReloadPending || shadowTlsReloadPending) &&
            !coreRejected
        ) {
            light.rift.RiftApp.reloadService(force = true)
        }

        // A subscription change is a config change: schedule an auto backup.
        AutoBackup.schedule()

        userInterface?.onUpdateSuccess(
            proxyGroup, changed, added, updated, deleted, duplicate,
            byUser, skipped, restored, notices
        )
        return coreRejected
    }

    /**
     * WARP 批：WireGuard 以 endpoint 形态复活，导入路径（订阅/
     * 文件/剪贴板/扫码）不再过滤 WG 节点；坏 WG 由 validateBean
     * 在各分支进 skipped 点名（密钥/localAddress 校验）。
     */
    suspend fun parseRaw(
        text: String,
        fileName: String = "",
        inSubscription: Boolean = false,
    ): RawParseResult = parseRawInternal(text, fileName, inSubscription)

    /**
     * Structured format checks for parseRawInternal. The old substring
     * sniffs stay only as cheap pre-filters; the branch decision is
     * structural: Clash requires a YAML map with a "proxies" list,
     * WireGuard requires an Ini file with an [Interface] section.
     * A text that merely contains "proxies:" but is not Clash YAML
     * used to enter the Clash branch and fail the whole update with
     * "no_proxies_found_in_file" instead of falling through to link parsing.
     */
    /**
     * 190：188 把 Yaml() 换 SafeConstructor 防反序列化，但 SafeConstructor
     * 拒绝一切非标准标签——部分面板下发 `password: !<str> 123456` 这类
     * 本地标签强制数字密码为字符串（旧代码的 TypeDescription("str")
     * 正是为它留的），整份 Clash YAML 在判定步被静默吞掉、落穿到
     * 明文扫描，只捡到裸 URL 伪造一个信息节点。
     * 修法：本地标签（非 tag:yaml.org,2002: 前缀）降级构造——标量取
     * 原文、映射/序列按普通 Map/List 构造，只产出标准类型；标准命名
     * 空间下的未知后缀（!!javax... 类名形）仍走 SafeConstructor 的
     * undefined 拒绝，攻击面不增。
     *
     * 191 追加（190 真机日志实锤）：Java/SnakeYAML 后端的面板给映射加
     * `!!java.util.Map` 显式标签（tag:yaml.org,2002:java.util.Map），
     * 上面的规则正好把它拒了，正经 Clash YAML 整份解析失败。修法：
     * 白名单良性集合/标量包装标签，同样降级构造（只产 Map/List/
     * String，绝不按类名实例化）；白名单外任意类名标签（javax 等）
     * 继续拒绝，CVE-2022-1471 面不重开。标量包装一并白名单：同一
     * 面板转储可能给 name/port 等标量也打 !!java.lang.String 之类
     * 标签，降级取原文字符串，下游 as String / toString().toInt()
     * 都接得住。
     */
    private class ClashSafeConstructor : SafeConstructor() {

        companion object {
            private const val YAML_NS = "tag:yaml.org,2002:"
            private val BENIGN_JAVA_TAGS = setOf(
                // 集合：降级按普通 Map/List 构造
                "java.util.Map", "java.util.HashMap", "java.util.LinkedHashMap",
                "java.util.TreeMap", "java.util.Hashtable",
                "java.util.List", "java.util.ArrayList", "java.util.LinkedList",
                "java.util.Collection", "java.util.Set", "java.util.HashSet",
                "java.util.LinkedHashSet", "java.util.TreeSet",
                // 标量包装：降级取原文字符串
                "java.lang.String", "java.lang.Integer", "java.lang.Long",
                "java.lang.Boolean", "java.lang.Double", "java.lang.Float",
                "java.lang.Short", "java.lang.Byte", "java.lang.Character",
                "java.math.BigInteger", "java.math.BigDecimal",
            ).map { YAML_NS + it }.toSet()
        }
        private inner class DegradeConstruct : AbstractConstruct() {
            override fun construct(node: Node): Any = when (node) {
                is ScalarNode -> node.value
                is MappingNode -> {
                    flattenMapping(node)
                    constructMapping(node)
                }
                is SequenceNode -> constructSequence(node)
                else -> throw YAMLException("unsupported YAML node: ${node.nodeId}")
            }
        }

        private val degrade = DegradeConstruct()

        override fun getConstructor(node: Node): Construct {
            val tag = node.tag.value
            return if (tag in BENIGN_JAVA_TAGS || !tag.startsWith(YAML_NS)) {
                degrade
            } else {
                super.getConstructor(node)
            }
        }
    }

    /** YAML 异常只记 problem + 行列，绝不记 snippet（可能含密码行原文）。 */
    private fun yamlProblem(e: Throwable): String {
        return if (e is MarkedYAMLException) {
            val mark = e.problemMark
            "${e.javaClass.simpleName}: ${e.problem}" +
                if (mark != null) " at line ${mark.line + 1}, column ${mark.column + 1}" else ""
        } else {
            "${e.javaClass.simpleName}: ${e.message?.lineSequence()?.firstOrNull()?.take(160)}"
        }
    }

    private fun looksLikeClashYaml(text: String): Boolean {
        // 预筛不带冒号：带引号键 "proxy-providers": 与冒号前空格
        // 也进探针，结构判定在下面 Node 树里做。
        if (!text.contains("proxies") && !text.contains("proxy-providers")) return false
        // 190：判定改走 Node 树（compose 不构造对象），构造拒绝不再
        // 误杀判定；失败留痕，不再静默吞——本次故障若有这行日志
        // 一眼定案。
        // 235：proxy-providers 型（无 proxies 段）也进 Clash 分支，
        // 在那里明说不支持；不进的话会落穿明文扫描，把 provider
        // 的 url 捡成假节点。
        return runCatching {
            val node = Yaml(ClashSafeConstructor()).compose(StringReader(text))
                as? MappingNode ?: return@runCatching false
            node.value.any {
                val key = (it.keyNode as? ScalarNode)?.value
                (key == "proxies" && it.valueNode is SequenceNode) ||
                    (key == "proxy-providers" && it.valueNode is MappingNode)
            }
        }.onFailure {
            Logs.w("Clash YAML probe failed: ${yamlProblem(it)}")
        }.getOrDefault(false)
    }

    private fun looksLikeWireGuardConf(text: String): Boolean {
        // 段名大小写不敏感（[interface] 也是 conf，别落穿明文
        // 分支捡假节点）；parseWireGuard 同口径取段/键。
        if (!Regex("(?im)^\\s*\\[interface\\]\\s*$").containsMatchIn(text)) {
            return false
        }
        return runCatching {
            Ini(StringReader(text)).keys.any {
                it.equals("Interface", ignoreCase = true)
            }
        }.getOrDefault(false)
    }

    /**
     * 190 诊断日志：订阅解析入口打一行形状指纹，事后能区分服务端回
     * HTML / YAML 被拒 / base64 坏。只记长度、行数、白名单标记与首行
     * 字符类（字母 a、数字 9、空白 _、安全标点原样、其余 ?），不记
     * 任何原文——base64 原文与节点凭据导出脱敏拦不住，源头不进日志。
     */
    private fun logParseShape(text: String) {
        val firstLine = text.lineSequence().firstOrNull { it.isNotBlank() } ?: ""
        val shape = firstLine.take(32).map { c ->
            when {
                c.isLetter() -> 'a'
                c.isDigit() -> '9'
                c.isWhitespace() -> '_'
                c in "{}[]<>:,-_/#!\"'=" -> c
                else -> '?'
            }
        }.joinToString("")
        val lower = text.take(4096).lowercase()
        Logs.d(
            "subparse len=${text.length} lines=${text.count { it == '\n' } + 1} " +
                "headLen=${firstLine.length} shape=$shape " +
                "markers{proxies:${text.contains("proxies:")}," +
                "wg:${text.contains("[Interface]")}," +
                "html:${lower.contains("<!doctype") || lower.contains("<html")}," +
                "json:${firstLine.trimStart().startsWith("{") || firstLine.trimStart().startsWith("[")}}"
        )
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun parseRawInternal(
        rawText: String,
        fileName: String = "",
        inSubscription: Boolean = false,
    ): RawParseResult {

        // 190：入口归一化 BOM（带 BOM 的 base64/JSON 此前整段落空）。
        val text = rawText.removePrefix("\uFEFF")
        logParseShape(text)

        // 191 B⑧：正文是 HTML 页（登录页/过期页）时预记提示，全零
        // 报错带上它；解析成功时 doUpdate 不读，无副作用。
        // 审核 #22：记账全是本地变量，随返回值走，不再写全局字段。
        val lowerHead = text.take(4096).lowercase()
        val failureHint = if (lowerHead.contains("<!doctype") ||
            lowerHead.contains("<html")
        ) {
            app.getString(R.string.no_proxies_html_hint)
        } else {
            null
        }
        val proxies = mutableListOf<AbstractBean>()
        // Batch 2 item 6: unsupported entries collected here, reported
        // by doUpdate instead of being imported silently as broken nodes.
        val skipped = mutableListOf<String>()
        // base64 分支解析出空、落穿到明文分支时，它的 skipped/links
        // 先存这里，全零收尾时带上（旧全局字段时代靠 lastSkipped
        // 残留实现，审核 #22 改本地后显式保存）。
        var stashSkipped: List<String> = emptyList()
        var stashLinks: List<FrontLink> = emptyList()
        // ShadowTLS Tier 2：本批解析记下的前置链接（dialer-proxy /
        // detour / shadow-tls 插件拆分），入库后由 doUpdate 按名解析。
        val frontLinks = mutableListOf<FrontLink>()

        if (looksLikeClashYaml(text)) {

            // clash & meta

            try {

                val yaml = Yaml(ClashSafeConstructor()).loadAs(text, Map::class.java)

                // 235：proxy-providers 型明说不支持（failureHint 随
                // 全零报错带出），不落穿明文扫描捡 provider url。
                if (ClashYamlSections.isProvidersOnly(yaml)) {
                    Logs.w("subparse branch=clash providers-only, unsupported")
                    return RawParseResult(
                        emptyList(), skipped.take(20), frontLinks,
                        app.getString(R.string.clash_yaml_providers_unsupported)
                    )
                }
                val ignoredSections = ClashYamlSections.ignoredSections(yaml)

                val globalClientFingerprint = yaml["global-client-fingerprint"]?.toString() ?: ""

                for (proxy in (yaml["proxies"] as? (List<Map<String, Any?>>) ?: error(
                    app.getString(R.string.no_proxies_found_in_file)
                ))) {
                    // Note: YAML numbers parsed as "Long"

                    // S-B4: one bad node must not kill the whole
                    // subscription — a per-node failure is recorded
                    // in the skipped list and parsing continues.
                    try {
                    // dialer-proxy 记账用：when 每分支只加一个 bean，记下
                    // 加之前的长度，事后就知道本次加的是哪一个。
                    val sizeBefore = proxies.size
                    val skippedBefore = skipped.size
                    when (proxy["type"] as String) {
                        "socks5" -> {
                            proxies.add(SOCKSBean().apply {
                                serverAddress = proxy["server"] as String
                                serverPort = proxy["port"].toString().toInt()
                                username = proxy["username"]?.toString() ?: ""
                                password = proxy["password"]?.toString() ?: ""
                                name = proxy["name"]?.toString() ?: ""
                            })
                        }

                        "http" -> {
                            proxies.add(HttpBean().apply {
                                serverAddress = proxy["server"] as String
                                serverPort = proxy["port"].toString().toInt()
                                username = proxy["username"]?.toString() ?: ""
                                password = proxy["password"]?.toString() ?: ""
                                setTLS(proxy["tls"]?.toString() == "true")
                                sni = proxy["sni"]?.toString() ?: ""
                                name = proxy["name"]?.toString() ?: ""
                                allowInsecure = proxy["skip-cert-verify"]?.toString() == "true"
                                pinnedCertSha256 = light.rift.fmt.hysteria
                                    .certificateSha256FromClashFingerprint(
                                        proxy["fingerprint"]?.toString()
                                    )
                            })
                        }

                        "ss" -> {
                            val ssPlugin = mutableListOf<String>()
                            var ssSkipReason: String? = null
                            if (proxy.contains("plugin")) {
                                val opts = proxy["plugin-opts"]
                                    as? Map<String, Any?>
                                when (proxy["plugin"]) {
                                    "obfs" -> {
                                        val o = opts
                                            ?: error("plugin-opts missing")
                                        ssPlugin.apply {
                                            add("obfs-local")
                                            add("obfs=" + (o["mode"]?.toString() ?: ""))
                                            add("obfs-host=" + (o["host"]?.toString() ?: ""))
                                        }
                                    }

                                    "v2ray-plugin" -> {
                                        val o = opts
                                            ?: error("plugin-opts missing")
                                        ssPlugin.apply {
                                            add("v2ray-plugin")
                                            add("mode=" + (o["mode"]?.toString() ?: ""))
                                            if (o["mode"]?.toString() == "true") add("tls")
                                            add("host=" + (o["host"]?.toString() ?: ""))
                                            add("path=" + (o["path"]?.toString() ?: ""))
                                            if (o["mux"]?.toString() == "true") add("mux=8")
                                        }
                                    }

                                    "shadow-tls" -> {
                                        // ShadowTLS Tier 2：不直通 plugin（Android 上没有
                                        // shadow-tls 二进制，SIP003 直通连不上）。记成
                                        // plugin 串，尾部统一合成单节点（327）。
                                        // 无条件写 shadow-tls 标记（含缺/空
                                        // host、缺 plugin-opts）：旧写法
                                        // host 空就不写标记，节点静默成
                                        // 普通 SS 导入；现尾部 merge 按
                                        // 缺 host 跳过整节点并记账。
                                        val o = opts ?: emptyMap()
                                        val host = o["host"]?.toString() ?: ""
                                        val stPassword =
                                            o["password"]?.toString() ?: ""
                                        val stVersion =
                                            o["version"]?.toString() ?: ""
                                        val stFingerprint =
                                            o["fingerprint"]?.toString() ?: ""
                                        // 拼接成 plugin 串前查截断形：
                                        // 任一字段含 ';' 会在解析时被
                                        // 当分隔符截断，密码首尾空格
                                        // 会被解析 trim 掉——结构化
                                        // 字段在此点名跳过，不拼坏串
                                        // 进去静默改凭据。保存期不拦
                                        // 这类密码（合法凭据、核心能
                                        // 连），只有拼接路与导出路
                                        // 拒绝（validateBean 只拦
                                        // host 含 ';'）。
                                        ssSkipReason = when {
                                            listOf(
                                                host, stPassword,
                                                stVersion, stFingerprint,
                                            ).any { ';' in it } ->
                                                "shadow-tls field must " +
                                                    "not contain ';'"
                                            stPassword.isNotEmpty() &&
                                                stPassword !=
                                                stPassword.trim() ->
                                                "shadow-tls password " +
                                                    "must not have " +
                                                    "leading/trailing spaces"
                                            else -> null
                                        }
                                        ssPlugin.add("shadow-tls")
                                        ssPlugin.add("host=$host")
                                        if (stPassword.isNotBlank()) {
                                            ssPlugin.add(
                                                "password=$stPassword"
                                            )
                                        }
                                        if (stVersion.isNotBlank()) {
                                            ssPlugin.add(
                                                "version=$stVersion"
                                            )
                                        }
                                        if (stFingerprint.isNotBlank()) {
                                            ssPlugin.add(
                                                "fingerprint=$stFingerprint"
                                            )
                                        }
                                    }

                                    else -> {
                                        // 未知 plugin 名：旧写法
                                        // 无 else 分支，节点静默
                                        // 成普通 SS 导入（少了
                                        // plugin 层多半连不上还
                                        // 不自知）。点名跳过记
                                        // skipped；plugin 写空
                                        // 视同没写，照常导入。
                                        val pluginName =
                                            proxy["plugin"]?.toString()
                                                ?.trim().orEmpty()
                                        if (pluginName.isNotEmpty()) {
                                            ssSkipReason =
                                                "unsupported ss plugin: " +
                                                    pluginName.take(32)
                                        }
                                    }
                                }
                            }
                            if (ssSkipReason != null) {
                                skipped.add(
                                    "${proxy["name"]?.toString() ?: "?"} " +
                                        "(invalid: $ssSkipReason)"
                                )
                            } else {
                                proxies.add(ShadowsocksBean().apply {
                                    serverAddress = proxy["server"] as String
                                    serverPort = proxy["port"].toString().toInt()
                                    password = proxy["password"]?.toString() ?: ""
                                    method = clashCipher(proxy["cipher"] as String)
                                    plugin = ssPlugin.joinToString(";")
                                    name = proxy["name"]?.toString() ?: ""
                                })
                            }
                        }

                        "vmess", "vless", "trojan" -> {
                            val bean = when (proxy["type"] as String) {
                                "vmess" -> VMessBean()
                                "vless" -> VMessBean().apply {
                                    alterId = -1 // make it VLESS
                                    packetEncoding = 2 // clash meta default XUDP
                                }

                                "trojan" -> TrojanBean().apply {
                                    security = "tls"
                                }

                                else -> error("impossible")
                            }

                            bean.serverAddress = proxy["server"]?.toString() ?: continue
                            bean.serverPort = proxy["port"]?.toString()?.toIntOrNull() ?: continue

                            // Batch 2 item 6: a transport this codebase
                            // cannot build (e.g. kcp, quic, trojan-xhttp)
                            // makes the whole entry skipped, never a
                            // silently broken node.
                            var unsupportedNetwork: String? = null
                            for (opt in proxy) {
                                when (opt.key) {
                                    "name" -> bean.name = opt.value?.toString() ?: ""
                                    "password" -> if (bean is TrojanBean) bean.password =
                                        opt.value?.toString() ?: ""

                                    "uuid" -> if (bean is VMessBean) bean.uuid =
                                        opt.value?.toString() ?: ""

                                    "alterId" -> if (bean is VMessBean && !bean.isVLESS) bean.alterId =
                                        opt.value?.toString()?.toIntOrNull() ?: 0

                                    "cipher" -> if (bean is VMessBean && !bean.isVLESS) bean.encryption =
                                        (opt.value as? String) ?: ""

                                    "flow" -> if (bean is VMessBean && bean.isVLESS) {
                                        (opt.value as? String)?.let {
                                            if (it.contains("xtls-rprx-vision")) {
                                                bean.encryption = "xtls-rprx-vision"
                                            }
                                        }
                                    }

                                    "packet-encoding" -> if (bean is VMessBean) {
                                        bean.packetEncoding = when ((opt.value as? String)) {
                                            "packetaddr" -> 1
                                            "xudp" -> 2
                                            else -> 0
                                        }
                                    }

                                    "tls" -> if (bean is VMessBean) {
                                        bean.security =
                                            if (opt.value as? Boolean == true) "tls" else ""
                                    }

                                    "servername", "sni" -> bean.sni = opt.value?.toString() ?: ""

                                    "alpn" -> bean.alpn =
                                        (opt.value as? List<Any>)?.joinToString("\n") ?: ""

                                    "skip-cert-verify" -> bean.allowInsecure =
                                        opt.value as? Boolean == true

                                    "client-fingerprint" -> bean.utlsFingerprint =
                                        opt.value as String

                                    // 377：mihomo fingerprint 是整证书
                                    // SHA-256 pin（同 hy2 口径）。
                                    "fingerprint" -> bean.pinnedCertSha256 =
                                        light.rift.fmt.hysteria
                                            .certificateSha256FromClashFingerprint(
                                                opt.value?.toString()
                                            )

                                    "reality-opts" -> (opt.value as? Map<String, Any?>)?.also {
                                        for (realityOpt in it) {
                                            bean.security = "tls"

                                            when (realityOpt.key) {
                                                "public-key" -> bean.realityPubKey =
                                                    realityOpt.value?.toString() ?: ""

                                                "short-id" -> bean.realityShortId =
                                                    realityOpt.value?.toString() ?: ""
                                            }
                                        }
                                    }

                                    "network" -> {
                                        when (opt.value) {
                                            "h2", "http" -> bean.type = "http"
                                            "ws", "grpc" -> bean.type = opt.value as String
                                            "tcp", null -> {
                                                // Plain TCP: bean.type stays default.
                                            }

                                            // Batch 2 item 6: Clash XHTTP.
                                            // Previously unmapped, so an
                                            // XHTTP node imported as plain
                                            // TCP and failed at connect
                                            // time. Now mapped to the
                                            // bean fields that
                                            // buildSingBoxOutbound turns
                                            // into a sing-box xhttp
                                            // transport (graft core).
                                            "xhttp", "splithttp" -> {
                                                // H1: xhttp is only
                                                // wired for VLESS
                                                // outbounds — a
                                                // VMess/Trojan node
                                                // mapped to xhttp
                                                // breaks the whole
                                                // config at parse
                                                // time. Only VLESS
                                                // maps; anything else
                                                // is skipped visibly.
                                                if (bean.isVLESS) {
                                                    bean.type = "xhttp"
                                                } else {
                                                    unsupportedNetwork = "xhttp"
                                                }
                                            }

                                            else -> unsupportedNetwork =
                                                opt.value?.toString() ?: "?"
                                        }
                                    }

                                    // Batch 2 item 6: Clash xhttp-opts.
                                    // path/host/mode go to the bean
                                    // fields; the rest (xmux, download
                                    // settings, padding) goes through
                                    // the existing clashToSingBox
                                    // converter into xhttpExtra JSON.
                                    "xhttp-opts" -> (opt.value as? Map<String, Any?>)?.also { xhttpOpts ->
                                        // H1: same VLESS-only rule as
                                        // "network" above.
                                        if (bean.isVLESS) {
                                            for (xhttpOpt in xhttpOpts) {
                                                when (xhttpOpt.key) {
                                                    "path" -> bean.path =
                                                        xhttpOpt.value?.toString() ?: ""

                                                    "host" -> bean.host =
                                                        when (val h = xhttpOpt.value) {
                                                            is List<*> -> h.joinToString("\n")
                                                            else -> h?.toString() ?: ""
                                                        }

                                                    "mode" -> bean.xhttpMode =
                                                        xhttpOpt.value?.toString() ?: ""
                                                }
                                            }
                                            bean.xhttpExtra = runCatching {
                                                XhttpExtraConverter.clashToSingBox(xhttpOpts)
                                            }.getOrDefault("")
                                        } else {
                                            unsupportedNetwork = "xhttp"
                                        }
                                    }

                                    "ws-opts" -> (opt.value as? Map<String, Any?>)?.also {
                                        for (wsOpt in it) {
                                            when (wsOpt.key) {
                                                "headers" -> (wsOpt.value as? Map<Any, Any?>)?.forEach { (key, value) ->
                                                    when (key.toString().lowercase()) {
                                                        "host" -> {
                                                            bean.host = value?.toString() ?: ""
                                                        }
                                                    }
                                                }

                                                "path" -> {
                                                    bean.path = wsOpt.value?.toString() ?: ""
                                                }

                                                "max-early-data" -> {
                                                    bean.wsMaxEarlyData =
                                                        wsOpt.value?.toString()?.toIntOrNull() ?: 0
                                                }

                                                "early-data-header-name" -> {
                                                    bean.earlyDataHeaderName =
                                                        wsOpt.value?.toString() ?: ""
                                                }

                                                "v2ray-http-upgrade" -> {
                                                    if (wsOpt.value as? Boolean == true) {
                                                        bean.type = "httpupgrade"
                                                    }
                                                }
                                            }
                                        }
                                    }

                                    "h2-opts" -> (opt.value as? Map<String, Any?>)?.also {
                                        for (h2Opt in it) {
                                            when (h2Opt.key) {
                                                "host" -> bean.host =
                                                    (h2Opt.value as? List<Any>)?.joinToString("\n") ?: ""

                                                "path" -> bean.path = h2Opt.value?.toString() ?: ""
                                            }
                                        }
                                    }

                                    "http-opts" -> (opt.value as? Map<String, Any?>)?.also {
                                        for (httpOpt in it) {
                                            when (httpOpt.key) {
                                                "path" -> bean.path =
                                                    (httpOpt.value as? List<Any>)?.joinToString("\n") ?: ""

                                                "headers" -> {
                                                    (httpOpt.value as? Map<Any, List<Any>>)?.forEach { (key, value) ->
                                                        when (key.toString().lowercase()) {
                                                            "host" -> {
                                                                bean.host = value.joinToString("\n")
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }

                                    "grpc-opts" -> (opt.value as? Map<String, Any?>)?.also {
                                        for (grpcOpt in it) {
                                            when (grpcOpt.key) {
                                                "grpc-service-name" -> bean.path =
                                                    grpcOpt.value?.toString() ?: ""
                                            }
                                        }
                                    }

                                    "smux" -> (opt.value as? Map<String, Any?>)?.also {
                                        for (smuxOpt in it) {
                                            when (smuxOpt.key) {
                                                "enabled" -> bean.enableMux =
                                                    smuxOpt.value.toString() == "true"

                                                "max-streams" -> bean.muxConcurrency =
                                                    smuxOpt.value.toString().toInt()

                                                "padding" -> bean.muxPadding =
                                                    smuxOpt.value.toString() == "true"
                                            }
                                        }
                                    }

                                    "ech-opts" -> (opt.value as? Map<String, Any?>)?.also {
                                        var explicitEnable: Boolean? = null
                                        for (echOpt in it) {
                                            when (echOpt.key) {
                                                "enable" -> explicitEnable =
                                                    echOpt.value.toString() == "true"

                                                "config" -> {
                                                    val raw = echOpt.value
                                                        ?.toString()?.trim()
                                                        .orEmpty()
                                                    if (raw.isNotEmpty()) {
                                                        bean.echConfig =
                                                            light.rift.fmt.v2ray
                                                                .normalizeEchConfig(raw)
                                                                ?: raw
                                                    }
                                                }
                                            }
                                        }
                                        // 显式 enable 定案，不被键序覆盖；
                                        // 没写 enable 时有 config 即开。
                                        bean.enableECH = explicitEnable
                                            ?: bean.echConfig.isNotBlank()
                                    }
                                }
                            }
                            if (unsupportedNetwork != null) {
                                skipped.add(
                                    "${bean.name ?: proxy["name"]?.toString() ?: "?"} " +
                                        "(network: $unsupportedNetwork)"
                                )
                            } else {
                                proxies.add(bean)
                            }
                        }

                        "anytls" -> {
                            val bean = AnyTLSBean()
                            for (opt in proxy) {
                                if (opt.value == null) continue
                                when (opt.key.replace("_", "-")) {
                                    "name" -> bean.name = opt.value.toString()
                                    "server" -> bean.serverAddress = opt.value as String
                                    "port" -> bean.serverPort = opt.value.toString().toInt()
                                    "password" -> bean.password = opt.value.toString()
                                    "client-fingerprint" -> bean.utlsFingerprint =
                                        opt.value as String

                                    "sni" -> bean.sni = opt.value.toString()
                                    "skip-cert-verify" -> bean.allowInsecure =
                                        opt.value.toString() == "true"

                                    "alpn" -> {
                                        val alpn = (opt.value as? (List<String>))
                                        bean.alpn = alpn?.joinToString("\n") ?: ""
                                    }

                                    "fingerprint" -> bean.pinnedCertSha256 =
                                        light.rift.fmt.hysteria
                                            .certificateSha256FromClashFingerprint(
                                                opt.value?.toString()
                                            )
                                }
                            }
                            proxies.add(bean)
                        }

                        "hysteria2" -> {
                            val bean = HysteriaBean()
                            bean.protocolVersion = 2
                            var hopPorts = ""
                            for (opt in proxy) {
                                if (opt.value == null) continue
                                when (opt.key.replace("_", "-")) {
                                    "name" -> bean.name = opt.value.toString()
                                    "server" -> bean.serverAddress = opt.value as String
                                    "port" -> bean.serverPorts = opt.value.toString()
                                    "ports" -> hopPorts = opt.value.toString()

                                    "obfs-password" -> bean.obfuscation = opt.value.toString()

                                    "password" -> bean.authPayload = opt.value.toString()

                                    "sni" -> bean.sni = opt.value.toString()

                                    "skip-cert-verify" -> bean.allowInsecure =
                                        opt.value.toString() == "true"

                                    // 236：mihomo 的 fingerprint 是整证书
                                    // SHA-256（hex，可带冒号），对应 hy2 的
                                    // pinSHA256。以前不读，带指纹的节点导入后
                                    // 静默变成不校验证书。非法值原样存，
                                    // validateBean 跳过并明示（同 pinSHA256）。
                                    "fingerprint" -> bean.certificateSha256 =
                                        light.rift.fmt.hysteria
                                            .certificateSha256FromClashFingerprint(
                                                opt.value?.toString()
                                            )

                                    "up" -> bean.uploadMbps =
                                        opt.value.toString().substringBefore(" ").toIntOrNull() ?: 0

                                    "down" -> bean.downloadMbps =
                                        opt.value.toString().substringBefore(" ").toIntOrNull() ?: 0
                                }
                            }
                            if (hopPorts.isNotBlank()) {
                                // 2026-11-23 -67：订阅里的 ports 是跳跃范围，
                                // 存 hopPorts，不再覆盖 serverPorts（真端口）。
                                bean.hopPorts = hopPorts
                            }
                            proxies.add(bean)
                        }

                        "tuic" -> {
                            val bean = TuicBean()
                            var ip = ""
                            for (opt in proxy) {
                                if (opt.value == null) continue
                                when (opt.key.replace("_", "-")) {
                                    "name" -> bean.name = opt.value.toString()
                                    "server" -> bean.serverAddress = opt.value.toString()
                                    "ip" -> ip = opt.value.toString()
                                    "port" -> bean.serverPort = opt.value.toString().toInt()

                                    "token" -> {
                                        bean.protocolVersion = 4
                                        bean.token = opt.value.toString()
                                    }

                                    "uuid" -> bean.uuid = opt.value.toString()

                                    "password" -> bean.token = opt.value.toString()

                                    "skip-cert-verify" -> bean.allowInsecure =
                                        opt.value.toString() == "true"

                                    "disable-sni" -> bean.disableSNI =
                                        opt.value.toString() == "true"

                                    "reduce-rtt" -> bean.reduceRTT =
                                        opt.value.toString() == "true"

                                    "sni" -> bean.sni = opt.value.toString()

                                    "alpn" -> {
                                        val alpn = (opt.value as? (List<String>))
                                        bean.alpn = alpn?.joinToString("\n") ?: ""
                                    }

                                    "congestion-controller" -> bean.congestionController =
                                        opt.value.toString()

                                    "udp-relay-mode" -> bean.udpRelayMode = opt.value.toString()

                                }
                            }
                            if (ip.isNotBlank()) {
                                bean.serverAddress = ip
                                if (bean.sni.isNullOrBlank() && !bean.serverAddress.isNullOrBlank() && !bean.serverAddress.isIpAddress()) {
                                    bean.sni = bean.serverAddress
                                }
                            }
                            proxies.add(bean)
                        }

                        "snell" -> {
                            proxies.add(parseClashSnell(proxy))
                        }

                        "naive" -> {
                            // ech-opts/idle-timeout/tunnel-timeout
                            // 存不下，非空记 skipped 明示丢弃。
                            proxies.add(parseClashNaive(proxy, skipped))
                        }

                        "sudoku" -> {
                            // v1+v2（337/339）：server-key 在场
                            // 即 v2，真解析成 SudokuBean；非法
                            // 值/跨版本字段由 parseClashSudoku
                            // 记 importError，尾部 validateBean
                            // 点名跳过，不静默降级；未知/拨号
                            // 字段记 skipped 明示丢弃。
                            proxies.add(parseClashSudoku(proxy, skipped))
                        }

                        "shadowtls" -> {
                            // ShadowTLS Tier 2：面板以 Clash YAML 下发 ShadowTLS
                            // 节点（生态没有 shadowtls:// 分享链接）。version 缺省
                            // 才默认 3；写了非法值记 skipped 跳过该节点，不静默
                            // 改写成 3（否则 validateBean 永远拦不到改写后的值）。
                            val versionRaw = proxy["version"]?.toString()?.takeIf { it.isNotBlank() }
                            val version = versionRaw?.toIntOrNull()?.takeIf { it in 1..3 }
                            if (versionRaw != null && version == null) {
                                skipped.add(
                                    "${proxy["name"]?.toString() ?: "?"} " +
                                        "(shadowtls version invalid: $versionRaw)"
                                )
                                continue
                            }
                            val bean = ShadowTLSBean()
                            bean.serverAddress = proxy["server"]?.toString() ?: continue
                            bean.serverPort = proxy["port"]?.toString()?.toIntOrNull() ?: continue
                            bean.password = proxy["password"]?.toString() ?: ""
                            bean.version = version ?: 3
                            bean.sni = proxy["sni"]?.toString() ?: proxy["servername"]?.toString() ?: ""
                            bean.alpn = (proxy["alpn"] as? List<Any>)?.joinToString("\n") ?: ""
                            bean.allowInsecure = proxy["skip-cert-verify"] as? Boolean == true
                            bean.utlsFingerprint = proxy["client-fingerprint"]?.toString() ?: ""
                            bean.name = proxy["name"]?.toString() ?: ""
                            proxies.add(bean)
                        }

                        "wireguard" -> {
                            // 263 审核：Clash/mihomo wireguard 此前落
                            // else 被记 skipped 整节点丢弃。平铺字段
                            // （server/port/ip/ipv6/private-key/
                            // public-key/pre-shared-key/reserved/mtu）
                            // 与 peers 列表两种形态都读；坏值由尾部
                            // validateBean 点名进 skipped。AmneziaWG
                            // 参数改握手、Rift 不支持，整节点跳过明示，
                            // 不导一个连不上的半成品。
                            val wgName = proxy["name"]?.toString() ?: ""
                            // 263 复核 M5：allowed-ips 非全路由、dns
                            // 字段 Rift 存不下，明示丢弃不静默按全
                            // 隧道导入（同 .conf 口径）。
                            fun allowedIpsText(raw: Any?): List<String> =
                                when (raw) {
                                    is List<*> -> raw.map { it.toString().trim() }
                                    null -> emptyList()
                                    else -> raw.toString().split(",")
                                        .map { it.trim() }
                                }.filter { it.isNotEmpty() }
                            // allowed-ips 顶层与 peers 两处都可写，
                            // 有效值取 peer 自己的、没有再退顶层；
                            // 只按有效值记账，避免一处写了双栈全
                            // 路由、另一处没写时误报 missing。
                            val topAllowedIps =
                                allowedIpsText(proxy["allowed-ips"])
                            val peerMaps = (proxy["peers"] as? List<*>)
                                ?.filterIsInstance<Map<String, Any?>>()
                            if (peerMaps.isNullOrEmpty()) {
                                noteNonFullAllowedIps(
                                    wgName, "allowed-ips",
                                    topAllowedIps, skipped,
                                )
                            } else {
                                peerMaps.forEach { peer ->
                                    val peerAllowedIps =
                                        allowedIpsText(peer["allowed-ips"])
                                    noteNonFullAllowedIps(
                                        wgName, "allowed-ips",
                                        peerAllowedIps.ifEmpty {
                                            topAllowedIps
                                        },
                                        skipped,
                                    )
                                }
                            }
                            val dnsField = proxy["dns"]
                            if ((dnsField as? List<*>)?.isNotEmpty() == true ||
                                (dnsField !is List<*> &&
                                    dnsField?.toString()?.isNotBlank() == true)
                            ) {
                                skipped.add("$wgName dns (not imported)")
                            }
                            if (proxy.containsKey("amnezia-wg-option")) {
                                skipped.add(
                                    "$wgName (wireguard amnezia-wg-option unsupported)"
                                )
                            } else {
                                val localAddresses = listOfNotNull(
                                    proxy["ip"]?.toString()?.takeIf { it.isNotBlank() },
                                    proxy["ipv6"]?.toString()?.takeIf { it.isNotBlank() },
                                )
                                fun reservedText(raw: Any?): String = when (raw) {
                                    is List<*> -> raw.joinToString(",") { it.toString() }
                                    null -> ""
                                    else -> raw.toString()
                                }
                                val peers = (proxy["peers"] as? List<*>)
                                    ?.filterIsInstance<Map<String, Any?>>()
                                if (peers.isNullOrEmpty()) {
                                    proxies.add(WireGuardBean().apply {
                                        serverAddress = proxy["server"]?.toString() ?: ""
                                        serverPort = proxy["port"]?.toString()
                                            ?.toIntOrNull() ?: 0
                                        localAddress = localAddresses.joinToString("\n")
                                        privateKey = proxy["private-key"]?.toString() ?: ""
                                        peerPublicKey = proxy["public-key"]?.toString() ?: ""
                                        peerPreSharedKey =
                                            proxy["pre-shared-key"]?.toString() ?: ""
                                        reserved = reservedText(proxy["reserved"])
                                        mtu = proxy["mtu"]?.toString()?.toIntOrNull() ?: 1420
                                        name = wgName
                                    })
                                } else {
                                    peers.forEachIndexed { index, peer ->
                                        proxies.add(WireGuardBean().apply {
                                            serverAddress = peer["server"]?.toString()
                                                ?: proxy["server"]?.toString() ?: ""
                                            serverPort = peer["port"]?.toString()
                                                ?.toIntOrNull()
                                                ?: proxy["port"]?.toString()
                                                    ?.toIntOrNull() ?: 0
                                            localAddress =
                                                localAddresses.joinToString("\n")
                                            privateKey =
                                                proxy["private-key"]?.toString() ?: ""
                                            peerPublicKey = peer["public-key"]
                                                ?.toString()
                                                ?: proxy["public-key"]?.toString() ?: ""
                                            peerPreSharedKey = peer["pre-shared-key"]
                                                ?.toString()
                                                ?: proxy["pre-shared-key"]?.toString()
                                                ?: ""
                                            reserved = reservedText(
                                                peer["reserved"] ?: proxy["reserved"]
                                            )
                                            mtu = proxy["mtu"]?.toString()
                                                ?.toIntOrNull() ?: 1420
                                            name = if (peers.size > 1) {
                                                "$wgName-${index + 1}"
                                            } else {
                                                wgName
                                            }
                                        })
                                    }
                                }
                            }
                        }

                        // Batch 2 item 6: an unknown Clash proxy
                        // type used to fall through silently and
                        // vanish. Record it so the update dialog
                        // can say it was not imported, and why.
                        else -> skipped.add(
                            "${proxy["name"]?.toString() ?: "?"} " +
                                "(type: ${proxy["type"]})"
                        )
                    }
                    // ShadowTLS Tier 2：Clash dialer-proxy——本节点之外前面
                    // 还要挂一跳。只记链接，入库后再按名解析成 id；解析不到
                    // 的进跳过，不静默丢。ss+shadow-tls 插件的情形下，尾部
                    // 合成单节点后链接留在 SS 节点上，dialer-proxy
                    // 是整节点的前置（327）。
                    proxy["dialer-proxy"]?.toString()
                        ?.takeIf { it.isNotBlank() }?.let { frontName ->
                            if (proxies.size > sizeBefore) {
                                // 多 Peer 的 wireguard 一次加多个
                                // bean：每个都挂前置，只挂第一个
                                // 其余的 dialer-proxy 就静默丢了。
                                for (i in sizeBefore until proxies.size) {
                                    frontLinks.add(
                                        FrontLink(
                                            proxies[i],
                                            FrontTarget.ByName(frontName),
                                        )
                                    )
                                }
                            } else if (skipped.size == skippedBefore) {
                                // 节点没导进来又没记账时，dialer-proxy
                                // 丢弃也要明示（已记账的跳过不重复报）。
                                skipped.add(
                                    "${proxy["name"]?.toString() ?: "?"} " +
                                        "dialer-proxy (not imported)"
                                )
                            }
                        }
                    } catch (e: Exception) {
                        Logs.w(e)
                        skipped.add(
                            "${proxy["name"]?.toString() ?: "?"} " +
                                "(parse failed: ${e.readableMessage})"
                        )
                    }
                }

                // Validate before initializeDefaultValues(): a blank
                // server or an out-of-range port must be skipped, not
                // silently defaulted (port 0 -> 1080, blank -> 127.0.0.1).
                val invalid = proxies.mapNotNull { bean ->
                    validateBean(bean)?.let { bean to it }
                }
                invalid.forEach { (bean, reason) ->
                    skipped.add("${bean.displayName()} (invalid: $reason)")
                }
                if (invalid.isNotEmpty()) {
                    proxies.removeAll(invalid.map { it.first }.toSet())
                }

                // Fix ent
                proxies.forEach {
                    it.initializeDefaultValues()
                    if (it is StandardV2RayBean) {
                        // 1. SNI
                        if (it.isTLS() && it.sni.isNullOrBlank() && !it.host.isNullOrBlank() && !it.host.isIpAddress()) {
                            it.sni = it.host
                        }
                        // 2. globalClientFingerprint
                        // 校验已在前面跑过，这里才填入全局指纹：只采纳白名单
                        // 内的值，非法值回落 chrome，不让非法指纹绕过校验入库。
                        if (!it.realityPubKey.isNullOrBlank() && it.utlsFingerprint.isNullOrBlank()) {
                            it.utlsFingerprint = globalClientFingerprint.takeIf { fp -> fp in VALID_UTLS_FINGERPRINTS } ?: "chrome"
                        }
                    }
                }
                // ShadowTLS 合成单节点（327）：ss:// shadow-tls
                // 插件并入 SS 节点附加字段（验证之后合并，合并
                // 失败的 SS 节点
                // 一并跳过并记账）。
                expandShadowTlsFronts(proxies, frontLinks, skipped)
                Logs.d("subparse branch=clash ok=${proxies.size} skipped=${skipped.size}")
                return RawParseResult(
                    proxies, skipped.take(20), frontLinks, failureHint, ignoredSections
                )
            } catch (e: YAMLException) {
                Logs.w("subparse branch=clash fail: ${yamlProblem(e)}")
                // 235：带 proxy-providers 标记的 YAML 解析失败也不
                // 落穿明文扫描——provider 的 url 会被捡成假节点。
                // 直接报不支持原因。
                if (text.contains("proxy-providers")) {
                    return RawParseResult(
                        emptyList(), skipped.take(20), frontLinks,
                        app.getString(R.string.clash_yaml_providers_unsupported)
                    )
                }
            }
        } else if (looksLikeWireGuardConf(text)) {
            // wireguard .conf（263 审核）：认准了就只走这条路，
            // 解析失败也直接返回记账结果，不落穿 JSON/base64/
            // 明文分支把 conf 里的地址捡成假节点。坏 Peer 与
            // 丢弃字段由 parseWireGuard 记 skipped，坏密钥/空
            // localAddress 由 validateBean 点名。
            try {
                val wgBeans = parseWireGuard(text, skipped).map {
                    if (fileName.isNotBlank()) it.name = fileName.removeSuffix(".conf")
                    it
                }
                proxies.addAll(wgBeans.validateAndInit(skipped))
            } catch (e: Exception) {
                Logs.w(e)
                skipped.add(
                    "WireGuard .conf (parse failed: ${e.readableMessage})"
                )
            }
            return RawParseResult(proxies, skipped.take(20), frontLinks, failureHint)
        }

        // 235：探针失败（YAML 损坏等）的 providers 型文本也不落穿
        // 明文扫描捡 provider url 成假节点，直接报不支持。
        if (text.contains("proxy-providers") && text.contains("url:")) {
            return RawParseResult(
                emptyList(), skipped.take(20), frontLinks,
                app.getString(R.string.clash_yaml_providers_unsupported)
            )
        }

        // JSON branch is already structural (JSONTokener + key checks
        // in parseJSON); invalid entries are validated out there.
        try {
            val json = JSONTokener(text).nextValue()
            val parsed = parseJSON(json, skipped, frontLinks)
            Logs.d("subparse branch=json ok=${parsed.size}")
            return RawParseResult(parsed, skipped.take(20), frontLinks, failureHint)
        } catch (e: Exception) {
            Logs.d("subparse branch=json fail: ${e.javaClass.simpleName}")
        }

        try {
            val result = parseProxies(text.decodeBase64UrlSafe(), inSubscription)
            stashLinks = result.links
            stashSkipped = (skipped + result.skipped).take(20)
            Logs.d("subparse branch=base64 ok=${result.profiles.size}")
            if (result.profiles.isNotEmpty()) {
                return RawParseResult(
                    result.profiles, stashSkipped, stashLinks, failureHint
                )
            }
            error("Not found")
        } catch (e: Exception) {
            Logs.w("subparse branch=base64 fail: ${e.javaClass.simpleName}: ${e.message?.take(120)}")
        }

        try {
            val result = parseProxies(text, inSubscription)
            stashLinks = result.links
            stashSkipped = (skipped + result.skipped).take(20)
            // 190 堵落穿伪造：正文是结构化文档（Clash YAML / HTML 页）
            // 却只从明文扫描捡到 http(s) 裸 URL 时，那是官网链接之类
            // 的假节点，宁可报解析失败也不入库。本次故障正是此形态。
            val structured = text.contains("proxies:") ||
                text.contains("proxy-providers") ||
                lowerHead.contains("<!doctype") || lowerHead.contains("<html")
            if (structured && text.length > 512 &&
                result.profiles.isNotEmpty() &&
                result.profiles.all { it is HttpBean }
            ) {
                Logs.w(
                    "subparse branch=plain rejected: structured document " +
                        "fell through to ${result.profiles.size} http token(s)"
                )
                return RawParseResult(
                    emptyList(), stashSkipped, stashLinks, failureHint
                )
            }
            Logs.d("subparse branch=plain ok=${result.profiles.size}")
            if (result.profiles.isNotEmpty()) {
                return RawParseResult(
                    result.profiles, stashSkipped, stashLinks, failureHint
                )
            }
            error("Not found")
        } catch (e: SubscriptionFoundException) {
            throw e
        } catch (e: Exception) {
            Logs.w("subparse branch=plain fail: ${e.javaClass.simpleName}")
        }

        Logs.w("subparse all branches failed len=${text.length}")
        return RawParseResult(
            emptyList(),
            stashSkipped.ifEmpty { skipped.take(20) },
            stashLinks.ifEmpty { frontLinks },
            failureHint
        )
    }

    fun clashCipher(cipher: String): String {
        return when (cipher) {
            "dummy" -> "none"
            else -> cipher
        }
    }

    /**
     * sing-box JSON 字符串列表字段的两种写法：数组形
     * （["a","b"]）与单字符串形（"a" 或逗号分隔 "a, b"，
     * 手写/其它工具导出常见）。只认数组时单字符串的
     * address 会整段丢、节点因空地址被拒，allowed_ips
     * 字符串形则查不到、非全路由不报。
     */
    private fun JSONObject.stringListField(name: String): List<String> {
        optJSONArray(name)?.let { arr ->
            return (0 until arr.length())
                .map { arr.optString(it).trim() }
                .filter { it.isNotEmpty() }
        }
        return getStr(name)?.split(',')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            .orEmpty()
    }

    /**
     * reserved 两种写法：整数数组 [1,2,3] 与字符串形
     * （"1,2,3" 或 base64 三字节——Go []byte 的 JSON 形、
     * WARP client_id 即此形）。字符串原样交 bean，
     * parseWireGuardReserved 两种都认、validateBean 把关。
     */
    private fun JSONObject.wireGuardReservedField(): String {
        optJSONArray("reserved")?.let { arr ->
            return (0 until arr.length())
                .joinToString(",") { arr.optInt(it).toString() }
        }
        return getStr("reserved")?.trim()
            ?.removeSurrounding("[", "]")?.trim() ?: ""
    }

    /**
     * allowed-ips 非全路由明示（263 复核 M5）：Rift 的 WG 固定
     * 双栈全隧道（0.0.0.0/0 + ::/0），原配置只走部分网段时
     * 导入后行为不同，必须记 skipped 说清。只有原样双栈全
     * 路由不报；空（原配置不走/没写）与仅 v4（v6 原本不进
     * 隧道）以前静默变双栈，一并明示。相同记账去重（Clash
     * 顶层/peers 两处同名时会重复）。
     */
    private fun noteNonFullAllowedIps(
        label: String,
        field: String,
        allowed: List<String>,
        skipped: MutableList<String>,
    ) {
        val set = allowed.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        if (set == setOf("0.0.0.0/0", "::/0")) return
        val note = when {
            set.isEmpty() ->
                "$label $field missing (imported as full tunnel)"
            set == setOf("0.0.0.0/0") ->
                "$label $field IPv4-only " +
                    "(imported as dual-stack full tunnel)"
            else -> "$label $field (imported as full tunnel)"
        }
        if (note !in skipped) skipped.add(note)
    }

    /**
     * WireGuard .conf 解析（263 审核）：坏 Peer 逐个记 [skipped]
     * 点名原因，不再静默 continue；Rift 存不下的字段（Interface
     * DNS/Table/PreUp 等脚本、ListenPort、Peer AllowedIPs 非全
     * 路由、PersistentKeepalive 非 25）明示丢弃，不假装完整导入。
     * 一个可用 Peer 都没有时抛错，调用方记账后直接返回，不落穿
     * JSON/base64/明文分支捡假节点。
     */
    fun parseWireGuard(
        conf: String,
        skipped: MutableList<String> = mutableListOf(),
    ): List<WireGuardBean> {
        // ini4j 默认多段关闭：多个 [Peer] 会合并成一段互相覆盖
        // （后段 Endpoint 盖前段、PublicKey 串段），必须开
        // multiSection 再 load，getAll("Peer") 才逐段返回。
        val ini = Ini().apply {
            config.isMultiSection = true
            load(StringReader(conf))
        }
        // 段名/键名大小写不敏感：[interface]/privatekey 这类
        // 小写 conf 此前整段认不出或字段全空。Section 是
        // Profile 的嵌套接口，Kotlin 里 Ini.Section 解析不到，
        // 必须写 Profile.Section。
        fun sections(name: String): List<Profile.Section> =
            ini.keys.filter { it.equals(name, ignoreCase = true) }
                .flatMap { ini.getAll(it).orEmpty() }
        fun values(section: Profile.Section, key: String): List<String> =
            section.keys.filter { it.equals(key, ignoreCase = true) }
                .flatMap { section.getAll(it).orEmpty() }
        fun value(section: Profile.Section, key: String): String? =
            values(section, key).firstOrNull()
        val iface = sections("Interface").firstOrNull()
            ?: error("Missing 'Interface' selection")
        val bean = WireGuardBean().applyDefaultValues()
        val localAddresses = values(iface, "Address")
        if (localAddresses.isEmpty()) error("Empty address in 'Interface' selection")
        bean.localAddress = localAddresses.flatMap { it.split(",") }
            .map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n")
        bean.privateKey = value(iface, "PrivateKey")?.trim() ?: ""
        val mtuRaw = value(iface, "MTU")?.trim()
        bean.mtu = mtuRaw?.toIntOrNull() ?: 1420
        if (!mtuRaw.isNullOrBlank() && mtuRaw.toIntOrNull() == null) {
            // MTU 写了非数字不静默回落 1420，明示丢弃。
            skipped.add(
                "WireGuard .conf Interface MTU=$mtuRaw " +
                    "(invalid, using 1420)"
            )
        }
        // Interface 丢弃字段明示（大小写不敏感比对 ini 键）。
        val droppedIface = listOf(
            "DNS", "Table", "ListenPort", "FwMark", "SaveConfig",
            "PreUp", "PostUp", "PreDown", "PostDown",
        ).filter { field ->
            iface.keys.any { it.equals(field, ignoreCase = true) }
        }
        if (droppedIface.isNotEmpty()) {
            skipped.add(
                "WireGuard .conf Interface ${droppedIface.joinToString("/")} " +
                    "(not imported)"
            )
        }
        val peers = sections("Peer")
        if (peers.isEmpty()) error("Missing 'Peer' selections")
        val beans = mutableListOf<WireGuardBean>()
        peers.forEachIndexed { index, peer ->
            val label = "WireGuard .conf Peer ${index + 1}"
            val endpoint = value(peer, "Endpoint")?.trim()
            if (endpoint.isNullOrBlank() || !endpoint.contains(":")) {
                skipped.add("$label (missing/invalid Endpoint)")
                return@forEachIndexed
            }
            val port = endpoint.substringAfterLast(":").trim().toIntOrNull()
            if (port == null || port !in 1..65535) {
                skipped.add("$label (invalid Endpoint port)")
                return@forEachIndexed
            }
            val publicKey = value(peer, "PublicKey")?.trim()
            if (publicKey.isNullOrBlank()) {
                skipped.add("$label (missing PublicKey)")
                return@forEachIndexed
            }
            // Peer 丢弃字段明示：AllowedIPs 非全路由意味着原配置
            // 只走部分网段，Rift 按全隧道导入，行为不同必须说清；
            // PersistentKeepalive Rift 固定 25s，不同值不保留。
            noteNonFullAllowedIps(
                label, "AllowedIPs",
                value(peer, "AllowedIPs")?.split(",")
                    ?.map { it.trim() }?.filter { it.isNotEmpty() }
                    .orEmpty(),
                skipped,
            )
            val keepalive = value(peer, "PersistentKeepalive")?.trim()?.toIntOrNull()
            if (keepalive != null && keepalive != 25) {
                skipped.add(
                    "$label PersistentKeepalive=$keepalive (Rift uses 25)"
                )
            }
            val peerBean = bean.clone()
            // IPv6 endpoint 带 []，裸地址存（与 WARP 归一口径一致）。
            peerBean.serverAddress = endpoint.substringBeforeLast(":")
                .trim().removeSurrounding("[", "]")
            peerBean.serverPort = port
            peerBean.peerPublicKey = publicKey
            peerBean.peerPreSharedKey = value(peer, "PresharedKey")?.trim() ?: ""
            beans.add(peerBean.applyDefaultValues())
        }
        if (beans.isEmpty()) error("Empty available peer list")
        return beans
    }

    /**
     * Validate before defaults (see validateBean): invalid entries go to
     * [skipped] and never reach the library; the rest get their defaults.
     */
    private fun List<AbstractBean>.validateAndInit(skipped: MutableList<String>): List<AbstractBean> {
        val valid = ArrayList<AbstractBean>()
        for (bean in this) {
            val reason = validateBean(bean)
            if (reason == null) {
                bean.initializeDefaultValues()
                valid.add(bean)
                // on_demand=false 明示等 validate 通过后
                // 才写：没过的节点整条跳过，不留假明示。
                if (bean is MasqueBean &&
                    bean.onDemandImportNote.isNotEmpty()
                ) {
                    skipped.add(bean.onDemandImportNote)
                    bean.onDemandImportNote = ""
                }
            } else {
                skipped.add("${bean.displayName()} (invalid: $reason)")
            }
        }
        return valid
    }

    /**
     * sing-box MASQUE endpoint 条目 → MasqueBean（2026-12-25）：
     * 生成工具下发的是整份配置（log/dns/inbounds/endpoints/
     * outbounds/route），节点在 endpoints 的 masque-client 里，
     * 此前 endpoints 只认 wireguard，MASQUE 整节点被 skipped
     * 丢掉、导入不进来。version 缺省/0 = 核心默认 3，写了
     * 非法值记 skipped 跳过（同 shadowtls 口径，不静默改写）；
     * Bean 存不下的字段（tls 路径形 *_path、顶层未知键等）
     * 明示丢弃。detour 由调用方记 FrontLink。
     * 368 Issue #1：protocol/headers/address/mtu 与
     * tls.client_certificate/client_key/
     * certificate_public_key_sha256 正式解析落 Bean
     * （证书型节点必需，此前明示丢弃后节点连不上）；
     * Listable 字段字符串/字符串数组两种写法都认，
     * 类型错逐个点名跳过整条。369 第二轮补齐
     * http2_connect_mode/disable_version_fallback/
     * disable_capsule_context_id 与 tls.engine/alpn
     * （H2 节点靠 plain 模式，此前丢弃后连不上）。
     * 已知字段类型错误（password 写数字、tls.insecure 写
     * 字符串、tls 非对象、server_port 浮点等）逐个查类型，
     * 错则整条 skipped 跳过——旧写法 getStr/optBoolean/
     * getIntNya 静默丢弃或截断，节点带着错凭据/错端口
     * 导入还查不出原因。
     */
    private fun parseMasqueEntry(
        entry: JSONObject,
        skipped: MutableList<String>,
    ): MasqueBean? {
        val tag = entry.getStr("tag") ?: ""
        val label = tag.ifBlank { "masque-client" }
        fun invalidType(field: String): MasqueBean? {
            skipped.add("$label (masque $field invalid type)")
            return null
        }
        // 字符串字段：写了就须是字符串（null 视同没写）。
        for (field in listOf(
            "tag", "server", "username", "password", "path", "detour",
            "protocol", "http2_connect_mode",
        )) {
            val raw = entry.opt(field)
            if (raw != null && raw != JSONObject.NULL && raw !is String) {
                return invalidType(field)
            }
        }
        // 369：两个 disable 开关须布尔（同 tls.insecure 口径）。
        // 370：on_demand 同须布尔；值不落 Bean，生成配置
        // 恒发 true（等隧道就绪，见 MasqueFmt），导入写
        // false 也按 true 跑，行为不同记一条 skipped 明示
        // （同 tls.enabled=false 口径，见下方）。
        for (field in listOf(
            "disable_version_fallback",
            "disable_capsule_context_id",
            "on_demand",
        )) {
            val raw = entry.opt(field)
            if (raw != null && raw != JSONObject.NULL &&
                raw !is Boolean
            ) {
                return invalidType(field)
            }
        }
        // server_port 须整数：浮点不截断、字符串不强转；
        // 超 Int 区间先拦——Long 直接 toInt 会截断回绕
        // 成另一个合法端口静默导入。
        val portRaw = entry.opt("server_port")
        if (portRaw != null && portRaw != JSONObject.NULL &&
            (portRaw !is Number || portRaw.toDouble() % 1.0 != 0.0 ||
                portRaw.toDouble() < Int.MIN_VALUE ||
                portRaw.toDouble() > Int.MAX_VALUE)
        ) {
            return invalidType("server_port")
        }
        // mtu 须整数（同 server_port 口径，含 Long 溢出
        // 回绕守卫：2^32+1280 的 mtu toInt 会变回 1280
        // 蒙混过 validateBean）；值区间交 validateBean
        // 点名。
        val mtuRaw = entry.opt("mtu")
        if (mtuRaw != null && mtuRaw != JSONObject.NULL &&
            (mtuRaw !is Number || mtuRaw.toDouble() % 1.0 != 0.0 ||
                mtuRaw.toDouble() < Int.MIN_VALUE ||
                mtuRaw.toDouble() > Int.MAX_VALUE)
        ) {
            return invalidType("mtu")
        }
        // Listable[string] 字段：字符串或字符串数组，
        // 其余类型（含数组里混非字符串）点名跳过。
        // 返回 null = 类型错；没写返回空串。
        fun listableString(
            obj: JSONObject,
            field: String,
        ): String? {
            return when (val raw = obj.opt(field)) {
                null, JSONObject.NULL -> ""
                is String -> raw
                is JSONArray -> {
                    val parts = ArrayList<String>()
                    for (i in 0 until raw.length()) {
                        val item = raw.opt(i)
                        if (item !is String) return null
                        parts.add(item)
                    }
                    parts.joinToString("\n")
                }
                else -> null
            }
        }
        val addressText = listableString(entry, "address")
            ?: return invalidType("address")
        // headers：对象，值字符串或字符串数组，落
        // "Key: Value" 行（同 Naive extraHeaders 形）。
        // key/value 含控制字符（含 CR/LF）、空 key、
        // key 非 token 字符的整条点名跳过：落进多行
        // 文本后一行变两行、后半截被当成新头，静默
        // 改义（甚至注入认证头）。不回显原文。
        val headersRaw = entry.opt("headers")
        val headerLines = ArrayList<String>()
        if (headersRaw != null && headersRaw != JSONObject.NULL) {
            if (headersRaw !is JSONObject) {
                return invalidType("headers")
            }
            fun invalidHeader(): MasqueBean? {
                skipped.add("$label (masque headers invalid header)")
                return null
            }
            for (key in headersRaw.keys()) {
                if (!isValidHeaderName(key)) {
                    return invalidHeader()
                }
                when (val value = headersRaw.opt(key)) {
                    is String -> {
                        if (value.any {
                                (it < ' ' && it != '\t') ||
                                    it == '\u007f'
                            }
                        ) {
                            return invalidHeader()
                        }
                        headerLines.add("$key: $value")
                    }
                    is JSONArray -> {
                        for (i in 0 until value.length()) {
                            val item = value.opt(i)
                            if (item !is String) {
                                return invalidType("headers.$key")
                            }
                            if (item.any {
                                    (it < ' ' && it != '\t') ||
                                        it == '\u007f'
                                }
                            ) {
                                return invalidHeader()
                            }
                            headerLines.add("$key: $item")
                        }
                    }
                    else -> return invalidType("headers.$key")
                }
            }
        }
        val tlsRaw = entry.opt("tls")
        if (tlsRaw != null && tlsRaw != JSONObject.NULL &&
            tlsRaw !is JSONObject
        ) {
            return invalidType("tls")
        }
        val tls = tlsRaw as? JSONObject
        if (tls != null) {
            for (field in listOf("enabled", "insecure")) {
                val raw = tls.opt(field)
                if (raw != null && raw != JSONObject.NULL &&
                    raw !is Boolean
                ) {
                    return invalidType("tls.$field")
                }
            }
            val serverNameRaw = tls.opt("server_name")
            if (serverNameRaw != null &&
                serverNameRaw != JSONObject.NULL &&
                serverNameRaw !is String
            ) {
                return invalidType("tls.server_name")
            }
            val engineRaw = tls.opt("engine")
            if (engineRaw != null &&
                engineRaw != JSONObject.NULL &&
                engineRaw !is String
            ) {
                return invalidType("tls.engine")
            }
        }
        // 证书三件套先验类型再落 Bean（tls 缺失时为空）。
        val clientCertificate: String? = if (tls == null) {
            ""
        } else {
            listableString(tls, "client_certificate")
        }
        if (clientCertificate == null) {
            return invalidType("tls.client_certificate")
        }
        val clientKey: String? = if (tls == null) {
            ""
        } else {
            listableString(tls, "client_key")
        }
        if (clientKey == null) {
            return invalidType("tls.client_key")
        }
        val publicKeyPin: String? = if (tls == null) {
            ""
        } else {
            listableString(tls, "certificate_public_key_sha256")
        }
        if (publicKeyPin == null) {
            return invalidType("tls.certificate_public_key_sha256")
        }
        // 369：tls.alpn 是 Listable[string]，同证书字段口径。
        val tlsAlpn: String? = if (tls == null) {
            ""
        } else {
            listableString(tls, "alpn")
        }
        if (tlsAlpn == null) {
            return invalidType("tls.alpn")
        }
        val versionRaw = entry.opt("version")
        // 浮点 version（2.5）不截断成整数静默导入，点名跳过。
        val version = parseMasqueVersion(
            if (versionRaw == JSONObject.NULL) null else versionRaw
        )
        if (version == null) {
            skipped.add("$label (masque version invalid: $versionRaw)")
            return null
        }
        val bean = MasqueBean().apply {
            serverAddress = entry.getStr("server") ?: ""
            serverPort = (portRaw as? Number)?.toInt() ?: 0
            username = entry.getStr("username") ?: ""
            password = entry.getStr("password") ?: ""
            path = entry.getStr("path") ?: ""
            this.version = version
            // protocol 归一 trim/小写落库（核心 enum
            // 精确小写）；白名单交 validateBean 点名。
            protocol = (entry.getStr("protocol") ?: "")
                .trim().lowercase()
            headers = headerLines.joinToString("\n")
            address = addressText.lineSequence()
                .map { it.trim() }.filter { it.isNotEmpty() }
                .joinToString("\n")
            mtu = (mtuRaw as? Number)?.toInt() ?: 0
            this.clientCertificate = clientCertificate.trim()
            this.clientKey = clientKey.trim()
            certificatePublicKeySha256 = publicKeyPin
                .lineSequence()
                .map { it.trim() }.filter { it.isNotEmpty() }
                .joinToString("\n")
            // 369：enum 字段归一小写落库（核心精确小写）。
            http2ConnectMode =
                (entry.getStr("http2_connect_mode") ?: "")
                    .trim().lowercase()
            disableVersionFallback =
                entry.optBoolean("disable_version_fallback", false)
            disableCapsuleContextId =
                entry.optBoolean("disable_capsule_context_id", false)
            this.tlsAlpn = tlsAlpn.lineSequence()
                .map { it.trim() }.filter { it.isNotEmpty() }
                .joinToString("\n")
            name = tag
        }
        if (entry.has("on_demand") &&
            !entry.optBoolean("on_demand", true)
        ) {
            // 生成配置恒 on_demand=true（等隧道就绪，
            // 见 MasqueFmt）；源配置写 false 行为不同，
            // 明示不静默。先暂存 Bean，validate 通过后
            // 由 validateAndInit 写进 skipped——校验
            // 没过的节点不留「已导入」假明示。
            bean.onDemandImportNote =
                "$label on_demand=false " +
                    "(imported with on_demand=true)"
        }
        if (tls != null) {
            bean.serverName = tls.getStr("server_name") ?: ""
            bean.allowInsecure = tls.optBoolean("insecure", false)
            bean.tlsEngine = (tls.getStr("engine") ?: "")
                .trim().lowercase()
            if (tls.has("enabled") && !tls.optBoolean("enabled", true)) {
                // MASQUE 跑 HTTP/3+QUIC，TLS 必开；源配置写关
                // 也按开导入，行为不同明示。
                skipped.add("$label tls.enabled=false (imported with TLS on)")
            }
            val droppedTls = tls.keys().asSequence()
                .filter {
                    it !in setOf(
                        "enabled", "server_name", "insecure",
                        "client_certificate", "client_key",
                        "certificate_public_key_sha256",
                        "engine", "alpn",
                    )
                }
                .toList()
            if (droppedTls.isNotEmpty()) {
                skipped.add(
                    "$label tls.${droppedTls.joinToString("/tls.")} (not imported)"
                )
            }
        }
        val known = setOf(
            "type", "tag", "server", "server_port", "username",
            "password", "path", "version", "tls", "detour",
            "protocol", "headers", "address", "mtu",
            "http2_connect_mode", "disable_version_fallback",
            "disable_capsule_context_id", "on_demand",
        )
        val dropped = entry.keys().asSequence()
            .filter { it !in known }
            .toList()
        if (dropped.isNotEmpty()) {
            skipped.add("$label ${dropped.joinToString("/")} (not imported)")
        }
        return bean
    }

    /**
     * sing-box JSON subscription: each outbound becomes a node. ShadowTLS
     * and Shadowsocks entries become real beans (so a front proxy can be
     * attached and detour-injected); anything else stays a ConfigBean
     * carrying the raw JSON. A `detour` on any entry is recorded as a
     * FrontLink and stripped from the raw JSON — the build re-injects the
     * correct detour for the Rift-assigned tag, and a stale tag must never
     * survive into the stored config.
     */
    fun parseJSON(
        json: Any,
        skipped: MutableList<String> = mutableListOf(),
        links: MutableList<FrontLink> = mutableListOf()
    ): List<AbstractBean> {
        val proxies = ArrayList<AbstractBean>()

        if (json is JSONObject) {
            when {
                json.has("method") -> {
                    val beans = listOf(json.parseShadowsocks()).validateAndInit(skipped).toMutableList()
                    expandShadowTlsFronts(beans, links, skipped)
                    return beans
                }

                json.has("outbounds") || json.has("endpoints") -> {
                    // 263 复核 M5：sing-box dns 段不导入（Rift 有
                    // 自己的 DNS 设置），明示丢弃不静默（同 Clash
                    // dns 段口径）。
                    val dnsSection = json.optJSONObject("dns")
                    if (dnsSection != null && dnsSection.length() > 0) {
                        skipped.add("dns (not imported)")
                    }
                    val beans = ArrayList<AbstractBean>()
                    // 191 B⑧：direct/block 等非节点出站正常订阅里都有，
                    // 不能逐条记 skipped 污染成功弹窗；只计数，全零时
                    // 补一条汇总原因（见下方 valid 为空处）。
                    var nonNodeOutbounds = 0
                    for (entry in (json.optJSONArray("outbounds") ?: JSONArray())
                        .filterIsInstance<JSONObject>()) {
                        val ty = entry.getStr("type")
                        if (ty.isNullOrBlank() ||
                            ty == "dns" || ty == "block" || ty == "direct" || ty == "selector" || ty == "urltest"
                        ) {
                            nonNodeOutbounds++
                            continue
                        }
                        val tag = entry.getStr("tag") ?: ""
                        val detourTag = entry.getStr("detour")
                        when (ty) {
                            "shadowtls" -> {
                                // I9：version 缺省才默认 3；写了非法值记 skipped
                                // 跳过该节点（连同它的 detour 链接），不静默改写。
                                val versionRaw = entry.opt("version")
                                val version = when (versionRaw) {
                                    null, JSONObject.NULL -> null
                                    is Number -> versionRaw.toInt().takeIf { it in 1..3 }
                                    is String -> versionRaw.toIntOrNull()?.takeIf { it in 1..3 }
                                    else -> null
                                }
                                if (versionRaw != null && versionRaw != JSONObject.NULL && version == null) {
                                    skipped.add("${tag.ifBlank { "?" }} (shadowtls version invalid: $versionRaw)")
                                } else {
                                    val bean = ShadowTLSBean()
                                    bean.serverAddress = entry.getStr("server") ?: ""
                                    bean.serverPort = entry.getIntNya("server_port") ?: 0
                                    bean.password = entry.getStr("password") ?: ""
                                    bean.version = version ?: 3
                                    entry.optJSONObject("tls")?.let { tls ->
                                        bean.sni = tls.getStr("server_name") ?: ""
                                        bean.alpn = tls.optJSONArray("alpn")?.let { alpn ->
                                            (0 until alpn.length()).joinToString("\n") { alpn.optString(it) }
                                        } ?: ""
                                        bean.allowInsecure = tls.optBoolean("insecure", false)
                                        tls.optJSONObject("utls")?.let {
                                            bean.utlsFingerprint = it.getStr("fingerprint") ?: ""
                                        }
                                    }
                                    bean.name = tag
                                    beans.add(bean)
                                    if (detourTag != null) links.add(FrontLink(bean, FrontTarget.ByName(detourTag)))
                                }
                            }

                            "shadowsocks" -> {
                                val bean = entry.parseShadowsocks()
                                if (bean.name.isBlank()) bean.name = tag
                                beans.add(bean)
                                if (detourTag != null) links.add(FrontLink(bean, FrontTarget.ByName(detourTag)))
                            }

                            "wireguard" -> {
                                // 263 审核：旧式 sing-box wireguard
                                // outbound 此前落 ConfigBean 被
                                // validateBean 拒掉整节点丢。字段
                                // 齐全就真解析成 WireGuardBean。
                                val bean = WireGuardBean().apply {
                                    serverAddress = entry.getStr("server") ?: ""
                                    serverPort = entry.getIntNya("server_port") ?: 0
                                    localAddress = entry
                                        .stringListField("local_address")
                                        .joinToString("\n")
                                    privateKey = entry.getStr("private_key") ?: ""
                                    peerPublicKey =
                                        entry.getStr("peer_public_key") ?: ""
                                    peerPreSharedKey =
                                        entry.getStr("pre_shared_key") ?: ""
                                    reserved = entry.wireGuardReservedField()
                                    mtu = entry.getIntNya("mtu") ?: 1420
                                    name = tag
                                }
                                noteNonFullAllowedIps(
                                    tag.ifBlank { "?" }, "allowed_ips",
                                    entry.stringListField("allowed_ips"),
                                    skipped,
                                )
                                beans.add(bean)
                                if (detourTag != null) {
                                    links.add(FrontLink(bean, FrontTarget.ByName(detourTag)))
                                }
                            }

                            "masque-client" -> {
                                // 正规位置在 endpoints；个别生成
                                // 工具写进 outbounds 也认，解析成
                                // 真节点而不是 ConfigBean 被拒。
                                parseMasqueEntry(entry, skipped)?.let { bean ->
                                    beans.add(bean)
                                    if (detourTag != null) {
                                        links.add(
                                            FrontLink(
                                                bean,
                                                FrontTarget.ByName(detourTag),
                                            )
                                        )
                                    }
                                }
                            }

                            "sudoku" -> {
                                // Sudoku v1+v2（337/339）：真解析
                                // 成 SudokuBean（可挂前置、编辑
                                // 页可改），不落 ConfigBean 原样
                                // JSON。server_key 在场即 v2；
                                // 非法值/跨版本字段由
                                // parseSingBoxSudoku 记
                                // importError，validateAndInit
                                // 点名跳过；未知/拨号字段记
                                // skipped 明示丢弃。
                                val bean = parseSingBoxSudoku(entry, skipped)
                                beans.add(bean)
                                if (detourTag != null) {
                                    links.add(
                                        FrontLink(
                                            bean,
                                            FrontTarget.ByName(detourTag),
                                        )
                                    )
                                }
                            }

                            else -> {
                                val bean = ConfigBean().apply {
                                    applyDefaultValues()
                                    type = 1
                                    name = tag
                                }
                                if (detourTag != null) {
                                    links.add(FrontLink(bean, FrontTarget.ByName(detourTag)))
                                    entry.remove("detour")
                                }
                                bean.config = entry.toStringPretty()
                                beans.add(bean)
                            }
                        }
                    }
                    // 263 审核：sing-box endpoints（WireGuard 新式
                    // 写法）此前整段被忽略、节点静默消失。wireguard
                    // endpoint 真解析成 WireGuardBean（每 peer 一
                    // 个），masque-client 真解析成 MasqueBean
                    // （2026-12-25，整份配置导入的主路），其它
                    // endpoint 类型 skipped 点名。
                    for (entry in (json.optJSONArray("endpoints") ?: JSONArray())
                        .filterIsInstance<JSONObject>()) {
                        val ty = entry.getStr("type") ?: ""
                        val tag = entry.getStr("tag") ?: ""
                        if (ty == "masque-client") {
                            parseMasqueEntry(entry, skipped)?.let { bean ->
                                beans.add(bean)
                                entry.getStr("detour")?.let { detourTag ->
                                    links.add(
                                        FrontLink(
                                            bean,
                                            FrontTarget.ByName(detourTag),
                                        )
                                    )
                                }
                            }
                            continue
                        }
                        if (ty != "wireguard") {
                            skipped.add(
                                "${tag.ifBlank { "?" }} (endpoint type: $ty)"
                            )
                            continue
                        }
                        val peers = entry.optJSONArray("peers")
                        if (peers == null || peers.length() == 0) {
                            skipped.add(
                                "${tag.ifBlank { "?" }} (wireguard endpoint: no peers)"
                            )
                            continue
                        }
                        val localAddress = entry.stringListField("address")
                            .joinToString("\n")
                        val detourTag = entry.getStr("detour")
                        for (i in 0 until peers.length()) {
                            val peer = peers.optJSONObject(i) ?: continue
                            val bean = WireGuardBean().apply {
                                serverAddress = peer.getStr("address") ?: ""
                                serverPort = peer.getIntNya("port") ?: 0
                                this.localAddress = localAddress
                                privateKey = entry.getStr("private_key") ?: ""
                                peerPublicKey = peer.getStr("public_key") ?: ""
                                peerPreSharedKey =
                                    peer.getStr("pre_shared_key") ?: ""
                                reserved = peer.wireGuardReservedField()
                                mtu = entry.getIntNya("mtu") ?: 1420
                                name = if (peers.length() > 1) {
                                    "$tag-${i + 1}"
                                } else {
                                    tag
                                }
                            }
                            noteNonFullAllowedIps(
                                bean.name.ifBlank { "?" }, "allowed_ips",
                                peer.stringListField("allowed_ips"),
                                skipped,
                            )
                            beans.add(bean)
                            if (detourTag != null) {
                                links.add(FrontLink(bean, FrontTarget.ByName(detourTag)))
                            }
                        }
                    }
                    val valid = beans.validateAndInit(skipped).toMutableList()
                    expandShadowTlsFronts(valid, links, skipped)
                    if (valid.isEmpty() && nonNodeOutbounds > 0 && skipped.isEmpty()) {
                        skipped.add(
                            "outbounds ×$nonNodeOutbounds " +
                                "(direct/block/selector only, no proxy node)"
                        )
                    }
                    return valid
                }

                (json.has("server") && json.has("server_port")) ||
                    json.getStr("type") == "sudoku" -> {
                    // 单条 sudoku 出站对象（无 outbounds 包裹，
                    // 或官方 server_address 形）真解析成
                    // SudokuBean（337/339，含 v2 server_key）。
                    if (json.getStr("type") == "sudoku") {
                        val bean = parseSingBoxSudoku(json, skipped)
                        json.getStr("detour")?.let { detourTag ->
                            links.add(
                                FrontLink(bean, FrontTarget.ByName(detourTag))
                            )
                        }
                        return listOf(bean).validateAndInit(skipped)
                    }
                    // 单条 masque-client 对象（无 endpoints 包裹）
                    // 同样真解析，不落 ConfigBean 被白名单拒掉。
                    if (json.getStr("type") == "masque-client") {
                        val bean = parseMasqueEntry(json, skipped)
                            ?: return emptyList()
                        json.getStr("detour")?.let { detourTag ->
                            links.add(
                                FrontLink(bean, FrontTarget.ByName(detourTag))
                            )
                        }
                        return listOf(bean).validateAndInit(skipped)
                    }
                    val bean = ConfigBean().applyDefaultValues().apply {
                        type = 1
                    }
                    json.getStr("detour")?.let { detourTag ->
                        links.add(FrontLink(bean, FrontTarget.ByName(detourTag)))
                        json.remove("detour")
                    }
                    bean.config = json.toStringPretty()
                    return listOf(bean).validateAndInit(skipped)
                }
            }
        } else {
            json as JSONArray
            json.forEach { _, it ->
                if (isJsonObjectValid(it)) {
                    proxies.addAll(parseJSON(it, skipped, links))
                }
            }
        }

        return proxies.validateAndInit(skipped)
    }


    /** 188：给正则匹配套 deadline。java.util.regex 逐字 charAt 读输入，
     * 每 1024 次访问查一次时钟，超时抛错中断回溯。 */
    private class DeadlineCharSequence(
        private val text: String,
        private val deadlineNanos: Long,
    ) : CharSequence {
        private var accesses = 0
        override val length: Int get() = text.length
        override fun get(index: Int): Char {
            if (++accesses and 1023 == 0 && System.nanoTime() > deadlineNanos) {
                throw IllegalStateException("regex deadline exceeded")
            }
            return text[index]
        }
        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence =
            DeadlineCharSequence(text.substring(startIndex, endIndex), deadlineNanos)
        override fun toString(): String = text
    }
}
