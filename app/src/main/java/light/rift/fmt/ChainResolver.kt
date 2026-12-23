package light.rift.fmt

import light.rift.database.ProxyEntity
import light.rift.database.ProxyGroup
import light.rift.fmt.internal.ChainBean
import light.rift.ktx.Logs

/**
 * 链展开（原 buildConfig 内的 resolveChainInternal / expandNodeFront /
 * resolveChain 三个局部函数，299 复核 M1/M3 时抽出以便单测）：把
 * 节点/链实体展开成 exit→entry 的 hop 列表，分组落地排最前、分组
 * 前置排最后，每个 hop 的节点级前置紧跟在它后面。
 *
 * M1：前置展开按「位置」记账，不按节点 id 去重。旧实现用
 * expanded: MutableSet<Long> 记已展开 id——同一节点在链里出现两次、
 * 或成员与头节点前置/分组落地/分组前置同 id 时，后一个位置的前置
 * 被当成「已展开」吞掉，那一跳的 detour 直接跳过本该走的前置。
 * 现在列表里每个位置是一个 Occurrence，各自 expanded 标记；重复 id
 * 的每个位置都展开自己的前置（tag 撞名由 buildChain 加位置后缀）。
 * 环检测改走每个位置的前置祖先路径（path）：展开某位置时其前置
 * 若已在该位置的祖先链上就是真环，抛错明示；菱形复用（两位置共用
 * 同一前置）祖先链互不相干，照常各插一份。每次展开都把前置 id
 * 加入新位置的祖先链，路径只增不减，展开必然终止（真环抛错）。
 *
 * M3：空链作主节点（成员全删/成环被跳过）直接抛错明示。旧实现
 * 返回空列表，buildChain 建不出 proxy 出站，核心只报缺 tag 的
 * 含糊错误，用户看不出是链空了。非主节点的空链保持旧行为
 * （返回空列表），不在本次范围。
 */
