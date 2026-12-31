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
 * - 延时数值只在已连接且测过（status=1、ping > 0）时显示；
 *   未连接时旧 ping 不冒充当前延时，胶囊落中性无数据档。
 * - 延时分档（2026-12-21 用户定，异于状态卡的 200/400）：
 *   <250 流畅、250–500 一般、>500 或测速失败（status 2/3，
 *   含解析失败/拒绝连接，不全是超时）高延迟、未测/断开无数据。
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

/** 分流模式标签（2026-12-21）：与 DataStore.routeMode 同口径。 */
enum class WidgetRouteMode {
    RULE, GLOBAL, DIRECT,
}

/** 小部件布局（2026-12-27 加条形与 2x1 专用）：宽 4x2 /
 * 紧凑 2x2 / 条形 4x1 / 迷你 2x1（条形高 + 窄宽）。 */
enum class WidgetLayout {
    WIDE, COMPACT, BAR, MINI,
}

/** 速度帧处置（348 M7）：局部更新 / 转全量 / 丢弃。 */
enum class WidgetSpeedAction {
    PARTIAL, FULL_REFRESH, SKIP,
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

    /**
     * 延时文案：只在已连接且最近测速可用（status=1、ping > 0）
     * 时给数值；失败/未测/断开返回 null，provider 分别显
     * 「不可用」与中性「— ms」，旧 ping 不冒充当前延时。
     * status 口径同节点列表：0 未测、1 可用、2/3 失败（2 是
     * 测速错误、3 是友好化后的失败，含解析失败/拒绝，不全是
     * 超时，故标签用「不可用」不写「超时」）。
     */
    fun pingText(state: WidgetConnState, ping: Int, status: Int): String? =
        if (state == WidgetConnState.CONNECTED && status == 1 && ping > 0) {
            "$ping ms"
        } else {
            null
        }

    /**
     * 已连接且最近测速失败（status 2/3）：胶囊显「不可用」走
     * 高延迟档。函数名沿用旧称（单测在引用），语义是测速失败、
     * 不只是超时。
     */
    fun pingTimedOut(state: WidgetConnState, status: Int): Boolean =
        state == WidgetConnState.CONNECTED && (status == 2 || status == 3)

