package light.rift.bg

/**
 * 切网无感重建的纯判定（307）：默认（底层）网络变化时决定要不要
 * 全量重建核心、等多久再建。只关连接（ResetNetwork）救不回绑死
 * 旧接口的 Hy2/UDP 会话——WiFi↔移动切换后必须手动重启才活，
 * 与长息屏唤醒同一类死状态，走 reload(force=true) 同一条路。
 *
 * 判定口径：
 * - 首次见到网络只记基线，不重建（启动/reload 后重新注册监听
 *   都会先收到当前网络，靠这条防自触发循环）；
 * - 网络句柄或接口名任一变化 = 切网；同网络的能力变化回调
 *   （onCapabilitiesChanged 经 update 转发）不算；
 * - 默认网络丢失后回来（哪怕同一句柄）也算切网：丢失期间旧
 *   会话已死，回来不重建就一直假死；
 * - 防抖：切网瞬间回调成串（lost→available→capabilities），
 *   返回的延迟让调用方取消旧任务、只建最后一次；
 * - 防循环/防抖动：两次自动重建至少间隔 [MIN_INTERVAL_MS]，
 *   WiFi/移动来回跳时后面的重建被推迟而不是丢弃，最终落在
 *   最新网络上。
 *
 * 线程：调用方串行调用（DefaultNetworkListener actor 线程）；
 * [markReloaded] 在重建真正触发时由主线程调用，两处只共享
 * 一个 Long 时间戳，竞态最坏是间隔算偏一点，不影响正确性。
 */
class NetworkSwitchTracker {

    private var baselineHandle: Long? = null
    private var baselineInterface: String? = null
    private var lost = false

    @Volatile
    private var lastReloadAtMs: Long = Long.MIN_VALUE / 2

    /**
     * 收到一个默认网络。返回需要重建时应等待的毫秒数
     * （防抖 + 最小间隔），不需要重建返回 null。
     */
    @Synchronized
    fun onNetwork(handle: Long, interfaceName: String?, nowMs: Long): Long? {
        val oldHandle = baselineHandle
        val oldInterface = baselineInterface
        baselineHandle = handle
        baselineInterface = interfaceName
        if (oldHandle == null) {
            lost = false
            return null
        }
        val changed = lost || oldHandle != handle || oldInterface != interfaceName
        lost = false
        if (!changed) return null
        val cooldown = lastReloadAtMs + MIN_INTERVAL_MS - nowMs
        return maxOf(DEBOUNCE_MS, cooldown)
    }

    /** 默认网络丢失：只记状态，等新网络回来再判定，不当场重建。 */
    @Synchronized
    fun onLost() {
        if (baselineHandle != null) lost = true
    }

    /** 自动重建真正执行时调用，起算最小间隔。 */
    @Synchronized
    fun markReloaded(nowMs: Long) {
        lastReloadAtMs = nowMs
    }

    /**
     * 真停止时重置基线（312 审核）：服务实例被绑定不销毁时
     * tracker 跨停启存活，旧基线会让换网后新启动刚连上又
     * 被判切网多建一次；lost 残留同理。重置后首个网络只
     * 记基线。冷却时间保留，防停启抖动连环重建。
     */
    @Synchronized
    fun reset() {
        baselineHandle = null
        baselineInterface = null
        lost = false
    }

    companion object {
        /** 切网回调成串到达，等网络落定再建。 */
        const val DEBOUNCE_MS = 1_500L

        /** 两次自动重建的最小间隔，防 WiFi/移动抖动连环重建。 */
        const val MIN_INTERVAL_MS = 15_000L
    }
}
