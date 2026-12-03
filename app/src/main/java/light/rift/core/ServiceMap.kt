package light.rift.core

import light.rift.database.ProfileManager
import light.rift.database.ProxyEntity
import light.rift.database.RiftDatabase
import light.rift.database.RuleEntity
import light.rift.fmt.internal.ChainBean
import light.rift.ktx.Logs
import light.rift.ktx.runOnDefaultDispatcher
import light.rift.ui.AutoBackup
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

// 服务地图（2026-12-02，驿站 HarmonyOS 版移植）：21 个海外全家桶各一行，
// 点一下把整个全家桶指到某个分组、某个节点、直连或拦截；一家公司必须
// 走同一个出口（风控）。国内不进地图。
//
// 数据模型：一分类对应一到两条 RuleEntity（family = 分类 id，空 =
// 普通自定义规则）：domains = "geosite:<id>" 一条；telegram 再加一条
// ip = 六个 DC 段的伴生规则（一条规则里同时写 rule_set 和 ip_cidr
// 是 AND，必须拆两条）。setFamilyTarget 只增或改该分类的规则，永不重复。
object ServiceMap {

    data class Category(val id: String, val label: String, val hint: String?)

    // 成员提示来源：google / meta / disney 按移植文档给的照用；其余只取
    // 自 v2fly/domain-list-community 的源列表（2026-12-02 核对过），
    // 单一产品的分类（discord / twitch / spotify / zoom / reddit /
    // pinterest / linkedin）没有可列的成员，留空，绝不凭空编。
    val CATEGORIES = listOf(
        Category("google", "Google 全家", "YouTube、Gmail、Google Play、Maps"),
        Category("meta", "Meta 全家", "Facebook、Instagram、WhatsApp、Messenger、Threads"),
        Category("tiktok", "TikTok", "TikTok、TikTok Shop、musical.ly"),
        Category("disney", "迪士尼", "Hulu、ESPN 等"),
        Category("twitter", "X（Twitter）", "X、Periscope、TweetDeck"),
        Category("telegram", "Telegram", "Telegram、t.me、telegra.ph"),
        Category("netflix", "Netflix", "Netflix、fast.com"),
        Category("discord", "Discord", null),
        Category("twitch", "Twitch", null),
        Category("spotify", "Spotify", null),
        Category("apple", "Apple", "App Store、iCloud、Apple Music、Apple TV+"),
        Category("microsoft", "微软", "Bing、Office、OneDrive、Xbox"),
        Category("amazon", "亚马逊", "AWS、Prime Video、Kindle、IMDb、Audible"),
        Category("openai", "OpenAI", "ChatGPT、Sora"),
        Category("github", "GitHub", "GitHub、Copilot、npm"),
        Category("cloudflare", "Cloudflare", "Cloudflare、WARP、Workers"),
        Category("zoom", "Zoom", null),
        Category("reddit", "Reddit", null),
        Category("pinterest", "Pinterest", null),
        Category("linkedin", "LinkedIn", null),
        Category("line", "LINE", "LINE、LINE GAME、LINE TV"),
    )

    fun category(id: String): Category? = CATEGORIES.firstOrNull { it.id == id }

    // Telegram MTProto 直连写死的 DC IP，不查 DNS：geosite-telegram.srs
    // 只有域名（262 B，全是域名 trie），纯域名规则永远匹配不上，必须
    // 补一条 IP 伴生规则。geoip-telegram.srs 在 sing-geoip 上不存在，别去找。
    val TELEGRAM_IP_CIDRS = listOf(
        "149.154.160.0/20",
        "91.108.4.0/22",
        "91.108.8.0/22",
        "91.108.56.0/22",
        "2001:67c:4e8::/48",
        "2001:b28:f23d::/48",
    )

    sealed interface Target {
        data object Unset : Target
        data object Proxy : Target
        data object Direct : Target
        data object Block : Target
        data class Group(val groupId: Long) : Target
        data class Profile(val profileId: Long) : Target
    }

    fun targetOf(outbound: Long): Target = when (outbound) {
        0L -> Target.Proxy
        -1L -> Target.Direct
        -2L -> Target.Block
        else -> {
            val groupId = light.rift.fmt.outboundGroupId(outbound)
            if (groupId != null) Target.Group(groupId)
            else Target.Profile(outbound)
        }
    }