    fun pingLevel(state: WidgetConnState, ping: Int, status: Int): WidgetPingLevel = when {
        pingTimedOut(state, status) -> WidgetPingLevel.BAD
        state != WidgetConnState.CONNECTED || status != 1 || ping <= 0 ->
            WidgetPingLevel.NONE
        ping < 250 -> WidgetPingLevel.GOOD
        ping <= 500 -> WidgetPingLevel.OK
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

    /**
     * H5：小部件该按哪个节点 id 取名/延时。已连接/连接中以 binder
     * getProfileId() 报的实际成员为准（failover/balancer/urltest
     * 核心自动切成员时 selectedProxy 不动，只看选中节点会显示错
     * 节点）；binder 没给 id（0，旧 :bg 无此方法/核心未起）回落
     * 选中节点。未连接显示选中节点（点开关将连的那个）。
     */
    fun shownProfileId(
        state: WidgetConnState,
        binderProfileId: Long,
        selectedId: Long,
    ): Long = when (state) {
        WidgetConnState.CONNECTED, WidgetConnState.CONNECTING ->
            if (binderProfileId > 0L) binderProfileId else selectedId
        else -> selectedId
    }

    /**
     * routeMode 存值 → 标签。1=全局、2=直连、其余（含默认 0 与
     * 损坏值）=规则，与 ConfigBuilder 的判定一致——核心实际就
     * 按规则跑，标签如实报，不另造“未知模式”。
     */
    fun routeMode(mode: Int): WidgetRouteMode = when (mode) {
        1 -> WidgetRouteMode.GLOBAL
        2 -> WidgetRouteMode.DIRECT
        else -> WidgetRouteMode.RULE
    }

    /**
     * 协议标签：取显示节点的 displayType()。取不到（无节点/
     * bean 损坏抛错由 provider 兜成 null）或未知类型占位
     * （"Undefined type N"）一律隐藏，不假报协议。
     */
    fun protocolLabel(displayType: String?): String? =
        displayType?.trim()?.takeIf {
            it.isNotEmpty() && !it.startsWith("Undefined type")
        }

    /**
     * 2x1 专用布局的宽度上限（不含）：条形高且宽 < 170dp
     * 走 MINI。170 与旧条形「<170dp 藏延迟胶囊」是同一条
     * 界——旧降级在 2x1 只剩状态点 + 截断节点名 + 电源键、
     * 第二行空着；MINI 第二行摆延时小字 + 状态文案，延时
     * 改常显不再藏。barShowPing 的阈值与本常量同源，改界
     * 两处一起动，不许把 2x1 延时藏回去。
     */
    const val MINI_WIDTH_LIMIT_DP = 170

    /**
     * 布局选择（2026-12-27）：高度先于宽度——1 行高
     * （minHeight < 80dp；条形/迷你内容高约 49-50dp，靠
     * 桌面 1 行格高约 52dp 容纳，40dp 只是 resize 下限、
     * 不保证不裁；2 行约 110dp，80 分界）走条形系：宽
     * < 170dp（2x1）专用迷你布局，其余条形；都不能落进
     * 紧凑布局（66dp 电源键 + 三行在 1 行高里裁字）。
     * 高度够时按旧口径：minWidth < 200dp 紧凑
     * （2 格约 110~180dp、4 格约 250dp+），其余宽。
     * 尺寸未知（0，options 还没给）不猜条形/紧凑/迷你，
     * 回落宽布局同旧行为（宽未知但高已知 1 行仍条形，
     * 不猜迷你），改尺寸回调会按真值重画。
     */
    /**
     * 354 固定四档：每档一个 provider（resizeMode=none、
     * targetCell 定死），布局由 provider 决定、不看尺寸。
     * 唯一例外是旧 provider（现 4x2 档）的存量实例：它们
     * 可能停在旧版拉出的任意跨度，resizeMode=none 后跨度
     * 改不了，若尺寸明显不是 4x2 就按尺寸吸附渲染保画面
     * 不裁；删掉重加即得固定 4x2。新三档实例恒固定布局。
     */
    fun resolveLayout(
        fixed: WidgetLayout,
        legacyInstance: Boolean,
        minWidthDp: Int,
        minHeightDp: Int,
    ): WidgetLayout =
        // 吸附只在明显不是 4x2 时：1 行高或 2 格宽。
        // 名义 4x2 宽可低至 250dp（minWidth 声明值），
        // 不能被 layout() 的 <270 紧凑阈值误吞；旧 3x2
        // 与窄屏新 4x2 尺寸无法区分，一律按宽布局画
        // （协议胶囊 <270 自藏，不裁模式）。
        if (legacyInstance &&
            (minHeightDp in 1 until 80 || minWidthDp in 1 until 200)
        ) {
            layout(minWidthDp, minHeightDp)
        } else {
            fixed
        }

    /** 降级判定用的名义宽度：options 没给（0）时按档位
     *  典型宽（4 格约 300dp、2 格约 150dp），不误藏。 */
    fun nominalWidthDp(layout: WidgetLayout, minWidthDp: Int): Int =
        if (minWidthDp > 0) minWidthDp else when (layout) {
            WidgetLayout.WIDE, WidgetLayout.BAR -> 300
            WidgetLayout.COMPACT, WidgetLayout.MINI -> 150
        }

    fun layout(minWidthDp: Int, minHeightDp: Int): WidgetLayout = when {
        // 352 固定四档吸附：中间尺寸落最近档。1 行高：
        // <200dp（2x1）迷你，其余（3x1/4x1）条形降级；
        // 2 行高：<270dp（2x2/3x2）紧凑居中，其余
        // （4x2）宽。3x2 不再套宽布局出空胶囊/速度折行。
        minHeightDp in 1 until 80 ->
            if (minWidthDp in 1 until 200) {
                WidgetLayout.MINI
            } else {
                WidgetLayout.BAR
            }
        minWidthDp in 1 until 270 -> WidgetLayout.COMPACT
        else -> WidgetLayout.WIDE
    }

    /**
     * 条形窄宽降级（2026-12-27）：RemoteViews 无响应式，
     * provider 按 minWidth 设 visibility，逐档让位：
     * 353：协议移第一行，第二行典型占用约 215dp、信息列
     * =总宽-71dp，总宽 >=286dp 上下行完整（4x1 约 300dp
     * 在内）；286 以下藏 ↑ 保 ↓ 读全，不显半截。
     * < 170dp 不再是条形降级档——那是 2x1，改走 MINI
     * 专用布局（节点名一行 + 第二行延时小字与状态文案，
     * 电源键 34dp），延时常显；barShowPing 只剩条形侧
     * 的守卫（条形宽恒 >= 170dp，实际恒显），阈值与
     * MINI_WIDTH_LIMIT_DP 同源对齐。电源键永不隐藏。
     * 宽度未知（0）按 4 格满宽全显，不误藏。
     */
    fun barShowUpSpeed(minWidthDp: Int): Boolean =
        minWidthDp <= 0 || minWidthDp >= 286

    /** 条形协议胶囊（353 移第一行）：<260dp 藏协议保节点名+延时。 */
    fun barShowProtocol(minWidthDp: Int): Boolean =
        minWidthDp <= 0 || minWidthDp >= 260

    fun barShowMode(minWidthDp: Int): Boolean =
        minWidthDp <= 0 || minWidthDp >= 260

    fun barShowDownSpeed(minWidthDp: Int): Boolean =
        minWidthDp <= 0 || minWidthDp >= 200

    fun barShowStatus(minWidthDp: Int): Boolean =
        minWidthDp <= 0 || minWidthDp >= 200

    fun barShowPing(minWidthDp: Int): Boolean =
        minWidthDp <= 0 || minWidthDp >= MINI_WIDTH_LIMIT_DP

    /** 宽布局协议胶囊（349）：总宽 <270dp 时左列剩余宽不够
     *  协议胶囊成形（只剩 padding 空药丸、模式仍被裁），整颗
     *  藏掉保延时+模式完整；未知宽（<=0）照常显。 */
    fun wideShowProtocol(minWidthDp: Int): Boolean =
        minWidthDp <= 0 || minWidthDp >= 270

    /**
     * 宽布局协议胶囊可用上限（366 修空白模式胶囊）：左列宽
     * = 总宽 - 128（左右 padding 40 + 电源键 72 + 间距 16），
     * 标签行延时胶囊 + 协议（上限 112，完整显示 Shadowsocks）+ 模式胶囊 + 两处
     * 5dp 间距，约 320dp 宽配长协议名（Shadowsocks）时
     * 总和超左列，排最后的模式胶囊被挤到只剩 padding、
     * 字全被 ellipsize 吞掉成空白橙药丸。协议先让位：
     * 按实际总宽与延时/模式胶囊实测宽算协议上限（留 2dp
     * 余量防 1px 挤压），模式恒完整；预算 <40dp 协议
     * 成不了形，返回 null 整颗藏掉。宽度未知（<=0）照
     * 旧口径给满 112，不误藏/误截。
     */
    fun wideProtocolMaxWidthDp(
        totalWidthDp: Int,
        pingPillDp: Int,
        modePillDp: Int,
    ): Int? {
        if (totalWidthDp <= 0) return WIDE_PROTOCOL_MAX_DP
        val budget = totalWidthDp - 128 - pingPillDp - modePillDp - 10 - 2
        return if (budget < 40) null else minOf(WIDE_PROTOCOL_MAX_DP, budget)
    }

    const val WIDE_PROTOCOL_MAX_DP = 112

    /**
     * 当前方向下的小部件尺寸（348 M5）：AppWidget options
     * 的 min/max 不是同一方向的上下限——竖屏尺寸是
     * minWidth × maxHeight、横屏是 maxWidth × minHeight
     * （系统口径）。旧版恒用 minWidth × minHeight，横屏
     * 时拿竖屏宽判布局/降级、竖屏时拿横屏高判条形，
     * 两个方向都可能选错布局。max 为 0（启动器没给）
     * 回落 min，同旧行为。
     */
    fun sizeDp(
        minWidthDp: Int,
        maxWidthDp: Int,
        minHeightDp: Int,
        maxHeightDp: Int,
        landscape: Boolean,
    ): Pair<Int, Int> = if (landscape) {
        (if (maxWidthDp > 0) maxWidthDp else minWidthDp) to minHeightDp
    } else {
        minWidthDp to
            (if (maxHeightDp > 0) maxHeightDp else minHeightDp)
    }

    /**
     * 速度局部更新一帧怎么发（348 M7）：未连接/代次已过期
     * （断开后迟到帧）整帧丢弃；布局与上一帧不一致（改
     * 尺寸/转屏后当前画面还是旧布局）走全量重画，局部
     * 更新套错布局只会静默不生效或刷错 id 集；其余局部
     * 更新。lastLayout 为 null（本会话首帧）按局部更新：
     * 连接/改尺寸的全量 render 已按同一 options 摆好
     * 布局。紧凑布局无速度行由调用方先跳过。
     */
    fun speedFrameAction(
        connected: Boolean,
        generationCurrent: Boolean,
        lastLayout: WidgetLayout?,
        layout: WidgetLayout,
    ): WidgetSpeedAction = when {
        !connected || !generationCurrent -> WidgetSpeedAction.SKIP
        lastLayout != null && lastLayout != layout ->
            WidgetSpeedAction.FULL_REFRESH
        else -> WidgetSpeedAction.PARTIAL
    }

    /**
     * M10 去抖判定：距上次广播已满窗口才立刻发，否则等窗口尾
     * 补发一次（provider 负责排 trailing）。now/last 用单调时钟。
     */
    fun refreshDue(lastBroadcastAt: Long, now: Long, windowMs: Long): Boolean =
        lastBroadcastAt <= 0L || now - lastBroadcastAt >= windowMs
}

/**
 * M12 刷新代次：每个 widget id 一条代次，旧刷新（bind 慢、DB 慢）
 * 落地时若已有更新的刷新启动，旧结果丢弃、不覆盖新画面。按 id
 * 分开记：单 id 改尺寸刷新不能把全量刷新对其它 id 的结果作废。
 * 线程安全（广播主线程发号、Default 线程验号）。
 */
class WidgetRefreshGate {
    private val generations = HashMap<Int, Long>()

    @Synchronized
    fun next(widgetId: Int): Long {
        val gen = (generations[widgetId] ?: 0L) + 1L
        generations[widgetId] = gen
        return gen
    }

    @Synchronized
    fun isCurrent(widgetId: Int, generation: Long): Boolean =
        generations[widgetId] == generation

    @Synchronized
    fun forget(widgetIds: IntArray) {
        for (id in widgetIds) generations.remove(id)
    }
}
