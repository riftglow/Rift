package light.rift.ui

import light.rift.R

// C1 按应用智能选择（推荐版，-116 第 3 批）。
//
// 纯函数，与 UI 解耦，方便单测。推荐只读：只算、不改任何勾选、不重载服务。
//
// 诚实前提（第一期）：推荐节点全组相同——组级最低延迟节点；应用间差异
// 只在“当前出口”不同。不假装每个应用算出了不同节点，不做加权评分。
//
// 延迟口径（与 ConfigurationFragment BY_DELAY / RawUpdater 一致）：
// 只有 status == 1 && ping > 0 才是可用且有延迟；ping == 0 一律视为未测 /
// 不可用。订阅刚刷新会把延迟清零（RawUpdater：字段变了才清，ping = 0、
// status = 0），所以“无数据”绝不能报成“节点全挂”。ping 不记来源与时间，
// 文案里不承诺时效、不写测量方式。downloadSpeed 不参与推荐。
//
// 出口分三层（见 ConfigBuilder / VpnService）：
// - TUN 层：VpnService 只在启动时读 bypass / individual。绕过模式
//   （bypass = true）时 individual 是直连表，在表里 = 直连；代理模式
//   （bypass = false）时 individual 是代理表，在表里 = 进隧道。两模式
//   的判定逻辑相反，调用方必须以 DataStore.bypass 为分支条件算出
//   inTunnel 再传进来，别把 isProxiedApp 的开关态直接当“走代理”。
// - 路由层：ConfigBuilder orderedRules（自定义在前、全家桶在后），
//   packages 命中的第一条规则定 TUN 内出口，无命中走主节点
//   selectedProxy；routeMode != 0 时全部用户规则跳过、出口直接取 final
//   （1 = 全局代理 → 主节点，2 = 全局直连 → 直连）。
// - 分组层：规则指向分组（outbound <= -10000）时走 selector 的 default
//   = groupPrimaryProfile，否则主节点、再否则组内首成员；urltest 分支
//   本地未跑通，算当前出口时按 selector 的 default 保守算。
// 文案模板是 R.string.app_recommend_*（中英文各在各的 strings 文件），
// 由调用方经 getString 解析后传进来；本文件是纯函数、没有 Context。
object AppRecommend {

    /** 当前分组内一个节点的最小视图（ProxyEntity 只读映射）。 */
    data class NodeInfo(
        val id: Long,
        val displayName: String,
        val status: Int,
        val ping: Int,
        val userOrder: Long,
    ) {
        /** 可用且有延迟：status == 1 && ping > 0；ping == 0 一律不可用。 */
        val isUsable: Boolean get() = status == 1 && ping > 0
    }

    /** 应用直连的原因：决定“直连中”一行括号里的后缀。 */
    enum class DirectReason {
        /** 绕过模式且应用在直连表里（TUN 层就没进隧道）。 */
        NOT_IN_TUNNEL_BYPASS,

        /** 代理模式且应用不在代理表里（TUN 层就没进隧道）。 */
        NOT_IN_TUNNEL_PROXY,

        /** 命中了 outbound == -1 的规则。 */
        RULE_DIRECT,

        /** routeMode == 2 全局直连，final = 直连。 */
        GLOBAL_DIRECT,
    }

    /** 一个应用的当前出口。 */
    sealed interface CurrentExit {
        /** 直连（原因见 DirectReason）。 */
        data class Direct(val reason: DirectReason) : CurrentExit

        /** 命中了 outbound == -2 的拦截规则。 */
        data object Blocked : CurrentExit

        /** 走某个节点（可能不在当前分组，带它自己的延迟）。 */
        data class Node(val node: NodeInfo) : CurrentExit

        /** 算不出来（例如没选主节点又无规则命中）。 */
        data object Unknown : CurrentExit
    }

    /** 一条用户规则定出口的那半（RuleEntity 只读映射，已排好序）。 */
    sealed interface RuleExit {
        /** outbound == 0：走主节点。 */
        data object ProxyMain : RuleExit

        /** outbound == -1：直连。 */
        data object Direct : RuleExit

        /** outbound == -2：拦截。 */
        data object Blocked : RuleExit

        /** outbound > 0：走该节点。 */
        data class Node(val nodeId: Long) : RuleExit

        /** outbound <= -10000：走该分组的 selector default。 */
        data class Group(val groupId: Long) : RuleExit
    }

    /** 一条已排序的规则：packages 命中即定出口（第一条命中者赢）。 */
    data class ResolvedRule(val packages: Set<String>, val exit: RuleExit)