    // 各分类当前目标（取域名规则的 outbound；telegram 的 IP 伴生规则与它同目标）。
    fun currentTargets(): Map<String, Long> {
        val map = HashMap<String, Long>()
        try {
            for (rule in RiftDatabase.rulesDao.allRules()) {
                if (rule.family.isBlank() || rule.domains.isBlank()) continue
                map.putIfAbsent(rule.family, rule.outbound)
            }
        } catch (e: Throwable) {
            Logs.e(e)
        }
        return map
    }

    // I1：同一分类快速连点会造出重复规则——整段操作由 targetMutex 串行
    // 化（含 ensureRuleSet 的下载，同一文件的两次下载不再撞同一个 .tmp），
    // familyRules 在锁内重读；多步写包进一次 runInTransaction。
    private val targetMutex = Mutex()

    // 只增或改该分类的规则，永不重复；target 为 null 删掉该分类的全部规则。
    // 设目标前先保证 geosite-<id>.srs 在本地，下载失败就不建规则，返回 false。
    // G4：整体包 try/catch，失败返回 false；本轮新建的规则删掉、改过的
    // 规则恢复原值，不让半份规则落库（取消仍原样抛出，不吞 CancellationException）。
    suspend fun setFamilyTarget(categoryId: String, target: Long?): Boolean {
        val cat = category(categoryId) ?: return false
        return targetMutex.withLock {
            val created = ArrayList<RuleEntity>()
            val updated = ArrayList<RuleEntity>()
            try {
                applyTargetLocked(cat, categoryId, target, created, updated)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Logs.e(e)
                runCatching { if (created.isNotEmpty()) ProfileManager.deleteRules(created) }
                for (old in updated) runCatching { ProfileManager.updateRule(old) }
                false
            }
        }
    }

    // 锁内实做：先在锁内重读 familyRules 再算要建/改/删的规则，多步写
    // 一次事务提交；提交成功后再发监听通知（新建沿用旧行为不发 onAdd）
    // 与 AutoBackup.schedule。调用方须已持 targetMutex。
    private suspend fun applyTargetLocked(
        cat: Category,
        categoryId: String,
        target: Long?,
        created: MutableList<RuleEntity>,
        updated: MutableList<RuleEntity>,
    ): Boolean {
        if (target != null && !ensureRuleSet(categoryId)) return false
        val dao = RiftDatabase.rulesDao
        val existing = try {
            dao.familyRules(categoryId)
        } catch (e: Throwable) {
            Logs.e(e)
            return false
        }
        if (target == null) {
            if (existing.isNotEmpty()) {
                RiftDatabase.instance.runInTransaction { dao.deleteRules(existing) }
                ProfileManager.ruleIterator { existing.forEach { onRemoved(it.id) } }
                AutoBackup.schedule()
            }
            return true
        }
        val domainRules = existing.filter { it.domains.isNotBlank() }
        val ipRules = existing.filter { it.ip.isNotBlank() }
        val toUpdate = ArrayList<RuleEntity>()
        val toDelete = ArrayList<RuleEntity>()
        val existingDomainRule = domainRules.firstOrNull()
        if (existingDomainRule == null) {
            created.add(
                RuleEntity(
                    name = cat.label,
                    domains = "geosite:$categoryId",
                    outbound = target,
                    enabled = true,
                    family = categoryId,
                )
            )
        } else {
            // 地图没有禁用入口：被（备份恢复等）禁掉的规则，地图上改目标后必须生效。
            if (existingDomainRule.outbound != target || !existingDomainRule.enabled) {
                updated.add(existingDomainRule.copy())
                existingDomainRule.outbound = target
                existingDomainRule.enabled = true
                toUpdate.add(existingDomainRule)
            }
        }
        // 同一分类的历史重复规则只留第一条，其余删掉（setFamilyTarget 永不重复）。
        if (domainRules.size > 1) toDelete.addAll(domainRules.drop(1))
        if (categoryId == "telegram") {
            val ipText = TELEGRAM_IP_CIDRS.joinToString("\n")
            val existingIpRule = ipRules.firstOrNull()
            if (existingIpRule == null) {
                created.add(
                    RuleEntity(
                        name = "${cat.label} IP",
                        ip = ipText,
                        outbound = target,
                        enabled = true,
                        family = categoryId,
                    )
                )
            } else if (existingIpRule.outbound != target || !existingIpRule.enabled ||
                existingIpRule.ip != ipText
            ) {
                updated.add(existingIpRule.copy())
                existingIpRule.outbound = target
                existingIpRule.enabled = true
                existingIpRule.ip = ipText
                toUpdate.add(existingIpRule)
            }
            if (ipRules.size > 1) toDelete.addAll(ipRules.drop(1))
        } else {
            // 非 telegram 分类不应有 IP 伴生规则，有就删掉（旧数据自愈）。
            toDelete.addAll(ipRules)
        }
        RiftDatabase.instance.runInTransaction {
            for (rule in created) {
                rule.userOrder = dao.nextOrder() ?: 1
                rule.id = dao.createRule(rule)
            }
            for (rule in toUpdate) dao.updateRule(rule)
            if (toDelete.isNotEmpty()) dao.deleteRules(toDelete)
        }
        for (rule in toUpdate) ProfileManager.ruleIterator { onUpdated(rule) }
        if (toDelete.isNotEmpty()) {
            ProfileManager.ruleIterator { toDelete.forEach { onRemoved(it.id) } }
        }
        if (created.isNotEmpty() || toUpdate.isNotEmpty() || toDelete.isNotEmpty()) {
            AutoBackup.schedule()
        }
        return true
    }

