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
