package light.rift.ui

/**
 * 节点列表状态筛选（250）。status 口径与测速落盘一致：
 * 0 未测、1 可用、2/3 失败（超时/不可用）。纯逻辑可单测，
 * adapter 只负责把筛选与文本查询叠加到可视 id 表。
 */
enum class NodeStatusFilter {
    ALL, AVAILABLE, FAILED, UNTESTED;

    fun matches(status: Int): Boolean = when (this) {
        ALL -> true
        AVAILABLE -> status == 1
        FAILED -> status != 0 && status != 1
        UNTESTED -> status == 0
    }

    companion object {
        /** 「只重测失败」的入选口径与 FAILED 筛选同一把尺子。 */
        fun isFailed(status: Int): Boolean = FAILED.matches(status)

        /**
         * 251：筛选行「测速后出现」——本组有任一测速结果
         * （status 非未测）才显示；筛选激活时保持显示，避免
         * 筛到空结果时行消失、用户无从切回全部。清理测试
         * 结果时调用方先重置筛选为 ALL，行随之收起。
         */
        fun shouldShowChips(statuses: Collection<Int>, filter: NodeStatusFilter): Boolean =
            filter != ALL || statuses.any { it != 0 }
    }
}

/**
 * 251：吞吐测速排序口径。测过速度（downloadSpeed>0）的按速度
 * 降序在前，未测/失败（0）沉底保持原相对顺序（稳定排序）。
 * 只排展示顺序，不动 userOrder、不自动切换节点。
 */
object SpeedSort {
    fun <T> sorted(items: List<T>, speedOf: (T) -> Long): List<T> =
        items.sortedWith(
            compareByDescending<T> { speedOf(it) > 0 }
                .thenByDescending { speedOf(it) }
        )

    /** 吞吐测速入选：只测延迟可用（status==1）的节点。 */
    fun isThroughputCandidate(status: Int): Boolean = status == 1
}