    fun srsFile(categoryId: String): File =
        RuleSetAssets.srsFile("geosite-$categoryId.srs")

    // 设目标的前置：本地已有文件直接用；没有就从 rift-rules 下一个，
    // 失败返回 false（调用方 Toast，不建规则）。knownBranchSha 由批量
    // 调用方（prefetch）一次取好传下来共用；下载后复核 file.isFile，
    // 不只信 updateSrsFile 的返回值（I2）。
    suspend fun ensureRuleSet(categoryId: String, knownBranchSha: String? = null): Boolean {
        val file = srsFile(categoryId)
        if (file.isFile) return true
        val versionFile = File(file.parentFile, "${file.nameWithoutExtension}.version.txt")
        return try {
            RuleSetAssets.updateSrsFile(file, versionFile, knownBranchSha)
            file.isFile
        } catch (e: Throwable) {
            Logs.w("ServiceMap: failed to download geosite-$categoryId.srs: ${e.message}")
            false
        }
    }

    private val prefetching = AtomicBoolean(false)

    // 预取：把 21 个分类缺失的 .srs 都补齐（总共约 47 KB），失败静默记
    // 日志、不打扰用户。三个时机各跑一次：App 启动、打开分流页、会话连上。
    // 进行中再触发直接跳过，不叠加下载。
    fun prefetch() {
        if (!prefetching.compareAndSet(false, true)) return
        runOnDefaultDispatcher {
            try {
                // G9：一次 prefetch 只取一次 branch sha，21 个分类共用，
                // 不再每文件各调一次 GitHub API。
                val branchSha = RuleSetAssets.branchHeadSha(
                    RuleSetAssets.RIFT_RULES_REPO, RuleSetAssets.RIFT_RULES_BRANCH
                )
                for (cat in CATEGORIES) {
                    if (!srsFile(cat.id).isFile) {
                        runCatching { ensureRuleSet(cat.id, branchSha) }
                            .onFailure { Logs.w("ServiceMap prefetch: ${cat.id} failed: ${it.message}") }
                    }
                }
            } finally {
                prefetching.set(false)
            }
        }
    }

    // 节点选择器用的候选：滤掉链式成员（不能直接指到链中间；链节点本身
    // 可以选，ConfigBuilder 会整条链展开）。WireGuard 出站 1.15 已删，不用管。
    fun eligibleProfiles(): List<ProxyEntity> {
        val all = try {
            RiftDatabase.proxyDao.getAll()
        } catch (e: Throwable) {
            Logs.e(e)
            return emptyList()
        }
        val chainMembers = HashSet<Long>()
        for (entity in all) {
            val bean = runCatching { entity.requireBean() }.getOrNull() as? ChainBean
                ?: continue
            chainMembers.addAll(bean.proxies)
        }
        return all.filter { it.id !in chainMembers }
    }
}
