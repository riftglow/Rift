package light.rift.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.res.ColorStateList
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.SystemClock
import android.provider.OpenableColumns
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
import android.text.format.Formatter
import android.text.style.ForegroundColorSpan
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.widget.PopupMenu
import androidx.appcompat.widget.SearchView
import androidx.appcompat.widget.Toolbar
import androidx.core.net.toUri
import androidx.core.view.isGone
import androidx.core.view.isVisible
import androidx.core.view.size
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceDataStore
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.adapter.FragmentStateAdapter
import androidx.viewpager2.widget.ViewPager2
import light.rift.ktx.RiftAlertDialogBuilder
import light.rift.ktx.withPasswordToggle
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.card.MaterialCardView
import com.google.android.material.tabs.TabLayout
import com.google.android.material.tabs.TabLayoutMediator
import com.google.android.material.progressindicator.CircularProgressIndicator
import com.google.android.material.snackbar.Snackbar
import light.rift.GroupOrder
import light.rift.GroupType
import light.rift.Key
import light.rift.R
import light.rift.RiftApp
import light.rift.aidl.TrafficData
import light.rift.bg.AutoSpeedTest
import light.rift.bg.BaseService
import light.rift.bg.CoreDnsResolver
import light.rift.bg.TcpDialer
import light.rift.bg.TestDnsResolver
import light.rift.bg.TestNetworkGuard
import light.rift.bg.proto.DownloadTest
import light.rift.bg.proto.TestInstance
import light.rift.bg.proto.UrlTest
import light.rift.database.DataStore
import light.rift.database.GroupManager
import light.rift.database.ProfileManager
import light.rift.database.ProxyEntity
import light.rift.database.ProxyGroup
import light.rift.database.RiftDatabase
import light.rift.database.SubscriptionBean
import light.rift.database.TrafficStatsStore
import light.rift.database.preference.OnPreferenceDataStoreChangeListener
import light.rift.databinding.LayoutProfileListBinding
import light.rift.databinding.LayoutProgressListBinding
import light.rift.fmt.AbstractBean
import light.rift.fmt.toUniversalLink
import light.rift.group.GroupUpdater
import light.rift.group.RawUpdater
import light.rift.ktx.FixedLinearLayoutManager
import light.rift.ktx.FrontLink
import light.rift.ktx.Logs
import light.rift.ktx.frontKeyByBean
import light.rift.ktx.SubscriptionFoundException
import light.rift.ktx.alert
import light.rift.ktx.app
import light.rift.ktx.dp2px
import light.rift.ktx.getColorAttr
import light.rift.ktx.getColour
import light.rift.ktx.isIpAddress
import light.rift.ktx.isValidDnsServerAddress
import light.rift.ktx.onMainDispatcher
import light.rift.ktx.readableMessage
import light.rift.ktx.runOnDefaultDispatcher
import light.rift.ktx.runOnLifecycleDispatcher
import light.rift.ktx.runOnMainDispatcher
import light.rift.ktx.scrollTo
import light.rift.ktx.showAllowingStateLoss
import light.rift.ktx.snackbar
import light.rift.ktx.startFilesForResult
import light.rift.ktx.tryToShow
import light.rift.ui.profile.ChainSettingsActivity
import light.rift.ui.profile.HttpSettingsActivity
import light.rift.ui.profile.HysteriaSettingsActivity
import light.rift.ui.profile.SSHSettingsActivity
import light.rift.ui.profile.ShadowsocksSettingsActivity
import light.rift.ui.profile.SnellSettingsActivity
import light.rift.ui.profile.MasqueSettingsActivity
import light.rift.ui.profile.NaiveSettingsActivity
import light.rift.ui.profile.SudokuSettingsActivity
import light.rift.ui.profile.SocksSettingsActivity
import light.rift.ui.profile.TrojanSettingsActivity
import light.rift.ui.profile.TuicSettingsActivity
import light.rift.ui.profile.VMessSettingsActivity
import light.rift.widget.PowerButton
import light.rift.widget.ProfileCardView
import light.rift.widget.QRCodeDialog
import light.rift.widget.RiftWidgetProvider
import light.rift.widget.SparklineView
import light.rift.widget.UndoSnackbarManager
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import light.rift.core.Protocols
import light.rift.core.Protocols.getProtocolColor
import light.rift.core.proxy.anytls.AnyTLSSettingsActivity
import light.rift.core.proxy.config.ConfigSettingActivity
import light.rift.core.proxy.shadowtls.ShadowTLSSettingsActivity
import light.rift.core.ui.ConnectionTestNotification
import light.rift.core.utils.toBytesString
import okhttp3.internal.closeQuietly
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipInputStream

// -145：状态卡 / 列表高亮要显示的节点 id。failover 分组且 MainActivity 已算出
// 当前成员时用成员 id，否则用选中节点。顶层函数：ConfigurationHolder 在
// GroupFragment 里，GroupFragment 是静态嵌套类（无 inner），Holder 够不着
// ConfigurationFragment 的实例方法，只能传 activity 进来算。
// 非 private：MainActivity 延时重测写回也要用同一个 displayId
// （M5：徽章读 displayId、写回 selectedProxy，failover 时测的
// 是实际成员、延时却记到选中节点头上）。
fun failoverDisplayNodeId(activity: Activity?): Long {
    val selected = ProfileManager.getProfile(DataStore.selectedProxy)
    return if (selected != null
        && DataStore.groupOutboundMode(selected.groupId) == "failover"
    ) {
        (activity as? MainActivity)?.currentFailoverMemberId ?: DataStore.selectedProxy
    } else {
        DataStore.selectedProxy
    }
}

