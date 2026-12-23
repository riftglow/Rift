package light.rift.ui

/**
 * 节点测速状态口径。status 与测速落盘一致：
 * 0 未测、1 可用、2/3 失败（超时/不可用）、4 未知（298：
 * 测速时断网/切网，分不清节点死活，不标红、不参与清理）。
 * 纯逻辑可单测。
 */
object NodeFilter {
    /** 未知态 status 值（断网/切网时测速失败）。 */
    const val STATUS_UNKNOWN = 4

    /** 「只重测失败」与「清理不可用」的入选口径：确凿失败。
     * 未知（4）不算失败——没证据证明节点死了，不许清理误删。 */
    fun isFailed(status: Int): Boolean = status == 2 || status == 3

    /** 未知态：测过但网络不可靠，结果作废待重测。 */
    fun isUnknown(status: Int): Boolean = status == STATUS_UNKNOWN

    /** 「只重测失败」入选：确凿失败 + 未知（网络回来后捞回重测）。 */
    fun isRetestable(status: Int): Boolean = isFailed(status) || isUnknown(status)
}

/**
 * 251：吞吐测速排序口径。只有延迟可用（status==1）且测过速度
 * （downloadSpeed>0）的节点才参与速度排名，按速度降序在前；
 * 其余（未测/延迟失败/吞吐失败，含残留旧速度的失败节点）沉底
 * 保持原相对顺序（稳定排序）。只排展示顺序，不动 userOrder、
 * 不自动切换节点。
 */
object SpeedSort {
    fun <T> sorted(items: List<T>, statusOf: (T) -> Int, speedOf: (T) -> Long): List<T> =
        items.sortedWith(
            compareByDescending<T> { isRanked(statusOf(it), speedOf(it)) }
                .thenByDescending { if (isRanked(statusOf(it), speedOf(it))) speedOf(it) else 0L }
        )

    /** 参与速度排名：延迟可用且有速度，缺一不可。 */
    fun isRanked(status: Int, downloadSpeed: Long): Boolean =
        status == 1 && downloadSpeed > 0

    /** 吞吐测速入选：只测延迟可用（status==1）的节点。 */
    fun isThroughputCandidate(status: Int): Boolean = status == 1
}

/**
 * 251 审核修复：吞吐测速的流量预算口径（纯逻辑可单测）。
 *
 * 单节点封顶走设置（默认 5MB），整轮再加一道总量上限：逐个测
 * 之前先按「已消耗 + 单节点封顶」预留，预留不下就不开下一个，
 * 保证整轮实际下载不超过上限（失败节点拿不到实际字节数，
 * 调用方按单节点封顶全额计入消耗，宁可早停不超支）。
 */
object ThroughputBudget {

    /** 整轮总量上限（MB）。默认单节点 5MB 时约够测 60 个节点。 */
    const val TOTAL_CAP_MB = 300

    /** 确认弹窗报的合计估算：N 个节点 × 单节点封顶。 */
    fun estimateTotalMB(nodeCount: Int, perNodeMB: Int): Long =
        nodeCount.toLong() * perNodeMB.toLong()

    /** 实际最多消耗：估算与整轮上限取小。 */
    fun effectiveTotalMB(nodeCount: Int, perNodeMB: Int): Long =
        minOf(estimateTotalMB(nodeCount, perNodeMB), TOTAL_CAP_MB.toLong())

    /**
     * 免确认条件：WiFi 且系统标记非计量（NOT_METERED）。
     * 计量 WiFi（热点/限量宽带）、移动数据、无网络一律先确认。
     */
    fun needsConfirmation(isWifi: Boolean, isNotMetered: Boolean): Boolean =
        !(isWifi && isNotMetered)

    /**
     * 还能不能开下一个节点：已消耗 + 单节点封顶不超过整轮上限。
     * consumedBytes 为 0 时恒可开（单节点封顶大于上限的极端设置
     * 也至少测一个，不至于整轮测不了）。
     */
    fun canStartNext(consumedBytes: Long, perNodeCapBytes: Long, totalCapBytes: Long): Boolean =
        consumedBytes <= 0L || consumedBytes + perNodeCapBytes <= totalCapBytes

    /** 吞吐成功判定：零字节/零速度是失败，不许清 error 冒充成功。 */
    fun isSuccess(bytes: Long, bytesPerSecond: Long): Boolean =
        bytes > 0 && bytesPerSecond > 0
}
