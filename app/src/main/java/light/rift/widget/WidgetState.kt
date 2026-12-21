package light.rift.widget

/**
 * 桌面小部件的纯逻辑（2026-12-21）：状态归类、开关动作、节点名与
 * 延时显示规则。刻意不依赖 Android / BaseService，单测直接跑；
 * provider 负责把 binder 的 BaseService.State 映射进来、把结果
 * 画成 RemoteViews。
 *
 * 规则与现有入口对齐，不自创一套：
 * - 开关动作同 TileService / QuickToggleShortcut：canStop
 *   （Connecting/Connected）停、Stopped 启、Stopping 等它落定。
 * - 延时只在已连接且测过（ping > 0）时显示，同首页状态卡；
 *   未连接时旧 ping 不冒充当前延时。
 * - 延时分档同状态卡：<200 好、<=400 中、>400 差。
 */
enum class WidgetConnState {
    CONNECTED, CONNECTING, STOPPING, DISCONNECTED, UNKNOWN,
}

enum class WidgetToggleAction {
    START, STOP, WAIT, OPEN_APP,
}

enum class WidgetPingLevel {
    NONE, GOOD, OK, BAD,
}

object WidgetState {

    /** binder getProfileName() 在无 proxy 时的占位值（BaseService.Binder）。 */
    const val IDLE_PROFILE_NAME = "Idle"

    /**
     * 点电源键做什么。hasProfile=false（没选节点）时不硬启服务：
     * 开应用让用户选，与首页 profile_empty 明示同一口径；
     * 状态未知（binder 没连上）也开应用，不盲目启停。
     */
    fun toggleAction(state: WidgetConnState, hasProfile: Boolean): WidgetToggleAction =
        when (state) {
            WidgetConnState.CONNECTED, WidgetConnState.CONNECTING -> WidgetToggleAction.STOP
            WidgetConnState.DISCONNECTED ->
                if (hasProfile) WidgetToggleAction.START else WidgetToggleAction.OPEN_APP
            WidgetConnState.STOPPING -> WidgetToggleAction.WAIT
            WidgetConnState.UNKNOWN -> WidgetToggleAction.OPEN_APP
        }

    /** 电源键是否呈“开”样：连接中也算开（点它就是停）。 */
    fun powerOn(state: WidgetConnState): Boolean =
        state == WidgetConnState.CONNECTED || state == WidgetConnState.CONNECTING

    /**
     * 显示哪个节点名。已连接/连接中以 binder 的实际在跑节点为准
     * （selector 切换后 displayProfileName 跟过去）；未连接显示
     * 当前选中节点（点开关将连的那个）。都没有返回 null，
     * provider 显示“未选择节点”。
     */
    fun displayNodeName(
        state: WidgetConnState,
        binderProfileName: String?,
        selectedName: String?,
    ): String? {
        val binderName = binderProfileName?.trim()
            ?.takeIf { it.isNotEmpty() && it != IDLE_PROFILE_NAME }
        return when (state) {
            WidgetConnState.CONNECTED, WidgetConnState.CONNECTING ->
                binderName ?: selectedName?.trim()?.takeIf { it.isNotEmpty() }
            else -> selectedName?.trim()?.takeIf { it.isNotEmpty() } ?: binderName
        }
    }

    /**
     * 选中节点的 ping 能不能挂在当前显示的节点名下。selector
     * 在核心侧切到别的成员、而 UI 进程不在场时 selectedProxy
     * 没跟上，此时 binder 名与选中节点名对不上——宁可不显示
     * 延时，也不把 A 节点的延时挂到 B 节点名下。
     * candidateNames 是选中节点的 displayName 与 genTitle
     * （带分组前缀）两种写法，任一命中即同一节点。
     */
    fun pingBelongsToShownNode(
        binderProfileName: String?,
        candidateNames: Collection<String>,
    ): Boolean {
        val binderName = binderProfileName?.trim()
            ?.takeIf { it.isNotEmpty() && it != IDLE_PROFILE_NAME }
            ?: return true // binder 没给名字，显示的是选中节点本身
        return candidateNames.any { it.trim() == binderName }
    }

    /** 延时文案：只在已连接且 ping > 0 时给，其余 null（隐藏）。 */
    fun pingText(state: WidgetConnState, ping: Int): String? =
        if (state == WidgetConnState.CONNECTED && ping > 0) "$ping ms" else null

    fun pingLevel(ping: Int): WidgetPingLevel = when {
        ping <= 0 -> WidgetPingLevel.NONE
        ping < 200 -> WidgetPingLevel.GOOD
        ping <= 400 -> WidgetPingLevel.OK
        else -> WidgetPingLevel.BAD
    }

    /**
     * 失败原因行：只在未连接且有持久化错误时显示（同首页状态卡
     * 235 的口径）；连接中/已连接时服务侧已清错，不显示旧账。
     */
    fun errorLine(state: WidgetConnState, lastError: String?): String? =
        if (state == WidgetConnState.DISCONNECTED) {
            lastError?.trim()?.takeIf { it.isNotEmpty() }
        } else {
            null
        }
}
