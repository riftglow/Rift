package light.rift.aidl

import android.os.Parcelable
import kotlinx.parcelize.Parcelize

/**
 * Speed snapshot handed from the background service to the UI.
 *
 * Rates are bytes per second; totals are bytes for the current session.
 * The "bypass" outbound is deliberately excluded from the totals.
 *
 * Field order is part of the parcel layout — do not reorder.
 */
@Parcelize
data class SpeedDisplayData(
    var txRateProxy: Long = 0L,
    var rxRateProxy: Long = 0L,
    var txRateDirect: Long = 0L,
    var rxRateDirect: Long = 0L,
    var txTotal: Long = 0L,
    var rxTotal: Long = 0L,
    // -131 D2：主代理当前实际走的成员 tag（failover 组由核心按 3m 探活
    // 自动切，UI 靠它显示真实出口节点）。selector/单节点时就是当前
    // 选中成员的 tag。只追加在末尾，不可改已有字段顺序。
    var activeOutboundTag: String? = null,
) : Parcelable