internal class ChainResolver(
    private val lookupProxy: (Long) -> ProxyEntity?,
    private val lookupProxies: (List<Long>) -> List<ProxyEntity>,
    private val lookupGroup: (Long) -> ProxyGroup?,
    private val mainProfileId: Long,
    private val logWarning: (String) -> Unit = { Logs.w(it) },
) {

    /** 列表中的一个位置：同一节点出现多次就是多个 Occurrence。 */
    private class Occurrence(
        val entity: ProxyEntity,
        /** 前置祖先链（含自身 id）：判环只看这条链。 */
        val path: Set<Long>,
        var expanded: Boolean = false,
    )

    // 链式引用环检测：visited 只记当前递归路径上的链（菱形共用成员仍可展开两次），
    // 深度上限防无环但极深的嵌套同样栈溢出。成环/超深的成员直接跳过并记日志，
    // 不让一次手误把整个 VPN 启动拖垮。
    private fun resolveChainInternal(
        entity: ProxyEntity,
        visited: MutableSet<Long>,
        depth: Int
    ): MutableList<ProxyEntity> {
        val bean = entity.requireBean()
        if (bean is ChainBean) {
            if (depth > 64 || !visited.add(entity.id)) {
                logWarning("Chain loop or too deep at profile ${entity.id}, skipped")
                return mutableListOf()
            }
            try {
                val beans = lookupProxies(bean.proxies)
                val beansMap = beans.associateBy { it.id }
                val beanList = ArrayList<ProxyEntity>()
                for (proxyId in bean.proxies) {
                    val item = beansMap[proxyId] ?: continue
                    beanList.addAll(resolveChainInternal(item, visited, depth + 1))
                }
                return beanList.asReversed()
            } finally {
                visited.remove(entity.id)
            }
        }
        return mutableListOf(entity)
    }

    private fun resolveChainInternal(entity: ProxyEntity): MutableList<ProxyEntity> {
        return resolveChainInternal(entity, HashSet(), 0)
    }

    /**
     * 把 [entity] 的前置展开插入 [list] 的 [insertAt] 处，返回插入的
     * 位置数。entity 本身不在 list 里（链实体锚点）或就是 list 里
     * 正在展开的那个位置——两种情况前置都紧跟其后。前置是链时，
     * 链成员整段插入，链实体自己的前置再锚定在段尾递归展开；插入的
     * 每个位置随后由 resolveChain 的主循环逐个展开各自的前置。
     * 前置不存在 / 自指 / 成环 / 是空链时直接抛错，不下发缺了前置
     * 的坏配置（流量会直拨、绕过本该走的前置）。
     */
    private fun expandFront(
        entity: ProxyEntity,
        list: MutableList<Occurrence>,
        insertAt: Int,
        path: Set<Long>,
        rootName: String,
    ): Int {
        val frontId = entity.frontProxyId
        if (frontId == 0L) return 0
        if (frontId == entity.id) {
            throw IllegalStateException("节点 ${entity.displayName()} 的前置代理指向自身")
        }
        if (frontId in path) {
            throw IllegalStateException("节点 $rootName 的前置代理形成环路")
        }
        val front = lookupProxy(frontId)
            ?: throw IllegalStateException("节点 ${entity.displayName()} 的前置代理不存在")
        val members = resolveChainInternal(front)
        if (members.isEmpty()) {
            // 前置是空链（成员全删/成环被跳过）：静默当没前置
            // 会让流量直拨、绕过本该走的前置，明示抛错。
            throw IllegalStateException(
                "节点 ${entity.displayName()} 的前置代理 ${front.displayName()} 没有可用成员"
            )
        }
        val segment = members.map {
            Occurrence(it, path + front.id + it.id)
        }
        list.addAll(insertAt, segment)
        var inserted = segment.size
        // 前置是链实体时它不在段里，它自己的前置锚定在段尾；
        // 前置是普通节点时它就是段里唯一的位置，主循环展开它
        // 自己的前置即可，不在这里重复处理。
        if (front.requireBean() is ChainBean) {
            inserted += expandFront(
                front, list, insertAt + segment.size,
                path + front.id, rootName,
            )
        }
        return inserted
    }

    fun resolveChain(entity: ProxyEntity): MutableList<ProxyEntity> {
        val thisGroup = lookupGroup(entity.groupId)
        // 分组前置/落地存量指向已删节点：明示抛错（同节点前置
        // 缺失口径），不静默当没设过、流量走错路还不知道。
        // -1/0 = 未设；其余 id 查不到就是悬空指针。
        fun groupProxy(proxyId: Long?, label: String): ProxyEntity? {
            if (proxyId == null || proxyId <= 0L) return null
            return lookupProxy(proxyId)
                ?: throw IllegalStateException(
                    "分组 ${thisGroup?.displayName()} 的${label}不存在（节点已删除）"
                )
        }
        val frontProxy = groupProxy(thisGroup?.frontProxy, "前置代理")
        val landingProxy = groupProxy(thisGroup?.landingProxy, "落地代理")
        val members = resolveChainInternal(entity)
        // M3：空链作主节点抛错明示。分组前置/落地/头节点前置
        // 拼出的列表不算数——链本身没有成员就没有出口，
        // 不能拿前置/落地冒充节点连上去。
        if (entity.id == mainProfileId &&
            entity.requireBean() is ChainBean && members.isEmpty()
        ) {
            throw IllegalStateException(
                "主节点 ${entity.displayName()} 是空链（没有可用成员），" +
                    "请给链添加成员或换一个节点再连接"
            )
        }
        val list = members.mapTo(ArrayList()) {
            Occurrence(it, setOf(it.id))
        }
        // 头节点本身是链式时它不在 list 里，它的前置追加到链尾
        // （分组前置之前）；单节点时头节点在成员循环里展开。
        if (entity.requireBean() is ChainBean) {
            expandFront(
                entity, list, list.size,
                setOf(entity.id), entity.displayName(),
            )
        }
        // 分组前置/落地存量选的是链节点时展开整条链（选择器
        // 已过滤链、不再新选，存量不因升级直接起不来）：落地
        // 链成员（exit→entry）整段排最前，前置链成员整段排
        // 最后。此前原样把 ChainBean 塞进 list，buildChain
        // 撞 else 直接抛「can't reach」，整服务起不来。
        val landingMembers = landingProxy?.let { resolveChainInternal(it) }.orEmpty()
        val frontMembers = frontProxy?.let { resolveChainInternal(it) }.orEmpty()
        if (landingProxy != null && landingMembers.isEmpty()) {
            throw IllegalStateException(
                "分组 ${thisGroup?.displayName()} 的落地代理 ${landingProxy.displayName()} 没有可用成员"
            )
        }
        if (frontProxy != null && frontMembers.isEmpty()) {
            throw IllegalStateException(
                "分组 ${thisGroup?.displayName()} 的前置代理 ${frontProxy.displayName()} 没有可用成员"
            )
        }
        list.addAll(0, landingMembers.map { Occurrence(it, setOf(it.id)) })
        list.addAll(frontMembers.map { Occurrence(it, setOf(it.id)) })
        // 分组落地/前置实体是链时不在段里，它自己的前置锚定在
        // 段尾（落地段之后 / 最尾）；普通节点就是段内成员，
        // 成员循环展开它自己的前置。
        if (landingProxy != null && landingProxy.requireBean() is ChainBean) {
            expandFront(
                landingProxy, list, landingMembers.size,
                setOf(landingProxy.id), landingProxy.displayName(),
            )
        }
        if (frontProxy != null && frontProxy.requireBean() is ChainBean) {
            expandFront(
                frontProxy, list, list.size,
                setOf(frontProxy.id), frontProxy.displayName(),
            )
        }
        // 逐个位置展开各自的前置（I5：链式成员各自的前置也要
        // 展开，不再静默忽略）：紧跟该位置插入，新插入的位置
        // 随后也会被轮到，展开它们自己的前置。按位置记账
        // （M1）：重复 id 的每个位置都展开，不互相吞。
        var index = 0
        while (index < list.size) {
            val occurrence = list[index]
            if (!occurrence.expanded) {
                occurrence.expanded = true
                expandFront(
                    occurrence.entity, list, index + 1,
                    occurrence.path, occurrence.entity.displayName(),
                )
            }
            index++
        }
        return list.mapTo(ArrayList()) { it.entity }
    }
}