    /**
     * 后台一次算好的快照（DB 只读结果）：当前组节点、主节点、规则指向的
     * 节点、分组 selector 默认。易变输入（bypass / routeMode / 各应用
     * 是否进隧道）不进快照，每次重算文案时现读。
     */
    data class Snapshot(
        val groupId: Long,
        val nodes: List<NodeInfo>,
        val recommended: NodeInfo?,
        val mainNode: NodeInfo?,
        /** 当前组 + 规则指向的节点 + 主节点 + 分组默认节点，按 id 索引。 */
        val nodeById: Map<Long, NodeInfo>,
        /** 分组 id -> selector default 节点 id（已按 primary→主节点→首成员解析）。 */
        val groupDefaultNodeId: Map<Long, Long>,
        /** 已按 ConfigBuilder 顺序排好：自定义在前、全家桶在后。 */
        val rulesInOrder: List<ResolvedRule>,
    )

    // 文案模板是 R.string（占位顺序固定：%1$s 当前节点名、%2$d 当前延迟、
    // %3$s 推荐节点名、%4$d 推荐延迟），由调用方经 getString 解析后传进来；
    // 本文件是纯函数、没有 Context。8 条指定情形 + 4 条补充（规则直连 /
    // 全局直连 / 拦截 / 当前出口未知），见 formatRecommendation。

    /** 推荐结果：情形 + 成行文案 + 推荐节点（无推荐时为 null）。 */
    enum class RecommendKind {
        /** 推荐 ≠ 当前出口且当前可用。 */
        BETTER,

        /** 推荐 = 当前出口，或当前出口不比组内最优差。 */
        ALREADY_BEST,

        /** 当前出口节点不可用（status != 1 或 ping == 0）。 */
        CURRENT_UNAVAILABLE,

        /** 全组无测速数据（没有任何节点测过：无一 status 为 2/3）。 */
        NO_SPEED_DATA,

        /** 全组不可用（至少一个节点测过且失败，无一可用）。 */
        ALL_UNAVAILABLE,

        /** 直连中（未进隧道 / 规则直连 / 全局直连）。 */
        DIRECT,

        /** 当前分组无节点。 */
        NO_NODES,

        /** 已拦截（命中拦截规则）。 */
        BLOCKED,

        /** 当前出口算不出来，只给推荐。 */
        UNKNOWN_CURRENT,
    }

    data class Recommendation(
        val kind: RecommendKind,
        val text: String,
        val recommended: NodeInfo?,
    )

    /**
     * 组级最优节点：只限当前分组；过滤 status == 1 && ping > 0；按 ping
     * 升序、平局 userOrder 小者在前，取首个。不考虑 downloadSpeed。
     */
    fun bestNode(nodes: List<NodeInfo>): NodeInfo? =
        nodes.filter { it.isUsable }
            .minWithOrNull(compareBy({ it.ping }, { it.userOrder }))

    /** 组里是否至少有一个节点测过且失败（status 2/3），用于区分“没测过”和“测了都挂”。 */
    private fun hasAnyTestedFailed(nodes: List<NodeInfo>): Boolean =
        nodes.any { it.status == 2 || it.status == 3 }

    /**
     * 算一个应用的当前出口（纯函数）。
     *
     * @param inTunnel 该应用流量是否进 TUN（调用方按 bypass 分支算：
     *   绕过模式在直连表里 = 不进，代理模式在代理表里 = 进；别传开关态本身）。
     * @param bypass DataStore.bypass（只用来区分两条“直连中”后缀）。
     * @param routeMode DataStore.routeMode：0 规则 / 1 全局代理 / 2 全局直连。
     */
    fun resolveCurrentExit(
        packageName: String,
        inTunnel: Boolean,
        snapshot: Snapshot,
        bypass: Boolean,
        routeMode: Int,
    ): CurrentExit {
        // TUN 层先行：没进隧道，路由层 / final 都够不着它。
        if (!inTunnel) {
            return CurrentExit.Direct(
                if (bypass) DirectReason.NOT_IN_TUNNEL_BYPASS
                else DirectReason.NOT_IN_TUNNEL_PROXY
            )
        }
        // routeMode != 0：全部用户规则跳过，出口直接取 final。
        when (routeMode) {
            1 -> return snapshot.mainNode?.let { CurrentExit.Node(it) }
                ?: CurrentExit.Unknown
            2 -> return CurrentExit.Direct(DirectReason.GLOBAL_DIRECT)
        }
        // 规则模式：packages 命中的第一条规则定出口。
        val rule = snapshot.rulesInOrder.firstOrNull { packageName in it.packages }
        val exit = rule?.exit
        if (exit == null) {
            return snapshot.mainNode?.let { CurrentExit.Node(it) }
                ?: CurrentExit.Unknown
        }
        return when (exit) {
            RuleExit.ProxyMain ->
                snapshot.mainNode?.let { CurrentExit.Node(it) }
                    ?: CurrentExit.Unknown
            RuleExit.Direct -> CurrentExit.Direct(DirectReason.RULE_DIRECT)
            RuleExit.Blocked -> CurrentExit.Blocked
            is RuleExit.Node ->
                // 指向已删节点时 ConfigBuilder 会跳过这条规则，流量落到
                // final（主节点），这里同样回落到主节点，不报“不可用”。
                snapshot.nodeById[exit.nodeId]?.let { CurrentExit.Node(it) }
                    ?: snapshot.mainNode?.let { CurrentExit.Node(it) }
                    ?: CurrentExit.Unknown
            is RuleExit.Group -> {
                val defaultId = snapshot.groupDefaultNodeId[exit.groupId]
                snapshot.nodeById[defaultId]?.let { CurrentExit.Node(it) }
                    ?: snapshot.mainNode?.let { CurrentExit.Node(it) }
                    ?: CurrentExit.Unknown
            }
        }
    }

