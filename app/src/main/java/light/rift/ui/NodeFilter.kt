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
    }
}
