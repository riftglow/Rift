package light.rift.ui.profile

/**
 * 链设置图形化（2026-12-21）纯逻辑：旧链 proxies 列表与两段单选
 * （前置/落地）之间的映射、保存校验与环检测。数据层零改动，
 * 落盘仍是 ChainBean.proxies = [前置id, 落地id]。
 */
object ChainSelection {

    sealed interface Mode {
        /** 两段图形化编辑；任一段可为 null（未选）。 */
        data class TwoSegment(val frontId: Long?, val landingId: Long?) : Mode

        /** 旧多跳链（>2 跳）：只读呈现，保存原样保留，不静默截断。 */
        data class MultiHop(val memberIds: List<Long>) : Mode
    }

    enum class Validation {
        OK,
        MISSING_FRONT,
        MISSING_LANDING,
        MISSING_BOTH,
        SAME_NODE,
        CIRCULAR,
    }

    /** 选中态的即时问题（加载旧链/转两段时明示，不等保存才拦）。 */
    enum class SelectionIssue {
        FRONT_DELETED,
        LANDING_DELETED,
        SAME_NODE,
        FRONT_CIRCULAR,
        LANDING_CIRCULAR,
    }

    /** 2 跳映射两段；1 跳前置预填、落地待选；空两段待选；>2 跳只读。 */
    fun fromProxies(proxies: List<Long>): Mode = when {
        proxies.size > 2 -> Mode.MultiHop(proxies.toList())
        proxies.size == 2 -> Mode.TwoSegment(proxies[0], proxies[1])
        proxies.size == 1 -> Mode.TwoSegment(proxies[0], null)
        else -> Mode.TwoSegment(null, null)
    }

    /** 多跳转两段：取首跳作前置、末跳作落地，中间跳丢弃（调用方先明示确认）。 */
    fun convertMultiHop(memberIds: List<Long>): Mode.TwoSegment =
        Mode.TwoSegment(memberIds.firstOrNull(), memberIds.lastOrNull())

    /**
     * 点选一段：点另一区已选节点自动交换两段（A 前置 B 落地时点
     * 前置区 B，变 B 前置 A 落地；另一段为空时交换即把该节点挪到
     * 本区、另一区变未选）。同区重复点已选返回 null（无变化，
     * 调用方不置 dirty）。其余正常选中本区。
     */
    fun select(two: Mode.TwoSegment, front: Boolean, id: Long): Mode.TwoSegment? {
        val ownId = if (front) two.frontId else two.landingId
        if (id == ownId) return null
        val otherId = if (front) two.landingId else two.frontId
        return when {
            id == otherId -> Mode.TwoSegment(two.landingId, two.frontId)
            front -> two.copy(frontId = id)
            else -> two.copy(landingId = id)
        }
    }

    /**
     * 选中态即时问题清单：成员已删、首=末、含环。[exists] 判断
     * 节点是否还在，[isCircular] 判断候选是否成环。未选（null）
     * 本身不是问题（1 跳旧链落地待选、空链待选都合法呈现）。
     */
    fun selectionIssues(
        frontId: Long?,
        landingId: Long?,
        exists: (Long) -> Boolean,
        isCircular: (Long) -> Boolean,
    ): List<SelectionIssue> = buildList {
        if (frontId != null && !exists(frontId)) add(SelectionIssue.FRONT_DELETED)
        if (landingId != null && !exists(landingId)) add(SelectionIssue.LANDING_DELETED)
        if (frontId != null && frontId == landingId && exists(frontId)) {
            add(SelectionIssue.SAME_NODE)
        }
        if (frontId != null && exists(frontId) && isCircular(frontId)) {
            add(SelectionIssue.FRONT_CIRCULAR)
        }
        if (landingId != null && exists(landingId) && isCircular(landingId)) {
            add(SelectionIssue.LANDING_CIRCULAR)
        }
    }