    /**
     * 按 8 条指定情形（+ 4 条补充）拼一行推荐文案。
     *
     * 优先级：分组无节点 > 无推荐节点（没测过 / 都不可用）> 直连 > 拦截 >
     * 当前出口未知 > 当前节点不可用 > 已是最优 / 有更优。
     * 当前出口节点若在别的分组，用它自己的延迟比：不比组内最优差时不
     * 推荐更差的节点，报“当前已是延迟最低”。
     */
    fun formatRecommendation(
        nodes: List<NodeInfo>,
        recommended: NodeInfo?,
        current: CurrentExit,
        getString: (Int, Array<out Any>) -> String,
    ): Recommendation {
        if (nodes.isEmpty()) {
            return Recommendation(
                RecommendKind.NO_NODES,
                getString(R.string.app_recommend_no_nodes, emptyArray()),
                null,
            )
        }
        if (recommended == null) {
            return if (hasAnyTestedFailed(nodes)) {
                Recommendation(
                    RecommendKind.ALL_UNAVAILABLE,
                    getString(R.string.app_recommend_all_unavailable, emptyArray()),
                    null,
                )
            } else {
                Recommendation(
                    RecommendKind.NO_SPEED_DATA,
                    getString(R.string.app_recommend_no_speed_data, emptyArray()),
                    null,
                )
            }
        }
        val args = arrayOf<Any>("", 0, recommended.displayName, recommended.ping)
        when (current) {
            is CurrentExit.Direct -> {
                val resId = when (current.reason) {
                    DirectReason.NOT_IN_TUNNEL_BYPASS -> R.string.app_recommend_direct_bypass
                    DirectReason.NOT_IN_TUNNEL_PROXY -> R.string.app_recommend_direct_proxy
                    DirectReason.RULE_DIRECT -> R.string.app_recommend_direct_rule
                    DirectReason.GLOBAL_DIRECT -> R.string.app_recommend_direct_global
                }
                return Recommendation(
                    RecommendKind.DIRECT,
                    getString(resId, args),
                    recommended,
                )
            }
            CurrentExit.Blocked -> return Recommendation(
                RecommendKind.BLOCKED,
                getString(R.string.app_recommend_blocked, args),
                recommended,
            )
            CurrentExit.Unknown -> return Recommendation(
                RecommendKind.UNKNOWN_CURRENT,
                getString(R.string.app_recommend_unknown_current, args),
                recommended,
            )
            is CurrentExit.Node -> {
                val node = current.node
                if (!node.isUsable) {
                    return Recommendation(
                        RecommendKind.CURRENT_UNAVAILABLE,
                        getString(R.string.app_recommend_current_unavailable, args),
                        recommended,
                    )
                }
                args[0] = node.displayName
                args[1] = node.ping
                if (node.id == recommended.id || node.ping <= recommended.ping) {
                    return Recommendation(
                        RecommendKind.ALREADY_BEST,
                        getString(R.string.app_recommend_already_best, args),
                        recommended,
                    )
                }
                return Recommendation(
                    RecommendKind.BETTER,
                    getString(R.string.app_recommend_better, args),
                    recommended,
                )
            }
        }
    }

    /**
     * 一个应用的完整推荐文案：先算当前出口，再按情形拼行。调用方
     * （AppManagerActivity）只传内存快照与现读的开关态，不查库；
     * getString 由调用方传（Activity.getString），本文件没有 Context。
     */
    fun recommendationText(
        packageName: String,
        inTunnel: Boolean,
        snapshot: Snapshot,
        bypass: Boolean,
        routeMode: Int,
        getString: (Int, Array<out Any>) -> String,
    ): String {
        val current = resolveCurrentExit(packageName, inTunnel, snapshot, bypass, routeMode)
        return formatRecommendation(snapshot.nodes, snapshot.recommended, current, getString).text
    }
}
