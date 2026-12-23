package light.rift.bg

import android.net.NetworkCapabilities
import light.rift.RiftApp

/**
 * 298：批量测速「未知」态的网络判据。测速失败时分不清是节点
 * 死了还是手机没网/切网，旧逻辑一律标不可用，进电梯测一轮
 * 好节点全标红、「清理不可用」还会误删。判据只认物理网络
 * 状态，不发额外探针流量：
 * - 没有带 INTERNET 的物理网络（断网）→ 未知；
 * - 物理网络未 VALIDATED（门户/连上 Wi-Fi 但无外网）→ 未知；
 * - 测速开始后物理网络句柄集合变了（切网）→ 本轮失败全
 *   未知，成功照常记成功；
 * - 同一物理网络且已验证 → 失败是节点的问题，照常标不可用。
 * 不确定一律偏未知，宁可漏判死节点，不误杀活节点。
 */
object TestNetworkGuard {

    /** 一次物理网络快照。handles 为带 INTERNET 的非 VPN 网络句柄。 */
    data class Snapshot(
        val handles: Set<Long>,
        val hasValidated: Boolean,
    )

    /** 失败是否疑似网络问题（应标未知而非不可用）。纯判定可单测。 */
    fun networkSuspect(start: Snapshot, now: Snapshot): Boolean =
        now.handles.isEmpty() ||
            !now.hasValidated ||
            now.handles != start.handles

    /** 当前物理网络快照；VPN 网络不算（它恒在、且不代表外网通）。
     * 读不到就返回疑似快照（偏未知），绝不抛异常卡死测速轮次。 */
    fun capture(): Snapshot = runCatching { captureInternal() }
        .getOrDefault(Snapshot(emptySet(), false))

    private fun captureInternal(): Snapshot {
        val cm = RiftApp.connectivity
        val handles = HashSet<Long>()
        var validated = false
        for (network in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(network) ?: continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                continue
            }
            handles.add(network.networkHandle)
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                validated = true
            }
        }
        return Snapshot(handles, validated)
    }
}