class ConfigurationFragment @JvmOverloads constructor(
    val select: Boolean = false, val selectedItem: ProxyEntity? = null, val titleRes: Int = 0
) : ToolbarFragment(R.layout.layout_group_list),
    PopupMenu.OnMenuItemClickListener,
    Toolbar.OnMenuItemClickListener,
    SearchView.OnQueryTextListener,
    OnPreferenceDataStoreChangeListener {

    interface SelectCallback {
        fun returnProfile(profileId: Long)
    }

    lateinit var adapter: GroupPagerAdapter
    lateinit var tabLayout: TabLayout
    lateinit var groupPager: ViewPager2

    // 玻璃菜单 / 协议弹窗引用：onDestroyView 时主动 dismiss，
    // 不留悬空窗口（子菜单换层时 GlassMenu 经 onPopup 回传最新弹窗）。
    private var glassPopup: PopupWindow? = null
    private var protocolDialog: BottomSheetDialog? = null

    // WARP 操作（生成/优选/绑 license）登记：弹窗记实例字段
    // （窗口绑 activity），Job/取消标志/操作种类放 companion
    // 跨实例共享——生成旋转不取消：旧实例销毁、新实例接管
    // 进度弹窗与结果投递（warpHostRef 指当前实例），busy
    // 守卫在新实例上也成立，不会重复生成。优选/绑定旋转仍
    // 按旧口径取消。warpCancelled 供扫描批次间/落盘前查。
    private var warpDialog: androidx.appcompat.app.AlertDialog? = null
    private val warpBusy: Boolean
        get() = warpJob?.isActive == true

    /** WARP 结果投递目标：当前活着的实例（旋转后是新实例）。 */
    private fun warpHost(): ConfigurationFragment? =
        warpHostRef?.get()?.takeIf { it.isAdded }

    /** busy 时给反馈不静默吞点击；返回 true 表示已拦截。 */
    private fun warpBusyFeedback(): Boolean {
        if (!warpBusy) return false
        if (isAdded) snackbar(R.string.warp_busy).show()
        return true
    }

    // 节点 ⋮/分享菜单在 GroupFragment（静态嵌套类，拿不到
    // 外层字段）里弹出，经这里登记到 glassPopup，旋转/切页
    // 销毁视图时 onDestroyView 一并 dismiss，不留悬空窗口、
    // 锚点底块能还原（子菜单换层经 onPopup 回传最新一层）。
    internal fun registerGlassPopup(popup: PopupWindow?) {
        glassPopup = popup
    }

    // 列表顶状态卡（201 第6批首页改版）：左圆形电源开关，右已连接 +
    // 节点名 + 出口 IP（国家/城市）+ 延时徽章，下排速度/波形/已用流量。
    // 节点名/速度/出口由 MainActivity 转发（速度回调、节点切换回调、
    // 出口自检通路），这里只缓存 + 显示；出口缓存同时供节点列表画旗。
    private lateinit var statusNode: TextView
    private lateinit var statusRx: TextView
    private lateinit var statusTx: TextView
    private lateinit var statusConn: TextView
    private lateinit var statusPing: TextView
    private lateinit var statusExit: TextView
    private lateinit var statusError: TextView
    private lateinit var statusWarning: TextView
    private lateinit var statusUsed: TextView
    private lateinit var powerButton: PowerButton
    private lateinit var sparkline: SparklineView
    // 波形图（2026-11-12，0.2.21 -5）：service 记的历史只在进首页时
    // 读一次当初始样本，之后 live 样本接着往后加；清过流量后重置。
    private var sparklineSeeded = false

    // 342 优化：状态卡整卡数据缓存。每秒速度回调只改速度/累计
    // 数字，不再每秒查节点库与 KV；整卡重查只发生在事件驱动的
    // refreshStatusCard()（状态/节点/出口/回首页/点按清除等）、
    // 列表侧节点变更标记 dirty 后的下一次速度回调，或 10 秒
    // 安全复核到期时（兜住别组改名/测速等无事件路径，旧值最多
    // 滞后 10 秒）。pingTesting 不进缓存判定：重测开始/结束都
    // 有显式刷新（setPingTesting / MainActivity 回调）。
    private var statusCardDirty = true
    private var statusCardCachedAt = 0L
    private var statusCardConnected = false

    /** 列表侧节点增删改时标记：下一次速度回调整卡重查一次。 */
    internal fun invalidateStatusCard() {
        statusCardDirty = true
    }

    // 状态卡数据缓存放 companion（268）：切页是 replace 新建
    // ConfigurationFragment，实例字段每次回首页全清零——出口行先
    // 消失、等重查几秒才回来，网速/已用流量归零重跳，看着像掉线。
    // 缓存跨实例保留，新值到前先显示旧值；出口缓存带节点标识
    //（cachedExitNodeId = 查询时实际出口节点 displayId），节点在
    // 别页换了回首页标识对不上就清掉重查，旧 IP 不冒充新节点。
    companion object {
        private var lastTxRate = 0L
        private var lastRxRate = 0L
        // 本次连接累计流量（SpeedDisplayData txTotal/rxTotal，与通知栏同源）。
        private var lastTxTotal = 0L
        private var lastRxTotal = 0L
        private var lastNodeId = -1L
        private var cachedExitIp: String? = null
        private var cachedExitCountry: String? = null
        private var cachedExitCity: String? = null
        private var cachedExitNodeId = -1L
        // 出口缓存最近一次查到/复核的时间（elapsedRealtime）：
        // 超过 5 分钟后台复核一次，复核期间旧值照常显示。
        private var cachedExitCheckedAt = 0L
        private var fetchingExitIp = false
        // 在途查询所属代次与是否手动发起：clear/stale 作废旧查询后
        // 新查询可立即开始，旧回调回来不许把新查询的 fetching
        // 标志清掉（否则点按被静默吞、查询中文案与在途不一致）；
        // 手动复核要在出口行上给出查询中反馈、失败给提示。
        private var fetchingExitGeneration = -1
        private var fetchingExitManual = false
        // 最近一次查询失败且无缓存：出口行留点按入口重试，
        // 自动查询开时也不因行隐藏而没入口。成功/清缓存/标过期清掉。
        private var exitQueryFailed = false
        private var lastExitIpAttemptAt = 0L
        // 出口查询代次：断开/重连/换节点时递增，在途查询
        // 回来发现代次变了就丢弃——上一会话/上一节点的
        // 结果不许写进新会话缓存顶出口。
        private var exitFetchGeneration = 0

        /**
         * 断开观测到就清出口缓存（MainActivity 转发与状态卡
         * 刷新都调，人不在首页时也清）：不清的话同节点重连
         * 会把上一会话的出口顶出来、5 分钟内不复核。
         */
        internal fun clearExitCache() {
            cachedExitIp = null
            cachedExitCountry = null
            cachedExitCity = null
            cachedExitNodeId = -1L
            cachedExitCheckedAt = 0L
            lastExitIpAttemptAt = 0L
            fetchingExitIp = false
            fetchingExitGeneration = -1
            fetchingExitManual = false
            exitQueryFailed = false
            exitFetchGeneration++
        }

        /**
         * 新连接后出口缓存标过期：旧值可先显示，但下次状态卡
         * 刷新立即后台复核（不等 5 分钟），在途旧查询作废。
         * 断开没被观测到（人不在首页断开又重连）靠这条兜。
         * 自动查询关时没有后台复核来换掉旧值，旧 IP 会永久顶显
         * 上一会话出口——直接清缓存，出口行回点按入口。
         */
        internal fun markExitCacheStale() {
            if (!DataStore.egressAutoQuery) {
                clearExitCache()
                return
            }
            cachedExitCheckedAt = 0L
            lastExitIpAttemptAt = 0L
            fetchingExitIp = false
            fetchingExitGeneration = -1
            fetchingExitManual = false
            exitQueryFailed = false
            exitFetchGeneration++
        }

        internal fun currentExitFetchGeneration(): Int = exitFetchGeneration

        // WARP 操作共享状态（见实例字段处说明）。
        private var warpJob: Job? = null
        @Volatile
        private var warpCancelled = false
        private var warpKind = 0
        private var warpProgressRes = 0
        private var warpProgressCancellable = false
        private var warpHostRef:
            java.lang.ref.WeakReference<ConfigurationFragment>? = null
        private const val WARP_OP_CREATE = 1
        private const val WARP_OP_RESCAN = 2
        private const val WARP_OP_BIND = 3
    }

    // 列表旗（2026-11-17，PRE -23；-25 改用 selectedProxy）：当前连接节点的
    // 出口国家；连着时列表优先用出口画旗，断开或不是当前节点时返回 null，走
    // 名字/入口那套。不能用 lastNodeId——它只在列表里点节点时才设，电源开关/
    // 通知栏切换/重启后已连着的连接都不会设它，永远是 -1。
    // 342 优化：出口国家只在列表快照刷新时算一次（selectedId /
    // failoverId 由快照传入），bind 只读快照，不再每行查库重算。
    // 语义不变：268 缓存跨实例保留后要认节点标识，别页换了节点时
    // 旧国家不能画到新节点行上；断开态不画旧出口旗。行侧只对
    // id == 快照 selectedId 的行应用这面旗。
    internal fun exitCountryForSnapshot(failoverId: Long): String? =
        if (DataStore.serviceState.connected &&
            cachedExitNodeId == failoverId
        ) {
            cachedExitCountry
        } else {
            null
        }

    fun getCurrentGroupFragment(): GroupFragment? =
        getGroupFragment(DataStore.selectedGroup)

    /**
     * 按组 id 取 GroupFragment（251 审核 M2）：测速完成时用户
     * 可能已切组，排序只能动被测的那一组，不能拿
     * 当前可见组顶替。组页未创建（ViewPager 还没滑到）时返回 null，
     * 落盘的排序/结果在进组重载时自然生效。
     */
    fun getGroupFragment(groupId: Long): GroupFragment? {
        // -94: exit-IP fetch can finish before this fragment is attached;
        // getChildFragmentManager() then throws (caught, but logs an error).
        if (!isAdded) return null
        return try {
            childFragmentManager.findFragmentByTag("f" + groupId) as GroupFragment?
        } catch (e: Exception) {
            Logs.e(e)
            null
        }
    }

    /**
     * Auto speed test progress (step ②), forwarded by MainActivity from the
     * AIDL `cbTestProgress` callback. Routes to the currently visible group
     * only — a round for another group is invisible here, its results are
     * already in the DB and show on re-entry.
     */
    // -79 B-I1：本轮是否测过当前可见分组。逐节点 DONE 会把 testStates
    // 一项项排空，所以不能拿 testStates 是否为空判断轮次是否属于当前
    // 页——正常跑完时守卫恒为 false，reload 永远走不到。改为：任一
    // 非 ROUND_DONE 事件的节点在当前页 id 表里时置 true，ROUND_DONE
    // 时只在 true 才 reloadProfiles()，否则只清 testStates、不碰列表。
    private var testRoundForVisibleGroup = false

    fun onTestProgress(profileId: Long, state: Int) {
        val fragment = getCurrentGroupFragment() ?: return
        if (profileId == AutoSpeedTest.ROUND_DONE_ID) {
            // 轮次结束：瞬态表总要清；列表只在测的就是当前页时刷新，
            // 测别的分组时不碰当前页、不 yank 用户的滚动位置。
            fragment.testStates.clear()
            if (testRoundForVisibleGroup) {
                testRoundForVisibleGroup = false
                fragment.adapter?.reloadProfiles()
            }
            return
        }
        if (state == AutoSpeedTest.STATE_DONE) {
            fragment.testStates.remove(profileId)
        } else {
            fragment.testStates[profileId] = state
        }
        val adapter = fragment.adapter ?: return
        val index = adapter.configurationIdList.indexOf(profileId)
        if (index >= 0) {
            testRoundForVisibleGroup = true
            adapter.notifyItemChanged(index)
        }
    }

    /** Multi-select menu state (step ②): "cancel selection" + test-item enable. */
    fun refreshSelectionMenu() {
        val adapter = getCurrentGroupFragment()?.adapter ?: return
        toolbar.menu.findItem(R.id.action_cancel_selection)?.isVisible = adapter.selectionMode
        // -117 A14②：多选复制分享链接，只在多选且有选中节点时可见。
        toolbar.menu.findItem(R.id.action_copy_share_links)?.isVisible =
            adapter.selectionMode && adapter.selectedIds.isNotEmpty()
        toolbar.menu.findItem(R.id.action_delete_selected)?.isVisible =
            adapter.selectionMode && adapter.selectedIds.isNotEmpty()
        val canTest = !adapter.selectionMode || adapter.selectedIds.isNotEmpty()
        toolbar.menu.findItem(R.id.action_connection_tcp_ping)?.isEnabled = canTest
        toolbar.menu.findItem(R.id.action_connection_url_test)?.isEnabled = canTest
        toolbar.menu.findItem(R.id.action_connection_retest_failed)?.isEnabled = canTest
        toolbar.menu.findItem(R.id.action_connection_download_test)?.isEnabled = canTest
    }

    /** -117 A14②：多选节点一次复制分享链接。取法与单节点分享一致
     * （标准链接优先、否则通用链接，见 showQrCode / export）；逐条
     * 失败的跳过不计入；0 条时报复制失败，不报成功。 */
    private fun copySelectedShareLinks() {
        val adapter = getCurrentGroupFragment()?.adapter ?: return
        if (!adapter.selectionMode || adapter.selectedIds.isEmpty()) return
        val selectedIds = adapter.selectedIds.toSet()
        runOnDefaultDispatcher {
            val group = DataStore.currentGroup()
            var skipped = 0
            var dropped = 0
            val links = RiftDatabase.proxyDao.getByGroup(group.id)
                .filter { it.id in selectedIds }
                .mapNotNull { entity ->
                    try {
                        when {
                            entity.haveStandardLink() -> {
                                val link = entity.toStdLink()
                                if (entity.standardLinkDroppedFields()
                                        .isNotEmpty()
                                ) dropped++
                                link
                            }
                            entity.haveLink() -> entity.requireBean().toUniversalLink()
                            else -> null
                        }
                    } catch (e: Exception) {
                        // 非法 host/端口导出抛 IllegalArgumentException：
                        // 单个坏节点只跳过它自己，不拖垮整批，并计数明示。
                        Logs.w(e)
                        skipped++
                        null
                    }
                }
            onMainDispatcher {
                when {
                    links.isEmpty() && skipped > 0 ->
                        snackbar(getString(R.string.export_link_invalid)).show()

                    links.isEmpty() ->
                        snackbar(getString(R.string.copy_share_links_failed)).show()

                    !RiftApp.trySetPrimaryClip(links.joinToString("\n")) ->
                        snackbar(getString(R.string.copy_share_links_failed)).show()

                    dropped > 0 && skipped > 0 -> snackbar(
                        getString(
                            R.string.copy_share_links_dropped_skipped,
                            links.size, dropped, skipped
                        )
                    ).show()

                    dropped > 0 -> snackbar(
                        getString(
                            R.string.copy_share_links_dropped,
                            links.size, dropped
                        )
                    ).show()

                    skipped > 0 -> snackbar(
                        getString(R.string.export_links_partial, links.size, skipped)
                    ).show()

                    else ->
                        snackbar(getString(R.string.copy_share_links_ok, links.size)).show()
                }
            }
        }
    }

    val updateSelectedCallback = object : ViewPager2.OnPageChangeCallback() {
        override fun onPageScrolled(
            position: Int, positionOffset: Float, positionOffsetPixels: Int
        ) {
            if (adapter.groupList.size > position) {
                DataStore.selectedGroup = adapter.groupList[position].id
            }
        }

        override fun onPageSelected(position: Int) {
            // 橙点随切页立即同步（2026-12-23）：此前只靠每秒
            // 速度回调刷，切到别组点晚一拍才出现。position
            // 显式传入，不等 TabLayout 选中态更新的先后。
            syncConnectedGroupDot(
                DataStore.serviceState.connected,
                failoverDisplayNodeId(activity),
                currentIndexOverride = position,
            )
        }
    }

    override fun onQueryTextChange(query: String): Boolean {
        getCurrentGroupFragment()?.adapter?.search(query)
        return false
    }

    override fun onQueryTextSubmit(query: String): Boolean = false

    @SuppressLint("DetachAndAttachSameFragment")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (savedInstanceState != null) {
            parentFragmentManager.beginTransaction()
                .setReorderingAllowed(false)
                .detach(this)
                .attach(this)
                .commit()
        }
    }

    // G1（175）：竖滑优先的 ViewPager2 层角度判断。-111 只在子列表层做，
    // 起手就斜的快速斜拉仍可能被 ViewPager2 先拦截（父级 onIntercept 先跑，
    // 横向分量先过 paging slop 就切组，子列表监听器再也收不到事件）。
    // ViewPager2 是 final 不能继承，拦截在它内部 RecyclerView 的
    // onInterceptTouchEvent 里（先跑 OnItemTouchListener，再按横向分量
    // 超 paging slop 判定拖拽）。这里在内部 RecyclerView
    //（groupPager.getChildAt(0)）上挂同一个角度判断：ACTION_MOVE 里一旦
    // |dy| > touchSlop 且 |dy| > |dx|，就 requestDisallowInterceptTouchEvent(true)。
    // 它比子列表监听器跑得早（父级先跑），且覆盖不在列表上的触摸（状态卡
    // 等处起手），子列表监听器保留作双保险。返回 false，绝不劫持点击/长按/拖拽。
    private val pagerVerticalTouchListener = object : RecyclerView.OnItemTouchListener {
        private var downX = 0f
        private var downY = 0f
        private var touchSlop = 0
        private var gestureLocked = false

        override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.x
                    downY = e.y
                    touchSlop = ViewConfiguration.get(rv.context).scaledTouchSlop
                    gestureLocked = false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (gestureLocked) return false
                    val dx = e.x - downX
                    val dy = e.y - downY
                    if (abs(dy) > touchSlop && abs(dy) > abs(dx)) {
                        // 竖直占优：锁住本次手势，ViewPager2 不再拦截。
                        gestureLocked = true
                        rv.requestDisallowInterceptTouchEvent(true)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    gestureLocked = false
                    rv.requestDisallowInterceptTouchEvent(false)
                }
            }
            return false
        }

        override fun onTouchEvent(rv: RecyclerView, e: MotionEvent) {}
        override fun onRequestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {}
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        if (!select) {
            toolbar.inflateMenu(R.menu.add_profile_menu)
            syncWarpMenuVisibility()
            toolbar.setOnMenuItemClickListener(this)
            setupGlassMenus(view)
        } else {
            toolbar.setTitle(titleRes)
            toolbar.setNavigationIcon(R.drawable.ic_navigation_close)
            toolbar.setNavigationOnClickListener {
                requireActivity().finish()
            }
        }

        val searchView = toolbar.findViewById<SearchView>(R.id.action_search)
        if (searchView != null) {
            searchView.setOnQueryTextListener(this)
            searchView.maxWidth = Int.MAX_VALUE

            searchView.setOnQueryTextFocusChangeListener { _, hasFocus ->
                if (!hasFocus) {
                    cancelSearch(searchView)
                }
            }
        }

        groupPager = view.findViewById(R.id.group_pager)
        tabLayout = view.findViewById(R.id.group_tab)
        adapter = GroupPagerAdapter()
        ProfileManager.addListener(adapter)
        GroupManager.addListener(adapter)

        groupPager.adapter = adapter
        groupPager.offscreenPageLimit = 2

        // G1（175）：竖滑优先的 ViewPager2 层角度判断（见 pagerVerticalTouchListener）。
        // 内部 RecyclerView 是 groupPager 的第 0 个子 view；同样 remove 再 add，
        // onViewCreated 重跑时不重复挂。
        (groupPager.getChildAt(0) as? RecyclerView)?.let { pagerRv ->
            pagerRv.removeOnItemTouchListener(pagerVerticalTouchListener)
            pagerRv.addOnItemTouchListener(pagerVerticalTouchListener)
        }

        TabLayoutMediator(tabLayout, groupPager) { tab, position ->
            if (adapter.groupList.size > position) {
                tab.text = adapter.groupList[position].displayName()
            }
            tab.view.setOnLongClickListener { // clear toast
                true
            }
        }.attach()

        // 分流模式切换（2026-11-10）：规则 / 全局 / 直连。切模式即改配置，
        // VPN 在跑就 reload 生效，不在跑则下次启动生效。
        // 注意：不用 MaterialButtonToggleGroup——它在冷启动/主题切换首帧
        // 会在每字后留一条竖条残影（#79/#81 两版都复现，与描边无关），
        // 改用三个 TextView 手动管理选中态，描边由外框 shape 提供。
        val modeRule = view.findViewById<TextView>(R.id.route_mode_rule)
        val modeGlobal = view.findViewById<TextView>(R.id.route_mode_global)
        val modeDirect = view.findViewById<TextView>(R.id.route_mode_direct)
        val modeViews = listOf(modeRule to 0, modeGlobal to 1, modeDirect to 2)
        // UI 专门批：选中浅橙底 + 橙字，层级低于电源开关实心深底。
        val modeCheckedText = requireContext().getColor(R.color.color_rift_mode_selected_text)
        // 未选中用 Rift 主文字色（#16224A）。不用 textColorPrimary：它解析成
        // 系统默认近黑色（#DE000000），不是 Rift 主文字色，fallback 永远走不到。
        val modeUncheckedText = requireContext().getColor(R.color.color_rift_primary_text)
        fun syncRouteMode() {
            for ((tv, mode) in modeViews) {
                val selected = DataStore.routeMode == mode
                // 选中态是圆角琥珀药丸（route_mode_selected_bg），未选中透明、
                // 透出灰底组（2026-11-12 首页重设计 -4）。
                if (selected) {
                    tv.setBackgroundResource(R.drawable.route_mode_selected_bg)
                } else {
                    tv.background = null
                }
                tv.setTextColor(if (selected) modeCheckedText else modeUncheckedText)
            }
        }
        syncRouteMode()
        for ((tv, mode) in modeViews) {
            tv.setOnClickListener {
                if (DataStore.routeMode == mode) return@setOnClickListener
                DataStore.routeMode = mode
                syncRouteMode()
                if (DataStore.serviceState.connected) RiftApp.reloadService()
            }
        }

        // 列表顶状态卡（201 第6批）。数据由 MainActivity 转发，见
        // onSpeedUpdate / onNodeChanged / onServiceStateChanged；
        // 出口查询本页单路发起（fetchExitIpIfNeeded）。
        // 首次显示时先按当前状态刷一遍。
        statusNode = view.findViewById(R.id.home_status_node)
        statusRx = view.findViewById(R.id.home_status_rx)
        statusTx = view.findViewById(R.id.home_status_tx)
        statusConn = view.findViewById(R.id.home_status_conn)
        statusPing = view.findViewById(R.id.home_status_ping)
        statusExit = view.findViewById(R.id.home_status_exit)
        statusError = view.findViewById(R.id.home_status_error)
        // 235：点错误行清除（下次连接尝试也会自动清）。
        statusError.setOnClickListener {
            DataStore.lastServiceError = ""
            refreshStatusCard()
        }
        statusWarning = view.findViewById(R.id.home_status_warning)
        // 236：点警告行清除（下次连接会按实际失效清单重写）。
        statusWarning.setOnClickListener {
            DataStore.lastRouteWarning = ""
            refreshStatusCard()
        }
        // 364：点出口行手动查一次（自动查询关时是唯一入口，
        // 开时点按也可立即复核，不等 5 分钟周期）。
        statusExit.setOnClickListener {
            if (DataStore.serviceState.connected) fetchExitIpIfNeeded(manual = true)
        }
        statusUsed = view.findViewById(R.id.home_status_used)
        // 点延时徽章重测（MainActivity.retestCurrentNode）。
        // 只接一次，不放进每秒跑的 refreshStatusCard。
        statusPing.setOnClickListener { (activity as? MainActivity)?.retestCurrentNode() }
        // 右侧圆形电源开关：点击转给 MainActivity（通知权限 + VPN 授权
        // 那条路不变）；选择模式（节点选择页）不是首页，整块隐藏。
        powerButton = view.findViewById(R.id.home_power)
        powerButton.initProgress(
            view.findViewById<CircularProgressIndicator>(R.id.home_power_progress)
        )
        powerButton.initRipples(
            view.findViewById(R.id.home_power_ripple1),
            view.findViewById(R.id.home_power_ripple2)
        )
        // 开关细节层：光晕 / 外圈描边 / 同心细纹一圈，状态切换时一起变色。
        powerButton.initDecor(
            view.findViewById(R.id.home_power_glow),
            view.findViewById(R.id.home_power_outer_ring),
            view.findViewById(R.id.home_power_texture1)
        )
        powerButton.setOnClickListener { (activity as? MainActivity)?.toggleService() }
        if (select) view.findViewById<View>(R.id.home_power_frame).isGone = true
        powerButton.changeState(DataStore.serviceState)
        // 波形图（2026-11-12，0.2.21）：状态卡里的实时下行速度线，View 自己攒点。
        sparkline = view.findViewById(R.id.home_status_sparkline)
        refreshStatusCard()

        toolbar.setOnClickListener {
            val fragment = getCurrentGroupFragment()

            if (fragment != null) {
                val selectedProxy = selectedItem?.id ?: DataStore.selectedProxy
                val selectedProfileIndex =
                    fragment.adapter!!.configurationIdList.indexOf(selectedProxy)
                if (selectedProfileIndex != -1) {
                    val layoutManager = fragment.layoutManager
                    val first = layoutManager.findFirstVisibleItemPosition()
                    val last = layoutManager.findLastVisibleItemPosition()

                    if (selectedProfileIndex !in first..last) {
                        fragment.configurationListView.scrollTo(selectedProfileIndex, true)
                        return@setOnClickListener
                    }

                }

                fragment.configurationListView.scrollTo(0)
            }

        }

        DataStore.profileCacheStore.registerChangeListener(this)

        // WARP 生成旋转接管：登记当前实例为结果投递目标；
        // 生成还在跑就把进度弹窗在新实例上重新挂出来
        // （取消按钮照常可用），不让它无声在后台跑。
        if (!select) {
            warpHostRef = java.lang.ref.WeakReference(this)
            if (warpBusy && warpKind == WARP_OP_CREATE && warpProgressRes != 0) {
                showWarpProgress(warpProgressRes, warpProgressCancellable)
            }
        }
    }

    // 列表顶状态卡。MainActivity 转发速度（每秒，含本次连接累计）、
    // 节点切换、连接成功时查到的出口 IP；这里只缓存 + 显示，
    // setText 有变化才写（防闪）。
    fun onSpeedUpdate(txRate: Long, rxRate: Long, txTotal: Long, rxTotal: Long) {
        lastTxRate = txRate
        lastRxRate = rxRate
        lastTxTotal = txTotal
        lastRxTotal = rxTotal
        // 波形图每秒喂一个下行速度点（View 自己只留最近 60 个）。
        // -5：第一个 live 样本到来时先把 service 记的历史种进去，再接
        // live 样本；onResume 已种过时这里直接跳过（只种一次）。
        if (::sparkline.isInitialized) {
            seedSparklineFromHistory()
            sparkline.addSample(rxRate)
        }
        refreshStatusSpeed()
    }

    /**
     * 342 优化：每秒速度回调的轻量路。缓存有效且连接态没变时只
     * 改速度/累计数字（纯内存 + setText），不查库；dirty、连接态
     * 变化、出口待查/待复核到期、或 10 秒安全复核到期时才整卡
     * 重查一次。出口重试节流语义不变：空白且距上次尝试满 30 秒
     * 才整卡刷新去触发 fetchExitIpIfNeeded。
     */
    private fun refreshStatusSpeed() {
        if (!isAdded || !::statusNode.isInitialized) {
            refreshStatusCard()
            return
        }
        val now = SystemClock.elapsedRealtime()
        val connected = DataStore.serviceState.connected
        // 先判到期再读开关：没到期时不碰 DataStore（每秒回调）。
        // 在途查询/30 秒节流内也不算到期，否则整卡每秒空转等节流。
        // 364：自动查询关时出口空白/过期都不触发整卡复核，
        // 手动点按出口行才查。
        val exitDueByTime = connected && !fetchingExitIp &&
            now - lastExitIpAttemptAt >= 30_000 && (
            cachedExitIp.isNullOrBlank() ||
                now - cachedExitCheckedAt > 5 * 60_000L
            )
        val exitDue = exitDueByTime && DataStore.egressAutoQuery
        if (statusCardDirty || connected != statusCardConnected || exitDue ||
            now - statusCardCachedAt >= 10_000L
        ) {
            refreshStatusCard()
            return
        }
        renderStatusSpeed(connected)
    }

    /** 速度/累计数字渲染：整卡刷新与每秒轻量路共用，只读内存缓存。 */
    private fun renderStatusSpeed(connected: Boolean) {
        val rxText = getString(R.string.speed, Formatter.formatFileSize(requireContext(), lastRxRate))
        if (statusRx.text.toString() != rxText) statusRx.text = rxText
        // 速度为 0 时变淡（2026-11-13，0.2.23 -6）：空闲不喊“0 B/s”；有流量时恢复主色。
        val rxColor = requireContext().getColorAttr(
            if (lastRxRate == 0L) android.R.attr.textColorSecondary else android.R.attr.textColorPrimary
        )
        if (statusRx.currentTextColor != rxColor) statusRx.setTextColor(rxColor)
        val txText = getString(R.string.speed, Formatter.formatFileSize(requireContext(), lastTxRate))
        if (statusTx.text.toString() != txText) statusTx.text = txText
        val txColor = requireContext().getColorAttr(
            if (lastTxRate == 0L) android.R.attr.textColorSecondary else android.R.attr.textColorPrimary
        )
        if (statusTx.currentTextColor != txColor) statusTx.setTextColor(txColor)
        // 已用流量（201 第6批）：本次连接累计下行/上行；未连且无累计隐藏。
        val usedText = if (connected || lastRxTotal > 0 || lastTxTotal > 0) {
            getString(
                R.string.home_status_used_traffic,
                Formatter.formatFileSize(requireContext(), lastRxTotal),
                Formatter.formatFileSize(requireContext(), lastTxTotal),
            )
        } else {
            ""
        }
        if (statusUsed.text.toString() != usedText) statusUsed.text = usedText
        statusUsed.visibility = if (usedText.isBlank()) View.GONE else View.VISIBLE
    }

    // 连接状态变化（MainActivity 转发）：电源开关底色/进度环跟上，
    // 状态卡整卡重刷（已连接/未连接、延时徽章、出口行显隐）。
    // 人不在首页时 fragment 不存在、这里收不到；回首页时 onViewCreated
    // 按 DataStore.serviceState 同步一次，不靠这次转发。
    fun onServiceStateChanged(state: BaseService.State) {
        if (::powerButton.isInitialized) powerButton.changeState(state)
        if (!state.connected) {
            // 断开即清速度与累计，卡上不留上一连接的数字冒充当前。
            lastTxRate = 0L
            lastRxRate = 0L
            lastTxTotal = 0L
            lastRxTotal = 0L
            // 断开观测到就清出口缓存：同节点重连不许把上一
            // 会话出口顶出来（MainActivity 那路也清，双保险）。
            clearExitCache()
        }
        refreshStatusCard()
        // 342 优化：连接态翻转时列表快照的出口旗要跟上（断开不画
        // 旧出口旗）；中间态不重复通知重绑。
        getCurrentGroupFragment()?.adapter?.let { adapter ->
            if (adapter.bindSnapshot.connected != state.connected) {
                adapter.refreshBindSnapshot(refreshMaps = false)
                adapter.notifyDataSetChanged()
            }
        }
    }

    // 延时重测进行中标记：徽章写“测速中…”，每秒 refreshStatusCard
    // 不许把它刷回旧 ping；结果回来 MainActivity 先清标记再重刷。
    private var pingTesting = false

    fun setPingTesting(testing: Boolean) {
        pingTesting = testing
        if (testing && ::statusPing.isInitialized) {
            val text = getString(R.string.connection_test_testing)
            if (statusPing.text.toString() != text) statusPing.text = text
            // 测速中无数值：胶囊回琥珀（与 refreshStatusCard 同规则）。
            statusPing.setTextColor(requireContext().getColor(R.color.color_rift_accent))
            statusPing.setBackgroundResource(R.drawable.bg_amber_outline_pill)
            statusPing.visibility = View.VISIBLE
        }
    }

    // 波形图（2026-11-12，0.2.21 -5）：service 每 60 秒把最近 60 个下行
    // 速率写进 DataStore；进首页（onResume / 第一个 live 样本）时读一次
    // 当初始样本，后台（YouTube 等）流过的量也有记录。只读一次；未连接
    // 或历史为空时不种，保持现在的空闲基线。跨进程读走 Room，直读即最新。
    private fun seedSparklineFromHistory() {
        if (sparklineSeeded || !::sparkline.isInitialized || !isAdded) return
        if (!DataStore.serviceState.connected) return
        val history = TrafficStatsStore.getSparklineHistory()
        if (history.isEmpty()) return
        sparkline.setSamples(history)
        sparklineSeeded = true
    }

    fun onNodeChanged(id: Long, name: String?) {
        // 节点真换了，出口 IP 可能也换了：清缓存，下次刷新时重查。
        // 只比较 id：连接成功时回调的也是当前节点，id 不变就不清，避免重复查。
        if (id != lastNodeId) {
            lastNodeId = id
            // 清缓存并作废在途查询（代次递增）：2026-11-22 -58
            // 节点换了就必须立刻重查出口，不能等 30 秒节流——
            // 旧 IP 对新节点一定是错的；节流只防重复刷新，
            // 不防换节点。clearExitCache 一并重置节流时间。
            clearExitCache()
        }
        refreshStatusCard()
        // 342 优化：failover 首次发现实际成员时旧成员 postUpdate
        // 不存在，列表高亮靠这里轻量刷快照跟过去。
        getCurrentGroupFragment()?.adapter?.let {
            if (it.refreshBindSnapshot(refreshMaps = false)) {
                it.notifyDataSetChanged()
            }
        }
    }

    // 出口缓存变了（到货/断开清掉）：状态卡 + 列表都要刷，当前节点的行才变旗。
    private fun onExitCacheChanged() {
        refreshStatusCard()
        // 342 优化：刷 bind 快照（出口国家 + 刚记下的记住出口），
        // bind 只读快照。整表重读挪后台（本函数在主线程），算完
        // 变了才 post 回来通知重绑，旗晚一帧跟上、不卡主线程。
        getCurrentGroupFragment()?.adapter?.refreshBindSnapshotAsync()
    }

    // 通知栏切分流后刷新选中态（2026-11-12，0.2.21）。
    // 注意：syncRouteMode 是 onViewCreated 里的局部函数，这里按同一套规则
    // 重写一遍（选中圆角琥珀药丸 + 深蓝字，未选中透明底 + 主文字色），
    // 供 MainActivity（DataStore 变化监听）与 onResume 调。
    // 跨进程注意：通知栏在后台进程改 routeMode，界面进程的 DataStore
    // 监听收不到，所以 onResume 回来时也要自查一次。
    fun refreshRouteMode() {
        if (!isAdded) return
        val root = view ?: return
        val modeRule = root.findViewById<TextView>(R.id.route_mode_rule) ?: return
        val modeGlobal = root.findViewById<TextView>(R.id.route_mode_global) ?: return
        val modeDirect = root.findViewById<TextView>(R.id.route_mode_direct) ?: return
        val modeCheckedText = requireContext().getColor(R.color.color_rift_mode_selected_text)
        val modeUncheckedText = requireContext().getColor(R.color.color_rift_primary_text)
        for ((tv, mode) in listOf(modeRule to 0, modeGlobal to 1, modeDirect to 2)) {
            val selected = DataStore.routeMode == mode
            // 选中态是圆角琥珀药丸（route_mode_selected_bg），未选中透明、透出灰底组
            //（2026-11-12 首页重设计 -4）。
            if (selected) {
                tv.setBackgroundResource(R.drawable.route_mode_selected_bg)
            } else {
                tv.background = null
            }
            tv.setTextColor(if (selected) modeCheckedText else modeUncheckedText)
        }
    }

    override fun onResume() {
        super.onResume()
        // 关于页解锁后回首页，添加菜单项可见性要跟上（视图未重建）。
        syncWarpMenuVisibility()
        // 通知栏切了分流、回来看首页时选中态要跟上（跨进程监听收不到）。
        refreshRouteMode()
        // 波形图 -5：回首页时把 service 记的历史种进去，后台流量也有记录。
        seedSparklineFromHistory()
        // 回首页时电源开关与状态卡按当前连接状态对一次（在别的页
        // 连接/断开时转发收不到，这里兜住）。
        if (::powerButton.isInitialized) powerButton.changeState(DataStore.serviceState)
        refreshStatusCard()
    }

    fun refreshStatusCard() {
        if (!isAdded || !::statusNode.isInitialized) return
        // -145：failover 分组时显示实际在跑的成员，不是选中的节点。
        // 节点名现查：改名后不用等回调也能跟上。
        val displayId = failoverDisplayNodeId(activity)
        // 268：lastNodeId 跟实际显示节点走，别页换过节点回来也对得上，
        // 下次 onNodeChanged 的同 id 判断不误判。
        lastNodeId = displayId
        val connected = DataStore.serviceState.connected
        if (!connected) {
            // 268：速度/累计缓存跨实例保留后，在别页断开时转发
            // 收不到，这里按连接状态兜底清掉，不留上一连接的
            // 数字冒充当前（与 onServiceStateChanged 同口径）。
            lastTxRate = 0L
            lastRxRate = 0L
            lastTxTotal = 0L
            lastRxTotal = 0L
            // 出口缓存同口径：观测到断开就清，同节点重连不顶
            // 上一会话出口。只在有缓存时清，避免每秒刷新反复
            // 递增代次。
            if (!cachedExitIp.isNullOrBlank() || cachedExitNodeId != -1L ||
                fetchingExitIp
            ) {
                clearExitCache()
            }
        }
        // 342 优化：显示节点整卡只查一次（名/延时/所属分组共用），
        // 此前三处各查一遍、连 bean 一起反序列化。
        val displayProfile = ProfileManager.getProfile(displayId)
        val nodeText = displayProfile?.displayName()
            ?: getString(R.string.home_status_node_none)
        if (statusNode.text.toString() != nodeText) statusNode.text = nodeText
        renderStatusSpeed(connected)
        // 出口 IP 行（201 第6批）：国旗 + IP + 国家 + 城市。数据走现有
        // 出口自检通路（EgressIp 经 mixed 入站查，App 自身流量不进
        // TUN、绝不直连查），缓存同时供节点列表画旗
        //（exitCountryForCurrentNode）。MainActivity 转发丢了（连接时
        // 人不在主页）就地补查一次；未连/未查到隐藏，不顶旧 IP。
        // 268：缓存跨实例保留，切页回来先显示旧出口、新值到了再换；
        // 但节点标识对不上（别页换了节点/failover 成员变了）就是
        // 旧节点的出口，清掉并绕过节流立刻重查，不冒充。
        if (connected && !cachedExitIp.isNullOrBlank() && cachedExitNodeId != displayId) {
            clearExitCache()
        }
        if (connected && DataStore.egressAutoQuery && cachedExitIp.isNullOrBlank()) {
            fetchExitIpIfNeeded()
        } else if (connected && DataStore.egressAutoQuery &&
            SystemClock.elapsedRealtime() - cachedExitCheckedAt > 5 * 60_000L
        ) {
            // 缓存超过 5 分钟后台复核一次（别页断开重连同节点时
            // 出口可能已变）；复核期间旧值照常显示，查到新值再换。
            // 查询真发起才记复核时间：被节流/在途挡下时不记，
            // 否则这次复核被吞掉、还要再等 5 分钟。发起后失败
            // 也等下一个 5 分钟（失败回调记 checkedAt），不打转。
            if (fetchExitIpIfNeeded()) {
                cachedExitCheckedAt = SystemClock.elapsedRealtime()
            }
        }
        val exitText = if (connected && !cachedExitIp.isNullOrBlank() &&
            cachedExitNodeId == displayId
        ) {
            val flag = EgressIp.flagEmoji(cachedExitCountry.orEmpty())
            val country = cachedExitCountry?.takeIf { it.length == 2 }?.let {
                try {
                    java.util.Locale("", it.uppercase())
                        .getDisplayCountry(java.util.Locale.CHINESE)
                } catch (_: Exception) {
                    ""
                }
            }.orEmpty()
            listOf(
                if (flag.isNotBlank()) "$flag $cachedExitIp" else cachedExitIp.orEmpty(),
                country,
                cachedExitCity.orEmpty(),
                // 有缓存时手动点按复核：旧值保留、尾加查询中，
                // 点按有反馈；后台自动复核不打扰显示。
                if (fetchingExitIp && fetchingExitManual) {
                    getString(R.string.egress_requerying)
                } else {
                    ""
                },
            ).filter { it.isNotBlank() }.joinToString(" · ")
        } else if (connected && fetchingExitIp) {
            getString(R.string.egress_querying)
        } else if (connected && (!DataStore.egressAutoQuery || exitQueryFailed)) {
            // 364：自动查询关且无缓存，出口行留点按入口，
            // 手动查一次才显示 IP，不连上就发请求。自动开但
            // 查询失败过同样留入口，不让出口行消失没处重试。
            getString(R.string.egress_tap_to_query)
        } else {
            ""
        }
        if (statusExit.text.toString() != exitText) statusExit.text = exitText
        statusExit.visibility = if (exitText.isBlank()) View.GONE else View.VISIBLE
        // 235：核心拒绝/启动失败常驻明示。只在未连接时读持久化
        // 错误（连接中/已连接已在服务侧清掉，不必每秒查库）。
        if (::statusError.isInitialized) {
            val errorText = if (connected) "" else DataStore.lastServiceError
            if (statusError.text.toString() != errorText) statusError.text = errorText
            statusError.visibility =
                if (errorText.isBlank()) View.GONE else View.VISIBLE
        }
        // 236：失效规则警告与连接状态无关地常驻（已连接时正是它
        // 该出现的时候），直到修好重连或点按清除。
        if (::statusWarning.isInitialized) {
            val warningText = DataStore.lastRouteWarning
            if (statusWarning.text.toString() != warningText) {
                statusWarning.text = warningText
            }
            statusWarning.visibility =
                if (warningText.isBlank()) View.GONE else View.VISIBLE
        }
        // 已用流量在 renderStatusSpeed 里与速度数字一起刷。
        // 卡顶状态行：绿“已连接”（未连接时灰“未连接”）+ 节点名 +
        // 延时徽章。延时读当前节点的 ping（批量测速/徽章重测会写回
        // 它），每秒速度回调都会顺带刷一次；已连但没测过时徽章写
        // “重测”，点按即测（原底栏点击重测的入口挪到这里）。
        val connText = if (connected) "● ${getString(R.string.home_status_connected)}"
            else "○ ${getString(R.string.home_status_disconnected)}"
        if (statusConn.text.toString() != connText) statusConn.text = connText
        statusConn.setTextColor(
            if (connected) requireContext().getColor(R.color.color_rift_success)
            else requireContext().getColor(android.R.color.tertiary_text_light)
        )
        val ping = displayProfile?.ping ?: 0
        val pingText = when {
            !connected -> ""
            pingTesting -> getString(R.string.connection_test_testing)
            ping > 0 -> "$ping ms"
            else -> getString(R.string.connection_test_retest)
        }
        if (statusPing.text.toString() != pingText) statusPing.text = pingText
        statusPing.visibility = if (pingText.isBlank()) View.GONE else View.VISIBLE
        // 延时颜色统一（配色统一批）：顶部胶囊与列表延迟同规则同色
        // （<200 苔藓绿、≤400 琥珀、>400 红），文字与描边一起换，
        // 同一数值同屏不再两色；测速中/重测无数值，保持琥珀。
        val pingColorRes = when {
            pingTesting || ping <= 0 -> R.color.color_rift_accent
            ping < 200 -> R.color.color_rift_success
            ping <= 400 -> R.color.color_rift_accent
            else -> R.color.color_rift_danger
        }
        statusPing.setTextColor(requireContext().getColor(pingColorRes))
        statusPing.setBackgroundResource(when (pingColorRes) {
            R.color.color_rift_success -> R.drawable.bg_ping_pill_success
            R.color.color_rift_danger -> R.drawable.bg_ping_pill_danger
            else -> R.drawable.bg_amber_outline_pill
        })
        syncConnectedGroupDot(
            connected, displayId,
            connectedGroupId = displayProfile?.groupId ?: -1L,
        )
        // 342 优化：整卡数据已新鲜，每秒速度回调走轻量路。
        statusCardDirty = false
        statusCardConnected = connected
        statusCardCachedAt = SystemClock.elapsedRealtime()
    }

    // 当前连接节点所属分组的标签旁常亮橘黄小点（2026-12-13 用户提出：
    // 分组多时切到别组不知道出口节点在哪组）。每秒随状态卡刷新比对，
    // 只在变化时写 tab 文本，避免闪烁。
    // UI 三处修整（2026-12-17）：下划线表示当前页、橙点表示连接组，
    // 两者同组时只留一个——连接组就是当前页时不加橙点（下划线已
    // 说明位置，选中节点卡也在眼前），切到别组橙点才出现指路。
    private fun syncConnectedGroupDot(
        connected: Boolean,
        displayId: Long,
        currentIndexOverride: Int? = null,
        connectedGroupId: Long? = null,
    ) {
        // detach 后切页回调/post 落地时 requireContext 会抛
        // （312 审核）；取色改 tabLayout.context 双保险。
        if (!isAdded) return
        if (!::tabLayout.isInitialized || !::adapter.isInitialized) return
        // 342 优化：状态卡整卡刷新已查过显示节点，所属分组直接
        // 传入不重查；切页回调没传时才现查一次。
        val connectedGroupId = when {
            !connected -> -1L
            connectedGroupId != null -> connectedGroupId
            else -> ProfileManager.getProfile(displayId)?.groupId ?: -1L
        }
        val currentIndex = currentIndexOverride ?: tabLayout.selectedTabPosition
        for ((index, group) in adapter.groupList.withIndex()) {
            val tab = tabLayout.getTabAt(index) ?: continue
            val name = group.displayName()
            val desired: CharSequence = if (group.id == connectedGroupId && index != currentIndex) {
                SpannableStringBuilder(name).append(" ●").apply {
                    setSpan(
                        ForegroundColorSpan(tabLayout.context.getColor(R.color.color_rift_group_dot)),
                        length - 1, length, SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
            } else {
                name
            }
            if (tab.text?.toString() != desired.toString()) tab.text = desired
        }
    }

    /**
     * 出口查询唯一发起路（连上/状态卡/手动点按都走这里，
     * MainActivity 不再另发一路）。返回是否真发起：被在途或
     * 节流挡下返回 false，调用方据此决定记不记复核时间。
     */
    private fun fetchExitIpIfNeeded(manual: Boolean = false): Boolean {
        if (fetchingExitIp) {
            // 已有查询在途：手动点按不重复发，但刷一次状态卡
            // 让查询中文案与在途一致，不静默吞掉点按。
            if (manual) refreshStatusCard()
            return false
        }
        val now = SystemClock.elapsedRealtime()
        // 自动重试节流 30 秒；手动点按绕过它（用户明确要查），
        // 但留 5 秒下限防连点打爆出口查询端点。
        if (now - lastExitIpAttemptAt < if (manual) 5_000 else 30_000) {
            return false
        }
        lastExitIpAttemptAt = now
        fetchingExitIp = true
        fetchingExitManual = manual
        exitQueryFailed = false
        // 268：记下发起查询时的实际出口节点，落缓存时带上标识；
        // 查询期间切页（fragment 已销毁）结果照常进 companion
        // 缓存，回首页直接显示，不再重查一遍。
        val displayIdAtStart = failoverDisplayNodeId(activity)
        val generationAtStart = currentExitFetchGeneration()
        fetchingExitGeneration = generationAtStart
        if (manual) refreshStatusCard()
        runOnDefaultDispatcher {
            val nodeIdAtStart = DataStore.selectedProxy
            val info = EgressIp.fetch()
            onMainDispatcher {
                // 只清自己那代的在途标志：clear/stale 已作废本代
                // 且可能已发起新查询时，旧回调不许清新查询的标志。
                if (fetchingExitGeneration == generationAtStart) {
                    fetchingExitIp = false
                    fetchingExitGeneration = -1
                    fetchingExitManual = false
                }
                // 2026-11-22 -57: 节点已换就丢掉这次结果，不写缓存；
                // 快速连点时旧查询会比新查询晚到，没有这道关就一直顶旧 IP。
                // 268：查询期间断开也丢掉，缓存跨实例保留后不能把
                // 断开瞬间的直连 IP 存下来下次顶出口。代次守卫再
                // 挡一层：断开又重连同节点（selectedProxy 没变、
                // 状态又是已连接）时，上一会话的结果照样作废。
                // 作废也要刷状态卡：查询中文案退回点按/旧值，
                // 不卡在「查询中」。
                if (generationAtStart != currentExitFetchGeneration() ||
                    DataStore.selectedProxy != nodeIdAtStart ||
                    !DataStore.serviceState.connected
                ) {
                    refreshStatusCard()
                    return@onMainDispatcher
                }
                if (info != null) {
                    exitQueryFailed = false
                    cachedExitIp = info.ip
                    cachedExitCountry = info.countryCode
                    cachedExitCity = info.city
                    cachedExitNodeId = displayIdAtStart
                    cachedExitCheckedAt = SystemClock.elapsedRealtime()
                    val currentId = DataStore.selectedProxy
                    if (info.countryCode.isNotBlank() && currentId > 0) {
                        DataStore.setNodeEgressCountry(currentId, info.countryCode)
                    }
                    onExitCacheChanged()
                } else {
                    // 失败：已有同节点成功缓存保留显示（标识对不上
                    // 时 refresh 已先清掉，不会冒充），不因一次
                    // 失败闪空；无缓存清残留并留点按入口。记
                    // checkedAt 让自动复核等下一个 5 分钟。
                    cachedExitCheckedAt = SystemClock.elapsedRealtime()
                    if (cachedExitIp.isNullOrBlank()) {
                        cachedExitCountry = null
                        cachedExitCity = null
                        cachedExitNodeId = -1L
                        exitQueryFailed = true
                    }
                    onExitCacheChanged()
                    // 手动查失败明示（自动失败静默）：有缓存也
                    // 提示这次复核没成，旧值仍在行上。
                    if (manual && isAdded) {
                        snackbar(R.string.egress_query_failed).show()
                    }
                }
            }
        }
        return true
    }

    override fun onPreferenceDataStoreChanged(store: PreferenceDataStore, key: String) {
        runOnMainDispatcher {
            // editingGroup
            if (key == Key.PROFILE_GROUP) {
                val targetId = DataStore.editingGroup
                if (targetId > 0 && targetId != DataStore.selectedGroup) {
                    DataStore.selectedGroup = targetId
                    val targetIndex = adapter.groupList.indexOfFirst { it.id == targetId }
                    if (targetIndex >= 0) {
                        groupPager.setCurrentItem(targetIndex, false)
                    } else {
                        adapter.reload()
                    }
                }
            }
        }
    }

    override fun onDestroyView() {
        // 视图销毁先关玻璃菜单与协议弹窗，避免窗口悬空/泄漏；
        // dismiss 回调会把引用置空，这里再兜底清一遍。
        glassPopup?.dismiss()
        glassPopup = null
        protocolDialog?.dismiss()
        protocolDialog = null
        warpDialog?.dismiss()
        warpDialog = null
        // 共享 WARP 操作只许宿主实例取消：select 实例（选节点/
        // 切换页，独立 Activity）从不登记 warpHostRef，它的视图
        // 销毁不能连带取消首页正在跑的生成/优选/绑定。宿主判定
        // 须在清 warpHostRef 之前取；!select 兜底保留首页切页/
        // 退出的旧取消口径（ref 已被新实例接管/清掉时也一样）。
        val isWarpHost = warpHostRef?.get() === this
        if (isWarpHost) warpHostRef = null
        // 生成旋转不取消：注册+扫描跨实例继续，新实例在
        // onViewCreated 接管进度弹窗与结果。切页/退出（非
        // 旋转）与优选/绑定仍取消，不留后台操作。
        val rotating = activity?.isChangingConfigurations == true
        if ((isWarpHost || !select) &&
            !(rotating && warpBusy && warpKind == WARP_OP_CREATE)
        ) {
            warpCancelled = true
            Warp.cancelActiveScan()
            warpJob?.cancel()
            warpJob = null
            warpKind = 0
            warpProgressRes = 0
        }
        super.onDestroyView()
    }

    override fun onDestroy() {
        DataStore.profileCacheStore.unregisterChangeListener(this)

        if (::adapter.isInitialized) {
            GroupManager.removeListener(adapter)
            ProfileManager.removeListener(adapter)
        }

        super.onDestroy()
    }

    override fun onKeyDown(ketCode: Int, event: KeyEvent): Boolean {
        val fragment = getCurrentGroupFragment()
        fragment?.configurationListView?.apply {
            if (!hasFocus()) requestFocus()
        }
        return super.onKeyDown(ketCode, event)
    }

    private val importFile =
        registerForActivityResult(ActivityResultContracts.GetContent()) { file ->
            if (file != null) runOnDefaultDispatcher {
                try {
                    val fileName =
                        requireContext().contentResolver.query(file, null, null, null, null)
                            ?.use { cursor ->
                                cursor.moveToFirst()
                                cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)
                                    .let(cursor::getString)
                            }
                    val proxies = mutableListOf<AbstractBean>()
                    // 审核 #22：zip 里多个文件逐个解析，记账逐份累积，
                    // 不再只剩最后一份的全局残留。
                    val parseSkipped = mutableListOf<String>()
                    val frontLinks = mutableListOf<FrontLink>()
                    // 235：Clash YAML 被忽略段与全零原因（providers 型）。
                    val ignoredSections = mutableSetOf<String>()
                    var failureHint: String? = null
                    if (fileName != null && fileName.endsWith(".zip")) {
                        // try parse wireguard zip
                        val zip =
                            ZipInputStream(requireContext().contentResolver.openInputStream(file)!!)
                        while (true) {
                            val entry = zip.nextEntry ?: break
                            if (entry.isDirectory) continue
                            val fileText = zip.bufferedReader().readText()
                            val result = RawUpdater.parseRaw(fileText, entry.name)
                            proxies.addAll(result.proxies)
                            parseSkipped.addAll(result.skipped)
                            frontLinks.addAll(result.frontLinks)
                            ignoredSections.addAll(result.ignoredSections)
                            if (failureHint == null) failureHint = result.failureHint
                            zip.closeEntry()
                        }
                        zip.closeQuietly()
                    } else {
                        val fileText =
                            requireContext().contentResolver.openInputStream(file)!!.use {
                                it.bufferedReader().readText()
                            }
                        val result = RawUpdater.parseRaw(fileText, fileName ?: "")
                        proxies.addAll(result.proxies)
                        parseSkipped.addAll(result.skipped)
                        frontLinks.addAll(result.frontLinks)
                        ignoredSections.addAll(result.ignoredSections)
                        failureHint = result.failureHint
                    }
                    if (proxies.isEmpty()) onMainDispatcher {
                        // 235：providers 型等有具体原因时带上，不只报没节点。
                        val base = getString(R.string.no_proxies_found_in_file)
                        snackbar(
                            if (failureHint != null) "$base\n$failureHint" else base
                        ).show()
                    } else import(proxies, parseSkipped, frontLinks, ignoredSections.toList())
                } catch (e: SubscriptionFoundException) {
                    (requireActivity() as MainActivity).importSubscription(e.link.toUri())
                } catch (e: Exception) {
                    Logs.w(e)
                    onMainDispatcher {
                        snackbar(e.readableMessage).show()
                    }
                }
            }
        }

    // 审核 #22：跳过清单与前置链接由调用方随 parseRaw 结果传进来，
    // 不再读 RawUpdater 全局字段（并发导入/更新会串账）。
    suspend fun import(
        proxies: List<AbstractBean>,
        parseSkipped: List<String> = emptyList(),
        frontLinks: List<FrontLink> = emptyList(),
        // 235：Clash YAML 被忽略段，导入结果明示。
        ignoredSections: List<String> = emptyList(),
    ) {
        val targetId = DataStore.selectedGroupForImport()
        // 入库前去重：与订阅更新同一把尺子（bean 全字段），先去粘贴
        // 内部的重复，再去与目标分组已有节点重复的；重复的跳过不建档。
        // 审核 #9：已有节点的前置/DNS 入键，来节点的前置按名入键；
        // 两体系不互通时判不重复（宁多留一个，不误删带前置的）。
        val frontKeys = frontKeyByBean(frontLinks)
        val seen = LinkedHashSet<Protocols.Deduplication>()
        // 去重键 -> 目标组现有节点 id（同键多行只记第一行）：
        // 订阅组里导入的节点与现有订阅节点同参数被去重跳过
        // 时，用户手动导入的意图是留住它——不建副本、直接给
        // 现有节点打手动标记，订阅更新不再认领/覆盖/清理它。
        // 不打标的话它仍是订阅的节点，下次更新订阅里没了就
        // 被清理，用户以为手动导入过能留住。
        val existingIdByKey = HashMap<Protocols.Deduplication, Long>()
        RiftDatabase.proxyDao.getByGroup(targetId).forEach {
            val bean = it.requireBean()
            val key = Protocols.Deduplication(
                bean, bean.javaClass.toString(),
                frontKey = if (it.frontProxyId != 0L) "id:${it.frontProxyId}" else "",
                dnsServer = it.dnsServer
            )
            seen.add(key)
            existingIdByKey.putIfAbsent(key, it.id)
        }
        val targetIsSubscription =
            RiftDatabase.groupDao.getById(targetId)?.type ==
                GroupType.SUBSCRIPTION
        var duplicate = 0
        // 本次新打标的现有节点（计数口径：节点数，不是重复
        // 条数——同一现有节点被多条重复命中只算一个；
        // duplicate 仍是被去重跳过的导入条数，两者分开报）。
        val newlyMarkedManual = LinkedHashSet<Long>()
        val unique = ArrayList<AbstractBean>()
        for (proxy in proxies) {
            val key = Protocols.Deduplication(
                proxy, proxy.javaClass.toString(),
                frontKey = frontKeys[proxy] ?: ""
            )
            if (!seen.add(key)) {
                duplicate++
                if (targetIsSubscription) {
                    val existingId = existingIdByKey[key]
                    if (existingId != null &&
                        !DataStore.isManualProfile(existingId)
                    ) {
                        DataStore.markManualProfile(existingId)
                        newlyMarkedManual.add(existingId)
                    }
                }
            } else {
                unique.add(proxy)
            }
        }
        val beanToId = java.util.IdentityHashMap<AbstractBean, Long>()
        for (proxy in unique) {
            beanToId[proxy] = ProfileManager.createProfile(targetId, proxy).id
        }
        // 前置链接按入库后的 id 解析，解析不到的并进跳过清单；
        // 被去重掉的副本的链接先剔除，免得报假的 node not imported。
        val uniqueSet = java.util.Collections.newSetFromMap(
            java.util.IdentityHashMap<AbstractBean, Boolean>()
        ).apply { addAll(unique) }
        val linkSkipped = ProfileManager.applyFrontLinks(
            targetId, frontLinks.filter { it.bean in uniqueSet }, beanToId
        )
        val skipped = (parseSkipped + linkSkipped).distinct().take(20)
        val groupName = RiftDatabase.groupDao.getById(targetId)?.displayName() ?: ""
        onMainDispatcher {
            DataStore.editingGroup = targetId
            val baseResultText = if (skipped.isEmpty() && duplicate == 0) {
                requireContext().resources.getQuantityString(
                    R.plurals.added, unique.size, unique.size
                )
            } else {
                getString(
                    R.string.import_result, unique.size, skipped.size, duplicate
                )
            }
            // 去重命中订阅组现有节点并打了手动标记的，明示
            // 节点数（与上面去重条数分开计数）：用户知道这些
            // 节点已被护住、订阅更新不清理，不是导入失败。
            val resultText = if (newlyMarkedManual.isEmpty()) {
                baseResultText
            } else {
                baseResultText + "\n其中 ${newlyMarkedManual.size} 个与订阅组" +
                    "现有节点相同，已标记为手动保留，订阅更新不清理"
            }
            // 235：rules/proxy-groups/dns 等段未导入，明示行拼在结果后。
            snackbar(
                if (ignoredSections.isEmpty()) resultText
                else resultText + "\n" + getString(
                    R.string.clash_yaml_sections_ignored,
                    unique.size, ignoredSections.joinToString("/")
                )
            ).show()
            // 跳过行摘要与订阅更新同一套展示（group_skipped），不能只在
            // 日志里，M>0 时弹出来让用户看到是哪几条没进来。
            if (skipped.isNotEmpty()) {
                RiftAlertDialogBuilder(requireContext()).setTitle(
                    getString(R.string.group_diff, groupName)
                ).setMessage(
                    getString(
                        R.string.group_skipped, skipped.joinToString("\n", postfix = "\n\n")
                    )
                ).setPositiveButton(android.R.string.ok, null).show()
            }
        }

    }

    // 首页两个菜单光影磨砂（2026-12-18 设计文稿）：拦截工具栏 + 与 ⋮
    // 按钮，改弹 GlassMenu；菜单项标题/可见/可用/选中仍读原 toolbar
    // menu（refreshSelectionMenu 管的那套不变），点击把原 MenuItem 交回
    // onMenuItemClick。工具栏按钮 view 要等布局后才有，post 里挂；
    // 找不到就保持系统子菜单，不硬拦。
    // 顶栏右上角三图标微磨玻璃底（2026-12-21 设计图）：半透明暖白 +
    // 白高光描边（bg_toolbar_glass，含波纹）。259 方框按按钮格全宽
    // 画、太大挤压（真机），260 缩小：视图定 45dp（点击区域不小于
    // 40dp），背景四周内收 4dp 出 37dp 方框，相邻方框间距 8dp，
    // 图标 20dp（ic_*_20 变体）。搜索展开时整条拉满，撤底并恢复
    // 宽高，收起再套回。锚点底块（GlassMenu 打开时盖的焦糖块内收
    // 同为 4dp，与方框同尺寸）关闭时还原为打开前的 background，
    // 即这层玻璃底，不冲突。
    private fun applyToolbarGlass(view: View?) {
        view ?: return
        view.background = android.graphics.drawable.InsetDrawable(
            androidx.core.content.ContextCompat.getDrawable(
                view.context, R.drawable.bg_toolbar_glass
            ),
            dp2px(4),
        )
        (view.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            lp.width = dp2px(45)
            lp.height = dp2px(45)
            lp.marginStart = 0
            lp.marginEnd = 0
            lp.topMargin = 0
            lp.bottomMargin = 0
            view.layoutParams = lp
        }
    }

    // 搜索展开布局：撤玻璃底、整条拉满（撤掉收起态的 45dp
    // 定宽高）。点开搜索与旋转恢复展开态共用同一套。
    private fun expandSearchLayout(searchView: SearchView) {
        searchView.background = null
        (searchView.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            lp.width = ViewGroup.LayoutParams.MATCH_PARENT
            lp.height = ViewGroup.LayoutParams.MATCH_PARENT
            lp.marginStart = 0
            lp.marginEnd = 0
            lp.topMargin = 0
            lp.bottomMargin = 0
            searchView.layoutParams = lp
        }
    }

    private fun setupGlassMenus(root: View) {
        toolbar.post {
            applyToolbarGlass(toolbar.menuItemView(R.id.action_add))
            applyToolbarGlass(toolbar.menuItemView(R.id.action_misc))
            toolbar.findViewById<SearchView>(R.id.action_search)?.let { searchView ->
                // 搜索图标换 Tabler 细线，与添加/滑杆同套。
                searchView.findViewById<android.widget.ImageView>(
                    androidx.appcompat.R.id.search_button
                )?.setImageResource(R.drawable.ic_search_20)
                // 旋转恢复展开态时 isIconified=false：无条件套
                // 45dp 玻璃方框会把输入框压扁，展开态走展开布局。
                if (searchView.isIconified) {
                    applyToolbarGlass(searchView)
                } else {
                    expandSearchLayout(searchView)
                }
                searchView.setOnSearchClickListener {
                    expandSearchLayout(searchView)
                }
                searchView.setOnCloseListener {
                    applyToolbarGlass(searchView)
                    false
                }
            }
            toolbar.menuItemView(R.id.action_add)?.setOnClickListener { anchor ->
                showAddGlassMenu(anchor)
            }
            toolbar.menuItemView(R.id.action_misc)?.setOnClickListener { anchor ->
                refreshSelectionMenu()
                showGlassMenu(
                    anchor, miscMenuSections(),
                    onPopup = { glassPopup = it },
                ) { id ->
                    toolbar.menu.findItemDeep(id)?.let { onMenuItemClick(it) }
                }
            }
        }
    }

    // 343：添加菜单里该项的可见性按解锁状态同步到原生菜单本身。
    // 此前只在玻璃菜单里过滤，窄屏/分屏时「+」落进原生溢出菜单，
    // 未解锁也会直接列出该项文案（点击仍被拦）。XML 默认不可见，
    // 这里在膨胀后、回首页、弹玻璃菜单前各对一次，解锁后照常出现。
    private fun syncWarpMenuVisibility() {
        if (view == null) return
        toolbar.menu.findItemDeep(R.id.action_new_warp)?.isVisible =
            DataStore.warpUnlocked
    }

    private fun glassItem(id: Int, iconRes: Int): GlassMenuItem? {
        val item = toolbar.menu.findItemDeep(id) ?: return null
        if (!item.isVisible) return null
        return GlassMenuItem(
            id, item.title ?: "", iconRes,
            enabled = item.isEnabled, checked = item.isChecked
        )
    }

    private fun addMenuSections(): List<GlassMenuSection> {
        val manual = toolbar.menu.findItem(R.id.action_add)?.subMenu
            ?.let { sub ->
                (0 until sub.size()).map { sub.getItem(it) }
                    .firstOrNull { it.hasSubMenu() }
            }?.takeIf { it.isVisible }
        val items = listOfNotNull(
            glassItem(R.id.action_scan_qr_code, R.drawable.ic_image_camera_alt),
            glassItem(R.id.action_import_clipboard, R.drawable.ic_baseline_content_paste_24),
            // 318：免费 WARP 入口默认隐藏，关于页连点版本号
            // 7 次解锁（DataStore.warpUnlocked）后才出现。
            if (DataStore.warpUnlocked) {
                glassItem(R.id.action_new_warp, R.drawable.ic_baseline_vpn_key_24)
            } else {
                null
            },
            glassItem(R.id.action_import_file, R.drawable.ic_baseline_rule_folder_24),
            manual?.let {
                GlassMenuItem(
                    0, it.title ?: "", R.drawable.ic_image_edit,
                    enabled = it.isEnabled,
                    onClick = { showProtocolSheet(it) }
                )
            },
        )
        return listOf(GlassMenuSection(null, items))
    }

    /** 添加玻璃菜单：工具栏 + 与空状态按钮共用。 */
    internal fun showAddGlassMenu(anchor: View) {
        if (!isAdded) return
        syncWarpMenuVisibility()
        showGlassMenu(
            anchor, addMenuSections(),
            onPopup = { glassPopup = it },
        ) { id ->
            toolbar.menu.findItemDeep(id)?.let { onMenuItemClick(it) }
        }
    }

    // WARP 一键（2026-12-21 批，263 审核修复）：注册+优选扫描
    // 在 Warp.kt，这里只管进度/取消/结果明示；弹窗与 Job 登记
    // 字段、回调 isAdded 守卫，旋转 detach 不崩（H-C1）。
    private fun showWarpProgress(messageRes: Int, cancellable: Boolean) {
        if (!isAdded) return
        // 记下进度形态：生成旋转后新实例靠它重挂弹窗。
        warpProgressRes = messageRes
        warpProgressCancellable = cancellable
        val ctx = requireContext()
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(dp2px(24), dp2px(20), dp2px(24), dp2px(20))
            addView(ProgressBar(ctx))
            addView(TextView(ctx).apply {
                text = getString(messageRes)
                setPadding(dp2px(16), 0, 0, 0)
            })
        }
        val builder = RiftAlertDialogBuilder(ctx)
            .setView(row)
            .setCancelable(false)
        if (cancellable) {
            builder.setNegativeButton(android.R.string.cancel) { _, _ ->
                warpCancelled = true
                Warp.cancelActiveScan()
            }
        }
        val dialog = builder.create()
        warpDialog?.dismiss()
        warpDialog = dialog
        dialog.show()
    }

    private fun dismissWarpDialog() {
        warpDialog?.dismiss()
        warpDialog = null
        // 操作收尾：清共享种类/进度，旋转接管不再重挂。
        warpKind = 0
        warpProgressRes = 0
    }

    /** 长指导 snackbar：不定时，点「知道了」才关。 */
    private fun showWarpLongSnackbar(text: String) {
        if (!isAdded) return
        snackbar(text).apply {
            duration = Snackbar.LENGTH_INDEFINITE
            setAction(android.R.string.ok) { dismiss() }
        }.show()
    }

    private fun warpErrorText(e: Throwable): String {
        val base = getString(Warp.errorMessageRes(e))
        val retry = Warp.retryAfter(e) ?: return base
        return base + getString(R.string.warp_error_retry_after, retry)
    }

    private fun warpRunning(profile: ProxyEntity): Boolean =
        DataStore.serviceState.started &&
            (DataStore.currentProfile == profile.id ||
                DataStore.selectedProxy == profile.id)

    private fun createWarpProfile() {
        if (!isAdded || warpBusyFeedback()) return
        // 274：落组在点击时定死（当前组，325 起订阅组也落
        // 当前组），生成/扫描期间切标签不串组。
        val targetGroupId = DataStore.selectedGroupForImport()
        warpKind = WARP_OP_CREATE
        warpJob = runOnDefaultDispatcher {
            val existing = Warp.existingWarpProfile()
            onMainDispatcher {
                // 旋转后投递给新实例，不丢在旧实例上。
                val host = warpHost() ?: return@onMainDispatcher
                if (existing == null) {
                    host.startCreateWarpProfile(targetGroupId)
                } else {
                    // 重复生成先确认：再生成多一个免费账户。
                    val dialog = RiftAlertDialogBuilder(host.requireContext())
                        .setMessage(R.string.warp_duplicate_confirm)
                        .setPositiveButton(R.string.confirm) { _, _ ->
                            host.startCreateWarpProfile(targetGroupId)
                        }
                        .setNegativeButton(android.R.string.cancel) { _, _ ->
                            warpKind = 0
                        }
                        .create()
                    host.warpDialog?.dismiss()
                    host.warpDialog = dialog
                    dialog.show()
                }
            }
        }
    }

    private fun startCreateWarpProfile(targetGroupId: Long) {
        if (!isAdded) return
        warpKind = WARP_OP_CREATE
        warpCancelled = false
        showWarpProgress(R.string.warp_creating, cancellable = true)
        warpJob = runOnDefaultDispatcher {
            try {
                val result = Warp.createProfile(targetGroupId) { warpCancelled }
                onMainDispatcher {
                    val host = warpHost() ?: return@onMainDispatcher
                    host.dismissWarpDialog()
                    host.showWarpLongSnackbar(
                        host.getString(
                            when (result.scan) {
                                Warp.ScanOutcome.FOUND ->
                                    R.string.warp_created_in_group
                                Warp.ScanOutcome.NONE ->
                                    R.string.warp_created_no_scan_in_group
                                Warp.ScanOutcome.NOT_MEASURED ->
                                    R.string.warp_created_not_measured_in_group
                            },
                            result.groupName,
                        )
                    )
                }
            } catch (e: CancellationException) {
                onMainDispatcher {
                    val host = warpHost() ?: return@onMainDispatcher
                    host.dismissWarpDialog()
                    host.snackbar(R.string.warp_cancelled).show()
                }
            } catch (e: Exception) {
                Logs.w(e)
                onMainDispatcher {
                    val host = warpHost() ?: return@onMainDispatcher
                    host.dismissWarpDialog()
                    // 用户已取消时抑制错误：注册阶段取消不走
                    // CancellationException、可能抛网络错，只报
                    // 已取消，不拿错误吓用户。
                    if (warpCancelled) {
                        host.snackbar(R.string.warp_cancelled).show()
                    } else {
                        host.showWarpLongSnackbar(host.warpErrorText(e))
                    }
                }
            }
        }
    }

    fun rescanWarpProfile(profile: ProxyEntity) {
        if (!isAdded || warpBusyFeedback()) return
        warpKind = WARP_OP_RESCAN
        warpCancelled = false
        showWarpProgress(R.string.warp_rescanning, cancellable = true)
        warpJob = runOnDefaultDispatcher {
            try {
                val outcome = Warp.rescanProfile(profile) { warpCancelled }
                onMainDispatcher {
                    if (!isAdded) return@onMainDispatcher
                    dismissWarpDialog()
                    when (outcome) {
                        Warp.ScanOutcome.FOUND -> showWarpLongSnackbar(
                            getString(
                                if (warpRunning(profile)) {
                                    R.string.warp_rescan_ok_reconnect
                                } else {
                                    R.string.warp_rescan_ok
                                }
                            )
                        )
                        Warp.ScanOutcome.NONE ->
                            showWarpLongSnackbar(getString(R.string.warp_rescan_fail))
                        Warp.ScanOutcome.NOT_MEASURED -> showWarpLongSnackbar(
                            getString(R.string.warp_rescan_not_measured)
                        )
                    }
                }
            } catch (e: CancellationException) {
                onMainDispatcher {
                    if (!isAdded) return@onMainDispatcher
                    dismissWarpDialog()
                    snackbar(R.string.warp_cancelled).show()
                }
            } catch (e: Exception) {
                Logs.w(e)
                onMainDispatcher {
                    if (!isAdded) return@onMainDispatcher
                    dismissWarpDialog()
                    // 取消抑制错误（同生成）：只报已取消。
                    if (warpCancelled) {
                        snackbar(R.string.warp_cancelled).show()
                    } else {
                        showWarpLongSnackbar(warpErrorText(e))
                    }
                }
            }
        }
    }

    fun bindWarpLicense(profile: ProxyEntity) {
        if (!isAdded || warpBusyFeedback()) return
        val input = EditText(requireContext()).apply {
            hint = getString(R.string.warp_license_hint)
            // license 是凭据，密码型输入不回显。
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val dialog = RiftAlertDialogBuilder(requireContext())
            .setTitle(R.string.warp_bind_license)
            // 直接 setView 无容器内边距，左右 24dp 同其它弹窗。
            .setView(input.withPasswordToggle(horizontalMarginDp = 24))
            .setPositiveButton(R.string.confirm, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        warpDialog?.dismiss()
        warpDialog = dialog
        dialog.show()
        // 空输入不静默关框：接管确定按钮，校验过才关并绑定。
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
            if (warpBusyFeedback()) return@setOnClickListener
            val license = input.text.toString().trim()
            if (license.isEmpty()) {
                Toast.makeText(
                    requireContext(), R.string.warp_license_empty,
                    Toast.LENGTH_SHORT,
                ).show()
                return@setOnClickListener
            }
            dialog.dismiss()
            warpKind = WARP_OP_BIND
            warpCancelled = false
            // 绑定可取消（同生成/优选）：取消标志经 bindLicense
            // 在发请求前/写 meta 前查，点了取消不再照常落盘
            // 报成功；离开页面 onDestroyView 置同一标志并取消
            // warpJob，阻塞的 Go 调用回来后同样被标志拦下。
            showWarpProgress(R.string.warp_license_binding, cancellable = true)
            warpJob = runOnDefaultDispatcher {
                try {
                    val result = Warp.bindLicense(profile, license) {
                        warpCancelled
                    }
                    onMainDispatcher {
                        if (!isAdded) return@onMainDispatcher
                        dismissWarpDialog()
                        showWarpLongSnackbar(
                            getString(
                                when {
                                    result.plus && result.refreshFailed ->
                                        R.string.warp_license_refresh_failed
                                    result.plus && result.configChanged &&
                                        warpRunning(profile) ->
                                        R.string.warp_license_ok_reconnect
                                    result.plus -> R.string.warp_license_ok
                                    result.refreshFailed ->
                                        R.string.warp_license_not_plus_refresh_failed
                                    else -> R.string.warp_license_not_plus
                                }
                            )
                        )
                    }
                } catch (e: CancellationException) {
                    onMainDispatcher {
                        if (!isAdded) return@onMainDispatcher
                        dismissWarpDialog()
                        snackbar(R.string.warp_cancelled).show()
                    }
                } catch (e: Exception) {
                    Logs.w(e)
                    onMainDispatcher {
                        if (!isAdded) return@onMainDispatcher
                        dismissWarpDialog()
                        // 取消抑制错误（同生成/优选）：Go 调用
                        // 取消期间抛的网络错只报已取消。
                        if (warpCancelled) {
                            snackbar(R.string.warp_cancelled).show()
                        } else {
                            showWarpLongSnackbar(warpErrorText(e))
                        }
                    }
                }
            }
        }
    }

    // 手动输入底部弹窗（2026-12-18 设计图）：标题「选择协议类型」+
    // 副标题（实际数量，含链式/自定义，现 16 种），推荐/主流、隧道与
    // 拓展、基础与传统三组；暖白卡 + 小图标底色块 + 协议名/描述，
    // 图标黑白。弹窗底暖白 #F7F3EC 真半透明（非纯白）：玻璃开
    // 时暖白 92% 直接透出底下压暗的主界面（85% 无模糊、组标题空隙处
    // 底下字仍抢），协议卡 100% 实色保阅读对比；不截窗口快照垫底——快照是画上
    // 去的假磨砂，放大后发脏，矩形层还会在顶角圆角外露直角
    // 白块（224 真机）。玻璃关/低内存回实色。点卡走原 MenuItem。未分组的新
    // 协议兜底进基础组，不静默丢。
    private fun showProtocolSheet(manual: MenuItem) {
        // 入口守卫：fragment 已脱离或 activity 正在结束时不弹，
        // 避免 BadToken / requireContext 抛错；已有弹窗在显示也不重复弹。
        if (!isAdded) return
        val act = activity ?: return
        if (act.isFinishing || act.isDestroyed) return
        if (protocolDialog?.isShowing == true) return
        val ctx = requireContext()
        val night = resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        val textColor = if (night) 0xFFF3EDE4.toInt() else 0xFF2C2621.toInt()
        val secondary = androidx.core.graphics.ColorUtils
            .setAlphaComponent(textColor, 0x99)
        val pageBg = if (night) 0xFF171410.toInt() else 0xFFF7F3EC.toInt()
        val lowRam = (ctx.getSystemService(android.content.Context.ACTIVITY_SERVICE)
            as? android.app.ActivityManager)?.isLowRamDevice == true
        val glass = DataStore.glassEffect && !lowRam
        // 卡片 100% 实色（与抽屉分组卡同档），协议名/描述对比干净；
        // 透光只靠外层 92% 填充的组间空隙与顶角。
        val cardBg = if (night) 0xFF1E1E1E.toInt() else 0xFFFFFDF9.toInt()
        val tileBg = if (night) 0xFF2A2A2A.toInt() else 0xFFEAE6DF.toInt() // 图标底灰，与淡焦糖按钮区分
        // 卡描边与菜单分割线同一套暖灰语言。
        val stroke = if (night) 0x24FFFFFF else 0x1A2C2218
        fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
        val byId = manual.subMenu?.let { sub ->
            (0 until sub.size()).map { sub.getItem(it) }
                .filter { it.isVisible && it.isEnabled }.associateBy { it.itemId }
        } ?: emptyMap()
        // Triple(菜单 id, 图标, 描述字符串)
        val groups = listOf(
            R.string.protocol_group_recommended to listOf(
                Triple(R.id.action_new_vless, R.drawable.ic_baseline_bolt_24,
                    R.string.protocol_desc_vless),
                Triple(R.id.action_new_hysteria, R.drawable.ic_baseline_rocket_launch_24,
                    R.string.protocol_desc_hysteria),
                Triple(R.id.action_new_anytls, R.drawable.ic_baseline_encrypted_24,
                    R.string.protocol_desc_anytls),
                Triple(R.id.action_new_tuic, R.drawable.ic_baseline_network_check_24,
                    R.string.protocol_desc_tuic),
            ),
            R.string.protocol_group_tunnel to listOf(
                Triple(R.id.action_new_shadowtls, R.drawable.ic_baseline_layers_24,
                    R.string.protocol_desc_shadowtls),
                Triple(R.id.action_new_wg, R.drawable.ic_baseline_cloud_24,
                    R.string.protocol_desc_wireguard),
                Triple(R.id.action_new_masque, R.drawable.ic_baseline_domain_24,
                    R.string.protocol_desc_masque),
                Triple(R.id.action_new_snell, R.drawable.ic_baseline_near_me_24,
                    R.string.protocol_desc_snell),
                Triple(R.id.action_new_naive, R.drawable.baseline_public_24,
                    R.string.protocol_desc_naive),
                Triple(R.id.action_new_sudoku, R.drawable.ic_baseline_grid_3x3_24,
                    R.string.protocol_desc_sudoku),
                Triple(R.id.action_new_ssh, R.drawable.ic_baseline_code_24,
                    R.string.protocol_desc_ssh),
                Triple(R.id.action_new_chain, R.drawable.ic_baseline_link_24,
                    R.string.protocol_desc_chain),
                Triple(R.id.action_new_config, R.drawable.ic_baseline_route_24,
                    R.string.protocol_desc_config),
            ),
            R.string.protocol_group_basic to listOf(
                Triple(R.id.action_new_socks, R.drawable.ic_baseline_input_24,
                    R.string.protocol_desc_socks),
                Triple(R.id.action_new_http, R.drawable.baseline_public_24,
                    R.string.protocol_desc_http),
                Triple(R.id.action_new_ss, R.drawable.ic_action_lock,
                    R.string.protocol_desc_ss),
                Triple(R.id.action_new_vmess, R.drawable.ic_baseline_alt_route_24,
                    R.string.protocol_desc_vmess),
                Triple(R.id.action_new_trojan, R.drawable.ic_baseline_fingerprint_24,
                    R.string.protocol_desc_trojan),
            ),
        )
        val groupedIds = groups.flatMap { it.second }.map { it.first }.toSet()
        val extras = byId.keys.filter { it !in groupedIds }.map {
            Triple(it, R.drawable.ic_baseline_route_24, R.string.protocol_desc_generic)
        }
        // 透明主题：bottomSheetStyle 实底/backgroundTint 在主题层
        // 先关掉，否则 design_bottom_sheet 的 surface tint 会把
        // 半透明底刷回不透明矩形（225 真机）。
        val dialog = BottomSheetDialog(
            ctx, R.style.Theme_Rift_TransparentBottomSheetDialog
        )
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(16))
        }
        root.addView(TextView(ctx).apply {
            text = getString(R.string.protocol_sheet_title)
            textSize = 17f
            setTextColor(textColor)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        // 防重复点击：dismiss 动画期间连点多张卡，只处理第一下。
        var handled = false
        for ((index, group) in groups.withIndex()) {
            val (titleRes, protocols) = group
            val all = if (index == groups.lastIndex) protocols + extras else protocols
            val present = all.filter { byId.containsKey(it.first) }
            if (present.isEmpty()) continue
            root.addView(TextView(ctx).apply {
                text = getString(titleRes)
                textSize = 12f
                setTextColor(secondary)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                // 234：标题行距压到卡片间距档——上方减半、下方贴紧卡片。
                setPadding(0, dp(5), 0, dp(1))
            })
            for (row in present.chunked(2)) {
                val line = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                }
                for ((id, iconRes, descRes) in row) {
                    val item = byId.getValue(id)
                    val card = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = android.view.Gravity.CENTER_VERTICAL
                        minimumHeight = dp(52)
                        setPadding(dp(10), dp(8), dp(10), dp(8))
                        background = android.graphics.drawable.GradientDrawable().apply {
                            cornerRadius = dp(14).toFloat()
                            setColor(cardBg)
                            setStroke(dp(1), stroke)
                        }
                        isClickable = true
                        isFocusable = true
                        setOnClickListener {
                            if (handled) return@setOnClickListener
                            handled = true
                            dialog.dismiss()
                            onMenuItemClick(item)
                        }
                    }
                    // 小图标底色块：浅暖圆角方块，图标黑白居中。
                    card.addView(LinearLayout(ctx).apply {
                        gravity = android.view.Gravity.CENTER
                        background = android.graphics.drawable.GradientDrawable().apply {
                            cornerRadius = dp(9).toFloat()
                            setColor(tileBg)
                        }
                        addView(ImageView(ctx).apply {
                            setImageResource(iconRes)
                            imageTintList = ColorStateList.valueOf(textColor)
                            layoutParams = LinearLayout.LayoutParams(dp(18), dp(18))
                        })
                        layoutParams = LinearLayout.LayoutParams(dp(32), dp(32))
                    })
                    card.addView(LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(
                            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                        ).apply { marginStart = dp(8) }
                        addView(TextView(ctx).apply {
                            text = item.title
                            textSize = 14f
                            setTextColor(textColor)
                            setTypeface(typeface, android.graphics.Typeface.BOLD)
                            maxLines = 1
                            ellipsize = android.text.TextUtils.TruncateAt.END
                        })
                        addView(TextView(ctx).apply {
                            text = getString(descRes)
                            textSize = 11f
                            setTextColor(secondary)
                            maxLines = 1
                            ellipsize = android.text.TextUtils.TruncateAt.END
                            setPadding(0, dp(2), 0, 0)
                        })
                    })
                    line.addView(card, LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                    ).apply { setMargins(dp(3), dp(3), dp(3), dp(3)) })
                }
                if (row.size == 1) {
                    line.addView(View(ctx), LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                    ))
                }
                root.addView(line)
            }
        }
        // 真半透明暖白 92%（与抽屉/右上角菜单统一），直接透出
        // 底下压暗的主界面；玻璃关/低内存回实色。
        val fillAlpha = if (glass) 0xEB else 0xFF // 92%
        val sheetFill = androidx.core.graphics.ColorUtils
            .setAlphaComponent(pageBg, fillAlpha)
        // BottomSheet 须 NestedScrollView，普通 ScrollView 会吞掉
        // 下拉关闭的手势嵌套滚动。最外层容器直接挂仅顶角圆角的
        // GradientDrawable 半透明底 + ViewOutlineProvider 硬件裁剪
        // （底边伸出圆角半径，底部两角保持直角贴屏底），不再手动
        // Path 裁剪；内层滚动容器与根布局背景置空，不盖半透明底。
        val container = android.widget.FrameLayout(ctx).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                val r = dp(24).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                setColor(sheetFill)
                // 顶部暖灰描边，与菜单描边同一套语言；侧/底贴屏边不可见。
                setStroke(
                    dp(1),
                    if (night) androidx.core.graphics.ColorUtils
                        .setAlphaComponent(android.graphics.Color.WHITE, 0x2E)
                    else androidx.core.graphics.ColorUtils
                        .setAlphaComponent(0xFFCBB99F.toInt(), 0x73)
                )
            }
            backgroundTintList = null
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) {
                    val r = dp(24).toFloat()
                    outline.setRoundRect(0, 0, view.width, view.height + dp(24), r)
                }
            }
            clipToOutline = true
            addView(
                androidx.core.widget.NestedScrollView(ctx).apply {
                    background = null
                    backgroundTintList = null
                    root.background = null
                    root.backgroundTintList = null
                    addView(root)
                },
                android.widget.FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        dialog.setContentView(container)
        // 显示前就定遮罩与底色（290 自查同类）：原先 OnShow 才清
        // design_bottom_sheet 及其祖先链、decor 的 background 与
        // backgroundTintList 并改 dim，滑入动画首帧底色/遮罩跳变。
        // setContentView 后 design_bottom_sheet 已挂载，提前清；
        // OnShow 同一动作兜底（幂等）。
        val clearSheetChrome = {
            dialog.window?.apply {
                setBackgroundDrawable(
                    android.graphics.drawable.ColorDrawable(
                        android.graphics.Color.TRANSPARENT
                    )
                )
                setDimAmount(if (night) 0.5f else 0.3f)
                decorView.background = null
                decorView.backgroundTintList = null
            }
            dialog.findViewById<View>(
                com.google.android.material.R.id.design_bottom_sheet
            )?.apply {
                background = null
                backgroundTintList = null
                elevation = 0f
            }
            var ancestor = container.parent as? View
            while (ancestor != null) {
                ancestor.background = null
                ancestor.backgroundTintList = null
                ancestor = ancestor.parent as? View
            }
        }
        clearSheetChrome()
        dialog.setOnShowListener { clearSheetChrome() }
        protocolDialog = dialog
        dialog.setOnDismissListener {
            if (protocolDialog === dialog) protocolDialog = null
        }
        dialog.show()
    }

    private fun miscMenuSections(): List<GlassMenuSection> {
        fun section(titleRes: Int, items: List<GlassMenuItem?>) =
            items.filterNotNull().takeIf { it.isNotEmpty() }
                ?.let { GlassMenuSection(getString(titleRes), it) }
        return listOfNotNull(
            section(
                R.string.glass_menu_speed, listOf(
                    glassItem(R.id.action_connection_tcp_ping, R.drawable.ic_baseline_bolt_24),
                    glassItem(R.id.action_connection_url_test, R.drawable.ic_baseline_speed_24),
                    // 251：250 漏了这一项——菜单 XML 与处理逻辑都在，
                    // 玻璃菜单清单没列，真机菜单里看不见。
                    glassItem(
                        R.id.action_connection_retest_failed,
                        R.drawable.ic_baseline_refresh_24
                    ),
                    glassItem(R.id.action_connection_download_test, R.drawable.ic_baseline_download_24),
                )
            ),
            section(
                R.string.glass_menu_manage, listOf(
                    glassItem(R.id.action_cancel_selection, R.drawable.ic_navigation_close),
                    glassItem(R.id.action_copy_share_links, R.drawable.ic_baseline_link_24),
                    glassItem(R.id.action_delete_selected, R.drawable.ic_action_delete),
                    glassItem(R.id.action_update_subscription, R.drawable.ic_baseline_refresh_24),
                    glassItem(R.id.action_clear_traffic_statistics, R.drawable.ic_baseline_bar_chart_24),
                    glassItem(R.id.action_remove_duplicate, R.drawable.ic_baseline_layers_24),
                )
            ),
            section(
                R.string.glass_menu_clean, listOf(
                    glassItem(
                        R.id.action_connection_test_clear_results,
                        R.drawable.ic_baseline_cleaning_services_24
                    ),
                    glassItem(
                        R.id.action_connection_test_delete_unavailable,
                        R.drawable.ic_baseline_block_24
                    ),
                    glassItem(
                        R.id.action_connection_test_delete_slow,
                        R.drawable.ic_baseline_hourglass_empty_24
                    ),
                )
            ),
            section(
                R.string.settings, listOf(
                    toolbar.menu.findItemDeep(R.id.action_order)
                        ?.takeIf { it.isVisible }?.let { order ->
                            GlassMenuItem(
                                R.id.action_order, order.title ?: "",
                                R.drawable.ic_baseline_swap_vert_24,
                                enabled = order.isEnabled, submenu = {
                                    val options = order.subMenu?.let { sub ->
                                        (0 until sub.size()).mapNotNull { i ->
                                            val o = sub.getItem(i)
                                            if (o.isVisible) GlassMenuItem(
                                                o.itemId, o.title ?: "",
                                                enabled = o.isEnabled, checked = o.isChecked
                                            ) else null
                                        }
                                    } ?: emptyList()
                                    listOf(
                                        GlassMenuSection(
                                            getString(R.string.group_order), options
                                        )
                                    )
                                }
                            )
                        },
                )
            ),
        )
    }

    // 排序落盘：用当前页 GroupFragment 的 proxyGroup（lateinit 守卫），
    // 先置 isChecked 再 updateGroup（groupUpdated 通知刷新列表排序）。
    private fun applyGroupOrder(item: MenuItem, order: Int) {
        val group = getCurrentGroupFragment()?.proxyGroupOrNull() ?: return
        item.isChecked = true
        if (group.order == order) return
        group.order = order
        runOnDefaultDispatcher {
            GroupManager.updateGroup(group)
        }
    }

    override fun onMenuItemClick(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.action_scan_qr_code -> {
                startActivity(Intent(context, ScannerActivity::class.java))
            }

            R.id.action_import_clipboard -> {
                val text = RiftApp.getClipboardText()
                if (text.isBlank()) {
                    snackbar(getString(R.string.clipboard_empty)).show()
                } else runOnDefaultDispatcher {
                    try {
                        val result = RawUpdater.parseRaw(text)
                        if (result.proxies.isEmpty()) onMainDispatcher {
                            val base = getString(R.string.no_proxies_found_in_clipboard)
                            snackbar(
                                if (result.failureHint != null) {
                                    "$base\n${result.failureHint}"
                                } else base
                            ).show()
                        } else import(
                            result.proxies, result.skipped, result.frontLinks,
                            result.ignoredSections
                        )
                    } catch (e: SubscriptionFoundException) {
                        (requireActivity() as MainActivity).importSubscription(e.link.toUri())
                    } catch (e: Exception) {
                        Logs.w(e)

                        onMainDispatcher {
                            snackbar(e.readableMessage).show()
                        }
                    }
                }
            }

            R.id.action_import_file -> {
                startFilesForResult(importFile, "*/*")
            }

            R.id.action_new_socks -> {
                startActivity(Intent(requireActivity(), SocksSettingsActivity::class.java))
            }

            R.id.action_new_http -> {
                startActivity(Intent(requireActivity(), HttpSettingsActivity::class.java))
            }

            R.id.action_new_ss -> {
                startActivity(Intent(requireActivity(), ShadowsocksSettingsActivity::class.java))
            }

            R.id.action_new_vmess -> {
                startActivity(Intent(requireActivity(), VMessSettingsActivity::class.java))
            }

            R.id.action_new_vless -> {
                startActivity(Intent(requireActivity(), VMessSettingsActivity::class.java).apply {
                    putExtra("vless", true)
                })
            }

            R.id.action_new_trojan -> {
                startActivity(Intent(requireActivity(), TrojanSettingsActivity::class.java))
            }

            R.id.action_new_hysteria -> {
                startActivity(Intent(requireActivity(), HysteriaSettingsActivity::class.java))
            }

            R.id.action_new_tuic -> {
                startActivity(Intent(requireActivity(), TuicSettingsActivity::class.java))
            }

            R.id.action_new_ssh -> {
                startActivity(Intent(requireActivity(), SSHSettingsActivity::class.java))
            }

            R.id.action_new_shadowtls -> {
                startActivity(Intent(requireActivity(), ShadowTLSSettingsActivity::class.java))
            }

            R.id.action_new_anytls -> {
                startActivity(Intent(requireActivity(), AnyTLSSettingsActivity::class.java))
            }

            R.id.action_new_snell -> {
                startActivity(Intent(requireActivity(), SnellSettingsActivity::class.java))
            }

            // 318：未解锁时入口本就不出现，这里再守一道，
            // 免得其它路径误触发一键生成。
            R.id.action_new_warp -> if (DataStore.warpUnlocked) {
                createWarpProfile()
            }

            R.id.action_new_wg -> {
                startActivity(
                    Intent(
                        requireActivity(),
                        light.rift.ui.profile.WireGuardSettingsActivity::class.java,
                    )
                )
            }

            R.id.action_new_masque -> {
                startActivity(Intent(requireActivity(), MasqueSettingsActivity::class.java))
            }

            R.id.action_new_naive -> {
                startActivity(Intent(requireActivity(), NaiveSettingsActivity::class.java))
            }

            R.id.action_new_sudoku -> {
                startActivity(Intent(requireActivity(), SudokuSettingsActivity::class.java))
            }

            R.id.action_new_config -> {
                startActivity(Intent(requireActivity(), ConfigSettingActivity::class.java))
            }

            R.id.action_new_chain -> {
                startActivity(Intent(requireActivity(), ChainSettingsActivity::class.java))
            }

            R.id.action_update_subscription -> {
                val group = DataStore.currentGroup()
                if (group.type != GroupType.SUBSCRIPTION) {
                    snackbar(R.string.group_not_subscription).show()
                    Logs.e("onMenuItemClick: Group(${group.displayName()}) is not subscription")
                } else {
                    runOnLifecycleDispatcher {
                        GroupUpdater.startUpdate(group, true)
                    }
                }
            }

            R.id.action_clear_traffic_statistics -> {
                runOnDefaultDispatcher {
                    // 0.2.21 -3：清全部节点（全部分组），不只当前组；同时把
                    // 每日桶（今日/本期/30天）也清掉。后台服务凭清除时间点
                    // 丢掉清之前攒的待刷量，见 TrafficLooper。
                    val profiles = RiftDatabase.proxyDao.getAll()
                    val toClear = mutableListOf<ProxyEntity>()
                    if (profiles.isNotEmpty()) for (profile in profiles) {
                        if (profile.tx != 0L || profile.rx != 0L) {
                            profile.tx = 0
                            profile.rx = 0
                            toClear.add(profile)
                        }
                    }
                    if (toClear.isNotEmpty()) {
                        ProfileManager.updateProfile(toClear)
                    }
                    TrafficStatsStore.clearAll()
                }
                // 波形图 -5：清完流量统计，波形也回到空闲基线，下次进首页
                // 重新读历史（已清空，不会把清之前的波形种回来）。
                if (::sparkline.isInitialized) sparkline.clearSamples()
                sparklineSeeded = false
            }

            R.id.action_connection_test_clear_results -> {
                // 251 审核 M2：组 id 在点击时同步定死，后台执行前
                // 用户切组也不能清到别的组头上。
                val clearGroupId = DataStore.currentGroupId()
                runOnDefaultDispatcher {
                    val profiles = RiftDatabase.proxyDao.getByGroup(clearGroupId)
                    for (profile in profiles) {
                        // M3：downloadSpeed 一并清——只清 status/ping
                        // 时旧速度残留，BY_SPEED 排序与速度行还会
                        // 拿旧值排/显。error 非空（吞吐失败）也清。
                        if (profile.status == 0 && profile.downloadSpeed == 0L &&
                            profile.error == null
                        ) continue
                        profile.status = 0
                        profile.ping = 0
                        profile.downloadSpeed = 0
                        profile.error = null
                        // M1：列级写回，不整行覆盖——清理与流量回写/
                        // 订阅更新并发时，整实体写回会把新值盖回旧值。
                        try {
                            RiftDatabase.proxyDao.updateTestResult(
                                profile.id, 0, 0, null
                            )
                            RiftDatabase.proxyDao.updateDownloadResult(
                                profile.id, 0, 0, null
                            )
                        } catch (e: Exception) {
                            Logs.w(e)
                        }
                        // noTraffic：行刷新不盖列表里更新的流量值。
                        ProfileManager.postUpdate(profile, noTraffic = true)
                    }
                    // 348：清完结果小部件延时胶囊跟上（选中
                    // 节点可能刚被清成未测）。
                    RiftWidgetProvider.requestRefresh(app)
                }
            }

            R.id.action_connection_test_delete_unavailable -> {
                runOnDefaultDispatcher {
                    val profiles = RiftDatabase.proxyDao.getByGroup(DataStore.currentGroupId())
                    val toClear = mutableListOf<ProxyEntity>()
                    if (profiles.isNotEmpty()) for (profile in profiles) {
                        // 298：未知（4）不清理——断网测的没证据。
                        if (NodeFilter.isFailed(profile.status)) {
                            toClear.add(profile)
                        }
                    }
                    if (toClear.isNotEmpty()) {
                        onMainDispatcher {
                            RiftAlertDialogBuilder(requireContext()).setTitle(R.string.confirm)
                                .setMessage(R.string.delete_confirm_prompt)
                                .setPositiveButton(R.string.yes) { _, _ ->
                                    deleteProfilesBulk(toClear)
                                }
                                .setNegativeButton(R.string.no, null)
                                .show()
                        }
                    }
                }
            }

            R.id.action_connection_test_delete_slow -> {
                runOnDefaultDispatcher {
                    val profiles = RiftDatabase.proxyDao.getByGroup(DataStore.currentGroupId())
                    // 只清测过且慢的：没测过（status 0 / ping 0）和测不通的（status 2/3）不在此列，后者走“清理不可用配置”。
                    val toClear =
                        profiles.filter { it.status == 1 && it.ping > slowPingThresholdMs }
                    if (toClear.isNotEmpty()) {
                        onMainDispatcher {
                            RiftAlertDialogBuilder(requireContext()).setTitle(R.string.confirm)
                                .setMessage(
                                    getString(R.string.delete_confirm_prompt) + "\n" +
                                            toClear.mapIndexedNotNull { index, proxyEntity ->
                                                if (index < 20) {
                                                    "${proxyEntity.displayName()} (${proxyEntity.ping} ms)"
                                                } else if (index == 20) {
                                                    "......"
                                                } else {
                                                    null
                                                }
                                            }.joinToString("\n")
                                )
                                .setPositiveButton(R.string.yes) { _, _ ->
                                    deleteProfilesBulk(toClear)
                                }
                                .setNegativeButton(R.string.no, null)
                                .show()
                        }
                    }
                }
            }

            R.id.action_remove_duplicate -> {
                runOnDefaultDispatcher {
                    val profiles = RiftDatabase.proxyDao.getByGroup(DataStore.currentGroupId())
                    val toClear = mutableListOf<ProxyEntity>()
                    val uniqueProxies = LinkedHashSet<Protocols.Deduplication>()
                    for (pf in profiles) {
                        // 审核 #9：实体层前置/DNS 入键，仅前置或 DNS
                        // 不同的节点不是重复，不许删。
                        val proxy = Protocols.Deduplication(
                            pf.requireBean(), pf.displayType(),
                            frontKey = if (pf.frontProxyId != 0L) {
                                "id:${pf.frontProxyId}"
                            } else "",
                            dnsServer = pf.dnsServer
                        )
                        if (!uniqueProxies.add(proxy)) {
                            toClear += pf
                        }
                    }
                    if (toClear.isNotEmpty()) {
                        onMainDispatcher {
                            RiftAlertDialogBuilder(requireContext()).setTitle(R.string.confirm)
                                .setMessage(
                                    getString(R.string.delete_confirm_prompt) + "\n" +
                                            toClear.mapIndexedNotNull { index, proxyEntity ->
                                                if (index < 20) {
                                                    proxyEntity.displayName()
                                                } else if (index == 20) {
                                                    "......"
                                                } else {
                                                    null
                                                }
                                            }.joinToString("\n")
                                )
                                .setPositiveButton(R.string.yes) { _, _ ->
                                    deleteProfilesBulk(toClear)
                                }
                                .setNegativeButton(R.string.no, null)
                                .show()
                        }
                    }
                }
            }

            // 排序：玻璃菜单点击直达这里，不经过 checkOrderMenu 挂在
            // MenuItem 上的监听（那条路只在系统子菜单时走），必须在此
            // 落盘，否则 ⋮→排序点了静默失效。
            R.id.action_order_origin -> applyGroupOrder(item, GroupOrder.ORIGIN)

            R.id.action_order_by_name -> applyGroupOrder(item, GroupOrder.BY_NAME)

            R.id.action_order_by_delay -> applyGroupOrder(item, GroupOrder.BY_DELAY)

            R.id.action_order_by_speed -> applyGroupOrder(item, GroupOrder.BY_SPEED)

            R.id.action_cancel_selection -> {
                getCurrentGroupFragment()?.adapter?.exitSelectionMode()
            }

            R.id.action_copy_share_links -> {
                copySelectedShareLinks()
            }

            R.id.action_delete_selected -> {
                val adapter = getCurrentGroupFragment()?.adapter
                if (adapter != null && adapter.selectionMode && adapter.selectedIds.isNotEmpty()) {
                    val selectedIds = adapter.selectedIds.toSet()
                    runOnDefaultDispatcher {
                        val profiles = RiftDatabase.proxyDao.getByGroup(DataStore.currentGroupId())
                            .filter { it.id in selectedIds }
                        if (profiles.isNotEmpty()) {
                            onMainDispatcher {
                                RiftAlertDialogBuilder(requireContext()).setTitle(R.string.confirm)
                                    .setMessage(
                                        getString(R.string.delete_confirm_prompt) + "\n" +
                                                profiles.mapIndexedNotNull { index, proxyEntity ->
                                                    if (index < 20) {
                                                        proxyEntity.displayName()
                                                    } else if (index == 20) {
                                                        "......"
                                                    } else {
                                                        null
                                                    }
                                                }.joinToString("\n")
                                    )
                                    .setPositiveButton(R.string.yes) { _, _ ->
                                        adapter.exitSelectionMode()
                                        deleteProfilesBulk(profiles)
                                    }
                                    .setNegativeButton(R.string.no, null)
                                    .show()
                            }
                        }
                    }
                }
            }

            R.id.action_connection_tcp_ping -> {
                pingTest(false)
            }

            R.id.action_connection_url_test -> {
                urlTest()
            }

            R.id.action_connection_retest_failed -> {
                urlTest(onlyFailed = true)
            }

            R.id.action_connection_download_test -> {
                downloadTest()
            }
        }
        return true
    }

    /** -115 A9：三个批量删除动作（删不可用/删慢节点/删重复）共用：查引用
     * 待删节点的规则，有规则先弹一次转移窗（一个目标管全部列出的规则），
     * 确认后再 UI 删除、后台删节点改规则；没规则走老路不变。批量删除
     * 没有 undo，直接在同一个后台任务里先改规则、再删节点。
     * 审核 #1：含运行中节点时先明示并排除——单删对运行中节点是置灰
     * 禁删的，批量删不能绕过：删掉运行中节点服务不停、界面出口与
     * 实际不一致。failover 组实际成员也算运行中。 */
    private fun deleteProfilesBulk(profiles: List<ProxyEntity>) {
        val runningIds = if (DataStore.serviceState.started) {
            setOf(DataStore.currentProfile, failoverDisplayNodeId(activity)) - 0L
        } else {
            emptySet()
        }
        val running = profiles.filter { it.id in runningIds }
        if (running.isNotEmpty()) {
            val rest = profiles.filter { it.id !in runningIds }
            val names = running.joinToString("\n") { it.displayName() }
            val builder = RiftAlertDialogBuilder(requireContext())
                .setTitle(R.string.confirm)
                .setMessage(
                    if (rest.isEmpty()) {
                        getString(R.string.bulk_delete_running_only, names)
                    } else {
                        getString(R.string.bulk_delete_running_excluded, names, rest.size)
                    }
                )
            if (rest.isEmpty()) {
                builder.setPositiveButton(android.R.string.ok, null)
            } else {
                builder.setPositiveButton(R.string.yes) { _, _ ->
                    deleteProfilesBulkChecked(rest)
                }.setNegativeButton(R.string.no, null)
            }
            builder.show()
            return
        }
        deleteProfilesBulkChecked(profiles)
    }

    private fun deleteProfilesBulkChecked(profiles: List<ProxyEntity>) {
        runOnDefaultDispatcher {
            val rules = ProfileManager.rulesReferencingProfiles(profiles.map { it.id })
            onMainDispatcher {
                if (rules.isEmpty()) {
                    deleteProfilesBulkNow(profiles, emptyMap())
                } else {
                    RuleTransferDialog.show(
                        requireContext(), rules, profiles.map { it.id }.toSet()
                    ) { target ->
                        deleteProfilesBulkNow(
                            profiles, profiles.associate { it.id to target }
                        )
                    }
                }
            }
        }
    }

    private fun deleteProfilesBulkNow(
        profiles: List<ProxyEntity>,
        transfers: Map<Long, Long>,
    ) {
        // 审核 #18：configurationList 无条件移除——搜索过滤中被删节点不在
        // 可视 id 表里，只在 index>=0 时移除会残留，改查询词可「复活」
        // 并被选中。被过滤掉的没有 notifyItemRemoved，订阅卡计数靠
        // 末尾一次 notifyDataSetChanged 刷新。
        var needRefresh = false
        for (profile in profiles) {
            adapter.groupFragments[DataStore.selectedGroup]?.adapter?.apply {
                val wasListed = configurationList.remove(profile.id) != null
                val index = configurationIdList.indexOf(profile.id)
                if (index >= 0) {
                    configurationIdList.removeAt(index)
                    notifyItemRemoved(index)
                } else if (wasListed) {
                    needRefresh = true
                }
            }
        }
        if (needRefresh) {
            adapter.groupFragments[DataStore.selectedGroup]?.adapter
                ?.notifyDataSetChanged()
        }
        runOnDefaultDispatcher {
            var orphanedRules = 0
            val deletingIds = profiles.map { it.id }.toSet()
            // 审核 #2：删前数前置/链式/分组前后置引用，删后明示，
            // 与单删同一套计数，不静默悬空。
            val orphanedRefs = ProfileManager.countOrphanedRefs(deletingIds)
            for (profile in profiles) {
                // -115 A9：先改规则、再删节点：已转移的规则不计入悬空数。
                transfers[profile.id]?.let { target ->
                    ProfileManager.retargetRules(profile.id, target, deletingIds)
                }
                orphanedRules += ProfileManager.deleteProfile2(profile.groupId, profile.id)
            }
            // 审核 #18：广播 onRemoved（deleteProfile2 不通知）——未分组
            // 删空时标签靠 GroupPagerAdapter.onRemoved 收起，不广播会残留。
            for (profile in profiles) {
                ProfileManager.iterator { this.onRemoved(profile.groupId, profile.id) }
            }
            ProfileManager.toastOrphanedRules(orphanedRules)
            ProfileManager.toastOrphanedRefs(orphanedRefs)
        }
    }

    inner class TestDialog {
        val binding = LayoutProgressListBinding.inflate(layoutInflater)
        val builder = RiftAlertDialogBuilder(requireContext()).setView(binding.root)
            .setPositiveButton(R.string.minimize) { _, _ ->
                minimize()
            }
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                cancel()
            }
            .setCancelable(false)

        lateinit var cancel: () -> Unit
        lateinit var minimize: () -> Unit

        val dialogStatus = AtomicInteger(0) // 1: hidden 2: cancelled
        var notification: ConnectionTestNotification? = null

        /**
         * 下载测速覆盖行状态文案：成功显示速度、失败显示原因；
         * 第二项为是否错误（251 审核 M7：错误红字，不与成功同色）。
         * 返回 null 沿用原有分支。
         */
        var statusTextOverride: ((ProxyEntity) -> Pair<String, Boolean>?)? = null

        val results: MutableSet<ProxyEntity> = ConcurrentHashMap.newKeySet()
        var proxyN = 0
        val finishedN = AtomicInteger(0)

        fun update(profile: ProxyEntity) {
            if (dialogStatus.get() != 2) {
                results.add(profile)
            }
            runOnMainDispatcher {
                val context = context ?: return@runOnMainDispatcher
                val progress = finishedN.addAndGet(1)
                val status = dialogStatus.get()
                notification?.updateNotification(
                    progress,
                    proxyN,
                    progress >= proxyN || status == 2
                )
                if (status >= 1) return@runOnMainDispatcher
                if (!isAdded) return@runOnMainDispatcher

                // refresh dialog

                var profileStatusText: String? = null
                var profileStatusColor = 0

                // 下载测速：成功行显示速度（绿），失败行显示原因
                // （红，M7）；无覆盖时沿用原有分支。
                val override = statusTextOverride?.invoke(profile)
                if (override != null) {
                    profileStatusText = override.first
                    profileStatusColor = context.getColour(
                        if (override.second) {
                            R.color.material_red_500
                        } else {
                            R.color.material_green_500
                        }
                    )
                } else when (profile.status) {
                    -1 -> {
                        profileStatusText = profile.error
                        profileStatusColor = context.getColorAttr(android.R.attr.textColorSecondary)
                    }

                    0 -> {
                        profileStatusText = getString(R.string.connection_test_testing)
                        profileStatusColor = context.getColorAttr(android.R.attr.textColorSecondary)
                    }

                    1 -> {
                        profileStatusText = getString(R.string.available, profile.ping)
                        profileStatusColor = context.getColour(R.color.material_green_500)
                    }

                    2 -> {
                        profileStatusText = profile.error
                        profileStatusColor = context.getColour(R.color.material_red_500)
                    }

                    3 -> {
                        val err = profile.error ?: ""
                        val msg = Protocols.genFriendlyMsg(err)
                        profileStatusText = if (msg != err) msg else getString(R.string.unavailable)
                        profileStatusColor = context.getColour(R.color.material_red_500)
                    }

                    NodeFilter.STATUS_UNKNOWN -> {
                        // 301：未知灰显但文案保留（超时/域名不存在），
                        // 原始长报错映射短文案，映射不了显未知。
                        profileStatusText = unknownStatusText(profile.error)
                        profileStatusColor =
                            context.getColour(R.color.color_rift_secondary_text)
                    }
                }

                val text = SpannableStringBuilder().apply {
                    append("\n" + profile.displayName())
                    append("\n")
                    append(
                        profile.displayType(),
                        ForegroundColorSpan(context.getProtocolColor(profile.type)),
                        SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    append(" ")
                    append(
                        profileStatusText,
                        ForegroundColorSpan(profileStatusColor),
                        SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    append("\n")
                }

                binding.nowTesting.text = text
                binding.progress.text = "$progress / $proxyN"
            }
        }

    }

    // 批量测速补齐（0.2.29 -13）：测完自动按延迟排；清理慢节点只删测过（status 1）且延迟超阈值的。
    private val slowPingThresholdMs = 1000

    /**
     * 测速互斥锁心跳（251 审核 M1）：锁 TTL 10 分钟，吞吐逐个测
     * 一轮很容易超过（60 节点 × 30s 上限）。不续期的话锁过期后
     * 自动轮次/订阅流水线会以为没人测、并发开跑互相盖结果。
     * 每分钟把 manual:<ts> 刷新一次；tokenRef 始终持有最新令牌，
     * 释放时按令牌精确比对，只清自己的锁。调用方在轮次结束时
     * cancel 返回的 Job。只在锁仍是自己持有时才续，不抢别人的。
     */
    private fun startTestMutexHeartbeat(
        scope: CoroutineScope,
        tokenRef: AtomicReference<String>,
    ): Job = scope.launch(Dispatchers.IO) {
        while (isActive) {
            delay(60_000L)
            val mine = tokenRef.get()
            val cur = DataStore.configurationStore.getString(AutoSpeedTest.MUTEX_KEY, "") ?: ""
            if (cur != mine) break
            val renewed = "manual:${System.currentTimeMillis()}"
            DataStore.configurationStore.putString(AutoSpeedTest.MUTEX_KEY, renewed)
            tokenRef.set(renewed)
        }
    }

    /** 释放测速互斥锁：只清自己令牌的那把，不误清后来一轮的锁。 */
    private fun releaseTestMutex(tokenRef: AtomicReference<String>) {
        val cur = DataStore.configurationStore.getString(AutoSpeedTest.MUTEX_KEY, "") ?: ""
        if (cur == tokenRef.get()) {
            DataStore.configurationStore.putString(AutoSpeedTest.MUTEX_KEY, "")
        }
        DataStore.runningTest = false
    }

    // 测完自动按延迟排（0.2.29 -14 修 -13 的竞态）：
    // -13 是 fire-and-forget：排序和存结果各跑各的，reloadProfiles 读库时
    // 还是旧延迟，通知也可能先于落盘到，排序就丢了。
    // -14 按顺序来：先落盘结果，再改排序，最后直接刷新列表，不靠通知时序。
    // 251 审核 M2/M5：只排被测组（group 在测速开始时定死，测速期间
    // 切组不误伤当前组）；空结果（空重测）不动排序。
    private fun autoSortByDelayAfterTest(results: Collection<ProxyEntity>, testedGroup: ProxyGroup) {
        if (results.isEmpty()) return
        runOnDefaultDispatcher {
            // 1. 先把测速结果落盘，reloadProfiles 读库才能看到新延迟
            // 列级写回（I17）：整实体写回会盖掉并发的流量回写。
            results.forEach {
                try {
                    RiftDatabase.proxyDao.updateTestResult(it.id, it.status, it.ping, it.error)
                } catch (e: Exception) {
                    Logs.w(e)
                }
            }
            // 批量测速/重测落盘后补一次小部件刷新：延迟胶囊读
            // 库里 ping，不刷会一直显示旧延迟（没小部件时
            // requestRefresh 查完 ids 直接返回）。放组行现读
            // 之前，组被删提前 return 也不漏。
            RiftWidgetProvider.requestRefresh(app)
            // 2. 改被测组排序为按延迟（落盘 + 发通知）。组行现读，
            // 不拿测速开始时的旧实体整行覆盖期间的改名/订阅更新。
            val group = RiftDatabase.groupDao.getById(testedGroup.id) ?: return@runOnDefaultDispatcher
            if (group.order != GroupOrder.BY_DELAY) {
                group.order = GroupOrder.BY_DELAY
                GroupManager.updateGroup(group)
            }
            // 3. 直接刷新被测组的列表，不等 GroupManager 通知；
            // 工具栏勾选只在用户还停留在被测组时才动。
            runOnMainDispatcher {
                getGroupFragment(testedGroup.id)?.let {
                    it.proxyGroupOrNull()?.order = GroupOrder.BY_DELAY
                    it.adapter?.reloadProfiles()
                }
                if (DataStore.selectedGroup == testedGroup.id) {
                    toolbar.menu.findItem(R.id.action_order_by_delay)?.isChecked = true
                }
            }
        }
    }

    // 301：未知态显示文案——短文案（超时/域名不存在/未知等）
    // 原样灰显；原始长报错走 genFriendlyMsg 映射，映射不了
    // （返回原文）显未知，不把堆栈贴到列表行上。
    private fun unknownStatusText(error: String?): String =
        TcpTestVerdict.displayText(
            error, getString(R.string.connection_test_unknown)
        ) { Protocols.genFriendlyMsg(it) }

    // 298：测速失败时网络已断/未验证/切网的，改标未知（灰），
    // 不标不可用（红），清理不可用跳过未知，不误杀。
    private fun applyUnknownIfNetworkSuspect(
        profile: ProxyEntity,
        netStart: TestNetworkGuard.Snapshot,
    ) {
        if (TestNetworkGuard.networkSuspect(netStart, TestNetworkGuard.capture())) {
            profile.status = NodeFilter.STATUS_UNKNOWN
            profile.ping = 0
            profile.error = getString(R.string.connection_test_unknown)
        }
    }

    // 列级写回单条测速结果（I17，与下载测速一致）：整实体写回会盖掉
    // 测速期间 TrafficLooper 的流量回写；行刷新走 postUpdate，不动库。
    private suspend fun writeTestResult(profile: ProxyEntity) {
        try {
            RiftDatabase.proxyDao.updateTestResult(
                profile.id, profile.status, profile.ping, profile.error
            )
        } catch (e: Exception) {
            Logs.w(e)
        }
        try {
            ProfileManager.postUpdate(profile)
        } catch (e: Exception) {
            Logs.w(e)
        }
        // 348 真机：4x1/4x2 延时刷新慢——批量测速完成有
        // 刷新，单节点测速/状态卡重测落盘却没人叫小部件，
        // 胶囊停在旧延时等下一次状态变化。选中节点结果
        // 一落盘就刷（去抖在 provider 侧，批量时合并）；
        // 非选中节点不刷，免得批量每台都广播。
        if (profile.id == DataStore.selectedProxy) {
            RiftWidgetProvider.requestRefresh(app)
        }
    }

    @OptIn(DelicateCoroutinesApi::class)
    @Suppress("EXPERIMENTAL_API_USAGE")
    fun pingTest(icmpPing: Boolean) {
        if (DataStore.runningTest) return else DataStore.runningTest = true
        // Cross-process mutex (step ②): skip while the auto worker is testing.
        // -79 B-I3：原子抢占——两个进程同时读到空键会双双开跑；抢不到
        // 时提示一声再退（以前是静默不跑，用户点了以为没反应）。
        val testStartMs = System.currentTimeMillis()
        if (!DataStore.configurationStore.tryAcquireTestMutex(
                AutoSpeedTest.MUTEX_KEY, "manual:$testStartMs", "auto:",
                testStartMs, AutoSpeedTest.MUTEX_TTL_MS
            )
        ) {
            DataStore.runningTest = false
            context?.let {
                Toast.makeText(it, R.string.auto_speed_test_running, Toast.LENGTH_SHORT).show()
            }
            return
        }
        val tokenRef = AtomicReference("manual:$testStartMs")
        val test = TestDialog()
        val dialog = test.builder.show()
        val testJobs = mutableListOf<Job>()
        val group = DataStore.currentGroup()
        // 选中集在入口同步快照：后台读库前用户切组/改选，
        // 不能把别组的选中 id 套到被测组上（M2 同类）。
        val selectedIds = getCurrentGroupFragment()?.adapter
            ?.takeIf { it.selectionMode && it.selectedIds.isNotEmpty() }
            ?.selectedIds?.toSet()

        val mainJob = runOnDefaultDispatcher {
            val heartbeat = startTestMutexHeartbeat(this, tokenRef)
            try {
            val allProfiles = RiftDatabase.proxyDao.getByGroup(group.id).filter {
                if (icmpPing) {
                    if (it.requireBean().canICMPing()) {
                        return@filter true
                    }
                } else {
                    if (it.requireBean().canTCPing()) {
                        return@filter true
                    }
                }
                return@filter false
            }
            // Multi-select (step ②): batch-test only the checked rows.
            val profilesList =
                if (selectedIds != null) {
                    allProfiles.filter { it.id in selectedIds }
                } else allProfiles
            test.proxyN = profilesList.size
            val profiles = ConcurrentLinkedQueue(profilesList)
            repeat(DataStore.connectionTestConcurrent) {
                testJobs.add(launch(Dispatchers.IO) {
                    while (isActive) {
                        val profile = profiles.poll() ?: break

                        profile.status = 0
                        val serverAddress = profile.requireBean().serverAddress
                        var addresses = listOf(serverAddress)
                        if (!serverAddress.isIpAddress()) {
                            // 301 根源修复：解析与核心同源（直连
                            // DNS/按节点 DNS 经底层网络直查，不
                            // 回退系统 DNS），3 秒预算隔离池；
                            // 解析失败落未知，连接失败也落未知。
                            val outcome = TestDnsResolver.resolve {
                                CoreDnsResolver.resolve(
                                    profile.dnsServer, serverAddress
                                )
                            }
                            if (outcome is TestDnsResolver.Outcome.Resolved) {
                                addresses = outcome.addresses
                            } else if (TestDnsResolver.fallsToUnknown(outcome)) {
                                if (!isActive) break
                                profile.status = NodeFilter.STATUS_UNKNOWN
                                profile.ping = 0
                                profile.error = getString(
                                    if (outcome is
                                        TestDnsResolver.Outcome.PoolFull
                                    ) {
                                        R.string.connection_test_unknown
                                    } else {
                                        R.string.connection_test_domain_not_found
                                    }
                                )
                                writeTestResult(profile)
                                test.update(profile)
                                continue
                            }
                        }
                        if (!isActive) break
                        try {
                            if (icmpPing) {
                                // removed
                            } else {
                                val elapsed = TcpDialer.dial(
                                    addresses,
                                    profile.requireBean().serverPort
                                )
                                if (!isActive) break
                                profile.status = 1
                                profile.ping = elapsed
                                // M7：成功清旧 error，不留残留原因。
                                profile.error = null
                                writeTestResult(profile)
                                test.update(profile)
                            }
                        } catch (e: Exception) {
                            if (!isActive) break
                            val message = e.readableMessage

                            // 301：TCP 直连一切失败落未知（灰），
                            // 文案保留；判不可用只留 URL 测速。
                            profile.status = TcpTestVerdict.failureStatus()
                            profile.ping = 0
                            if (icmpPing) {
                                profile.error = getString(R.string.connection_test_unreachable)
                            } else {
                                profile.error = when (TcpTestVerdict.failureKind(message)) {
                                    TcpTestVerdict.FailureKind.TIMEOUT ->
                                        getString(R.string.connection_test_timeout)
                                    TcpTestVerdict.FailureKind.REFUSED ->
                                        getString(R.string.connection_test_refused)
                                    TcpTestVerdict.FailureKind.UNREACHABLE ->
                                        getString(R.string.connection_test_unreachable)
                                    TcpTestVerdict.FailureKind.OTHER -> message
                                }
                            }
                            writeTestResult(profile)
                            test.update(profile)
                        }
                    }
                })
            }

            testJobs.joinAll()

            runOnMainDispatcher {
                autoSortByDelayAfterTest(test.results, group)
                test.cancel()
            }
            } finally {
                heartbeat.cancel()
            }
        }
        test.cancel = {
            test.dialogStatus.set(2)
            // 最小化后取消：在飞节点不会再有 update，通知在这里撤。
            test.notification?.updateNotification(0, 0, true)
            dialog.dismiss()
            runOnDefaultDispatcher {
                mainJob.cancel()
                testJobs.forEach { it.cancel() }
                // H2 同类：等子任务真正停下才放锁。joinAll 被取消
                // 时立即抛，但父 Job 要等子任务实际结束才完成，
                // join() 等的就是这个；提前放锁会让下一轮并发开跑。
                mainJob.join()
                releaseTestMutex(tokenRef)
                // 中途取消已落盘的部分结果也要让小部件延迟
                // 胶囊跟上；正常完成时与 autoSort 的刷新先后
                // 两次重画无害（provider 侧有去抖）。
                RiftWidgetProvider.requestRefresh(app)
            }
        }
        test.minimize = {
            test.dialogStatus.set(1)
            test.notification = ConnectionTestNotification(
                dialog.context,
                "[${group.displayName()}] ${getString(R.string.connection_test)}"
            )
            dialog.hide()
        }
    }

    /** 单节点测速（2026-11-13，0.2.23 -4）：节点卡 ⋮ 菜单“测速”用，只测这一个节点，
     * 不弹批量测速框；结果写回 profile，updateProfile 触发单项刷新。
     * TCP 直连逻辑与 pingTest 的单节点分支一致（3 秒超时）。 */
    @OptIn(DelicateCoroutinesApi::class)
    fun testSingleProfile(profile: ProxyEntity) {
        if (DataStore.runningTest) return
        // Hy2/TUIC/WireGuard/MASQUE 是 UDP 协议，TCP 直连本来就连不上，
        // canTCPing() 都是 false；批量与自动测速都按它过滤，只有单测漏了
        // 守卫，失败会把“连接重置”写到卡片上一直留着误导选节点。
        // 守卫放互斥锁之前：这条路不跑 TCP，不占测速互斥。
        if (!profile.requireBean().canTCPing()) {
            if (DataStore.serviceState.connected && DataStore.selectedProxy == profile.id) {
                // 已连接的当前节点：走隧道内 URL 测速，与状态卡延时徽章“重测”
                // 同一条路（MainActivity.urlTest → 服务 urlTest）。
                val mainActivity = activity as? MainActivity ?: return
                runOnDefaultDispatcher {
                    val netStart = TestNetworkGuard.capture()
                    profile.status = 0
                    writeTestResult(profile)
                    try {
                        val elapsed = mainActivity.urlTest()
                        profile.status = 1
                        profile.ping = elapsed
                        profile.error = null
                        writeTestResult(profile)
                    } catch (e: Exception) {
                        // 切换节点时核心关闭会被掐断，不是节点不通，不写失败。
                        val message = e.readableMessage
                        if (message.contains("use of closed network connection", ignoreCase = true) ||
                            message.contains("not started", ignoreCase = true)
                        ) return@runOnDefaultDispatcher
                        // endpoint 隧道等满等待窗仍未就绪落
                        // 未知不判死，同批量 URL 测速口径
                        // （此前单测漏了这条，慢建隧道的
                        // MASQUE 节点单测必标红）。
                        if (NodeFilter.isEndpointNotReady(message)) {
                            profile.status =
                                NodeFilter.STATUS_UNKNOWN
                            profile.ping = 0
                            profile.error = getString(
                                R.string
                                    .connection_test_tunnel_establishing
                            )
                        } else {
                            profile.status = 2
                            profile.error = message
                            applyUnknownIfNetworkSuspect(
                                profile, netStart
                            )
                        }
                        writeTestResult(profile)
                    }
                }
            } else {
                // 未连接：不写任何失败结果，只提示一声。
                context?.let {
                    Toast.makeText(
                        it, R.string.connection_test_tcp_not_supported, Toast.LENGTH_SHORT
                    ).show()
                }
            }
            return
        }
        // -79 B-I3：单节点测速也参加跨进程互斥。原先它既不读互斥键、
        // 也不置 runningTest，和自动轮次 / 手动批量撞车时互相盖延迟。
        val testStartMs = System.currentTimeMillis()
        if (!DataStore.configurationStore.tryAcquireTestMutex(
                AutoSpeedTest.MUTEX_KEY, "manual:$testStartMs", "auto:",
                testStartMs, AutoSpeedTest.MUTEX_TTL_MS
            )
        ) {
            context?.let {
                Toast.makeText(it, R.string.auto_speed_test_running, Toast.LENGTH_SHORT).show()
            }
            return
        }
        DataStore.runningTest = true
        runOnDefaultDispatcher {
            try {
            profile.status = 0
            writeTestResult(profile)
            val serverAddress = profile.requireBean().serverAddress
            var addresses = listOf(serverAddress)
            if (!serverAddress.isIpAddress()) {
                // 301：同批量，解析与核心同源，失败落未知。
                val outcome = TestDnsResolver.resolve {
                    CoreDnsResolver.resolve(profile.dnsServer, serverAddress)
                }
                if (outcome is TestDnsResolver.Outcome.Resolved) {
                    addresses = outcome.addresses
                } else if (TestDnsResolver.fallsToUnknown(outcome)) {
                    profile.status = NodeFilter.STATUS_UNKNOWN
                    profile.ping = 0
                    profile.error = getString(
                        if (outcome is TestDnsResolver.Outcome.PoolFull) {
                            R.string.connection_test_unknown
                        } else {
                            R.string.connection_test_domain_not_found
                        }
                    )
                    writeTestResult(profile)
                    return@runOnDefaultDispatcher
                }
            }
            try {
                val elapsed = TcpDialer.dial(
                    addresses, profile.requireBean().serverPort
                )
                profile.status = 1
                profile.ping = elapsed
                profile.error = null
            } catch (e: Exception) {
                // 301：同批量，TCP 一切失败落未知，文案保留。
                val message = e.readableMessage
                profile.status = TcpTestVerdict.failureStatus()
                profile.ping = 0
                profile.error = when (TcpTestVerdict.failureKind(message)) {
                    TcpTestVerdict.FailureKind.TIMEOUT ->
                        getString(R.string.connection_test_timeout)
                    TcpTestVerdict.FailureKind.REFUSED ->
                        getString(R.string.connection_test_refused)
                    TcpTestVerdict.FailureKind.UNREACHABLE ->
                        getString(R.string.connection_test_unreachable)
                    TcpTestVerdict.FailureKind.OTHER -> message
                }
            }
            writeTestResult(profile)
            } finally {
                // 只清自己的键；finally 里清，保证异常 / 提前 return 也不漏。
                val curMutex =
                    DataStore.configurationStore.getString(AutoSpeedTest.MUTEX_KEY, "") ?: ""
                if (curMutex == "manual:$testStartMs") {
                    DataStore.configurationStore.putString(AutoSpeedTest.MUTEX_KEY, "")
                }
                DataStore.runningTest = false
            }
        }
    }

    @OptIn(DelicateCoroutinesApi::class)
    fun urlTest(onlyFailed: Boolean = false) {
        if (DataStore.runningTest) return else DataStore.runningTest = true
        // Cross-process mutex (step ②): skip while the auto worker is testing.
        // -79 B-I3：原子抢占——两个进程同时读到空键会双双开跑；抢不到
        // 时提示一声再退（以前是静默不跑，用户点了以为没反应）。
        val testStartMs = System.currentTimeMillis()
        if (!DataStore.configurationStore.tryAcquireTestMutex(
                AutoSpeedTest.MUTEX_KEY, "manual:$testStartMs", "auto:",
                testStartMs, AutoSpeedTest.MUTEX_TTL_MS
            )
        ) {
            DataStore.runningTest = false
            context?.let {
                Toast.makeText(it, R.string.auto_speed_test_running, Toast.LENGTH_SHORT).show()
            }
            return
        }
        val tokenRef = AtomicReference("manual:$testStartMs")
        val test = TestDialog()
        val dialog = test.builder.show()
        val testJobs = mutableListOf<Job>()
        val group = DataStore.currentGroup()
        // 选中集入口同步快照（M2 同类，见 pingTest）。
        val selectedIds = getCurrentGroupFragment()?.adapter
            ?.takeIf { it.selectionMode && it.selectedIds.isNotEmpty() }
            ?.selectedIds?.toSet()

        val mainJob = runOnDefaultDispatcher {
            val heartbeat = startTestMutexHeartbeat(this, tokenRef)
            val netStart = TestNetworkGuard.capture()
            try {
            val allProfiles = RiftDatabase.proxyDao.getByGroup(group.id)
            // Multi-select (step ②): batch-test only the checked rows.
            val selectedList =
                if (selectedIds != null) {
                    allProfiles.filter { it.id in selectedIds }
                } else allProfiles
            // 250：只重测失败——在多选/全量基础上再筛 status 失败；
            // 298 未知一并捞回重测，口径见 NodeFilter.isRetestable。
            val profilesList = if (onlyFailed) {
                selectedList.filter { NodeFilter.isRetestable(it.status) }
            } else selectedList
            if (profilesList.isEmpty()) {
                // M5：空重测只 Toast 明示，不动排序、不误测可用
                // 节点；锁由 test.cancel 的等停释放统一收尾。
                runOnMainDispatcher {
                    context?.let {
                        Toast.makeText(
                            it,
                            if (onlyFailed) {
                                R.string.retest_failed_none
                            } else {
                                // 空组是没节点可测，不是下载测速
                                // 的「先做延迟测速」，文案分开。
                                R.string.connection_test_no_nodes
                            },
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    test.cancel()
                }
                return@runOnDefaultDispatcher
            }
            test.proxyN = profilesList.size
            val profiles = ConcurrentLinkedQueue(profilesList)
            repeat(DataStore.connectionTestConcurrent) {
                testJobs.add(launch(Dispatchers.IO) {
                    val urlTest = UrlTest() // note: this is NOT in bg process
                    while (isActive) {
                        val profile = profiles.poll() ?: break
                        profile.status = 0

                        try {
                            val result = urlTest.doTest(profile)
                            if (!isActive) break
                            profile.status = 1
                            profile.ping = result
                            // M7：成功清旧 error。
                            profile.error = null
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            if (!isActive) break
                            // 370：endpoint 等满等待窗仍未就绪
                            // 落未知不判死（见 NodeFilter）。
                            if (NodeFilter.isEndpointNotReady(
                                    e.readableMessage
                                )
                            ) {
                                profile.status =
                                    NodeFilter.STATUS_UNKNOWN
                                profile.ping = 0
                                profile.error = getString(
                                    R.string
                                        .connection_test_tunnel_establishing
                                )
                            } else {
                                profile.status = 3
                                profile.error = e.readableMessage
                                applyUnknownIfNetworkSuspect(
                                    profile, netStart
                                )
                            }
                        }

                        writeTestResult(profile)
                        test.update(profile)
                    }
                })
            }

            testJobs.joinAll()

            runOnMainDispatcher {
                autoSortByDelayAfterTest(test.results, group)
                test.cancel()
            }
            } finally {
                heartbeat.cancel()
            }
        }
        test.cancel = {
            test.dialogStatus.set(2)
            // 最小化后取消：在飞节点不会再有 update，通知在这里撤。
            test.notification?.updateNotification(0, 0, true)
            dialog.dismiss()
            runOnDefaultDispatcher {
                mainJob.cancel()
                testJobs.forEach { it.cancel() }
                // H2 同类：等真正停下才放锁（见 pingTest）。
                mainJob.join()
                releaseTestMutex(tokenRef)
                // 中途取消已落盘的部分结果也要让小部件延迟
                // 胶囊跟上；正常完成时与 autoSort 的刷新先后
                // 两次重画无害（provider 侧有去抖）。
                RiftWidgetProvider.requestRefresh(app)
            }
        }
        test.minimize = {
            test.dialogStatus.set(1)
            test.notification = ConnectionTestNotification(
                dialog.context,
                "[${group.displayName()}] ${getString(R.string.connection_test)}"
            )
            dialog.hide()
        }
    }

    /**
     * 按节点下载测速（同行批第 4 项）：⋮ 菜单入口，与 TCP ping / URL test
     * 并列，复用多选批量（只测选中 / 全部）。只测延迟可用节点。
     *
     * 251 审核 H1：入口先数清要测几个节点。免确认只限 WiFi 且系统
     * 标记非计量（NOT_METERED）；计量 WiFi/移动数据先弹确认，报
     * 「N 个节点、每节点最多约 X MB、合计最多约 N×X MB（整轮上限
     * 封顶）」。整轮总量上限在 startDownloadTest 里逐个预留执行。
     * 组与选中集在入口同步快照，确认弹窗开着时切组/改选不影响
     * 这一轮（M2）。自动测速不跑下载。
     */
    // 确认弹窗/数节点期间防连点：第二次点击直接忽略，不叠弹窗。
    private val downloadConfirmShowing = AtomicBoolean(false)

    fun downloadTest() {
        if (DataStore.runningTest) {
            context?.let {
                Toast.makeText(it, R.string.connection_test_running, Toast.LENGTH_SHORT).show()
            }
            return
        }
        if (!downloadConfirmShowing.compareAndSet(false, true)) return
        val groupId = getCurrentGroupFragment()?.proxyGroupOrNull()?.id
            ?: DataStore.currentGroupId()
        val selectedIds = getCurrentGroupFragment()?.adapter
            ?.takeIf { it.selectionMode && it.selectedIds.isNotEmpty() }
            ?.selectedIds?.toSet()
        // 设置在入口快照：确认文案的 X 与实际执行的单节点封顶一致，
        // 弹窗开着时改设置不让估算与执行对不上。
        val perNodeMB = DataStore.downloadTestMaxMB
        val maxSeconds = DataStore.downloadTestMaxSeconds
        val link = DataStore.downloadTestURL
        runOnDefaultDispatcher {
            val nodeCount = RiftDatabase.proxyDao.getByGroup(groupId).count {
                (selectedIds == null || it.id in selectedIds) &&
                    SpeedSort.isThroughputCandidate(it.status)
            }
            runOnMainDispatcher {
                if (!isAdded || context == null) {
                    downloadConfirmShowing.set(false)
                    return@runOnMainDispatcher
                }
                if (DataStore.runningTest) {
                    downloadConfirmShowing.set(false)
                    Toast.makeText(
                        requireContext(), R.string.connection_test_running, Toast.LENGTH_SHORT
                    ).show()
                    return@runOnMainDispatcher
                }
                if (nodeCount == 0) {
                    // M5：一个可用节点都没有，只 Toast，不开测速框、
                    // 不动排序。
                    downloadConfirmShowing.set(false)
                    Toast.makeText(
                        requireContext(), R.string.download_test_no_available, Toast.LENGTH_LONG
                    ).show()
                    return@runOnMainDispatcher
                }
                // VPN 开着时 activeNetwork 是 VPN 网络，caps 不带
                // WiFi 传输，免确认恒失效（每次都弹）。改遍历物理
                // 网络：排除 VPN，取已验证（VALIDATED）的 WiFi 判
                // 传输与计量——待命蜂窝无 VALIDATED 不抢判；WiFi
                // 未验证（门户/无网、实际走蜂窝）不免确认，走
                // 确认的保守侧。
                val wifiCaps = RiftApp.connectivity.allNetworks
                    .mapNotNull { RiftApp.connectivity.getNetworkCapabilities(it) }
                    .firstOrNull {
                        !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                            it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                            it.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    }
                val isWifi = wifiCaps != null
                val isNotMetered = wifiCaps?.hasCapability(
                    NetworkCapabilities.NET_CAPABILITY_NOT_METERED
                ) == true
                if (!ThroughputBudget.needsConfirmation(isWifi, isNotMetered)) {
                    downloadConfirmShowing.set(false)
                    startDownloadTest(groupId, selectedIds, perNodeMB, maxSeconds, link)
                    return@runOnMainDispatcher
                }
                val dialog = RiftAlertDialogBuilder(requireContext())
                    .setTitle(R.string.confirm)
                    .setMessage(
                        getString(
                            R.string.download_test_confirm,
                            nodeCount,
                            perNodeMB,
                            ThroughputBudget.effectiveTotalMB(nodeCount, perNodeMB),
                            ThroughputBudget.TOTAL_CAP_MB
                        )
                    )
                    .setPositiveButton(R.string.yes) { _, _ ->
                        startDownloadTest(groupId, selectedIds, perNodeMB, maxSeconds, link)
                    }
                    .setNegativeButton(R.string.no, null)
                    .show()
                dialog.setOnDismissListener { downloadConfirmShowing.set(false) }
            }
        }
    }

    /**
     * 单节点吞吐探针。DownloadTest.doTest 不暴露临时核心句柄，
     * 取消时关不掉在飞下载（H2）；这里照它的口径（同样的
     * link/封顶/JSON 解析，设置由入口快照传入）直接持
     * TestInstance，取消时关 box 掐断下载。Go 侧 box.Close
     * 幂等，runProbe 的 use{} 随后二次 close 无害。
     */
    private suspend fun doThroughputProbe(
        profile: ProxyEntity,
        link: String,
        perNodeCapBytes: Long,
        maxSeconds: Int,
        currentInstance: AtomicReference<TestInstance?>,
        cancelRequested: AtomicBoolean,
    ): DownloadTest.Result {
        val instance = TestInstance(profile, link, maxSeconds * 1000)
        currentInstance.set(instance)
        try {
            if (cancelRequested.get()) throw CancellationException()
            val json = instance.doDownloadTest(link, perNodeCapBytes, maxSeconds)
            val obj = JSONObject(json)
            return DownloadTest.Result(
                bytes = obj.optLong("bytes"),
                ms = obj.optLong("ms"),
                mbps = obj.optDouble("mbps"),
                timeout = obj.optBoolean("timeout"),
            )
        } finally {
            currentInstance.compareAndSet(instance, null)
        }
    }

    @OptIn(DelicateCoroutinesApi::class)
    private fun startDownloadTest(
        groupId: Long,
        selectedIds: Set<Long>?,
        perNodeMB: Int,
        maxSeconds: Int,
        link: String,
    ) {
        // H2 入口守卫：上一轮没真正停下（runningTest 未放）时
        // 不许并发开第二轮，明示而不是静默吞掉点击。
        if (DataStore.runningTest) {
            context?.let {
                Toast.makeText(it, R.string.connection_test_running, Toast.LENGTH_SHORT).show()
            }
            return
        }
        DataStore.runningTest = true
        // Cross-process mutex (step ②)：与 urlTest / pingTest 同一把锁，
        // 自动轮次跑着时不抢跑。
        val testStartMs = System.currentTimeMillis()
        if (!DataStore.configurationStore.tryAcquireTestMutex(
                AutoSpeedTest.MUTEX_KEY, "manual:$testStartMs", "auto:",
                testStartMs, AutoSpeedTest.MUTEX_TTL_MS
            )
        ) {
            DataStore.runningTest = false
            context?.let {
                Toast.makeText(it, R.string.auto_speed_test_running, Toast.LENGTH_SHORT).show()
            }
            return
        }
        val tokenRef = AtomicReference("manual:$testStartMs")
        val group = RiftDatabase.groupDao.getById(groupId)
        if (group == null) {
            // 确认弹窗开着时组被删：明示，不静默吞掉点击。
            context?.let {
                Toast.makeText(it, R.string.route_group_deleted, Toast.LENGTH_LONG).show()
            }
            releaseTestMutex(tokenRef)
            return
        }
        val test = TestDialog()
        // 下载测速行状态：成功显速度（绿），失败显原因（红，M7）；
        // 速度只认延迟可用节点（M4），残留旧速度不冒充本轮结果。
        test.statusTextOverride = { profile ->
            when {
                SpeedSort.isRanked(profile.status, profile.downloadSpeed) ->
                    "%.1f Mbps".format(
                        profile.downloadSpeed * 8.0 / 1_000_000.0
                    ) to false
                profile.error != null -> profile.error!! to true
                else -> null
            }
        }
        val dialog = test.builder.show()
        // H2 状态：当前临时核心（取消时关它）、取消标记、子任务与
        // 心跳句柄（finally 里等它们真正结束才放锁）。
        val currentInstance = AtomicReference<TestInstance?>(null)
        val cancelRequested = AtomicBoolean(false)
        val testJobRef = AtomicReference<Job?>(null)
        val heartbeatRef = AtomicReference<Job?>(null)
        val completedNormally = AtomicBoolean(false)
        val bodyStarted = AtomicBoolean(false)

        val mainJob = runOnDefaultDispatcher {
            try {
                bodyStarted.set(true)
                heartbeatRef.set(startTestMutexHeartbeat(this, tokenRef))
                val profilesList = RiftDatabase.proxyDao.getByGroup(groupId)
                    .filter { selectedIds == null || it.id in selectedIds }
                    // 251：只测延迟可用节点（先延迟、后吞吐），
                    // 未测/超时节点不浪费流量。
                    .filter { SpeedSort.isThroughputCandidate(it.status) }
                if (profilesList.isEmpty()) {
                    // 入口数过节点、执行前被清/删光的竞态：只
                    // Toast，不动排序（M5），收尾走 finally。
                    runOnMainDispatcher {
                        context?.let {
                            Toast.makeText(
                                it, R.string.download_test_no_available, Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                    return@runOnDefaultDispatcher
                }
                test.proxyN = profilesList.size
                val profiles = ConcurrentLinkedQueue(profilesList)
                val perNodeCapBytes = perNodeMB * 1024L * 1024L
                val totalCapBytes = ThroughputBudget.TOTAL_CAP_MB * 1024L * 1024L
                val consumedBytes = AtomicLong(0)
                val testedCount = AtomicInteger(0)
                val capReached = AtomicBoolean(false)
                // 251：逐个测（并发 1）。并行抢带宽互相压低数值，
                // 还容易触发机场限流；单节点封顶走设置快照
                // （默认 5MB/30s，Go 侧到限即停并返回已测部分）。
                val testJob = launch(Dispatchers.IO) {
                    while (isActive) {
                        val profile = profiles.poll() ?: break
                        // H1 整轮上限：开测前按单节点封顶预留，
                        // 预留不下就停，不超支。
                        if (!ThroughputBudget.canStartNext(
                                consumedBytes.get(), perNodeCapBytes, totalCapBytes
                            )
                        ) {
                            capReached.set(true)
                            break
                        }
                        // 测速期间节点被删/清理结果/订阅更新换掉：
                        // 现行状态已不是可用就跳过，不浪费流量，
                        // 也不把结果写回已清掉的行。
                        val before = RiftDatabase.proxyDao.getById(profile.id)
                        if (before == null || before.status != 1) continue
                        // 失败拿不到实际字节数，按封顶全额计入
                        // 消耗（宁可早停）；成功按实际字节计。
                        var consumedThis = perNodeCapBytes
                        // 251：不把 status 清零/改失败——吞吐失败不
                        // 写坏延迟结果，ping 与可用状态原样保留，
                        // 只清速度、记错误，弹窗行明示原因。
                        try {
                            val result = doThroughputProbe(
                                profile, link, perNodeCapBytes, maxSeconds,
                                currentInstance, cancelRequested
                            )
                            // H2：取消后返回的结果不落盘。
                            if (!isActive || cancelRequested.get()) {
                                throw CancellationException()
                            }
                            consumedThis = result.bytes.coerceAtLeast(0)
                            if (ThroughputBudget.isSuccess(
                                    result.bytes, result.bytesPerSecond
                                )
                            ) {
                                profile.downloadSpeed = result.bytesPerSecond
                                // M7：成功清旧 error。
                                profile.error = null
                            } else {
                                // M6：零字节/零速度判失败。
                                profile.downloadSpeed = 0
                                profile.error = getString(R.string.download_test_no_data)
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            // 关核心掐断的失败在取消语境下不记 error。
                            if (!isActive || cancelRequested.get()) {
                                throw CancellationException()
                            }
                            profile.downloadSpeed = 0
                            // endpoint 未就绪不是节点死了，
                            // 行文案同延迟测速明说隧道建立
                            // 中，不甩英文哨兵原文。
                            profile.error = if (
                                NodeFilter.isEndpointNotReady(
                                    e.readableMessage
                                )
                            ) {
                                getString(
                                    R.string
                                        .connection_test_tunnel_establishing
                                )
                            } else {
                                e.readableMessage
                            }
                        }
                        consumedBytes.addAndGet(consumedThis)
                        testedCount.incrementAndGet()

                        // M1：只写速度/error 两列的实际效果——DAO
                        // 的 updateDownloadResult 带 status 参数，
                        // 这里先现读当前行、把现行 status 原样传回，
                        // 不整行覆盖、不复活测速期间被清/改的状态；
                        // 节点已被删或状态已不是可用时不落盘。
                        try {
                            val current = RiftDatabase.proxyDao.getById(profile.id)
                            if (current != null && current.status == 1) {
                                RiftDatabase.proxyDao.updateDownloadResult(
                                    profile.id, current.status,
                                    profile.downloadSpeed, profile.error
                                )
                                // noTraffic：行刷新不盖更新的流量值。
                                ProfileManager.postUpdate(profile, noTraffic = true)
                            }
                        } catch (e: Exception) {
                            Logs.w(e)
                        }
                        test.update(profile)
                    }
                }
                testJobRef.set(testJob)
                testJob.join()

                if (capReached.get()) {
                    // H1：到限明示已达总量上限与已测进度。
                    runOnMainDispatcher {
                        context?.let {
                            Toast.makeText(
                                it,
                                getString(
                                    R.string.download_test_total_cap_reached,
                                    ThroughputBudget.TOTAL_CAP_MB,
                                    testedCount.get(),
                                    profilesList.size
                                ),
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }

                // 251：测完按速度排（只排展示，不自动切换节点）。
                // 有任一可用节点测出速度才切排序（M4），全失败
                // 保持原排序不误导。M2：只排被测组，组行现读不
                // 整行覆盖，界面刷新只动被测组页。
                if (test.results.any {
                        SpeedSort.isRanked(it.status, it.downloadSpeed)
                    }
                ) {
                    val freshGroup = RiftDatabase.groupDao.getById(groupId)
                    if (freshGroup != null && freshGroup.order != GroupOrder.BY_SPEED) {
                        freshGroup.order = GroupOrder.BY_SPEED
                        GroupManager.updateGroup(freshGroup)
                    }
                    runOnMainDispatcher {
                        getGroupFragment(groupId)?.let {
                            it.proxyGroupOrNull()?.order = GroupOrder.BY_SPEED
                            it.adapter?.reloadProfiles()
                        }
                        if (DataStore.selectedGroup == groupId) {
                            toolbar.menu.findItem(R.id.action_order_by_speed)
                                ?.isChecked = true
                        }
                    }
                }
                completedNormally.set(true)
            } catch (e: CancellationException) {
                // H2：取消原样上抛，不吞、不落盘在飞节点。
                throw e
            } finally {
                // H2：锁等真正停止后才放。joinAll 在取消时立即
                // 抛、并不等子任务，这里 NonCancellable 等测速
                // 子任务与心跳实际结束（在飞下载已被取消路径关
                // 核心掐断），再按令牌精确释放。
                heartbeatRef.get()?.cancel()
                withContext(NonCancellable) {
                    testJobRef.get()?.join()
                    heartbeatRef.get()?.join()
                }
                releaseTestMutex(tokenRef)
                runOnMainDispatcher {
                    if (completedNormally.get()) {
                        test.notification?.updateNotification(
                            test.finishedN.get(), test.proxyN, true
                        )
                    }
                    dialog.dismiss()
                }
            }
        }
        // 主任务还没被调度就被取消时 try/finally 不执行，锁会
        // 永久占住；完成回调只在 body 没跑过时补放（跑过则
        // finally 已放，不重复动 runningTest 误伤下一轮）。
        mainJob.invokeOnCompletion {
            if (!bodyStarted.get()) releaseTestMutex(tokenRef)
        }
        test.cancel = {
            // H2 取消真停：标记取消、取消协程，并持续关当前临时
            // 核心直到主任务真正完成——核心还在 init 时 box 尚
            // 未就绪，单次 close 会扑空，轮询补关（Go 侧 Close
            // 幂等）。放锁在 mainJob 的 finally 里等停后统一做，
            // 这里不提前放，下一轮开不起来。
            if (cancelRequested.compareAndSet(false, true)) {
                test.dialogStatus.set(2)
                test.notification?.updateNotification(0, 0, true)
                dialog.dismiss()
                runOnDefaultDispatcher {
                    mainJob.cancel()
                    while (!mainJob.isCompleted) {
                        currentInstance.get()
                            ?.takeIf { it.isInitialized() }
                            ?.let { runCatching { it.box.close() } }
                        delay(200L)
                    }
                }
            } else {
                dialog.dismiss()
            }
        }
        test.minimize = {
            test.dialogStatus.set(1)
            test.notification = ConnectionTestNotification(
                dialog.context,
                "[${group.displayName()}] ${getString(R.string.connection_test)}"
            )
            dialog.hide()
        }
    }

    inner class GroupPagerAdapter : FragmentStateAdapter(this),
        ProfileManager.Listener,
        GroupManager.Listener {

        var selectedGroupIndex = 0
        var groupList: ArrayList<ProxyGroup> = ArrayList()
        var groupFragments: HashMap<Long, GroupFragment> = HashMap()

        fun reload(now: Boolean = false) {

            if (!select) {
                groupPager.unregisterOnPageChangeCallback(updateSelectedCallback)
            }

            runOnDefaultDispatcher {
                var newGroupList = ArrayList(RiftDatabase.groupDao.allGroups())
                if (newGroupList.isEmpty()) {
                    GroupManager.ensureUngroupedGroup()
                    newGroupList = ArrayList(RiftDatabase.groupDao.allGroups())
                }
                newGroupList.find { it.ungrouped }?.let {
                    // 审核 #35：种子组改过名（如「自建节点」）后即使为空
                    // 也常驻显示；未改名且为空才隐藏。
                    if (it.name.isNullOrBlank() &&
                        RiftDatabase.proxyDao.countByGroup(it.id) == 0L
                    ) {
                        newGroupList.remove(it)
                    }
                }

                var selectedGroup = selectedItem?.groupId ?: DataStore.currentGroupId()
                var set = false
                if (selectedGroup > 0L) {
                    selectedGroupIndex = newGroupList.indexOfFirst { it.id == selectedGroup }
                    set = true
                } else if (groupList.size == 1) {
                    selectedGroup = groupList[0].id
                    if (DataStore.selectedGroup != selectedGroup) {
                        DataStore.selectedGroup = selectedGroup
                    }
                }

                val runFunc = if (now) activity?.let { it::runOnUiThread } else groupPager::post
                if (runFunc != null) {
                    runFunc {
                        groupList = newGroupList
                        notifyDataSetChanged()
                        if (set) groupPager.setCurrentItem(selectedGroupIndex, false)
                        // 只有一个分组时页签栏也显示（2026-12-09，169）：全新安装后
                        // 只剩未分组一个组，旧逻辑 groupList.size < 2 会把整栏藏掉，
                        // 用户觉得“主页没有显示分组了”。页签栏只要有分组就露出来，
                        // 至少未分组一个页签也看得到；不要为凑两个分组造假分组。
                        // 列表真空时（仅剩空的未分组被上面去掉）仍藏栏，没有页签可显示。
                        val hideTab = groupList.isEmpty()
                        tabLayout.isGone = hideTab
                        toolbar.elevation = if (hideTab) 0F else dp2px(4).toFloat()
                        if (!select) {
                            groupPager.registerOnPageChangeCallback(updateSelectedCallback)
                        }
                        // reload 重建页签文本会抹掉橙点，post 到
                        // 页签重建后立即补回，不等每秒速度回调
                        // （2026-12-23）。
                        tabLayout.post {
                            syncConnectedGroupDot(
                                DataStore.serviceState.connected,
                                failoverDisplayNodeId(activity),
                            )
                        }
                    }
                }
            }
        }

        init {
            reload(true)
        }

        override fun getItemCount(): Int {
            return groupList.size
        }

        override fun createFragment(position: Int): Fragment {
            return GroupFragment().apply {
                proxyGroup = groupList[position]
                groupFragments[proxyGroup.id] = this
                if (position == selectedGroupIndex) {
                    selected = true
                }
            }
        }

        override fun getItemId(position: Int): Long {
            return groupList[position].id
        }

        override fun containsItem(itemId: Long): Boolean {
            return groupList.any { it.id == itemId }
        }

        override suspend fun groupAdd(group: ProxyGroup) {
            tabLayout.post {
                groupList.add(group)

                if (groupList.any { !it.ungrouped }) tabLayout.post {
                    tabLayout.visibility = View.VISIBLE
                }

                notifyItemInserted(groupList.size - 1)
                tabLayout.getTabAt(groupList.size - 1)?.select()
            }
        }

        override suspend fun groupRemoved(groupId: Long) {
            tabLayout.post {
                // 审核 #19：index 在 post 里重算（193 模式）——排队
                // 期间别的增删会让先算好的 index 错位，删错分组标签。
                val index = groupList.indexOfFirst { it.id == groupId }
                if (index == -1) return@post
                groupList.removeAt(index)
                notifyItemRemoved(index)
            }
        }

        override suspend fun groupUpdated(group: ProxyGroup) {
            if (groupList.none { it.id == group.id }) {
                // 审核 #35 副作用：空种子组改名后不在列表里，触发 reload
                // 让标签立刻出现，不等下次重载。
                if (group.ungrouped && !group.name.isNullOrBlank()) reload()
                return
            }

            tabLayout.post {
                // 审核 #17：新名回写 groupList——小点刷新按 groupList
                // 旧名拼 tab 文本，不回写改名会被打回旧名。index 在
                // post 里重算，免得排队期间列表变动错位。
                val index = groupList.indexOfFirst { it.id == group.id }
                if (index == -1) return@post
                groupList[index] = group
                tabLayout.getTabAt(index)?.text = group.displayName()
            }
        }

        override suspend fun groupUpdated(groupId: Long) = Unit

        override suspend fun onAdd(profile: ProxyEntity) {
            if (groupList.find { it.id == profile.groupId } == null) {
                DataStore.selectedGroup = profile.groupId
                reload()
            }
        }

        override suspend fun onUpdated(data: TrafficData) = Unit

        override suspend fun onUpdated(profile: ProxyEntity, noTraffic: Boolean) = Unit

        override suspend fun onRemoved(groupId: Long, profileId: Long) {
            val group = groupList.find { it.id == groupId } ?: return
            // 审核 #35 副作用：改过名的种子组删空也常驻，不必 reload。
            if (group.ungrouped && group.name.isNullOrBlank() &&
                RiftDatabase.proxyDao.countByGroup(groupId) == 0L
            ) {
                reload()
            }
        }
    }

    class GroupFragment : Fragment() {

        lateinit var proxyGroup: ProxyGroup
        var selected = false

        // lateinit 守卫：::proxyGroup.isInitialized 只能在声明类里用，
        // 外层 ConfigurationFragment 经此取，未初始化返回 null 不抛。
        fun proxyGroupOrNull(): ProxyGroup? =
            if (::proxyGroup.isInitialized) proxyGroup else null

        override fun onCreateView(
            inflater: LayoutInflater,
            container: ViewGroup?,
            savedInstanceState: Bundle?,
        ): View {
            return LayoutProfileListBinding.inflate(inflater).root
        }

        lateinit var undoManager: UndoSnackbarManager<ProxyEntity>
        var adapter: ConfigurationAdapter? = null

        // Auto speed test transient states (step ②): profileId -> 1 testing / 2 queued.
        // In-memory only, never written to DB; cleared when the round ends.
        val testStates = ConcurrentHashMap<Long, Int>()

        override fun onSaveInstanceState(outState: Bundle) {
            super.onSaveInstanceState(outState)

            if (::proxyGroup.isInitialized) {
                outState.putParcelable("proxyGroup", proxyGroup)
            }
        }

        override fun onViewStateRestored(savedInstanceState: Bundle?) {
            super.onViewStateRestored(savedInstanceState)

            savedInstanceState?.getParcelable<ProxyGroup>("proxyGroup")?.also {
                proxyGroup = it
                onViewCreated(requireView(), savedInstanceState)
            }
        }

        private val isEnabled: Boolean
            get() {
                return DataStore.serviceState.let { it.canStop || it == BaseService.State.Stopped }
            }

        lateinit var layoutManager: LinearLayoutManager
        lateinit var configurationListView: RecyclerView

        // -111：竖滑优先（见 list-stutter 诊断 §5 A）。
        // 分组页是原生 ViewPager2 + 原生竖直 RecyclerView，零自定义拦截：
        // 横滑接管阈值只有系统 touch slop（约 8dp），300px 下拉偏 5° 就漂移
        // 26px，手指稍斜就被抢走切组；顶部 offset 0 时竖滑连抢手势的资格
        // 都没有。做法：ACTION_MOVE 里一旦 |dy| > touchSlop 且 |dy| > |dx|，
        // 就 requestDisallowInterceptTouchEvent(true)，本次手势内 ViewPager2
        // 不再拦截。-127：原来还有 B 路“顶端下拉展开状态卡”，卡片不再折叠后
        // 已无物可展开，那一路随折叠机制一起删了。
        // 横滑起手 |dx| 先占优时不抢，正常横滑切组不受影响。
        // 返回 false，绝不劫持点击/长按/拖拽。
        private val verticalScrollTouchListener = object : RecyclerView.OnItemTouchListener {
            private var downX = 0f
            private var downY = 0f
            private var touchSlop = 0
            private var gestureLocked = false

            override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = e.x
                        downY = e.y
                        touchSlop = ViewConfiguration.get(rv.context).scaledTouchSlop
                        gestureLocked = false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (gestureLocked) return false
                        val dx = e.x - downX
                        val dy = e.y - downY
                        if (abs(dy) > touchSlop && abs(dy) > abs(dx)) {
                            // 竖直占优：锁住本次手势，ViewPager2 不再拦截。
                            gestureLocked = true
                            rv.parent.requestDisallowInterceptTouchEvent(true)
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        gestureLocked = false
                        rv.parent.requestDisallowInterceptTouchEvent(false)
                    }
                }
                return false
            }

            override fun onTouchEvent(rv: RecyclerView, e: MotionEvent) {}
            override fun onRequestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {}
        }

        // 批三第 17 项：空状态（节点数为 0 时显示）。
        private lateinit var emptyState: View
        private lateinit var emptyStateAdd: View
        private lateinit var emptyStateText: TextView

        // -136：订阅卡两行紧凑版（-134 删掉后加回）。第一行节点数 +
        // 上次更新，第二行用量 + 到期；只在分组有订阅且非选择模式时显示。
        private lateinit var subscriptionCard: View
        private lateinit var subscriptionLine1: TextView
        private lateinit var subscriptionLine2: TextView
        private lateinit var subscriptionUpdate: View

        // SimpleDateFormat 非线程安全，照 Util.kt 用 ThreadLocal，每线程一份。
        private val sdfShortLocal = ThreadLocal.withInitial {
            @SuppressLint("SimpleDateFormat")
            SimpleDateFormat("MM-dd HH:mm")
        }
        private val sdfDateLocal = ThreadLocal.withInitial {
            @SuppressLint("SimpleDateFormat")
            SimpleDateFormat("yyyy-MM-dd")
        }

        val select by lazy {
            try {
                (parentFragment as ConfigurationFragment).select
            } catch (e: Exception) {
                Logs.e(e)
                false
            }
        }
        val selectedItem by lazy {
            try {
                (parentFragment as ConfigurationFragment).selectedItem
            } catch (e: Exception) {
                Logs.e(e)
                null
            }
        }

        override fun onResume() {
            super.onResume()

            if (::configurationListView.isInitialized && configurationListView.size == 0) {
                configurationListView.adapter = adapter
                runOnDefaultDispatcher {
                    adapter?.reloadProfiles()
                }
            } else if (!::configurationListView.isInitialized) {
                onViewCreated(requireView(), null)
            }
            // 342 优化：切页/回前台时快照对一次最新状态（别组
            // 选了节点、连接态/出口变了），变了才通知重绑。两张
            // 表 stale 时整表重读挪后台算完再 post 通知，不在
            // onResume 主线程查表；没 stale 走轻量同步对齐。
            adapter?.let {
                if (it.bindSnapshotMapsStale()) {
                    it.refreshBindSnapshotAsync()
                } else if (it.refreshBindSnapshot(refreshMaps = false)) {
                    it.notifyDataSetChanged()
                }
            }
            checkOrderMenu()
            configurationListView.requestFocus()
        }

        fun checkOrderMenu() {
            if (select) return

            val pf = requireParentFragment() as? ToolbarFragment ?: return
            val menu = pf.toolbar.menu
            val origin = menu.findItem(R.id.action_order_origin)
            val byName = menu.findItem(R.id.action_order_by_name)
            val byDelay = menu.findItem(R.id.action_order_by_delay)
            val bySpeed = menu.findItem(R.id.action_order_by_speed)
            when (proxyGroup.order) {
                GroupOrder.ORIGIN -> {
                    origin.isChecked = true
                }

                GroupOrder.BY_NAME -> {
                    byName.isChecked = true
                }

                GroupOrder.BY_DELAY -> {
                    byDelay.isChecked = true
                }

                GroupOrder.BY_SPEED -> {
                    bySpeed?.isChecked = true
                }
            }

            fun updateTo(order: Int) {
                if (proxyGroup.order == order) return
                runOnDefaultDispatcher {
                    proxyGroup.order = order
                    GroupManager.updateGroup(proxyGroup)
                }
            }

            origin.setOnMenuItemClickListener {
                it.isChecked = true
                updateTo(GroupOrder.ORIGIN)
                true
            }
            byName.setOnMenuItemClickListener {
                it.isChecked = true
                updateTo(GroupOrder.BY_NAME)
                true
            }
            byDelay.setOnMenuItemClickListener {
                it.isChecked = true
                updateTo(GroupOrder.BY_DELAY)
                true
            }
            bySpeed?.setOnMenuItemClickListener {
                it.isChecked = true
                updateTo(GroupOrder.BY_SPEED)
                true
            }
        }

        override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
            if (!::proxyGroup.isInitialized) return

            configurationListView = view.findViewById(R.id.configuration_list)
            layoutManager = FixedLinearLayoutManager(configurationListView)
            configurationListView.layoutManager = layoutManager
            adapter = ConfigurationAdapter()
            ProfileManager.addListener(adapter!!)
            GroupManager.addListener(adapter!!)
            configurationListView.adapter = adapter
            configurationListView.setItemViewCacheSize(20)

            // -136：订阅卡两行版。-137：更新按钮以琥珀色文字放回卡片
            // 右侧（横向布局 center_vertical，按钮居中），点一下走
            // GroupUpdater.startUpdate（内部已防重复更新）；⋮ 菜单的
            // 「更新订阅」入口同样保留。
            subscriptionCard = view.findViewById(R.id.subscription_card)
            subscriptionLine1 = view.findViewById(R.id.subscription_line1)
            subscriptionLine2 = view.findViewById(R.id.subscription_line2)
            subscriptionUpdate = view.findViewById(R.id.subscription_update)
            subscriptionUpdate.setOnClickListener {
                GroupUpdater.startUpdate(proxyGroup, true)
            }
            syncSubscriptionCard()

            // 批三第 17 项：空状态。节点数为 0 时显示一句话 + 添加按钮；
            // 按钮弹添加菜单（复用工具栏的 add_profile_menu 与 onMenuItemClick）。
            // 空状态只由 adapter 回调驱动：初次加载前 itemCount 是 0，不在这里
            // 预判，避免没数据时闪一下。
            emptyState = view.findViewById(R.id.empty_state)
            emptyStateText = view.findViewById(R.id.empty_state_text)
            emptyStateAdd = view.findViewById(R.id.empty_state_add)
            emptyStateAdd.setOnClickListener {
                // 空状态复用工具栏玻璃添加菜单（263 审核：不再
                // 弹纯白 PopupMenu，与整套暖白不一致）。
                (parentFragment as? ConfigurationFragment)
                    ?.showAddGlassMenu(emptyStateAdd)
            }

            // M8：订阅卡与空状态由 AdapterDataObserver 统一同步——
            // reload/搜索/测速结果/清理/增删/撤销最终都落到
            // notify*，一条路径全覆盖，不再在各回调里散落调用
            // （散落时漏了 onAdd/onRemoved/undo 等路径）。
            adapter?.registerAdapterDataObserver(object : RecyclerView.AdapterDataObserver() {
                private fun syncAll() {
                    syncSubscriptionCard()
                    syncEmptyState()
                }

                override fun onChanged() = syncAll()

                override fun onItemRangeInserted(positionStart: Int, itemCount: Int) =
                    syncAll()

                override fun onItemRangeRemoved(positionStart: Int, itemCount: Int) =
                    syncAll()

                override fun onItemRangeChanged(
                    positionStart: Int,
                    itemCount: Int,
                    payload: Any?,
                ) = syncAll()

                override fun onItemRangeMoved(
                    fromPosition: Int,
                    toPosition: Int,
                    itemCount: Int,
                ) = syncAll()
            })

            if (!select) {

                undoManager = UndoSnackbarManager(activity as MainActivity, adapter!!)

                ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
                    ItemTouchHelper.UP or ItemTouchHelper.DOWN, ItemTouchHelper.START
                ) {
                    override fun getSwipeDirs(
                        recyclerView: RecyclerView,
                        viewHolder: RecyclerView.ViewHolder,
                    ): Int {
                        return 0
                    }

                    override fun getDragDirs(
                        recyclerView: RecyclerView,
                        viewHolder: RecyclerView.ViewHolder,
                    ) = if (isEnabled && adapter?.isSearching() != true) super.getDragDirs(
                        recyclerView, viewHolder
                    ) else 0
                    // 搜索中禁拖拽：move() 按可视位置改 userOrder，
                    // 过滤后的列表拖动会写乱顺序。getDragDirs 每次触摸都重算，
                    // 搜索清空后拖拽自动恢复，不用另行通知。

                    override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
                    }

                    override fun onMove(
                        recyclerView: RecyclerView,
                        viewHolder: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder,
                    ): Boolean {
                        adapter?.move(
                            viewHolder.bindingAdapterPosition, target.bindingAdapterPosition
                        )
                        return true
                    }

                    override fun clearView(
                        recyclerView: RecyclerView,
                        viewHolder: RecyclerView.ViewHolder,
                    ) {
                        super.clearView(recyclerView, viewHolder)
                        adapter?.commitMove()
                    }
                }).attachToRecyclerView(configurationListView)

            }

            // -111：竖滑优先 + 顶端下拉展开状态卡（见 verticalScrollTouchListener）。
            // 同样 remove 再 add，onViewCreated 重跑时不重复挂。
            configurationListView.removeOnItemTouchListener(verticalScrollTouchListener)
            configurationListView.addOnItemTouchListener(verticalScrollTouchListener)

        }

        // 批三第 17 项：空状态。只由 adapter 回调驱动，不在加载前预判。
        // 搜索结果为 0 时不说“还没有节点”：只报找到 0 个，不给添加按钮。
        private fun syncEmptyState() {
            if (!::emptyState.isInitialized || !::emptyStateText.isInitialized ||
                !::emptyStateAdd.isInitialized
            ) return
            val adapter = adapter
            val empty = (adapter?.itemCount ?: 0) == 0
            emptyState.isVisible = empty
            if (empty && adapter?.isSearching() == true) {
                emptyStateText.isVisible = true
                emptyStateText.text = getString(R.string.node_search_count, 0)
                emptyStateAdd.isGone = true
            } else {
                // 空状态只留添加按钮，不再配一句说明（234 文案清理）。
                emptyStateText.isGone = true
                emptyStateAdd.isVisible = true
            }
        }

        // -136：订阅卡两行紧凑版（-134 删掉后按用户要求加回，照截图的
        // 两行信息量）。第一行：节点数 + 上次更新（短日期）；第二行：
        // 用量 + 到期，用 " · " 拼接，两样都没有时第二行藏起来。
        // 更新按钮不放回卡上，更新订阅走 ⋮ 菜单。
        private fun syncSubscriptionCard() {
            if (!::subscriptionCard.isInitialized) return
            val subscription = proxyGroup.subscription
            if (subscription == null || select) {
                subscriptionCard.isGone = true
                return
            }
            subscriptionCard.isVisible = true
            // 第一行：节点数 + 上次更新。configurationList 是全量分组，
            // size 就是本组节点数；lastUpdated 是秒，转毫秒再格式化。
            val count = adapter?.configurationList?.size ?: 0
            subscriptionLine1.text = if (subscription.lastUpdated > 0) {
                getString(
                    R.string.group_status_proxies_subscription,
                    count,
                    sdfShortLocal.get()!!.format(Date(subscription.lastUpdated * 1000L))
                )
            } else {
                getString(R.string.group_status_empty_subscription)
            }
            // 第二行：用量 + 到期，用 " · " 拼接；两样都没有整行藏起来。
            val parts = mutableListOf<String>()
            subscriptionTrafficText(subscription)?.let { parts.add(it) }
            subscriptionExpireText(subscription)?.let { parts.add(it) }
            if (parts.isEmpty()) {
                subscriptionLine2.isGone = true
            } else {
                subscriptionLine2.isVisible = true
                subscriptionLine2.text = parts.joinToString(" · ")
            }
        }

        // -136：订阅用量文案（复用旧版逻辑）。SIP008（bytesUsed/
        // bytesRemaining）优先，否则解析 subscriptionUserinfo
        //（upload/download/total）；都没数据返回 null。
        private fun subscriptionTrafficText(subscription: SubscriptionBean): String? {
            if (subscription.bytesUsed > 0L) {
                val ctx = requireContext()
                return if (subscription.bytesRemaining > 0L) {
                    getString(
                        R.string.subscription_traffic,
                        Formatter.formatFileSize(ctx, subscription.bytesUsed),
                        Formatter.formatFileSize(ctx, subscription.bytesRemaining)
                    )
                } else {
                    getString(
                        R.string.subscription_used,
                        Formatter.formatFileSize(ctx, subscription.bytesUsed)
                    )
                }
            }
            val info = subscription.subscriptionUserinfo
            if (info.isNullOrBlank()) return null
            fun get(regex: String): Long? =
                regex.toRegex().find(info)?.groupValues?.getOrNull(1)?.toLongOrNull()
            val used = (get("upload=([0-9]+)") ?: 0L) + (get("download=([0-9]+)") ?: 0L)
            val total = get("total=([0-9]+)") ?: 0L
            if (used <= 0L && total <= 0L) return null
            val remain = total - used
            return if (remain > 0L) {
                getString(
                    R.string.subscription_traffic,
                    used.toBytesString(), remain.toBytesString()
                )
            } else {
                getString(R.string.subscription_used, used.toBytesString())
            }
        }

        // -136：到期文案。userinfo 的 expire= 秒数优先，否则
        // subscription.expiryDate（秒）；都没数据返回 null。日期只取年月日。
        private fun subscriptionExpireText(subscription: SubscriptionBean): String? {
            val expireSec = subscription.subscriptionUserinfo
                .takeIf { it.isNotBlank() }
                ?.let { info ->
                    "expire=([0-9]+)".toRegex().find(info)
                        ?.groupValues?.getOrNull(1)?.toLongOrNull()
                }
                ?.takeIf { it > 0L }
                ?: subscription.expiryDate.takeIf { it > 0 }?.toLong()
                ?: return null
            return getString(
                R.string.subscription_expire,
                sdfDateLocal.get()!!.format(Date(expireSec * 1000L))
            )
        }

        override fun onDestroy() {
            adapter?.let {
                ProfileManager.removeListener(it)
                GroupManager.removeListener(it)
            }

            super.onDestroy()

            if (!::undoManager.isInitialized) return
            undoManager.flush()
        }

        // 342 优化：bind 快照数据（放 GroupFragment 层，inner
        // 适配器内不能声明 data class）。
        data class BindSnapshot(
            val primaryId: Long = 0L,
            val highlightId: Long = 0L,
            val selectedId: Long = 0L,
            val connected: Boolean = false,
            val exitCountry: String? = null,
            val egressCountries: Map<Long, String> = emptyMap(),
            val flagCountries: Map<String, String> = emptyMap(),
            // 两张表读入时的版本号（-1 = 从未读表），切页回来
            // 版本变了才整表重读。
            val egressVersion: Int = -1,
            val flagVersion: Int = -1,
        )


        inner class ConfigurationAdapter : RecyclerView.Adapter<ConfigurationHolder>(),
            ProfileManager.Listener,
            GroupManager.Listener,
            UndoSnackbarManager.Interface<ProxyEntity> {

            init {
                setHasStableIds(true)
            }

            var configurationIdList: MutableList<Long> = mutableListOf()
            val configurationList = HashMap<Long, ProxyEntity>()

            // Multi-select for manual batch test (step ②): long-press a row to enter.
            val selectedIds = LinkedHashSet<Long>()
            var selectionMode = false

            // -115 A9：待转移规则：节点 id → 目标出口。UI 删除（undo 窗口内）
            // 时记，commit() 里随删节点一起改规则，undo() 时丢掉。
            val pendingRuleTransfers = HashMap<Long, Long>()

            // 文本查询（工具栏搜索）：queryText 非空即搜索中，只走
            // applySearchFilter()；搜索中禁拖拽（见 getDragDirs）。
            var queryText = ""

            fun isSearching(): Boolean = queryText.isNotEmpty()

            // 342 优化：bind 快照。此前每行 bind 在主线程同步查库
            // 2–3 次（主节点标记、记住的出口国家、国旗缓存整表解析）
            // 还每行启协程算选中态。改为快照刷新时一次算好（整组
            // 出口国家一条批量查询、国旗整表一次解析），bind 只读
            // 内存。刷新时机：reloadProfiles、节点增删改、出口缓存
            // 变化、设主节点——覆盖选中/主标记/旗的全部变化路径；
            // 流量更新不刷快照（只改流量文字）。
            @Volatile
            var bindSnapshot = BindSnapshot()
                private set

            // 快照刷新串行化：后台整表刷新与主线程轻量刷新并发时，
            // 先算后到的旧快照不许覆盖新值（审查中危）。
            private val bindSnapshotLock = Any()

            /** 两张表是否已 stale（别组记了出口/查了国旗）。 */
            fun bindSnapshotMapsStale(): Boolean {
                val cur = bindSnapshot
                return cur.egressVersion != DataStore.nodeEgressVersion ||
                    cur.flagVersion != NodeFlag.cacheVersion
            }

            /**
             * 重算 bind 快照。[refreshMaps] 为 true 时整表重读出口/
             * 国旗两张表（前缀批量查询 + JSON 一次解析，不迭代
             * configurationList，避开并发修改）；轻量路只重算 id
             * 类字段。任意线程可调，锁内串行，bind 读 volatile
             * 引用永远是完整一份。
             */
            fun refreshBindSnapshot(refreshMaps: Boolean = true): Boolean {
                synchronized(bindSnapshotLock) {
                    val cur = bindSnapshot
                    // 版本号必须在读表之前捕获（正式版前审核中危）：
                    // 先读表后读版本，读表期间别组写入并推进版本，
                    // 旧表会被标成新版本、stale 检测再也发现不了，
                    // 旗/记住出口永久缺一条。读前捕获则写入只要发生
                    // 在捕获之后，版本必然对不上、切页回来整表重读
                    // 补齐；表里恰好已含新值也只是多读一次。
                    val egressVersion = if (refreshMaps) {
                        DataStore.nodeEgressVersion
                    } else {
                        cur.egressVersion
                    }
                    val flagVersion = if (refreshMaps) {
                        NodeFlag.cacheVersion
                    } else {
                        cur.flagVersion
                    }
                    val egressCountries = if (refreshMaps) {
                        DataStore.nodeEgressCountries()
                    } else {
                        cur.egressCountries
                    }
                    val flagCountries = if (refreshMaps) {
                        NodeFlag.cachedCountryCodes()
                    } else {
                        cur.flagCountries
                    }
                    val selectedId = DataStore.selectedProxy
                    val failoverId = failoverDisplayNodeId(activity)
                    val next = BindSnapshot(
                        primaryId = DataStore.groupPrimaryProfile(proxyGroup.id),
                        highlightId = selectedItem?.id ?: failoverId,
                        selectedId = selectedId,
                        connected = DataStore.serviceState.connected,
                        exitCountry = (parentFragment as? ConfigurationFragment)
                            ?.exitCountryForSnapshot(failoverId),
                        egressCountries = egressCountries,
                        flagCountries = flagCountries,
                        egressVersion = egressVersion,
                        flagVersion = flagVersion,
                    )
                    bindSnapshot = next
                    return next != cur
                }
            }

            /**
             * 整表刷新挪后台（主线程路径用，正式版前审核中危）：
             * 出口/国旗两张表的前缀查询 + JSON 解析不占主线程，
             * 算完变了才 post 回主线程通知重绑。刷新在执行时现读
             * 数据源、锁内串行、volatile 发布，语义与同步版一致；
             * 多次排队也只是多算一遍同样的新值，不会旧覆盖新。
             */
            fun refreshBindSnapshotAsync() {
                runOnDefaultDispatcher {
                    if (refreshBindSnapshot()) {
                        runOnMainDispatcher { notifyDataSetChanged() }
                    }
                }
            }

            /** 新查到的服务器归属国家即时并入快照，不等下次刷新。 */
            fun noteFlagCountry(server: String, countryCode: String) {
                synchronized(bindSnapshotLock) {
                    val cur = bindSnapshot
                    if (cur.flagCountries[server] == countryCode) return
                    // 只并入一条不代表整表新鲜：不推进 flagVersion，
                    // 否则别组期间查到的其它条目会被这一次并入掩盖
                    // 成已同步、再也不补。保留旧版本，切页回来整表
                    // 重读补齐（本条已落缓存，重读含它，不丢）。
                    bindSnapshot = cur.copy(
                        flagCountries = cur.flagCountries + (server to countryCode),
                    )
                }
            }

            fun exitSelectionMode() {
                if (!selectionMode && selectedIds.isEmpty()) return
                selectionMode = false
                selectedIds.clear()
                notifyDataSetChanged()
                (parentFragment as? ConfigurationFragment)?.refreshSelectionMenu()
            }

            private fun getItem(profileId: Long): ProxyEntity {
                var profile = configurationList[profileId]
                if (profile == null) {
                    profile = ProfileManager.getProfile(profileId)
                    if (profile != null) {
                        configurationList[profileId] = profile
                    }
                }
                return profile!!
            }

            private fun getItemAt(index: Int) = getItem(configurationIdList[index])

            override fun onCreateViewHolder(
                parent: ViewGroup,
                viewType: Int,
            ): ConfigurationHolder {
                return ConfigurationHolder(
                    LayoutInflater.from(parent.context)
                        .inflate(R.layout.layout_profile, parent, false)
                )
            }

            override fun getItemId(position: Int): Long {
                return configurationIdList[position]
            }

            override fun onBindViewHolder(holder: ConfigurationHolder, position: Int) {
                try {
                    holder.bind(getItemAt(position))
                } catch (ignored: NullPointerException) { // when group deleted
                }
            }

            override fun getItemCount(): Int {
                return configurationIdList.size
            }

            private val updated = HashSet<ProxyEntity>()

            fun search(name: String) {
                queryText = name
                if (name.isEmpty()) {
                    reloadProfiles()
                    return
                }
                applySearchFilter()
            }

            // 文本查询。只在主线程调：改 configurationIdList +
            // notifyDataSetChanged。configurationList 始终是全量分组，
            // 过滤只动可视 id 表。
            fun applySearchFilter() {
                val lower = queryText.lowercase()
                // 过滤前先记下当前可视顺序，过滤结果按它排——configurationList 是
                // HashMap，直接取 keys 是迭代序、不是 userOrder。快照为空
                // （上次筛出 0 个）或新节点不在快照里时，退到 userOrder，
                // 新节点落最后。
                val orderIndex = configurationIdList.withIndex()
                    .associate { it.value to it.index }
                configurationIdList.clear()
                configurationIdList.addAll(configurationList.filter { (_, profile) ->
                    lower.isEmpty() ||
                        profile.displayName().lowercase().contains(lower) ||
                        profile.displayType().lowercase().contains(lower) ||
                        profile.displayAddress().lowercase().contains(lower)
                }.keys.sortedWith(
                    compareBy(
                        { orderIndex[it] ?: Int.MAX_VALUE },
                        { configurationList[it]?.userOrder ?: Long.MAX_VALUE }
                    )
                ))
                notifyDataSetChanged()
            }

            fun move(from: Int, to: Int) {
                // 搜索中禁拖拽：getDragDirs 已拦住手势，这里再守一道——过滤后
                // 的可视位置不是真实顺序，写 userOrder 会写乱。
                if (isSearching()) return
                val first = getItemAt(from)
                var previousOrder = first.userOrder
                val (step, range) = if (from < to) Pair(1, from until to) else Pair(
                    -1, from downTo to + 1
                )
                for (i in range) {
                    val next = getItemAt(i + step)
                    val order = next.userOrder
                    next.userOrder = previousOrder
                    previousOrder = order
                    configurationIdList[i] = next.id
                    updated.add(next)
                }
                first.userOrder = previousOrder
                configurationIdList[to] = first.id
                updated.add(first)
                notifyItemMoved(from, to)
            }

            fun commitMove() = runOnDefaultDispatcher {
                updated.forEach { RiftDatabase.proxyDao.updateProxy(it) }
                updated.clear()
            }

            fun remove(pos: Int) {
                if (pos < 0) return
                // 审核 #16：configurationList 同步移除——订阅卡计数读
                // 它的 size，只移可视表删后计数永久 +1。undo 时
                // undo() 会把实体加回，不受影响。
                configurationList.remove(configurationIdList[pos])
                configurationIdList.removeAt(pos)
                notifyItemRemoved(pos)
            }

            override fun undo(actions: List<Pair<Int, ProxyEntity>>) {
                for ((index, item) in actions) {
                    configurationListView.post {
                        // 审核 #19：undo 窗口内列表可能已增删，原 index
                        // 可能越界或 id 已被别的路径加回；夹紧位置、
                        // 已在列表里的不重复插。
                        if (item.id in configurationIdList) return@post
                        val at = index.coerceIn(0, configurationIdList.size)
                        configurationList[item.id] = item
                        configurationIdList.add(at, item.id)
                        // 342 优化：undo 窗口内选中可能已切走，恢复
                        // 行 bind 前轻量刷快照，弧不回到非选中节点。
                        refreshBindSnapshot(refreshMaps = false)
                        notifyItemInserted(at)
                    }
                }
                // -115 A9：撤销恢复节点，丢掉它的待转移（规则不动）。
                for ((_, item) in actions) {
                    pendingRuleTransfers.remove(item.id)
                }
            }

            override fun commit(actions: List<Pair<Int, ProxyEntity>>) {
                val profiles = actions.map { it.second }
                runOnDefaultDispatcher {
                    // 汇总后一次 Toast（G25）：deleteProfile 每删一个就弹一次
                    // 悬空规则 Toast，N 个节点叠 N 条。deleteProfile2 只删库，
                    // 不重排、不发 onRemoved 通知，这两步调用方在这里补齐。
                    // I6 + 审核 #2：批量删节点也要汇总前置/链式/分组前后置
                    // 悬空数后一次 Toast。先数后删，被删节点之间互指不算。
                    val deletedIds = profiles.map { it.id }.toSet()
                    val orphanedRefs = ProfileManager.countOrphanedRefs(deletedIds)
                    var orphanedRules = 0
                    val groupIds = mutableSetOf<Long>()
                    for (entity in profiles) {
                        // -115 A9：先改规则、再删节点：已转移的规则不计入
                        // 悬空数（deleteProfile2 的返回值就不含它们）。
                        pendingRuleTransfers.remove(entity.id)?.let { target ->
                            ProfileManager.retargetRules(entity.id, target, deletedIds)
                        }
                        orphanedRules += ProfileManager.deleteProfile2(entity.groupId, entity.id)
                        groupIds.add(entity.groupId)
                    }
                    for (groupId in groupIds) {
                        if (RiftDatabase.proxyDao.countByGroup(groupId) > 1) {
                            GroupManager.rearrange(groupId)
                        }
                    }
                    for (entity in profiles) {
                        ProfileManager.iterator { this.onRemoved(entity.groupId, entity.id) }
                    }
                    ProfileManager.toastOrphanedRules(orphanedRules)
                    ProfileManager.toastOrphanedRefs(orphanedRefs)
                }
            }

            override suspend fun onAdd(profile: ProxyEntity) {
                if (profile.groupId != proxyGroup.id) return

                configurationListView.post {
                    if (::undoManager.isInitialized) {
                        undoManager.flush()
                    }
                    configurationList[profile.id] = profile
                    // 342 优化：新增节点若成了选中节点才轻量刷
                    // 快照（订阅导入逐个新增时不逐个查库；出口
                    // 国家表随下一次重载补齐）。
                    if (DataStore.selectedProxy != bindSnapshot.selectedId) {
                        refreshBindSnapshot(refreshMaps = false)
                    }
                    (parentFragment as? ConfigurationFragment)
                        ?.invalidateStatusCard()
                    if (isSearching()) {
                        // 搜索中新节点不一定匹配查询词，重算一遍，不直插。
                        applySearchFilter()
                    } else {
                        val pos = itemCount
                        configurationIdList.add(profile.id)
                        notifyItemInserted(pos)
                    }
                }
            }

            override suspend fun onUpdated(profile: ProxyEntity, noTraffic: Boolean) {
                if (profile.groupId != proxyGroup.id) return
                configurationListView.post {
                    // 342 优化：只有更新的是当前高亮/选中行时才轻量
                    // 刷快照（批量测速逐节点回结果不逐个刷快照）。放在
                    // index 判定之前：搜索过滤掉新成员时可见旧行也要
                    // 去弧。343 补跨组选中：旧选中在别组时本组只收到
                    // 新行 postUpdate，新行既不是旧高亮也不是旧选中，
                    // 只看行 id 快照不刷新、选中弧不跟（未连接必现）；
                    // 再比 DataStore.selectedProxy 与快照是否已脱节，
                    // 脱节才刷，测速期间选中不变不触发。状态卡标记
                    // dirty，下一次速度回调整卡重查。
                    // 正式版前审核中危：脱节判定只比 selectedId 不够
                    // ——连接态在别组翻转、出口国家到货时本组快照
                    // 同样脱节，只通知一行会留旧出口旗/双弧。补两个
                    // 廉价可得的脱节信号（connected 是内存态、
                    // selectedItem 是 lazy 缓存，都不查库；primary 与
                    // failover 高亮要查库、不在逐节点回调里比，它们的
                    // 变化路径各自刷快照+全量通知）。刷新后只要影响
                    // 行外字段（主标记/高亮/选中/连接态/出口国家）
                    // 变了就全量通知，不只刷这一行——快照真变才走，
                    // 批量测速期间不变、仍只刷一行。
                    val snap = bindSnapshot
                    var rowFieldsChanged = false
                    if (profile.id == snap.highlightId ||
                        profile.id == snap.selectedId ||
                        DataStore.selectedProxy != snap.selectedId ||
                        DataStore.serviceState.connected != snap.connected ||
                        selectedItem?.let { it.id != snap.highlightId } == true
                    ) {
                        if (refreshBindSnapshot(refreshMaps = false)) {
                            val next = bindSnapshot
                            rowFieldsChanged =
                                next.primaryId != snap.primaryId ||
                                    next.highlightId != snap.highlightId ||
                                    next.selectedId != snap.selectedId ||
                                    next.connected != snap.connected ||
                                    next.exitCountry != snap.exitCountry
                        }
                    }
                    (parentFragment as? ConfigurationFragment)
                        ?.invalidateStatusCard()
                    // 审核 #19：index 在 post 里重算（193 模式），排队
                    // 期间的增删不让 notifyItemChanged 打错行。
                    val index = configurationIdList.indexOf(profile.id)
                    if (index < 0) {
                        // 搜索中：不在可视表里的节点更新后可能新匹配
                        // 查询词，重算一遍；非搜索中不在表里即已被
                        // 删/移走，本行无事可做，但快照行外字段刚变
                        // 时可见行也要重绑自愈。
                        if (isSearching()) {
                            configurationList[profile.id] = profile
                            applySearchFilter()
                        } else if (rowFieldsChanged) {
                            notifyDataSetChanged()
                        }
                        return@post
                    }
                    if (::undoManager.isInitialized) {
                        undoManager.flush()
                    }
                    // 旧流量值须在覆盖前取：旧代码覆盖后才读 oldProfile，
                    // 读到的就是新实体本身，noTraffic 回填等于没填。
                    val oldProfile = configurationList[profile.id]
                    configurationList[profile.id] = profile
                    if (rowFieldsChanged) {
                        notifyDataSetChanged()
                    } else {
                        notifyItemChanged(index)
                    }
                    if (noTraffic && oldProfile != null) {
                        runOnDefaultDispatcher {
                            onUpdated(
                                TrafficData(
                                    id = profile.id,
                                    rx = oldProfile.rx,
                                    tx = oldProfile.tx
                                )
                            )
                        }
                    }
                }
            }

            override suspend fun onUpdated(data: TrafficData) {
                // 342 优化：流量每秒更新只改流量文字，不再整行
                // bind（此前把每行查库+启协程整套重跑一遍）。
                // 正式版前审核中危：回调在 Default 线程，旧写法
                // 在后台算 index、findViewByPosition、getChildViewHolder
                // 碰 RecyclerView 内部状态，与主线程布局/复用并发
                // 不安全。整体 post 主线程再算 index/找 holder/
                // 校验/刷字；不碰 configurationList，实体流量随行
                // 一起更新。
                runOnMainDispatcher {
                    try {
                        val index = configurationIdList.indexOf(data.id)
                        if (index != -1) {
                            val holder = layoutManager.findViewByPosition(index)
                                ?.let { configurationListView.getChildViewHolder(it) }
                                as ConfigurationHolder?
                            // holder 可能已复用给别的行，只认 entity.id。
                            if (holder != null && holder.entity.id == data.id) {
                                holder.entity.rx = data.rx
                                holder.entity.tx = data.tx
                                holder.bindTrafficOnly(data)
                            }
                        }
                    } catch (e: Exception) {
                        Logs.w(e)
                    }
                }
            }

            override suspend fun onRemoved(groupId: Long, profileId: Long) {
                if (groupId != proxyGroup.id) return
                configurationListView.post {
                    // Index must be resolved here, not before post: deleting
                    // several profiles queues several posts, and each removal
                    // shifts the indices the later ones captured (crash
                    // 2026-12-13: index 78 == length 78).
                    val index = configurationIdList.indexOf(profileId)
                    configurationList.remove(profileId)
                    // 342 优化：删掉的是高亮/选中/主节点时才轻量
                    // 刷快照；状态卡下一次速度回调重查。
                    val snap = bindSnapshot
                    if (profileId == snap.highlightId ||
                        profileId == snap.selectedId ||
                        profileId == snap.primaryId
                    ) {
                        refreshBindSnapshot(refreshMaps = false)
                    }
                    (parentFragment as? ConfigurationFragment)
                        ?.invalidateStatusCard()
                    if (index >= 0) {
                        configurationIdList.removeAt(index)
                        notifyItemRemoved(index)
                    }
                }
            }

            override suspend fun groupAdd(group: ProxyGroup) = Unit
            override suspend fun groupRemoved(groupId: Long) = Unit

            override suspend fun groupUpdated(group: ProxyGroup) {
                if (group.id != proxyGroup.id) return
                proxyGroup = group
                reloadProfiles()
            }

            override suspend fun groupUpdated(groupId: Long) {
                if (groupId != proxyGroup.id) return
                proxyGroup = RiftDatabase.groupDao.getById(groupId) ?: return
                reloadProfiles()
            }

            fun reloadProfiles() {
                // Multi-select does not survive a full reload (step ②) — a
                // finished auto-test round ends it too, by design.
                if (selectionMode || selectedIds.isNotEmpty()) {
                    selectionMode = false
                    selectedIds.clear()
                }
                // -134：数据源恒为本组（跨分组搜索取消）。
                var newProfiles = RiftDatabase.proxyDao.getByGroup(proxyGroup.id)
                when (proxyGroup.order) {
                    GroupOrder.BY_NAME -> {
                        newProfiles = newProfiles.sortedBy { it.displayName() }

                    }

                    GroupOrder.BY_DELAY -> {
                        newProfiles =
                            newProfiles.sortedBy { if (it.status == 1) it.ping else 114514 }
                    }

                    GroupOrder.BY_SPEED -> {
                        // M4：只认 status==1 的速度参与排名。
                        newProfiles = SpeedSort.sorted(
                            newProfiles, { it.status }, { it.downloadSpeed }
                        )
                    }
                }

                configurationList.clear()
                configurationList.putAll(newProfiles.associateBy { it.id })
                // 342 优化：重载时一次算好 bind 快照（整组出口国家
                // 批量查、国旗整表解析），post 到主线程重绑时每行
                // 只读内存。reloadProfiles 多在后台跑，这里的查询
                // 不占主线程；主线程调用时也只是一次批量查询。
                refreshBindSnapshot()
                val newProfileIds = newProfiles.map { it.id }

                var selectedProfileIndex = -1

                if (selected) {
                    val selectedProxy = selectedItem?.id ?: DataStore.selectedProxy
                    selectedProfileIndex = newProfileIds.indexOf(selectedProxy)
                }

                configurationListView.post {
                    configurationIdList.clear()
                    configurationIdList.addAll(newProfileIds)
                    // 查询状态不随重载丢：重载先铺全量，再按现有查询重算一遍。
                    if (isSearching()) applySearchFilter() else notifyDataSetChanged()

                    if (selectedProfileIndex != -1) {
                        configurationListView.scrollTo(selectedProfileIndex, true)
                    } else if (newProfiles.isNotEmpty()) {
                        configurationListView.scrollTo(0, true)
                    }

                    // A reload ends multi-select (step ②); sync the menu.
                    (parentFragment as? ConfigurationFragment)?.refreshSelectionMenu()
                }
            }

        }

        val profileAccess = Mutex()
        val reloadAccess = Mutex()

        inner class ConfigurationHolder(val view: View) : RecyclerView.ViewHolder(view) {

            lateinit var entity: ProxyEntity

            val profileName: TextView = view.findViewById(R.id.profile_name)
            val profileFlag: TextView = view.findViewById(R.id.profile_flag)
            val profileType: TextView = view.findViewById(R.id.profile_type)
            val profilePrimary: TextView = view.findViewById(R.id.profile_primary)
            // -115 A10：无加密/明文红色标记（layout_profile.xml 的
            // profile_insecure，默认 gone，只在无加密或明文节点显示）。
            val profileInsecure: TextView = view.findViewById(R.id.profile_insecure)
            val profileStatus: TextView = view.findViewById(R.id.profile_status)
            val profileCheckbox: CheckBox = view.findViewById(R.id.profile_checkbox)

            val trafficText: TextView = view.findViewById(R.id.traffic_text)
            val profileSpeed: TextView = view.findViewById(R.id.profile_speed)
            val overflowButton: ImageView = view.findViewById(R.id.overflow)

            // 只刷延时/流量：测速完成（payload）时调用。两行卡（2026-11-13，0.2.23 -4）：
            // 第一行右边是延时（测过才显示，20sp，按延时着色），第二行右边是流量；
            // 地址行已删，不再把流量挪进延时位。
            /** 342 优化：每秒流量更新只走这里，只改流量文字。 */
            fun bindTrafficOnly(data: TrafficData) {
                bindTrafficText(data.rx, data.tx)
            }

            private fun bindTrafficText(rx: Long, tx: Long) {
                val showTraffic = rx + tx != 0L
                trafficText.isVisible = showTraffic
                if (showTraffic) {
                    trafficText.text = view.context.getString(
                        R.string.traffic,
                        Formatter.formatFileSize(view.context, tx),
                        Formatter.formatFileSize(view.context, rx)
                    )
                }
            }

            private fun bindStatusTraffic(proxyEntity: ProxyEntity, trafficData: TrafficData? = null) {
                bindTrafficText(
                    trafficData?.rx ?: proxyEntity.rx,
                    trafficData?.tx ?: proxyEntity.tx,
                )

                // 下载速度（同行批第 4 项）：测过且当前可用才显示一位小数 Mbps；
                // 失败/未测不显示旧值（与延时行一致：status != 1 时不显示旧值）。
                val showSpeed = proxyEntity.status == 1 && proxyEntity.downloadSpeed > 0
                profileSpeed.isVisible = showSpeed
                if (showSpeed) {
                    profileSpeed.text = "%.1f Mbps".format(
                        proxyEntity.downloadSpeed * 8.0 / 1_000_000.0
                    )
                }

                if (proxyEntity.status <= 0) {
                    profileStatus.textSize = 15f
                    profileStatus.text = ""
                } else if (proxyEntity.status == 1) {
                    profileStatus.text = "${proxyEntity.ping} ms"
                    profileStatus.textSize = 20f
                    profileStatus.setTextColor(requireContext().getColour(when {
                        proxyEntity.ping < 200 -> R.color.color_rift_success
                        proxyEntity.ping <= 400 -> R.color.color_rift_accent
                        else -> R.color.color_rift_danger
                    }))
                } else if (NodeFilter.isUnknown(proxyEntity.status)) {
                    // 298 未知灰字不标红；301 文案保留（超时/
                    // 域名不存在），原始长报错映射短文案。
                    profileStatus.textSize = 15f
                    profileStatus.setTextColor(
                        requireContext().getColour(R.color.color_rift_secondary_text)
                    )
                    profileStatus.text = TcpTestVerdict.displayText(
                        proxyEntity.error,
                        getString(R.string.connection_test_unknown)
                    ) { Protocols.genFriendlyMsg(it) }
                } else {
                    profileStatus.textSize = 15f
                    profileStatus.setTextColor(requireContext().getColour(R.color.color_rift_danger))
                    if (proxyEntity.status == 2) {
                        profileStatus.text = proxyEntity.error
                    }
                }

                if (proxyEntity.status == 3) {
                    val err = proxyEntity.error ?: "<?>"
                    val msg = Protocols.genFriendlyMsg(err)
                    profileStatus.text = if (msg != err) msg else getString(R.string.unavailable)
                    profileStatus.setOnClickListener {
                        alert(err).tryToShow()
                    }
                } else {
                    profileStatus.setOnClickListener(null)
                }
            }

            // 国旗（2026-11-13，0.2.23 -10）：名字前面一面旗。先名字解析，
            // 再读缓存，最后后台查服务器 IP 归属（只查一次、记缓存）；
            // 查不到就不显示。holder 复用后只认 entity.id，别把旧结果
            // 刷到别的节点上。
            private fun bindFlag(
                proxyEntity: ProxyEntity,
                snapshot: BindSnapshot,
            ) {
                // 342 优化：出口/记住出口/国旗缓存全读 bind 快照，
                // 不再每行查库。列表旗优先用出口（2026-11-17，
                // PRE -23）：正连着且这行就是当前节点、出口国家
                // 已查到时用出口画旗；断开或没查到时走下面那套。
                if (snapshot.connected && proxyEntity.id == snapshot.selectedId) {
                    val exitCountry = snapshot.exitCountry
                    if (exitCountry != null) {
                        setFlag(exitCountry)
                        return
                    }
                }
                // 记住的出口（PRE -24）：以前连过这台、记下了出口国家，断开也
                // 显示真实出口；重连会刷新。
                val recorded = snapshot.egressCountries[proxyEntity.id]
                if (recorded != null) {
                    setFlag(recorded)
                    return
                }
                val name = proxyEntity.displayName() ?: ""
                val codeFromName = NodeFlag.countryCodeForName(name)
                if (codeFromName != null) {
                    setFlag(codeFromName)
                    return
                }
                val server = try {
                    proxyEntity.requireBean().serverAddress
                } catch (_: Exception) {
                    null
                }
                if (server.isNullOrBlank()) {
                    profileFlag.isGone = true
                    return
                }
                val cached = snapshot.flagCountries[server]
                if (cached != null) {
                    setFlag(cached)
                    return
                }
                profileFlag.isGone = true
                if (!NodeFlag.markFetching(server)) return
                runOnDefaultDispatcher {
                    val code = NodeFlag.fetchCountryCode(server)
                    if (code != null) NodeFlag.cacheCountryCode(server, code)
                    NodeFlag.unmarkFetching(server)
                    if (code != null) {
                        onMainDispatcher {
                            // 新国家并入快照，后续行 bind 直接命中，
                            // 不等下次快照刷新。
                            adapter?.noteFlagCountry(server, code)
                            if (entity.id == proxyEntity.id) setFlag(code)
                        }
                    }
                }
            }

            private fun setFlag(countryCode: String) {
                val flag = EgressIp.flagEmoji(countryCode)
                if (flag.isBlank()) {
                    profileFlag.isGone = true
                } else {
                    profileFlag.text = flag
                    profileFlag.isVisible = true
                }
            }

            // 选中高亮：极淡暖底与左侧弧线同步，不再叠整圈橙色描边
            // （三重高亮太满，2026-12-18 减重），描边始终是普通卡片的
            // 细描边。默认值只在
            // 第一次绑定时从刚 inflate 的卡片上取（此时尚未涂过选中态），
            // 未选中时原样恢复——不写死白色，夜间深色卡片不受影响。
            // 注意：Material 1.8.0 的 strokeColor / cardBackgroundColor
            // 在 Kotlin 里解析为 Int 属性（setStrokeColor(int) /
            // setCardBackgroundColor(int)，抽屉卡片 MainActivity:595
            // 就是这么调的）；ColorStateList 那套写法编不过（#89），
            // 所以默认值也按 Int 存（背景取 ColorStateList.defaultColor）。
            private var defaultCardBackground: Int? = null
            private var defaultStrokeColor: Int? = null
            private var defaultStrokeWidth = -1

            private fun applySelectedCard(selected: Boolean) {
                // 2026-12-07 闪退：bind() 的选中协程跑在 GlobalScope，
                // 切页/退出致 Fragment detach 后主线程回调才跑，
                // requireContext() 抛 IllegalStateException；未 attached
                // 直接返回（跑在主线程，isAdded 与 requireContext()
                // 之间不会被 detach 插队，故无竞态）。
                if (!isAdded) return
                val card = view as? MaterialCardView ?: return
                if (defaultCardBackground == null) {
                    defaultCardBackground = card.cardBackgroundColor?.defaultColor
                    defaultStrokeColor = card.strokeColor
                    defaultStrokeWidth = card.strokeWidth
                }
                val bg = defaultCardBackground
                val stroke = defaultStrokeColor
                val width = defaultStrokeWidth
                if (selected) {
                    card.setCardBackgroundColor(
                        requireContext().getColour(R.color.color_rift_selected_card_bg)
                    )
                    if (stroke != null && width >= 0) {
                        card.setStrokeColor(stroke)
                        card.strokeWidth = width
                    }
                } else if (bg != null && stroke != null && width >= 0) {
                    card.setCardBackgroundColor(bg)
                    card.setStrokeColor(stroke)
                    card.strokeWidth = width
                }
            }

            fun bind(proxyEntity: ProxyEntity, trafficData: TrafficData? = null) {
                if (parentFragment !is ConfigurationFragment) return

                entity = proxyEntity
                // 342 优化：整行只读这一份快照（主标记/国旗/选中），
                // bind 内不再查库、不再启协程。
                val snapshot = adapter?.bindSnapshot
                    ?: BindSnapshot()

                view.setOnClickListener {
                    if (adapter?.selectionMode == true) {
                        toggleSelection(proxyEntity.id)
                    } else if (select) {
                        (requireActivity() as SelectCallback).returnProfile(proxyEntity.id)
                    } else {
                        selectProfile(proxyEntity)
                    }
                }

                // Multi-select (step ②): long-press any row to enter, tap to toggle.
                view.setOnLongClickListener {
                    if (adapter?.selectionMode != true && !select) {
                        adapter?.selectionMode = true
                        adapter?.selectedIds?.add(proxyEntity.id)
                        adapter?.notifyDataSetChanged()
                        (parentFragment as? ConfigurationFragment)?.refreshSelectionMenu()
                        true
                    } else {
                        false
                    }
                }

                // 搜索高亮（同行批第 1 项）：只描查询词在名字里的命中子串
                // （沿用本文件测速弹窗的 ForegroundColorSpan 写法）；复用
                // holder 时查询为空要回到纯文本，不留旧 span。
                profileName.text = highlightQuery(
                    proxyEntity.displayName(), adapter?.queryText.orEmpty()
                )
                profileType.text = proxyEntity.displayType()
                // 主备组（2026-11-17，PRE -22）：本组主节点显示“主”标记。
                profilePrimary.isVisible = snapshot.primaryId == proxyEntity.id
                // -115 A10：无加密/明文节点打红色标记，文案就是原因本身；
                // holder 复用要每行重算，不 insecure 的行徽标一定隐藏。
                // 选择模式与跨分组模式下都显示（它是节点属性，不是选中态）。
                when (proxyEntity.requireBean().insecureReason()) {
                    AbstractBean.REASON_UNENCRYPTED -> {
                        profileInsecure.isVisible = true
                        profileInsecure.setText(R.string.profile_insecure_unencrypted)
                    }
                    AbstractBean.REASON_PLAINTEXT -> {
                        profileInsecure.isVisible = true
                        profileInsecure.setText(R.string.profile_insecure_plaintext)
                    }
                    else -> profileInsecure.isGone = true
                }
                bindFlag(proxyEntity, snapshot)

                // Multi-select checkbox (step ②): always re-set on bind — holder
                // reuse would otherwise carry a stale checked state to another row.
                profileCheckbox.isVisible = adapter?.selectionMode == true
                profileCheckbox.isChecked = adapter?.selectedIds?.contains(proxyEntity.id) == true
                profileCheckbox.setOnClickListener { toggleSelection(proxyEntity.id) }

                // Auto speed test transient state (step ②): shown instead of the
                // stored ping while the round is running; never written to DB.
                val testState = testStates[proxyEntity.id]
                if (testState != null) {
                    profileStatus.textSize = 15f
                    profileStatus.setTextColor(
                        requireContext().getColour(R.color.color_rift_accent)
                    )
                    profileStatus.text = when (testState) {
                        AutoSpeedTest.STATE_TESTING ->
                            getString(R.string.connection_test_testing)
                        AutoSpeedTest.STATE_QUEUED ->
                            getString(R.string.auto_speed_test_queued)
                        else -> ""
                    }
                    profileStatus.setOnClickListener(null)
                } else {
                    bindStatusTraffic(proxyEntity, trafficData)
                }

                // ⋮ 菜单（2026-11-13，0.2.23 -4）：连接/测速/编辑/分享/二维码/删除；
                // 选节点模式（select）下不显示，点卡就是选节点。
                overflowButton.isGone = select
                overflowButton.setOnClickListener { showItemMenu(it, proxyEntity) }

                // 342 优化：选中态同步算（快照 highlightId 已含
                // -145 failover 实际成员 / select 模式 selectedItem
                // 口径），不再每行启协程查库再回主线程涂卡——
                // holder 复用时也不会有旧协程晚到涂错行。
                val selected = snapshot.highlightId == proxyEntity.id
                (view as? ProfileCardView)?.selectedArc = selected
                applySelectedCard(selected)
            }

            private fun highlightQuery(name: String, query: String): CharSequence {
                if (query.isEmpty()) return name
                val lowerName = name.lowercase()
                val lowerQuery = query.lowercase()
                val span = SpannableStringBuilder(name)
                var from = 0
                while (from < lowerName.length) {
                    val start = lowerName.indexOf(lowerQuery, from)
                    // 大小写折叠可能改变长度，命中尾越过原串时停，不硬描。
                    if (start < 0 || start + query.length > name.length) break
                    span.setSpan(
                        ForegroundColorSpan(
                            requireContext().getColour(R.color.color_rift_accent)
                        ),
                        start, start + query.length, SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    from = start + query.length
                }
                return span
            }

            /** Multi-select (step ②): flip one row's selection, rebind it, sync menu. */
            private fun toggleSelection(id: Long) {
                val ids = adapter?.selectedIds ?: return
                if (id in ids) ids.remove(id) else ids.add(id)
                val index = adapter?.configurationIdList?.indexOf(id) ?: -1
                if (index >= 0) adapter?.notifyItemChanged(index)
                (parentFragment as? ConfigurationFragment)?.refreshSelectionMenu()
            }

            /** 点卡 / ⋮ 菜单“连接”共用：选这个节点，切节点后若 VPN 在跑就重载。 */
            private fun selectProfile(proxyEntity: ProxyEntity) {
                // -139：模式是分组的属性，点节点永远不改模式（成熟软件
                // Clash/Surge 也是这样：手动选只是临时指定，策略一直在）。
                // failover 组里点节点 = 把它记为优先节点（只排第一，存的
                // 列表顺序不动）：活着就用它，死了切备用，活了自动回来；
                // 再也不用去设置里把故障切换开回来。-133 的确认框随之删掉。
                // -150：-138 的已选节点守卫要加回来，但只挡“无操作”的情况
                // （点已选节点且已是优先、或不是 failover 组）：否则电视上
                // 点当前节点会走到 selectProfileAfterConfirm 的 else if
                // 分支把服务开关一次。failover 组里点未优先的节点是设优先，
                // 不能挡。
                if (proxyEntity.id == DataStore.selectedProxy) {
                    val isFailover = DataStore.groupOutboundMode(proxyGroup.id) == "failover"
                    val alreadyPreferred = !isFailover ||
                        DataStore.groupFailoverPreferred(proxyGroup.id) == proxyEntity.id
                    if (alreadyPreferred) return
                }
                selectProfileAfterConfirm(proxyEntity)
            }

            private fun selectProfileAfterConfirm(proxyEntity: ProxyEntity) {
                runOnDefaultDispatcher {
                    // -139：failover 组里点节点记优先；优先变了、哪怕选的
                    // 节点没变也要重载配置，否则新顺序下次重连才生效。
                    // -133 的“切回 selector”删掉：点节点永远不改模式。
                    var preferredChanged = false
                    if (DataStore.groupOutboundMode(proxyGroup.id) == "failover") {
                        preferredChanged =
                            DataStore.groupFailoverPreferred(proxyGroup.id) != proxyEntity.id
                        if (preferredChanged) {
                            DataStore.setGroupFailoverPreferred(proxyGroup.id, proxyEntity.id)
                        }
                    }
                    var update: Boolean
                    var lastSelected: Long
                    profileAccess.withLock {
                        update = DataStore.selectedProxy != proxyEntity.id
                        lastSelected = DataStore.selectedProxy
                        DataStore.selectedProxy = proxyEntity.id
                    }

                    if (update || preferredChanged) {
                        // -150：新行也 postUpdate 重绑，高亮由 bind 按节点 id
                        // 算，不再直接碰 selectedView。直接碰 view 有竞态：
                        // onMainDispatcher 切回主线程前行被复用给别的节点，
                        // 高亮就闪到错的行上（之后重绑才纠回来）。
                        ProfileManager.postUpdate(lastSelected)
                        ProfileManager.postUpdate(proxyEntity.id)
                        if (DataStore.serviceState.canStop && reloadAccess.tryLock()) {
                            RiftApp.reloadService()
                            reloadAccess.unlock()
                        }
                    } else if (RiftApp.isTv) {
                        if (DataStore.serviceState.started) {
                            RiftApp.stopService()
                        } else {
                            RiftApp.startService()
                        }
                    }
                }
            }

            /** ⋮ 菜单（2026-11-13，0.2.23 -4）。链式节点没有链接，复制链接/二维码去掉；
             * -125：正在跑的节点也能进编辑页（只读配置、保存进库，运行中的
             * 连接不受影响，改动下次连接生效）；删除仍置灰——删正在跑的
             * 节点会拆掉当前连接的配置。 */
            private fun showItemMenu(anchor: View, proxyEntity: ProxyEntity) {
                val popup = PopupMenu(requireContext(), anchor)
                popup.menuInflater.inflate(R.menu.profile_item_menu, popup.menu)
                val selected = (selectedItem?.id ?: DataStore.selectedProxy) == proxyEntity.id
                val started = selected && DataStore.serviceState.started &&
                    DataStore.currentProfile == proxyEntity.id
                if (proxyEntity.type == ProxyEntity.TYPE_CHAIN || !proxyEntity.haveLink()) {
                    popup.menu.removeItem(R.id.action_item_copy_link)
                    popup.menu.removeItem(R.id.action_item_qr)
                }
                // 按节点设 DNS：链式行不是单个出站，没有可设的节点，
                // 各成员节点自己设。
                if (proxyEntity.type == ProxyEntity.TYPE_CHAIN) {
                    popup.menu.removeItem(R.id.action_item_set_dns)
                }
                // 主备组（2026-11-17，PRE -22）：组内多于 1 个节点、且不是当前主节点时，
                // 显示“设为本组主节点”。holder 与 adapter 是平级（都在 GroupFragment 内），
                // 列表要走 adapter?.configurationIdList，不能直接用（-22 #9 编译错的教训）。
                if ((adapter?.configurationIdList?.size ?: 0) <= 1 ||
                    DataStore.groupPrimaryProfile(proxyGroup.id) == proxyEntity.id
                ) {
                    popup.menu.removeItem(R.id.action_item_set_primary)
                }
                popup.menu.findItem(R.id.action_item_delete)?.isEnabled = !started
                // WARP 批（263 审核 H-C2）：重新优选与绑 license
                // 都只给有注册元数据且身份匹配的 WARP 节点；
                // 已绑 license 菜单项标识出来。
                if (!Warp.hasMeta(proxyEntity)) {
                    popup.menu.removeItem(R.id.action_item_warp_rescan)
                    popup.menu.removeItem(R.id.action_item_warp_license)
                } else if (Warp.licenseBound(proxyEntity)) {
                    popup.menu.findItem(R.id.action_item_warp_license)
                        ?.setTitle(R.string.warp_license_bound_menu)
                }
                // 套右上角 GlassMenu 磨砂套（2026-12-21 真机：纯白
                // PopupMenu 与整套暖白不像同一软件）：图标/行距/分割
                // 线/字体与 ⋮ 菜单一致；项的显隐与置灰仍读上面原
                // menu 的删项/禁用结果，功能不变。原 menu 只作数据源，
                // 不再 show。
                val icons = mapOf(
                    R.id.action_item_test to R.drawable.ic_baseline_bolt_24,
                    R.id.action_item_set_primary to R.drawable.ic_baseline_map_pin_24,
                    R.id.action_item_edit to R.drawable.ic_image_edit,
                    R.id.action_item_set_dns to R.drawable.ic_action_dns,
                    R.id.action_item_copy_link to R.drawable.ic_baseline_content_paste_24,
                    R.id.action_item_qr to R.drawable.ic_image_camera_alt,
                    R.id.action_item_warp_rescan to R.drawable.ic_baseline_refresh_24,
                    R.id.action_item_warp_license to R.drawable.ic_baseline_vpn_key_24,
                    R.id.action_item_delete to R.drawable.ic_action_delete,
                )
                val items = (0 until popup.menu.size()).map { popup.menu.getItem(it) }
                    .filter { it.isVisible }
                    .map {
                        GlassMenuItem(
                            it.itemId, it.title ?: "",
                            icons[it.itemId] ?: 0, enabled = it.isEnabled,
                        )
                    }
                showGlassMenu(
                    anchor, listOf(GlassMenuSection(null, items)),
                    fillAlpha = 0xE6, // 90% 真半透明，盖白卡片透感稍强于右上角 92%
                    onPopup = {
                        (parentFragment as? ConfigurationFragment)
                            ?.registerGlassPopup(it)
                    },
                ) { id ->
                    val item = popup.menu.findItem(id) ?: return@showGlassMenu
                    when (item.itemId) {
                        R.id.action_item_test -> (parentFragment as? ConfigurationFragment)
                            ?.testSingleProfile(proxyEntity)
                        R.id.action_item_set_primary -> {
                            runOnDefaultDispatcher {
                                DataStore.setGroupPrimaryProfile(proxyGroup.id, proxyEntity.id)
                                onMainDispatcher {
                                    Toast.makeText(
                                        view.context, R.string.primary_set, Toast.LENGTH_SHORT
                                    ).show()
                                    // 342 优化：主标记在快照里，先刷再重绑。
                                    adapter?.refreshBindSnapshot(refreshMaps = false)
                                    adapter?.notifyDataSetChanged()
                                }
                            }
                        }
                        R.id.action_item_edit -> editProfile(proxyEntity)
                        R.id.action_item_set_dns -> showSetDnsDialog(proxyEntity)
                        R.id.action_item_copy_link -> copyLink(proxyEntity)
                        R.id.action_item_qr -> showQrCode(proxyEntity)
                        R.id.action_item_warp_rescan ->
                            (parentFragment as? ConfigurationFragment)
                                ?.rescanWarpProfile(proxyEntity)
                        R.id.action_item_warp_license ->
                            (parentFragment as? ConfigurationFragment)
                                ?.bindWarpLicense(proxyEntity)
                        R.id.action_item_delete -> deleteProfile(proxyEntity)
                    }
                }
            }

            /** ⋮ 菜单“设置 DNS”：给这个节点单独指定解析它服务器域名用的
             * DNS 服务器；留空恢复默认（跟随全局），下次连接生效。
             * 不自动重载、不自动重连——配置在下次连接时才重建。 */
            private fun showSetDnsDialog(proxyEntity: ProxyEntity) {
                val context = requireContext()
                val input = EditText(context).apply {
                    hint = getString(R.string.node_dns_input_hint)
                    setText(proxyEntity.dnsServer)
                    setSelection(text.length)
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                }
                val hintView = TextView(context).apply {
                    text = getString(R.string.node_dns_hint)
                }
                val container = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp2px(24), dp2px(4), dp2px(24), dp2px(4))
                    addView(hintView)
                    addView(input)
                }
                val dialog = RiftAlertDialogBuilder(context)
                    .setTitle(R.string.set_dns)
                    .setView(container)
                    .setPositiveButton(R.string.confirm) { _, _ -> }
                    .setNegativeButton(android.R.string.cancel, null)
                    .create()
                dialog.show()
                // 非法输入不关对话框：AlertDialog 的确定按钮默认一点就关，
                // 这里接管点击事件，校验通过才写库关框。
                dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
                    val value = input.text.toString().trim()
                    if (value.isNotEmpty() && !isValidDnsServerAddress(value)) {
                        Toast.makeText(context, R.string.node_dns_invalid, Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    // 先同步内存里的值：对话框预填读的就是它，只写库不改它，
                    // 再打开对话框还是旧值（-102 真机反馈）。
                    val oldValue = proxyEntity.dnsServer
                    proxyEntity.dnsServer = value
                    runOnDefaultDispatcher {
                        try {
                            if (RiftDatabase.proxyDao.updateDnsServer(proxyEntity.id, value) == 0) {
                                throw IllegalStateException("updateDnsServer: no row for ${proxyEntity.id}")
                            }
                            onMainDispatcher { dialog.dismiss() }
                        } catch (e: Exception) {
                            Logs.w(e)
                            proxyEntity.dnsServer = oldValue
                            onMainDispatcher {
                                Toast.makeText(
                                    app,
                                    app.getString(R.string.route_update_failed, e.readableMessage),
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    }
                }
            }

            /** ⋮ 菜单“编辑”：原来卡上编辑按钮的逻辑。 */
            private fun editProfile(proxyEntity: ProxyEntity) {
                // WARP 批：WireGuard 以 endpoint 形态复活，编辑放开。
                view.context.startActivity(
                    proxyEntity.settingIntent(
                        view.context, proxyGroup.type == GroupType.SUBSCRIPTION
                    )
                )
            }

            /** ⋮ 菜单“删除”：原来卡上删除按钮的逻辑。-115 A9：有规则引用
             * 该节点时先弹转移窗，确认目标后再 UI 删除；待转移记在
             * adapter.pendingRuleTransfers，真删在 undo 窗口后的 commit()
             * 里，撤销时丢掉。没规则走老路不变。 */
            private fun deleteProfile(proxyEntity: ProxyEntity) {
                runOnDefaultDispatcher {
                    val rules = ProfileManager.rulesReferencingProfiles(listOf(proxyEntity.id))
                    onMainDispatcher {
                        if (rules.isEmpty()) {
                            removeProfileNow(proxyEntity)
                        } else {
                            RuleTransferDialog.show(
                                view.context, rules, setOf(proxyEntity.id)
                            ) { target ->
                                adapter?.pendingRuleTransfers?.set(proxyEntity.id, target)
                                removeProfileNow(proxyEntity)
                            }
                        }
                    }
                }
            }

            private fun removeProfileNow(proxyEntity: ProxyEntity) {
                adapter?.let {
                    val index = it.configurationIdList.indexOf(proxyEntity.id)
                    it.remove(index)
                    undoManager.remove(index to proxyEntity)
                }
            }

            /** ⋮ 菜单“复制链接”（2026-12-30 扁平化）：点完直接复制
             * 标准链接并提示已复制，不再进分享四层菜单。无标准链接的
             * 类型（SSH/WireGuard/ShadowTLS/自定义配置）toStdLink 本就
             * 回退通用 SN Link，与二维码直达同口径；SN Link 与配置
             * 导出收进编辑页底部「导出」卡。 */
            private fun copyLink(proxyEntity: ProxyEntity) {
                try {
                    val link = proxyEntity.toStdLink()
                    val dropped = if (proxyEntity.haveStandardLink()) {
                        proxyEntity.standardLinkDroppedFields()
                    } else emptyList()
                    if (dropped.isEmpty()) {
                        export(link, R.string.link_copied)
                    } else {
                        // 375：标准链接丢 mux/ECH，复制时明示，
                        // 保全走编辑页 SN Link。
                        val names = dropped.joinToString("/") {
                            when (it) {
                                "mux" -> getString(R.string.mux_short)
                                "ech" -> "ECH"
                                "certificates" -> getString(
                                    R.string.certificates_short
                                )
                                "mtls" -> "mTLS"
                                "session" -> getString(
                                    R.string.session_reuse_short
                                )
                                else -> "Reality"
                            }
                        }
                        val success = RiftApp.trySetPrimaryClip(link)
                        (activity as MainActivity).snackbar(
                            if (success) {
                                getString(R.string.link_copied_dropped, names)
                            } else {
                                getString(R.string.action_export_err)
                            }
                        ).show()
                    }
                } catch (e: IllegalArgumentException) {
                    // 非法 host/端口导出抛错：给本地化提示，不甩英文原文。
                    Logs.w(e)
                    (activity as MainActivity)
                        .snackbar(getString(R.string.export_link_invalid)).show()
                } catch (e: Exception) {
                    Logs.w(e)
                    (activity as MainActivity).snackbar(e.readableMessage).show()
                }
            }

            /** ⋮ 菜单“二维码”：有标准链接就出标准码，没有就出通用码。 */
            private fun showQrCode(proxyEntity: ProxyEntity) {
                try {
                    currentName = proxyEntity.displayName()!!
                    when {
                        proxyEntity.haveStandardLink() -> {
                            if (proxyEntity.standardLinkDroppedFields()
                                    .isNotEmpty()
                            ) {
                                (activity as MainActivity).snackbar(
                                    getString(
                                        R.string.qr_dropped,
                                        proxyEntity.standardLinkDroppedFields()
                                            .joinToString("/") {
                                                when (it) {
                                                    "mux" -> getString(
                                                        R.string.mux_short
                                                    )
                                                    "ech" -> "ECH"
                                                    "certificates" ->
                                                        getString(
                                                            R.string
                                                                .certificates_short
                                                        )
                                                    "mtls" -> "mTLS"
                                                    "session" -> getString(
                                                        R.string
                                                            .session_reuse_short
                                                    )
                                                    else -> "Reality"
                                                }
                                            }
                                    )
                                ).show()
                            }
                            showCode(proxyEntity.toStdLink())
                        }
                        proxyEntity.haveLink() -> showCode(proxyEntity.requireBean().toUniversalLink())
                    }
                } catch (e: IllegalArgumentException) {
                    // 非法 host/端口导出抛错：给本地化提示，不甩英文原文。
                    Logs.w(e)
                    (activity as MainActivity)
                        .snackbar(getString(R.string.export_link_invalid)).show()
                } catch (e: Exception) {
                    Logs.w(e)
                    (activity as MainActivity).snackbar(e.readableMessage).show()
                }
            }

            var currentName = ""
            fun showCode(link: String) {
                QRCodeDialog(link, currentName).showAllowingStateLoss(parentFragmentManager)
            }

            fun export(link: String, successMsg: Int = R.string.action_export_msg) {
                val success = RiftApp.trySetPrimaryClip(link)
                (activity as MainActivity).snackbar(if (success) successMsg else R.string.action_export_err)
                    .show()
            }

        }

    }

    private fun cancelSearch(searchView: SearchView) {
        searchView.onActionViewCollapsed()
        searchView.clearFocus()
        // 失焦收起不走 OnCloseListener，玻璃方框须在这里套回
        //（展开时撤了底并拉满宽高），post 等收起布局落定。
        searchView.post {
            if (searchView.isIconified) applyToolbarGlass(searchView)
        }
    }

}