    /** 转两段后的即时问题：按首跳=前置、末跳=落地判定。 */
    fun convertIssues(
        memberIds: List<Long>,
        exists: (Long) -> Boolean,
        isCircular: (Long) -> Boolean,
    ): List<SelectionIssue> =
        selectionIssues(memberIds.firstOrNull(), memberIds.lastOrNull(), exists, isCircular)

    /**
     * 保存校验。[isCircular] 判断候选节点是否成环（候选是链且包含
     * 当前编辑的链，或候选就是当前链本身）。
     */
    fun validate(
        frontId: Long?,
        landingId: Long?,
        isCircular: (Long) -> Boolean,
    ): Validation = when {
        frontId == null && landingId == null -> Validation.MISSING_BOTH
        frontId == null -> Validation.MISSING_FRONT
        landingId == null -> Validation.MISSING_LANDING
        frontId == landingId -> Validation.SAME_NODE
        isCircular(frontId) || isCircular(landingId) -> Validation.CIRCULAR
        else -> Validation.OK
    }

    /**
     * 保存校验（带旧链只改名放行）：已有链的选中态与原链成员完全
     * 一致（没改成员）时允许保存——旧 1 跳/空链只改名不强制补落地，
     * 旧非法态（首=末/含环）只改名也不拦（加载时已明示）。改了
     * 成员、或新建链，一律按两段校验。
     */
    fun validateForSave(
        two: Mode.TwoSegment,
        initialProxies: List<Long>,
        isExisting: Boolean,
        isCircular: (Long) -> Boolean,
    ): Validation {
        if (isExisting && serializeProxies(two) == initialProxies) {
            return Validation.OK
        }
        return validate(two.frontId, two.landingId, isCircular)
    }

    /**
     * 旋转保存选中态的时机：数据加载完成前 mode 还是默认空两段
     * （尚未按 initialProxies 映射），存了会让重建后误以为已恢复、
     * 选中变空——此时不存，重建后 loadData 按 initialProxies 映射。
     * 已从保存状态恢复的 mode（旋转后重载途中再旋转）是可信选中
     * 态（含用户改动），照存不丢。
     */
    fun shouldPersistMode(dataLoaded: Boolean, modeRestored: Boolean): Boolean =
        dataLoaded || modeRestored

    /** 落盘列表：多跳原样返回；两段按 [前置, 落地]（校验通过后调用）。 */
    fun serializeProxies(mode: Mode): List<Long> = when (mode) {
        is Mode.MultiHop -> mode.memberIds.toList()
        is Mode.TwoSegment -> listOfNotNull(mode.frontId, mode.landingId)
    }

    /**
     * 环检测：候选链 [candidateId] 的成员树里是否包含 [targetId]
     * （当前编辑的链）。[membersOf] 只对链节点返回成员 id 列表，
     * 普通节点返回 null。visited 防已有环数据死循环。
     */
    fun chainContains(
        candidateId: Long,
        targetId: Long,
        membersOf: (Long) -> List<Long>?,
    ): Boolean {
        if (targetId == 0L) return false
        if (candidateId == targetId) return true
        val visited = HashSet<Long>()
        val stack = ArrayDeque<Long>()
        stack.addLast(candidateId)
        while (stack.isNotEmpty()) {
            val current = stack.removeLast()
            if (!visited.add(current)) continue
            val members = membersOf(current) ?: continue
            for (member in members) {
                if (member == targetId) return true
                if (member !in visited) stack.addLast(member)
            }
        }
        return false
    }

    /**
     * 新建链默认名是否可自动预填：用户没手动改过名，且当前名为空
     * 或正是上次自动填的名字（落地换了跟着换）。
     */
    fun shouldAutoName(
        currentName: String?,
        userEditedName: Boolean,
        lastAutoName: String?,
    ): Boolean {
        if (userEditedName) return false
        return currentName.isNullOrBlank() || currentName == lastAutoName
    }
}
