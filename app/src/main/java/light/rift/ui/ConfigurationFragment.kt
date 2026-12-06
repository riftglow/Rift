package light.rift.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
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
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.widget.PopupMenu
import androidx.appcompat.widget.SearchView
import androidx.appcompat.widget.Toolbar
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.core.view.isGone
import androidx.core.view.isVisible
import androidx.core.view.size
import androidx.fragment.app.Fragment
import androidx.preference.PreferenceDataStore
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.adapter.FragmentStateAdapter
import androidx.viewpager2.widget.ViewPager2
import light.rift.ktx.RiftAlertDialogBuilder
import com.google.android.material.card.MaterialCardView
import com.google.android.material.tabs.TabLayout
import com.google.android.material.tabs.TabLayoutMediator
import light.rift.GroupOrder
import light.rift.GroupType
import light.rift.Key
import light.rift.R
import light.rift.RiftApp
import light.rift.aidl.TrafficData
import light.rift.bg.AutoSpeedTest
import light.rift.bg.BaseService
import light.rift.bg.proto.DownloadTest
import light.rift.bg.proto.UrlTest
import light.rift.database.DataStore
import light.rift.database.GroupManager
import light.rift.database.ProfileManager
import light.rift.database.ProxyEntity
import light.rift.database.ProxyGroup
import light.rift.database.SubscriptionBean
import light.rift.database.RiftDatabase
import light.rift.database.TrafficStatsStore
import light.rift.database.preference.OnPreferenceDataStoreChangeListener
import light.rift.databinding.LayoutProfileListBinding
import light.rift.databinding.LayoutProgressListBinding
import light.rift.fmt.AbstractBean
import light.rift.fmt.toUniversalLink
import light.rift.group.GroupUpdater
import light.rift.group.RawUpdater
import light.rift.ktx.FixedLinearLayoutManager
import light.rift.ktx.Logs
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
import light.rift.core.utils.Util
import light.rift.core.utils.toBytesString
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
import light.rift.ui.profile.SocksSettingsActivity
import light.rift.ui.profile.TrojanSettingsActivity
import light.rift.ui.profile.TuicSettingsActivity
import light.rift.ui.profile.VMessSettingsActivity
import light.rift.widget.QRCodeDialog
import light.rift.widget.SparklineView
import light.rift.widget.UndoSnackbarManager
import kotlin.math.abs
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import light.rift.core.Protocols
import light.rift.core.Protocols.getProtocolColor
import light.rift.core.proxy.anytls.AnyTLSSettingsActivity
import light.rift.core.proxy.config.ConfigSettingActivity
import light.rift.core.proxy.shadowtls.ShadowTLSSettingsActivity
import light.rift.core.ui.ConnectionTestNotification
import okhttp3.internal.closeQuietly
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipInputStream

// -98：状态卡折叠阈值（dp）。列表滑出这么多才算离开顶部；切页时列表
// 布局一动也会回调 onScrolled，偏移到不了这个数就不会误判折叠。
// 两处共用（滚动监听 + syncScrollState），改只改这里。
private const val STATUS_CARD_COLLAPSE_THRESHOLD_DP = 24

// -124：状态卡展开阈值（dp），与折叠阈值构成回滞。单阈值时，滚动偏移
// 在 24dp 附近晃一下（布局/迷你栏显隐都会动 offset）就会让卡在折叠
// 与展开间来回翻，整列跟着抖（2026-12-06 实机视频：卡在全高/半高/
// 0 之间跳）。折叠 >24dp，展开 <8dp，中间 16dp 死区内保持当前态。
private const val STATUS_CARD_EXPAND_THRESHOLD_DP = 8

// -124：按滚动偏移算目标折叠态（回滞版）。死区内返回当前态，不翻。
private fun collapsedForOffset(offsetPx: Int, currentlyCollapsed: Boolean): Boolean = when {
    offsetPx > dp2px(STATUS_CARD_COLLAPSE_THRESHOLD_DP) -> true
    offsetPx < dp2px(STATUS_CARD_EXPAND_THRESHOLD_DP) -> false
    else -> currentlyCollapsed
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

    // 批三第 16 项：列表顶状态卡。节点名/速度/出口 IP 由 MainActivity 转发
    // （速度回调、节点切换回调、连接成功时查到的出口 IP），这里只缓存 + 显示。
    private lateinit var statusNode: TextView
    private lateinit var statusRx: TextView
    private lateinit var statusTx: TextView
    private lateinit var statusIp: TextView
    private lateinit var statusLocation: TextView
    private lateinit var statusConn: TextView
    private lateinit var statusPing: TextView
    private lateinit var sparkline: SparklineView
    // 首页改版 -97：状态卡随列表滚动折叠（手动折叠，不用 CoordinatorLayout）。
    // 卡全程保持 VISIBLE，只改 layoutParams.height（0 ↔ 实测 wrap 高），
    // 每秒的 refreshStatusCard / onSpeedUpdate 继续写同一批 view。
    private lateinit var statusCard: View
    private var statusCardCollapsed = false
    private var statusCardAnimator: ValueAnimator? = null
    private var lastTxRate = 0L
    private var lastRxRate = 0L
    // 波形图（2026-11-12，0.2.21 -5）：service 记的历史只在进首页时
    // 读一次当初始样本，之后 live 样本接着往后加；清过流量后重置。
    private var sparklineSeeded = false
    private var lastNodeId = -1L
    private var cachedExitIp: String? = null
    private var cachedExitCountry: String? = null
    private var cachedExitCity: String? = null
    private var fetchingExitIp = false
    private var lastExitIpAttemptAt = 0L

    // 列表旗（2026-11-17，PRE -23；-25 改用 selectedProxy）：当前连接节点的
    // 出口国家；连着时列表优先用出口画旗，断开或不是当前节点时返回 null，走
    // 名字/入口那套。不能用 lastNodeId——它只在列表里点节点时才设，悬浮按钮/
    // 通知栏切换/重启后已连着的连接都不会设它，永远是 -1。
    internal fun exitCountryForCurrentNode(nodeId: Long): String? =
        if (nodeId == DataStore.selectedProxy) cachedExitCountry else null

    // -114 A8 跨分组搜索：全局开关（不在某一页的 adapter 里，各页共用）。
    // 开着时各页 adapter 的数据源是全库节点（见 reloadProfiles），结果行
    // 带分组标注；点结果跳到其分组并闪一下标出（jumpToProfile）。
    // 选择模式（select）下不显示跨分组 chip，开关恒为 false。
    var crossGroupSearch = false
        private set

    // 跳转后待闪的节点（id + 所在分组 id）。目标页在 reloadProfiles 的
    // post 里或切页后由 consumePendingFlash() 认领；不是该分组的页不碰它。
    var pendingFlashProfile: ProxyEntity? = null

    // 开/关跨分组搜索：当前页 adapter 换数据源并重算筛选；其他页在各自
    // onResume 里按开关比对 adapter.crossGroup，不一致时重载（见 onResume）。
    fun setCrossGroupSearch(on: Boolean) {
        if (select || crossGroupSearch == on) return
        crossGroupSearch = on
        val fragment = getCurrentGroupFragment() ?: return
        val pageAdapter = fragment.adapter ?: return
        runOnDefaultDispatcher {
            pageAdapter.reloadProfiles()
        }
    }

    // 点跨分组结果：先退跨分组模式，再切到节点所在分组页，目标页认领
    // pendingFlashProfile 后滚到该节点并闪一下标出。同组结果也走这里：
    // 切页是 no-op，reloadProfiles 的 post 里同样认领。
    fun jumpToProfile(profile: ProxyEntity) {
        pendingFlashProfile = profile
        crossGroupSearch = false
        val index = adapter.groupList.indexOfFirst { it.id == profile.groupId }
        if (index == -1) {
            pendingFlashProfile = null
            return
        }
        if (index == groupPager.currentItem) {
            // 已在目标页：直接重载回单分组视图，post 里认领并闪一下。
            val fragment = getCurrentGroupFragment() ?: return
            val pageAdapter = fragment.adapter ?: return
            runOnDefaultDispatcher {
                pageAdapter.reloadProfiles()
            }
            return
        }
        groupPager.setCurrentItem(index, false)
        // 切页动画后 onPageSelected / 目标页 onResume 会认领；这里再补一
        // 次 post，防目标页已建好且 onResume 不重跑的情况。
        groupPager.post {
            getCurrentGroupFragment()?.consumePendingFlash()
        }
    }

    fun getCurrentGroupFragment(): GroupFragment? {
        // -94: exit-IP fetch can finish before this fragment is attached;
        // getChildFragmentManager() then throws (caught, but logs an error).
        if (!isAdded) return null
        return try {
            childFragmentManager.findFragmentByTag("f" + DataStore.selectedGroup) as GroupFragment?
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
        val canTest = !adapter.selectionMode || adapter.selectedIds.isNotEmpty()
        toolbar.menu.findItem(R.id.action_connection_tcp_ping)?.isEnabled = canTest
        toolbar.menu.findItem(R.id.action_connection_url_test)?.isEnabled = canTest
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
            val links = RiftDatabase.proxyDao.getByGroup(group.id)
                .filter { it.id in selectedIds }
                .mapNotNull { entity ->
                    try {
                        when {
                            entity.haveStandardLink() -> entity.toStdLink()
                            entity.haveLink() -> entity.requireBean().toUniversalLink()
                            else -> null
                        }
                    } catch (e: Exception) {
                        Logs.w(e)
                        null
                    }
                }
            onMainDispatcher {
                if (links.isEmpty()) {
                    snackbar(getString(R.string.copy_share_links_failed)).show()
                } else if (RiftApp.trySetPrimaryClip(links.joinToString("\n"))) {
                    snackbar(getString(R.string.copy_share_links_ok, links.size)).show()
                } else {
                    snackbar(getString(R.string.copy_share_links_failed)).show()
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

        // -97：切分组页时重置——新页从顶部开始，状态卡回到展开态、底栏藏起来。
        // -98：切页那路不要跑 200ms 高度动画（与 ViewPager 滑动叠加会闪），直接落位。
        override fun onPageSelected(position: Int) {
            onListScrolled(false, animate = false)
            // -114 A8：切到目标分组页后，认领待闪的节点（若本页就是目标页）。
            getCurrentGroupFragment()?.consumePendingFlash()
        }

        // -98：切页滑停后强制对一次状态。切页时列表布局一动可能误触发
        // 折叠监听把卡收走，滑停后按真实滚动位置复位，卡住也能自己回来。
        override fun onPageScrollStateChanged(state: Int) {
            if (state == ViewPager2.SCROLL_STATE_IDLE) {
                syncScrollState()
            }
        }
    }

    override fun onQueryTextChange(query: String): Boolean {
        getCurrentGroupFragment()?.adapter?.filter(query)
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

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        if (!select) {
            toolbar.inflateMenu(R.menu.add_profile_menu)
            toolbar.setOnMenuItemClickListener(this)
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
        // 琥珀底上的深蓝字：白天夜间都用它（夜间主文字色是浅色，放琥珀底上看不清）。
        val modeCheckedText = 0xFF16224A.toInt()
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

        // 批三第 16 项：列表顶状态卡。数据由 MainActivity 转发，见 onSpeedUpdate /
        // onNodeChanged / onExitIpChanged；首次显示时先按当前状态刷一遍。
        statusNode = view.findViewById(R.id.home_status_node)
        statusRx = view.findViewById(R.id.home_status_rx)
        statusTx = view.findViewById(R.id.home_status_tx)
        statusIp = view.findViewById(R.id.home_status_ip)
        statusLocation = view.findViewById(R.id.home_status_location)
        statusConn = view.findViewById(R.id.home_status_conn)
        statusPing = view.findViewById(R.id.home_status_ping)
        // -97 第 1 项：点延迟 pill 重测，与底栏点击同一条路
        //（MainActivity.retestCurrentNode → StatsBar.testConnection）。
        // 只接一次，不放进每秒跑的 refreshStatusCard；pill 没延时时是 GONE，点不到。
        statusPing.setOnClickListener { (activity as? MainActivity)?.retestCurrentNode() }
        statusCard = view.findViewById(R.id.home_status_card)
        // 波形图（2026-11-12，0.2.21）：状态卡里的实时下行速度线，View 自己攒点。
        sparkline = view.findViewById(R.id.home_status_sparkline)
        refreshStatusCard()
        // -97：进页先按当前列表滚动位置同步一次（一般在顶部 → 底栏藏起来；
        // applyStatsBarVisibility 进页时先 performShow，这里把它压回去，
        // 同一帧内先 show 后 hide）。post 到布局后：ViewPager2 的子页
        // 那时才建好，滚动偏移才准。
        view.post { syncScrollState() }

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
    }

    // 批三第 16 项：列表顶状态卡。MainActivity 转发速度（每秒）、节点切换、
    // 连接成功时查到的出口 IP；这里只缓存 + 显示，setText 有变化才写（防闪）。
    fun onSpeedUpdate(txRate: Long, rxRate: Long) {
        lastTxRate = txRate
        lastRxRate = rxRate
        // 波形图每秒喂一个下行速度点（View 自己只留最近 60 个）。
        // -5：第一个 live 样本到来时先把 service 记的历史种进去，再接
        // live 样本；onResume 已种过时这里直接跳过（只种一次）。
        if (::sparkline.isInitialized) {
            seedSparklineFromHistory()
            sparkline.addSample(rxRate)
        }
        refreshStatusCard()
    }

    // 首页改版 -97：列表滚动折叠状态卡 + 底部智能切换。
    // GroupFragment 的滚动监听调这里（collapsed = 列表滑出阈值，即已离开顶部）；
    // 切页回调与 onResume 经 syncScrollState 走同一条路。
    // 状态不变直接 return：onScrolled 每帧都来，不在这里重复做动画/显隐。
    // animate 默认 true（手指滚动）；切页那路传 false，直接落位不跑动画。
    fun onListScrolled(collapsed: Boolean, animate: Boolean = true) {
        if (!isAdded || !::statusCard.isInitialized) return
        if (collapsed == statusCardCollapsed) return
        statusCardCollapsed = collapsed
        animateStatusCard(collapsed, animate)
        (activity as? MainActivity)?.setHomeStatsBarVisible(shouldShowStatsBar())
    }

    // 状态卡折叠状态的读口（-97/-98 用；-99 起底栏同步改走 shouldShowStatsBar）。
    fun isStatusCardCollapsed(): Boolean = statusCardCollapsed

    // -99：迷你栏显隐与状态卡折叠拆开。栏显示条件 = 卡已折叠，或当前
    // 列表根本滑不动（短组，内容塞不满一屏）。列表未建好时回退到折叠
    // 状态，别在未布局时读 range/height。
    fun shouldShowStatsBar(): Boolean {
        if (statusCardCollapsed) return true
        val fragment = getCurrentGroupFragment() ?: return statusCardCollapsed
        if (!fragment.isConfigurationListReady()) return statusCardCollapsed
        return !fragment.isListScrollable()
    }

    // 按当前可见分组列表的实际滚动位置同步一次。post 到列表布局后：
    // 刚进页/刚切页时子页 view 可能还没量好，滚动偏移不准。
    // 初始同步里 onListScrolled 状态不变时直接 return，所以这里无条件
    // 再按实测状态套一次底栏显隐（进页时 applyStatsBarVisibility 先
    // performShow 的那一下就靠这里压回去）。
    fun syncScrollState() {
        val fragment = getCurrentGroupFragment() ?: return
        if (!fragment.isConfigurationListReady()) return
        fragment.configurationListView.post {
            if (!isAdded || !::statusCard.isInitialized) return@post
            val collapsed = collapsedForOffset(
                fragment.configurationListView.computeVerticalScrollOffset(),
                statusCardCollapsed
            )
            onListScrolled(collapsed)
            (activity as? MainActivity)?.setHomeStatsBarVisible(shouldShowStatsBar())
        }
    }

    // 状态卡高度动画（-97）：200ms，0 ↔ 实测 wrap 高；结束时展开态落回
    // WRAP_CONTENT（内容变了如下次刷出城市名，高度自己跟得上），折叠态落 0。
    // 全程 VISIBLE，refreshStatusCard / onSpeedUpdate 继续写同一批 view。
    private fun animateStatusCard(collapsed: Boolean, animate: Boolean = true) {
        val card = statusCard
        statusCardAnimator?.cancel()
        statusCardAnimator = null
        // -98：不要动画时直接落位（0 或 WRAP_CONTENT），正在跑的 animator
        // 上面已经 cancel + 置空，不会再回来改高度。
        if (!animate) {
            card.layoutParams = card.layoutParams.apply {
                height = if (collapsed) 0 else ViewGroup.LayoutParams.WRAP_CONTENT
            }
            return
        }
        val fromHeight = card.height
        val toHeight = if (collapsed) 0 else measureStatusCardHeight(card)
        // 还没量好（刚进页、宽还是 0）：直接落 WRAP_CONTENT，不循环 post
        // 等布局——这时用户还没见过卡，瞬时展开与动画展开看不出区别。
        if (toHeight == 0 && !collapsed) {
            card.layoutParams = card.layoutParams.apply {
                height = ViewGroup.LayoutParams.WRAP_CONTENT
            }
            return
        }
        if (fromHeight == toHeight) {
            card.layoutParams = card.layoutParams.apply {
                height = if (collapsed) 0 else ViewGroup.LayoutParams.WRAP_CONTENT
            }
            return
        }
        val animator = ValueAnimator.ofInt(fromHeight, toHeight).apply {
            duration = 200
            addUpdateListener {
                card.layoutParams = card.layoutParams.apply {
                    height = it.animatedValue as Int
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (statusCardAnimator !== animation) return
                    statusCardAnimator = null
                    card.layoutParams = card.layoutParams.apply {
                        height = if (collapsed) 0 else ViewGroup.LayoutParams.WRAP_CONTENT
                    }
                }
            })
        }
        statusCardAnimator = animator
        animator.start()
    }

    // 实测状态卡的 wrap 高：卡折叠时 layoutParams.height 是 0，height 读不到，
    // 用 UNSPECIFIED 高重测一次（卡是 VISIBLE，子 view 内容都在，能量出真高）。
    private fun measureStatusCardHeight(card: View): Int {
        val lp = card.layoutParams as? ViewGroup.MarginLayoutParams
        val width = card.width.takeIf { it > 0 }
            ?: ((card.parent as? View)?.width?.takeIf { it > 0 }?.let {
                it - (lp?.marginStart ?: 0) - (lp?.marginEnd ?: 0)
            } ?: 0)
        if (width <= 0) return 0
        card.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        return card.measuredHeight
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
            cachedExitIp = null
            cachedExitCountry = null
            cachedExitCity = null
            // 2026-11-22 -58: 节点换了就必须立刻重查出口，不能等 30 秒节流——
            // 旧 IP 对新节点一定是错的；节流只防重复刷新，不防换节点。
            lastExitIpAttemptAt = 0L
        }
        refreshStatusCard()
    }

    fun onExitIpChanged(ip: String?, countryCode: String?, city: String?) {
        cachedExitIp = ip
        cachedExitCountry = countryCode
        cachedExitCity = city
        // 记住出口（PRE -24；-25 改用 selectedProxy）：出口到货时按当前节点记下，
        // 重连/切节点时刷新；断开时 countryCode 为 null，不记。selectedProxy
        // 是持久化的当前节点 id，悬浮按钮/通知栏切换/重启后已连着都对得上；
        // lastNodeId 只在列表点选时才设，不能用。
        val currentId = DataStore.selectedProxy
        if (!countryCode.isNullOrBlank() && currentId > 0) {
            DataStore.setNodeEgressCountry(currentId, countryCode)
        }
        onExitCacheChanged()
    }

    // 出口缓存变了（到货/断开清掉）：状态卡 + 列表都要刷，当前节点的行才变旗。
    private fun onExitCacheChanged() {
        refreshStatusCard()
        getCurrentGroupFragment()?.adapter?.notifyDataSetChanged()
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
        val modeCheckedText = 0xFF16224A.toInt()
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
        // 通知栏切了分流、回来看首页时选中态要跟上（跨进程监听收不到）。
        refreshRouteMode()
        // 波形图 -5：回首页时把 service 记的历史种进去，后台流量也有记录。
        seedSparklineFromHistory()
        // -97：回来时按当前列表滚动位置重同步一次（applyStatsBarVisibility
        // 可能在切页回来时把底栏重新 show 出来）。
        syncScrollState()
    }

    private fun refreshStatusCard() {
        if (!isAdded || !::statusNode.isInitialized) return
        // 节点名现查：改名后不用等回调也能跟上。
        val name = ProfileManager.getProfile(DataStore.selectedProxy)?.displayName()
        val nodeText = name ?: getString(R.string.home_status_node_none)
        if (statusNode.text.toString() != nodeText) statusNode.text = nodeText
        // 速度（2026-11-12 首页重设计）：左右两个大数字，下载在左、上传在右，
        // 各自只在变化时写（防闪），与原来同一套 guard。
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
        // 出口 IP：未连接显示“未连接”；已连接但还没拿到（MainActivity 转发丢了，
        // 比如连接时人不在主页）就地补查一次，失败 30 秒内不重试。
        val ipText = when {
            !DataStore.serviceState.connected -> getString(
                R.string.home_status_ip, getString(R.string.home_status_ip_off)
            )

            cachedExitIp.isNullOrBlank() -> {
                fetchExitIpIfNeeded()
                getString(R.string.home_status_ip, getString(R.string.home_status_ip_fetching))
            }

            else -> {
                val flag = EgressIp.flagEmoji(cachedExitCountry ?: "")
                val ip = if (flag.isNotBlank()) "$flag $cachedExitIp" else cachedExitIp!!
                getString(R.string.home_status_ip, ip)
            }
        }
        if (statusIp.text.toString() != ipText) statusIp.text = ipText
        // 出口 IP 行右边：国家 · 英文城市（“美国 · Los Angeles”），只作装饰、填右边
        // 的空（用户 2026-11-12 定：显示，英文也行）。未连接/还没拿到时隐藏。
        val locText = if (DataStore.serviceState.connected && !cachedExitIp.isNullOrBlank()) {
            exitLocationText()
        } else ""
        if (statusLocation.text.toString() != locText) statusLocation.text = locText
        statusLocation.visibility = if (locText.isBlank()) View.GONE else View.VISIBLE
        // 卡顶状态行（2026-11-12 首页重设计 -4）：左边绿“已连接”（未连接时灰“未连接”），
        // 右边当前节点延时（有测速结果才显示）。延时读当前节点的 ping（批量测速/
        // 底栏重测会写回它），每秒速度回调都会顺带刷一次。
        val connected = DataStore.serviceState.connected
        val connText = if (connected) "● ${getString(R.string.home_status_connected)}"
            else "○ ${getString(R.string.home_status_disconnected)}"
        if (statusConn.text.toString() != connText) statusConn.text = connText
        statusConn.setTextColor(
            if (connected) requireContext().getColor(R.color.color_rift_success)
            else requireContext().getColor(android.R.color.tertiary_text_light)
        )
        val ping = ProfileManager.getProfile(DataStore.selectedProxy)?.ping ?: 0
        val pingText = if (connected && ping > 0) "$ping ms" else ""
        if (statusPing.text.toString() != pingText) statusPing.text = pingText
        statusPing.visibility = if (pingText.isBlank()) View.GONE else View.VISIBLE
    }

    /** 国家名（中文）· 英文城市，如“美国 · Los Angeles”。国家名用系统 Locale 由
     * countryCode 翻；城市名 ipwho.is 只给英文，系统翻不了中文，直接显示英文。 */
    private fun exitLocationText(): String {
        val country = countryName(cachedExitCountry)
        val city = cachedExitCity?.trim().orEmpty()
        return when {
            country.isNotBlank() && city.isNotBlank() -> "$country · $city"
            country.isNotBlank() -> country
            city.isNotBlank() -> city
            else -> ""
        }
    }

    private fun countryName(countryCode: String?): String {
        if (countryCode.isNullOrBlank() || countryCode.length != 2) return ""
        return try {
            java.util.Locale("", countryCode.uppercase())
                .getDisplayCountry(java.util.Locale.CHINESE)
        } catch (_: Exception) {
            ""
        }
    }

    private fun fetchExitIpIfNeeded() {
        if (fetchingExitIp) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastExitIpAttemptAt < 30_000) return
        lastExitIpAttemptAt = now
        fetchingExitIp = true
        runOnDefaultDispatcher {
            val nodeIdAtStart = DataStore.selectedProxy
            val info = EgressIp.fetch()
            onMainDispatcher {
                fetchingExitIp = false
                // 2026-11-22 -57: 节点已换就丢掉这次结果，不写缓存；
                // 快速连点时旧查询会比新查询晚到，没有这道关就一直顶旧 IP。
                if (DataStore.selectedProxy != nodeIdAtStart) return@onMainDispatcher
                if (info != null) {
                    cachedExitIp = info.ip
                    cachedExitCountry = info.countryCode
                    cachedExitCity = info.city
                    val currentId = DataStore.selectedProxy
                    if (info.countryCode.isNotBlank() && currentId > 0) {
                        DataStore.setNodeEgressCountry(currentId, info.countryCode)
                    }
                    onExitCacheChanged()
                } else {
                    // 2026-11-22 -56: 查不到就清掉缓存，不留旧 IP 冒充当前出口——
                    // 旧 IP 顶着不走就是“切节点没反应”的错觉来源。
                    if (cachedExitIp != null || cachedExitCountry != null || cachedExitCity != null) {
                        cachedExitIp = null
                        cachedExitCountry = null
                        cachedExitCity = null
                        onExitCacheChanged()
                    }
                }
            }
        }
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
                    if (fileName != null && fileName.endsWith(".zip")) {
                        // try parse wireguard zip
                        val zip =
                            ZipInputStream(requireContext().contentResolver.openInputStream(file)!!)
                        while (true) {
                            val entry = zip.nextEntry ?: break
                            if (entry.isDirectory) continue
                            val fileText = zip.bufferedReader().readText()
                            RawUpdater.parseRaw(fileText, entry.name)
                                ?.let { pl -> proxies.addAll(pl) }
                            zip.closeEntry()
                        }
                        zip.closeQuietly()
                    } else {
                        val fileText =
                            requireContext().contentResolver.openInputStream(file)!!.use {
                                it.bufferedReader().readText()
                            }
                        RawUpdater.parseRaw(fileText, fileName ?: "")
                            ?.let { pl -> proxies.addAll(pl) }
                    }
                    if (proxies.isEmpty()) onMainDispatcher {
                        snackbar(getString(R.string.no_proxies_found_in_file)).show()
                    } else import(proxies)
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

    suspend fun import(proxies: List<AbstractBean>) {
        val targetId = DataStore.selectedGroupForImport()
        // 入库前去重：与订阅更新同一把尺子（server+port+type），先去粘贴
        // 内部的重复，再去与目标分组已有节点重复的；重复的跳过不建档。
        val seen = LinkedHashSet<Protocols.Deduplication>()
        RiftDatabase.proxyDao.getByGroup(targetId).forEach {
            val bean = it.requireBean()
            seen.add(Protocols.Deduplication(bean, bean.javaClass.toString()))
        }
        var duplicate = 0
        val unique = ArrayList<AbstractBean>()
        for (proxy in proxies) {
            if (!seen.add(Protocols.Deduplication(proxy, proxy.javaClass.toString()))) {
                duplicate++
            } else {
                unique.add(proxy)
            }
        }
        val beanToId = java.util.IdentityHashMap<AbstractBean, Long>()
        for (proxy in unique) {
            beanToId[proxy] = ProfileManager.createProfile(targetId, proxy).id
        }
        // 跳过清单由 parseRaw 记账（RawUpdater.lastSkipped），import() 的两处
        // 调用方（剪贴板、文件）都刚调过 parseRaw，这里直接读就是本次的。
        // 前置链接同理（RawUpdater.lastFrontLinks）：按入库后的 id 解析，
        // 解析不到的并进跳过清单。
        val linkSkipped = ProfileManager.applyFrontLinks(targetId, RawUpdater.lastFrontLinks, beanToId)
        val skipped = (RawUpdater.lastSkipped + linkSkipped).distinct().take(20)
        val groupName = RiftDatabase.groupDao.getById(targetId)?.displayName() ?: ""
        onMainDispatcher {
            DataStore.editingGroup = targetId
            if (skipped.isEmpty() && duplicate == 0) {
                snackbar(
                    requireContext().resources.getQuantityString(
                        R.plurals.added, unique.size, unique.size
                    )
                ).show()
            } else {
                snackbar(
                    getString(
                        R.string.import_result, unique.size, skipped.size, duplicate
                    )
                ).show()
            }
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
                        val proxies = RawUpdater.parseRaw(text)
                        if (proxies.isNullOrEmpty()) onMainDispatcher {
                            snackbar(getString(R.string.no_proxies_found_in_clipboard)).show()
                        } else import(proxies)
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
                runOnDefaultDispatcher {
                    val profiles = RiftDatabase.proxyDao.getByGroup(DataStore.currentGroupId())
                    val toClear = mutableListOf<ProxyEntity>()
                    if (profiles.isNotEmpty()) for (profile in profiles) {
                        if (profile.status != 0) {
                            profile.status = 0
                            profile.ping = 0
                            profile.error = null
                            toClear.add(profile)
                        }
                    }
                    if (toClear.isNotEmpty()) {
                        ProfileManager.updateProfile(toClear)
                    }
                }
            }

            R.id.action_connection_test_delete_unavailable -> {
                runOnDefaultDispatcher {
                    val profiles = RiftDatabase.proxyDao.getByGroup(DataStore.currentGroupId())
                    val toClear = mutableListOf<ProxyEntity>()
                    if (profiles.isNotEmpty()) for (profile in profiles) {
                        if (profile.status != 0 && profile.status != 1) {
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
                        val proxy = Protocols.Deduplication(pf.requireBean(), pf.displayType())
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

            R.id.action_cancel_selection -> {
                getCurrentGroupFragment()?.adapter?.exitSelectionMode()
            }

            R.id.action_copy_share_links -> {
                copySelectedShareLinks()
            }

            R.id.action_connection_tcp_ping -> {
                pingTest(false)
            }

            R.id.action_connection_url_test -> {
                urlTest()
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
     * 没有 undo，直接在同一个后台任务里先改规则、再删节点。 */
    private fun deleteProfilesBulk(profiles: List<ProxyEntity>) {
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
        for (profile in profiles) {
            adapter.groupFragments[DataStore.selectedGroup]?.adapter?.apply {
                val index = configurationIdList.indexOf(profile.id)
                if (index >= 0) {
                    configurationIdList.removeAt(index)
                    configurationList.remove(profile.id)
                    notifyItemRemoved(index)
                }
            }
        }
        runOnDefaultDispatcher {
            var orphanedRules = 0
            val deletingIds = profiles.map { it.id }.toSet()
            for (profile in profiles) {
                // -115 A9：先改规则、再删节点：已转移的规则不计入悬空数。
                transfers[profile.id]?.let { target ->
                    ProfileManager.retargetRules(profile.id, target, deletingIds)
                }
                orphanedRules += ProfileManager.deleteProfile2(profile.groupId, profile.id)
            }
            ProfileManager.toastOrphanedRules(orphanedRules)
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

        /** 下载测速覆盖行状态文案：成功时显示速度而不是延时；返回 null 沿用原有分支。 */
        var statusTextOverride: ((ProxyEntity) -> String?)? = null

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

                // 下载测速：成功行显示速度而不是延时；失败沿用原有分支。
                val overrideText = statusTextOverride?.invoke(profile)
                if (overrideText != null) {
                    profileStatusText = overrideText
                    profileStatusColor = context.getColour(R.color.material_green_500)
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

    // 测完自动按延迟排（0.2.29 -14 修 -13 的竞态）：
    // -13 是 fire-and-forget：排序和存结果各跑各的，reloadProfiles 读库时
    // 还是旧延迟，通知也可能先于落盘到，排序就丢了。
    // -14 按顺序来：先落盘结果，再改排序，最后直接刷新当前列表，不靠通知时序。
    private fun autoSortByDelayAfterTest(results: Collection<ProxyEntity>) {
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
            // 2. 改当前组排序为按延迟（落盘 + 发通知）
            val group = DataStore.currentGroup()
            if (group.order != GroupOrder.BY_DELAY) {
                group.order = GroupOrder.BY_DELAY
                GroupManager.updateGroup(group)
            }
            // 3. 直接刷新当前分组的列表，不等 GroupManager 通知
            runOnMainDispatcher {
                getCurrentGroupFragment()?.let {
                    it.proxyGroup.order = GroupOrder.BY_DELAY
                    it.adapter?.reloadProfiles()
                }
                toolbar.menu.findItem(R.id.action_order_by_delay)?.isChecked = true
            }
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
        val test = TestDialog()
        val dialog = test.builder.show()
        val testJobs = mutableListOf<Job>()
        val group = DataStore.currentGroup()

        val mainJob = runOnDefaultDispatcher {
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
            val adapter = getCurrentGroupFragment()?.adapter
            val profilesList =
                if (adapter?.selectionMode == true && adapter.selectedIds.isNotEmpty()) {
                    allProfiles.filter { it.id in adapter.selectedIds }
                } else allProfiles
            test.proxyN = profilesList.size
            val profiles = ConcurrentLinkedQueue(profilesList)
            repeat(DataStore.connectionTestConcurrent) {
                testJobs.add(launch(Dispatchers.IO) {
                    while (isActive) {
                        val profile = profiles.poll() ?: break

                        profile.status = 0
                        var address = profile.requireBean().serverAddress
                        if (!address.isIpAddress()) {
                            try {
                                (RiftApp.underlyingNetwork?.getAllByName(address)
                                    ?: InetAddress.getAllByName(address)).apply {
                                    if (isNotEmpty()) {
                                        address = this[0].hostAddress
                                    }
                                }
                            } catch (ignored: Exception) {
                            }
                        }
                        if (!isActive) break
                        if (!address.isIpAddress()) {
                            profile.status = 2
                            profile.error = app.getString(R.string.connection_test_domain_not_found)
                            writeTestResult(profile)
                            test.update(profile)
                            continue
                        }
                        try {
                            if (icmpPing) {
                                // removed
                            } else {
                                val socket =
                                    RiftApp.underlyingNetwork?.socketFactory?.createSocket()
                                        ?: Socket()
                                try {
                                    socket.soTimeout = 3000
                                    socket.bind(InetSocketAddress(0))
                                    val start = SystemClock.elapsedRealtime()
                                    socket.connect(
                                        InetSocketAddress(
                                            address, profile.requireBean().serverPort
                                        ), 3000
                                    )
                                    if (!isActive) break
                                    profile.status = 1
                                    profile.ping = (SystemClock.elapsedRealtime() - start).toInt()
                                    writeTestResult(profile)
                                    test.update(profile)
                                } finally {
                                    socket.closeQuietly()
                                }
                            }
                        } catch (e: Exception) {
                            if (!isActive) break
                            val message = e.readableMessage

                            if (icmpPing) {
                                profile.status = 2
                                profile.error = getString(R.string.connection_test_unreachable)
                            } else {
                                profile.status = 2
                                when {
                                    !message.contains("failed:") -> profile.error =
                                        getString(R.string.connection_test_timeout)

                                    else -> when {
                                        message.contains("ECONNREFUSED") -> {
                                            profile.error =
                                                getString(R.string.connection_test_refused)
                                        }

                                        message.contains("ENETUNREACH") -> {
                                            profile.error =
                                                getString(R.string.connection_test_unreachable)
                                        }

                                        else -> {
                                            profile.status = 3
                                            profile.error = message
                                        }
                                    }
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
                autoSortByDelayAfterTest(test.results)
                test.cancel()
            }
        }
        test.cancel = {
            test.dialogStatus.set(2)
            dialog.dismiss()
            runOnDefaultDispatcher {
                mainJob.cancel()
                testJobs.forEach { it.cancel() }
                // 结果已逐条落盘（列级写回），取消时不再整实体写回；
                // 行刷新在测速过程中已由 postUpdate 逐条触发，不用全量刷新。
                // Cross-process mutex (step ②): release our manual-test lock.
                val curMutex = DataStore.configurationStore.getString(AutoSpeedTest.MUTEX_KEY, "") ?: ""
                if (curMutex.startsWith("manual:")) {
                    DataStore.configurationStore.putString(AutoSpeedTest.MUTEX_KEY, "")
                }
                DataStore.runningTest = false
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
            var address = profile.requireBean().serverAddress
            if (!address.isIpAddress()) {
                try {
                    (RiftApp.underlyingNetwork?.getAllByName(address)
                        ?: InetAddress.getAllByName(address)).apply {
                        if (isNotEmpty()) {
                            address = this[0].hostAddress
                        }
                    }
                } catch (ignored: Exception) {
                }
            }
            if (!address.isIpAddress()) {
                profile.status = 2
                profile.error = getString(R.string.connection_test_domain_not_found)
                writeTestResult(profile)
                return@runOnDefaultDispatcher
            }
            try {
                val socket =
                    RiftApp.underlyingNetwork?.socketFactory?.createSocket()
                        ?: Socket()
                try {
                    socket.soTimeout = 3000
                    socket.bind(InetSocketAddress(0))
                    val start = SystemClock.elapsedRealtime()
                    socket.connect(
                        InetSocketAddress(
                            address, profile.requireBean().serverPort
                        ), 3000
                    )
                    profile.status = 1
                    profile.ping = (SystemClock.elapsedRealtime() - start).toInt()
                } finally {
                    socket.closeQuietly()
                }
            } catch (e: Exception) {
                val message = e.readableMessage
                profile.status = 2
                when {
                    !message.contains("failed:") -> profile.error =
                        getString(R.string.connection_test_timeout)

                    message.contains("ECONNREFUSED") -> {
                        profile.error =
                            getString(R.string.connection_test_refused)
                    }

                    message.contains("ENETUNREACH") -> {
                        profile.error =
                            getString(R.string.connection_test_unreachable)
                    }

                    else -> {
                        profile.status = 3
                        profile.error = message
                    }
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
    fun urlTest() {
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
        val test = TestDialog()
        val dialog = test.builder.show()
        val testJobs = mutableListOf<Job>()
        val group = DataStore.currentGroup()

        val mainJob = runOnDefaultDispatcher {
            val allProfiles = RiftDatabase.proxyDao.getByGroup(group.id)
            // Multi-select (step ②): batch-test only the checked rows.
            val adapter = getCurrentGroupFragment()?.adapter
            val profilesList =
                if (adapter?.selectionMode == true && adapter.selectedIds.isNotEmpty()) {
                    allProfiles.filter { it.id in adapter.selectedIds }
                } else allProfiles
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
                            profile.status = 1
                            profile.ping = result
                        } catch (e: Exception) {
                            profile.status = 3
                            profile.error = e.readableMessage
                        }

                        writeTestResult(profile)
                        test.update(profile)
                    }
                })
            }

            testJobs.joinAll()

            runOnMainDispatcher {
                autoSortByDelayAfterTest(test.results)
                test.cancel()
            }
        }
        test.cancel = {
            test.dialogStatus.set(2)
            dialog.dismiss()
            runOnDefaultDispatcher {
                mainJob.cancel()
                testJobs.forEach { it.cancel() }
                // 结果已逐条落盘（列级写回），取消时不再整实体写回；
                // 行刷新在测速过程中已由 postUpdate 逐条触发，不用全量刷新。
                // Cross-process mutex (step ②): release our manual-test lock.
                val curMutex = DataStore.configurationStore.getString(AutoSpeedTest.MUTEX_KEY, "") ?: ""
                if (curMutex.startsWith("manual:")) {
                    DataStore.configurationStore.putString(AutoSpeedTest.MUTEX_KEY, "")
                }
                DataStore.runningTest = false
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
     * 并列，复用多选批量（只测选中 / 全部）。移动数据下先弹一次确认
     * （每节点约消耗设置里的 MB 数）；WiFi 下直接跑。自动测速不跑下载。
     */
    fun downloadTest() {
        if (DataStore.runningTest) return
        if (!isWifiConnected()) {
            RiftAlertDialogBuilder(requireContext()).setTitle(R.string.confirm)
                .setMessage(
                    getString(R.string.download_test_mobile_data, DataStore.downloadTestMaxMB)
                )
                .setPositiveButton(R.string.yes) { _, _ -> startDownloadTest() }
                .setNegativeButton(R.string.no, null)
                .show()
            return
        }
        startDownloadTest()
    }

    /** WiFi 判断复用自动测速的写法（AutoSpeedTest.networkOk）。 */
    private fun isWifiConnected(): Boolean {
        val cm = RiftApp.connectivity
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    @OptIn(DelicateCoroutinesApi::class)
    private fun startDownloadTest() {
        if (DataStore.runningTest) return else DataStore.runningTest = true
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
        val test = TestDialog()
        // 下载测速行状态：速度代替延时（一位小数 Mbps）。
        test.statusTextOverride = { profile ->
            if (profile.status == 1 && profile.downloadSpeed > 0) {
                "%.1f Mbps".format(profile.downloadSpeed * 8.0 / 1_000_000.0)
            } else null
        }
        val dialog = test.builder.show()
        val testJobs = mutableListOf<Job>()
        val group = DataStore.currentGroup()

        val mainJob = runOnDefaultDispatcher {
            val allProfiles = RiftDatabase.proxyDao.getByGroup(group.id)
            // Multi-select (step ②): batch-test only the checked rows.
            val adapter = getCurrentGroupFragment()?.adapter
            val profilesList =
                if (adapter?.selectionMode == true && adapter.selectedIds.isNotEmpty()) {
                    allProfiles.filter { it.id in adapter.selectedIds }
                } else allProfiles
            test.proxyN = profilesList.size
            val profiles = ConcurrentLinkedQueue(profilesList)
            // 下载测速并发 2：带宽争抢会互相压低数值，不与 URL 测速共用 5 并发。
            repeat(2) {
                testJobs.add(launch(Dispatchers.IO) {
                    val downloadTest = DownloadTest()
                    while (isActive) {
                        val profile = profiles.poll() ?: break
                        profile.status = 0

                        try {
                            val result = downloadTest.doTest(profile)
                            profile.status = 1
                            profile.downloadSpeed = result.bytesPerSecond
                            profile.error = null
                        } catch (e: Exception) {
                            profile.status = 3
                            profile.error = e.readableMessage
                        }

                        // 只写下载结果列（-79 B-I5 的教训）：整实体写回会盖掉并发的
                        // 流量回写与自动轮次的延迟；行刷新走 postUpdate，不动库。
                        try {
                            RiftDatabase.proxyDao.updateDownloadResult(
                                profile.id, profile.status, profile.downloadSpeed, profile.error
                            )
                        } catch (e: Exception) {
                            Logs.w(e)
                        }
                        test.update(profile)
                        ProfileManager.postUpdate(profile)
                    }
                })
            }

            testJobs.joinAll()

            runOnMainDispatcher {
                test.cancel()
            }
        }
        test.cancel = {
            test.dialogStatus.set(2)
            dialog.dismiss()
            runOnDefaultDispatcher {
                mainJob.cancel()
                testJobs.forEach { it.cancel() }
                // 结果已逐条落盘（列级写回），取消时不再整实体写回。
                // Cross-process mutex (step ②): release our manual-test lock.
                val curMutex = DataStore.configurationStore.getString(AutoSpeedTest.MUTEX_KEY, "") ?: ""
                if (curMutex.startsWith("manual:")) {
                    DataStore.configurationStore.putString(AutoSpeedTest.MUTEX_KEY, "")
                }
                DataStore.runningTest = false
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
                    RiftDatabase.groupDao.createGroup(ProxyGroup(ungrouped = true))
                    newGroupList = ArrayList(RiftDatabase.groupDao.allGroups())
                }
                newGroupList.find { it.ungrouped }?.let {
                    if (RiftDatabase.proxyDao.countByGroup(it.id) == 0L) {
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
                        val hideTab = groupList.size < 2
                        tabLayout.isGone = hideTab
                        toolbar.elevation = if (hideTab) 0F else dp2px(4).toFloat()
                        if (!select) {
                            groupPager.registerOnPageChangeCallback(updateSelectedCallback)
                        }
                        // -117 A14③：首页点当前节点名跳过来时，组列表刚就绪，
                        // 在这里认领待跳目标（onResume 时组列表还是空的）。
                        (activity as? MainActivity)?.let { host ->
                            host.pendingJumpProfile?.let { profile ->
                                host.pendingJumpProfile = null
                                jumpToProfile(profile)
                            }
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
            val index = groupList.indexOfFirst { it.id == groupId }
            if (index == -1) return

            tabLayout.post {
                groupList.removeAt(index)
                notifyItemRemoved(index)
            }
        }

        override suspend fun groupUpdated(group: ProxyGroup) {
            val index = groupList.indexOfFirst { it.id == group.id }
            if (index == -1) return

            tabLayout.post {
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
            if (group.ungrouped && RiftDatabase.proxyDao.countByGroup(groupId) == 0L) {
                reload()
            }
        }
    }

    class GroupFragment : Fragment() {

        lateinit var proxyGroup: ProxyGroup
        var selected = false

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
                onViewCreated(requireView(), null)
            }
        }

        private val isEnabled: Boolean
            get() {
                return DataStore.serviceState.let { it.canStop || it == BaseService.State.Stopped }
            }

        lateinit var layoutManager: LinearLayoutManager
        lateinit var configurationListView: RecyclerView

        // -97：供父 fragment 查列表是否已建好。::xxx.isInitialized 只能在
        // 声明类里用，父 fragment 直接写 fragment::configurationListView
        // .isInitialized 编不过（#89：Backing field not accessible）。
        fun isConfigurationListReady(): Boolean = ::configurationListView.isInitialized

        // -99：列表能不能滑出折叠阈值。最大可滚距离 = range - extent；
        // 只有超过 24dp 时，用户才真能把卡滑走（与 -98 的折叠阈值同一
        // 把尺子，避免“能滑一点点但到不了阈值、栏永远不出”的夹缝组；
        // 列表的 76dp 底边距也由此被 extent 吃掉，不再单独算）。
        // 必须在布局完成后读；还没量出高时按能滑算，shouldShowStatsBar
        // 回退到旧规则（只看折叠状态）。
        fun isListScrollable(): Boolean {
            if (configurationListView.height == 0) return true
            val range = configurationListView.computeVerticalScrollRange()
            val extent = configurationListView.computeVerticalScrollExtent()
            return range - extent > dp2px(STATUS_CARD_COLLAPSE_THRESHOLD_DP)
        }

        // 首页改版 -97：状态卡随列表滚动折叠。
        // -98：按真实滚动距离判——滑出阈值才算离开顶部；切页时列表
        // 布局一动也会回调 onScrolled，偏移到不了阈值就不会误判折叠。
        // 复用字段 + 先 remove 再 add：onViewCreated 会重跑
        //（onViewStateRestored / onResume 补调），不去重会挂多个监听。
        private val collapseScrollListener = object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                val parent = parentFragment as? ConfigurationFragment ?: return
                parent.onListScrolled(
                    collapsedForOffset(
                        recyclerView.computeVerticalScrollOffset(),
                        parent.isStatusCardCollapsed()
                    )
                )
            }
        }

        // -111：竖滑优先 + 顶端下拉展开状态卡（见 list-stutter 诊断 §5 A/B）。
        // 分组页是原生 ViewPager2 + 原生竖直 RecyclerView，零自定义拦截：
        // 横滑接管阈值只有系统 touch slop（约 8dp），300px 下拉偏 5° 就漂移
        // 26px，手指稍斜就被抢走切组；顶部 offset 0 时竖滑连抢手势的资格
        // 都没有。做法：ACTION_MOVE 里一旦 |dy| > touchSlop 且 |dy| > |dx|，
        // 就 requestDisallowInterceptTouchEvent(true)，本次手势内 ViewPager2
        // 不再拦截；offset 0 且下拉时直接展开状态卡——顶端下拉不产生任何
        // 滚动事件，卡片只能靠这条路回来。横滑起手 |dx| 先占优时不抢，
        // 正常横滑切组不受影响。返回 false，绝不劫持点击/长按/拖拽。
        private val verticalScrollTouchListener = object : RecyclerView.OnItemTouchListener {
            private var downX = 0f
            private var downY = 0f
            private var touchSlop = 0
            private var gestureLocked = false
            private var pullDownExpanded = false

            override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = e.x
                        downY = e.y
                        touchSlop = ViewConfiguration.get(rv.context).scaledTouchSlop
                        gestureLocked = false
                        pullDownExpanded = false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (gestureLocked) return false
                        val dx = e.x - downX
                        val dy = e.y - downY
                        if (abs(dy) > touchSlop && abs(dy) > abs(dx)) {
                            // 竖直占优：锁住本次手势，ViewPager2 不再拦截。
                            gestureLocked = true
                            rv.parent.requestDisallowInterceptTouchEvent(true)
                            // B：顶端下拉 → 展开状态卡。offset 0 时下拉不产生
                            // 滚动事件（collapseScrollListener 收不到 onScrolled），
                            // 这是卡片唯一的下拉恢复入口；onListScrolled 本身是
                            // latch，未折叠时调用即 no-op。
                            if (dy > 0 && !rv.canScrollVertically(-1) && !pullDownExpanded) {
                                pullDownExpanded = true
                                (parentFragment as? ConfigurationFragment)?.onListScrolled(false)
                            }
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

        // 批三第 4 项：订阅卡（分组有订阅且非选择模式时显示）。
        private lateinit var subscriptionCard: View
        private lateinit var subscriptionName: TextView
        private lateinit var subscriptionTraffic: TextView
        private lateinit var subscriptionUpdated: TextView
        private lateinit var subscriptionUpdate: View

        // 批三第 17 项：空状态（节点数为 0 时显示）。
        private lateinit var emptyState: View
        private lateinit var emptyStateAdd: View
        private lateinit var emptyStateText: TextView

        // 同行批第 1 项第一批：筛选 chips 行 + 结果计数。chips 只取当前分组
        // 实际出现的值，动态建；行常驻（非空分组），选择模式下不显示。
        private lateinit var filterRow: HorizontalScrollView
        private lateinit var filterChips: LinearLayout
        private lateinit var filterCount: TextView
        private var filterChipViews = listOf<FilterChip>()
        private var lastFilterFacets: FilterFacets? = null

        // 筛选 chip：kind 0=全部（清所有筛选），1=可用桶，2=协议，3=地区，
        // 4=跨分组开关（-114 A8，点一下切数据源）。value：可用桶是
        // "0"/"1"/"2"，协议是 displayType()，地区是 ISO 码（""=未知桶），
        // 全部与跨分组是 null。
        private data class FilterChip(val view: TextView, val kind: Int, val value: String?)

        private data class FilterFacets(
            val statusBuckets: Set<Int>,
            val protocols: List<String>,
            val countries: List<String>,
            val hasUnknownCountry: Boolean,
        )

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
            // -114 A8：跨分组开关是全局的，切页回来时本页数据源可能还是旧
            // 模式（开着时是全库、关了是本组），不一致就重载一次对齐。
            val parentCrossGroup = (parentFragment as? ConfigurationFragment)?.crossGroupSearch
            if (::configurationListView.isInitialized && adapter?.crossGroup != parentCrossGroup) {
                runOnDefaultDispatcher {
                    adapter?.reloadProfiles()
                }
            }
            syncSubscriptionCard()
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

            // 批三第 4 项：订阅卡。只在分组有订阅且非选择模式时显示；
            // 更新按钮复用 GroupUpdater.startUpdate（内部已防重复更新）。
            subscriptionCard = view.findViewById(R.id.subscription_card)
            subscriptionName = view.findViewById(R.id.subscription_name)
            subscriptionTraffic = view.findViewById(R.id.subscription_traffic)
            subscriptionUpdated = view.findViewById(R.id.subscription_updated)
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
                val popup = PopupMenu(requireContext(), emptyStateAdd)
                popup.menuInflater.inflate(R.menu.add_profile_menu, popup.menu)
                popup.menu.removeItem(R.id.action_search)
                popup.setOnMenuItemClickListener { item ->
                    (parentFragment as? ConfigurationFragment)?.onMenuItemClick(item) ?: false
                }
                popup.show()
            }
            // 同行批第 1 项第一批：筛选 chips 行 + 结果计数。值由 reloadProfiles /
            // 增删改回调里 rebuildFilterChips() 填，这里只接 view。
            filterRow = view.findViewById(R.id.filter_row)
            filterChips = view.findViewById(R.id.filter_chips)
            filterCount = view.findViewById(R.id.filter_count)

            adapter?.registerAdapterDataObserver(object : RecyclerView.AdapterDataObserver() {
                override fun onChanged() {
                    syncSubscriptionCard()
                    syncEmptyState()
                }

                override fun onItemRangeInserted(positionStart: Int, itemCount: Int) {
                    syncEmptyState()
                }

                override fun onItemRangeRemoved(positionStart: Int, itemCount: Int) {
                    syncEmptyState()
                }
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
                    ) = if (isEnabled && adapter?.isFiltering() != true) super.getDragDirs(
                        recyclerView, viewHolder
                    ) else 0
                    // 筛选中禁拖拽（同行批第 1 项）：move() 按可视位置改 userOrder，
                    // 筛过的列表拖动会写乱顺序。getDragDirs 每次触摸都重算，
                    // 筛选清空后拖拽自动恢复，不用另行通知。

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

            // -97：状态卡滚动折叠的监听（见 collapseScrollListener）。
            // 挂在这里、ItemTouchHelper 之后：attachToRecyclerView 已完成，
            // 列表已是最终形态。remove 再 add 防 onViewCreated 重跑时重复挂。
            configurationListView.removeOnScrollListener(collapseScrollListener)
            configurationListView.addOnScrollListener(collapseScrollListener)

            // -111：竖滑优先 + 顶端下拉展开状态卡（见 verticalScrollTouchListener）。
            // 同样 remove 再 add，onViewCreated 重跑时不重复挂。
            configurationListView.removeOnItemTouchListener(verticalScrollTouchListener)
            configurationListView.addOnItemTouchListener(verticalScrollTouchListener)

        }

        // 批三第 4 项：订阅卡。分组有订阅且非选择模式时显示订阅名 + 用量 +
        // 节点数 + 上次更新时间；从未更新过显示“从未更新”（复用
        // group_status_empty_subscription）。-126：用量与节点数照分组页
        // 同款（subscription_traffic / group_status_proxies），免得用户
        // 为看这点信息还得切到分组页去。订阅更新后 groupUpdated 会触发
        // adapter 刷新，observer 的 onChanged 会顺带刷这张卡。
        private fun syncSubscriptionCard() {
            if (!::subscriptionCard.isInitialized) return
            val subscription = proxyGroup.subscription
            if (subscription == null || select) {
                subscriptionCard.isGone = true
                return
            }
            subscriptionCard.isVisible = true
            subscriptionName.text = proxyGroup.displayName()
            // 用量：SIP008（bytesUsed/bytesRemaining）优先，否则解析
            // subscriptionUserinfo（upload/download/total）。与分组页
            // GroupFragment 同款文案；无数据时整行藏起来。
            val trafficText = subscriptionTrafficText(subscription)
            if (trafficText != null) {
                subscriptionTraffic.isVisible = true
                subscriptionTraffic.text = trafficText
            } else {
                subscriptionTraffic.isGone = true
            }
            // 节点数 + 上次更新：configurationList 是全量分组（过滤只动
            // 可视 id 表），size 就是本组节点数。
            val count = adapter?.configurationList?.size ?: 0
            subscriptionUpdated.text = if (subscription.lastUpdated > 0) {
                getString(R.string.group_status_proxies, count) + " | " +
                    getString(
                        R.string.home_subscription_updated,
                        Util.timeStamp2Text(subscription.lastUpdated * 1000L)
                    )
            } else {
                getString(R.string.group_status_empty_subscription)
            }
        }

        // -126：订阅用量文案（分组页 GroupFragment 同款）。SIP008 优先；
        // 否则解析 userinfo；都没数据返回 null。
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

        // 批三第 17 项：空状态。只由 adapter 回调驱动，不在加载前预判。
        // 筛选结果为 0 时不说“还没有节点”：只报找到 0 个，不给添加按钮。
        private fun syncEmptyState() {
            if (!::emptyState.isInitialized || !::emptyStateText.isInitialized ||
                !::emptyStateAdd.isInitialized
            ) return
            val adapter = adapter
            val empty = (adapter?.itemCount ?: 0) == 0
            emptyState.isVisible = empty
            if (empty && adapter?.isFiltering() == true) {
                emptyStateText.text = getString(R.string.node_filter_count, 0)
                emptyStateAdd.isGone = true
            } else {
                emptyStateText.text = getString(R.string.home_empty_state)
                emptyStateAdd.isVisible = true
            }
        }

        // ---- 同行批第 1 项第一批：筛选 chips ----
        // 值域只取当前分组实际出现的值；值域不变时不重建，避免后台更新把
        // chips 横向滚动位置 yank 回 0。选中值不在新值域时清掉（节点删了 /
        // 测完变桶），不留指空的选中态；清掉后重算一遍列表。
        private fun rebuildFilterChips() {
            if (!::filterChips.isInitialized || select) return
            val adapter = adapter ?: return
            val profiles = adapter.configurationList.values.toList()
            filterRow.isVisible = profiles.isNotEmpty()
            if (profiles.isEmpty()) {
                // 分组空了：chip 筛选无意义，清掉——否则行藏起来后用户
                // 没地方点“全部”，下次加节点仍被旧筛选挡住。
                adapter.statusFilter = null
                adapter.protocolFilter = null
                adapter.countryFilter = null
                // -114 A8：全库都空了同样退跨分组模式——否则空态走
                // “找到 0 个”分支，加节点按钮出不来。setCrossGroupSearch
                // 会再触发一次重载，第二次进这里时开关已是关，早退。
                (parentFragment as? ConfigurationFragment)?.setCrossGroupSearch(false)
                filterChips.removeAllViews()
                filterChipViews = emptyList()
                lastFilterFacets = null
                return
            }
            val facets = FilterFacets(
                statusBuckets = profiles.map { adapter.statusBucketOf(it.status) }.toSet(),
                protocols = profiles.mapNotNull { adapter.safeDisplayType(it) }.distinct().sorted(),
                countries = profiles.mapNotNull { adapter.countryCodeOf(it) }.distinct().sorted(),
                hasUnknownCountry = profiles.any { adapter.countryCodeOf(it) == null },
            )
            if (facets == lastFilterFacets) {
                // 值域没变也不直接走：跨分组开关只改数据源、不改值域时（如
                // 只有一个分组），chip 选中态仍要按开关刷新，否则开关开了
                // chip 还是未选中态。
                refreshFilterChipStates()
                return
            }
            lastFilterFacets = facets
            var cleared = false
            if (adapter.statusFilter != null && adapter.statusFilter !in facets.statusBuckets) {
                adapter.statusFilter = null
                cleared = true
            }
            if (adapter.protocolFilter != null && adapter.protocolFilter !in facets.protocols) {
                adapter.protocolFilter = null
                cleared = true
            }
            val countryOk = adapter.countryFilter == null ||
                adapter.countryFilter in facets.countries ||
                (adapter.countryFilter == "" && facets.hasUnknownCountry)
            if (!countryOk) {
                adapter.countryFilter = null
                cleared = true
            }
            if (cleared) adapter.applyFilter()
            filterChips.removeAllViews()
            val built = mutableListOf<FilterChip>()
            fun addChip(label: String, kind: Int, value: String?) {
                val chip = makeFilterChip(label, kind, value)
                filterChips.addView(chip)
                built.add(FilterChip(chip, kind, value))
            }
            addChip(getString(R.string.log_filter_all), 0, null)
            // -114 A8：跨分组开关 chip（kind 4）。点一下切数据源（本组 ↔
            // 全库），选中态就是父 fragment 的 crossGroupSearch；不参与
            // “全部”的清筛选语义（清筛选不关跨分组）。
            addChip(getString(R.string.node_filter_cross_group), 4, null)
            if (1 in facets.statusBuckets) {
                addChip(getString(R.string.streaming_available), 1, "1")
            }
            if (2 in facets.statusBuckets) {
                addChip(getString(R.string.unavailable), 1, "2")
            }
            if (0 in facets.statusBuckets) {
                addChip(getString(R.string.node_filter_untested), 1, "0")
            }
            for (type in facets.protocols) addChip(type, 2, type)
            filterChipViews = built
            refreshFilterChipStates()
            updateFilterUi()
        }

        // 节点筛选 chip 专用样式（chip_node_filter_bg / chip_log_filter_text）：
        // 选中态琥珀描边 + 浅橙底，未选中灰药丸，isSelected 驱动。
        // 不复用 chip_log_filter_bg（日志页共用，改它会连带改日志页）。
        private fun makeFilterChip(label: String, kind: Int, value: String?): TextView {
            return TextView(requireContext()).apply {
                text = label
                textSize = 13f
                setBackgroundResource(R.drawable.chip_node_filter_bg)
                setTextColor(
                    ContextCompat.getColorStateList(context, R.color.chip_log_filter_text)
                )
                setPadding(dp2px(14), dp2px(6), dp2px(14), dp2px(6))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp2px(8) }
                setOnClickListener { onFilterChipClicked(kind, value) }
            }
        }

        private fun onFilterChipClicked(kind: Int, value: String?) {
            val adapter = adapter ?: return
            when (kind) {
                0 -> {
                    adapter.statusFilter = null
                    adapter.protocolFilter = null
                    adapter.countryFilter = null
                }
                1 -> {
                    val bucket = value!!.toInt()
                    adapter.statusFilter = if (adapter.statusFilter == bucket) null else bucket
                }
                2 -> adapter.protocolFilter =
                    if (adapter.protocolFilter == value) null else value
                3 -> adapter.countryFilter =
                    if (adapter.countryFilter == value) null else value
                // -114 A8：跨分组开关。切数据源要重载整表（见
                // setCrossGroupSearch），不能只 applyFilter；chip 选中态
                // 由重载后 rebuildFilterChips 的 refreshFilterChipStates 刷。
                4 -> (parentFragment as? ConfigurationFragment)?.let {
                    it.setCrossGroupSearch(!it.crossGroupSearch)
                    return
                }
            }
            adapter.applyFilter()
            refreshFilterChipStates()
        }

        private fun refreshFilterChipStates() {
            val adapter = adapter ?: return
            for ((view, kind, value) in filterChipViews) {
                // “全部”只表示没挂 chip 筛选，文本查询不影响它。
                view.isSelected = when (kind) {
                    0 -> adapter.statusFilter == null && adapter.protocolFilter == null &&
                        adapter.countryFilter == null
                    1 -> adapter.statusFilter?.toString() == value
                    2 -> adapter.protocolFilter == value
                    // -114 A8：跨分组 chip 的选中态就是父 fragment 的开关。
                    4 -> (parentFragment as? ConfigurationFragment)?.crossGroupSearch == true
                    else -> adapter.countryFilter == value
                }
            }
        }

        // 结果计数：只在筛选中且有结果时显示一行小字；0 结果走空状态。
        private fun updateFilterUi() {
            if (!::filterCount.isInitialized) return
            val adapter = adapter ?: return
            val show = adapter.isFiltering() && adapter.itemCount > 0
            filterCount.isVisible = show
            if (show) filterCount.text = getString(R.string.node_filter_count, adapter.itemCount)
        }

        // -114 A8：跳到分组后认领待闪的节点。只认领本组的目标（pending
        // 的 groupId 对不上就留着，等切到目标页再认领）；列表里没有该
        // 节点也留着（重载的 post 里会再认领一次）。认领成功后滚到该
        // 行、闪 1.5 秒琥珀卡态标出，再清掉闪态。
        fun consumePendingFlash() {
            val parent = parentFragment as? ConfigurationFragment ?: return
            val pending = parent.pendingFlashProfile ?: return
            if (pending.groupId != proxyGroup.id) return
            val pageAdapter = adapter ?: return
            val pos = pageAdapter.configurationIdList.indexOf(pending.id)
            if (pos == -1) return
            parent.pendingFlashProfile = null
            if (!::configurationListView.isInitialized) return
            configurationListView.post {
                configurationListView.scrollTo(pos, true)
                pageAdapter.flashNodeId = pending.id
                pageAdapter.notifyItemChanged(pos)
                configurationListView.postDelayed({
                    if (pageAdapter.flashNodeId == pending.id) {
                        pageAdapter.flashNodeId = null
                        val posNow = pageAdapter.configurationIdList.indexOf(pending.id)
                        if (posNow != -1) pageAdapter.notifyItemChanged(posNow)
                    }
                }, 1500)
            }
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

            // 同行批第 1 项第一批：筛选状态，与文本查询叠加，都走 applyFilter()。
            var queryText = ""
            var statusFilter: Int? = null // null=全部，0=未测，1=可用，2=不可用（status 2/3）
            var protocolFilter: String? = null // displayType() 精确值
            var countryFilter: String? = null // ISO 码；""=未知桶（名字与缓存都查不到）

            // -114 A8 跨分组搜索：本页 adapter 当前数据源是不是全库。
            // 与父 fragment 的 crossGroupSearch 对齐（reloadProfiles /
            // onResume）；开着时 isFiltering() 为真——跨分组的可视位置不
            // 是任一分组的真实顺序，拖拽排序必须禁掉（getDragDirs 与
            // move() 两道守卫都靠 isFiltering()）。
            var crossGroup = false

            // -114 A8：跳到分组后待闪的节点 id（琥珀卡态），1.5 秒后由
            // consumePendingFlash 的 postDelayed 清掉。
            var flashNodeId: Long? = null

            // -114 A8：分组 id → 显示名（跨分组结果行标注用）。reloadProfiles
            // 里随数据源一起刷，不在 bind() 里查库。
            var groupNames: Map<Long, String> = emptyMap()

            // -115 小修2：分组 id → 页签顺序。applyFilter 的过滤结果按
            // 它排（组内再按 userOrder），与 reloadProfiles 的数据源
            // 排序同源；不在 bind()/applyFilter 里查库。
            var groupOrder: Map<Long, Int> = emptyMap()

            fun isFiltering(): Boolean =
                queryText.isNotEmpty() || statusFilter != null || protocolFilter != null ||
                    countryFilter != null || crossGroup

            fun statusBucketOf(status: Int): Int = when {
                status == 1 -> 1
                status == 2 || status == 3 -> 2
                else -> 0
            }

            // 地区判定与列表国旗同源（NodeFlag）：先名字解析，再读 IP 归属缓存；
            // 两路都查不到进未知桶，不触发联网查询（筛选是同步过滤）。
            fun countryCodeOf(profile: ProxyEntity): String? {
                val name = try {
                    profile.displayName()
                } catch (_: Exception) {
                    return null
                }
                NodeFlag.countryCodeForName(name)?.let { return it }
                val server = try {
                    profile.requireBean().serverAddress
                } catch (_: Exception) {
                    null
                }
                if (server.isNullOrBlank()) return null
                return NodeFlag.cachedCountryCode(server)
            }

            fun safeDisplayType(profile: ProxyEntity): String? = try {
                profile.displayType()
            } catch (_: Exception) {
                null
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

            fun filter(name: String) {
                queryText = name
                if (name.isEmpty() && statusFilter == null && protocolFilter == null &&
                    countryFilter == null
                ) {
                    reloadProfiles()
                    return
                }
                applyFilter()
            }

            // 文本查询与三组 chip 筛选叠加。只在主线程调：改
            // configurationIdList + notifyDataSetChanged。configurationList
            // 始终是全量分组，过滤只动可视 id 表（与旧 filter() 同理）。
            fun applyFilter() {
                val lower = queryText.lowercase()
                // -115 小修2：过滤前先记下当前可视顺序（加载时已按组排序/
                // 分组顺序排好），过滤结果按它排——configurationList 是
                // HashMap，直接取 keys 是迭代序、不是 userOrder。快照为空
                // （上次筛出 0 个）或新节点不在快照里时，退到（分组页签
                // 顺序，组内 userOrder），新节点落最后。
                val orderIndex = configurationIdList.withIndex()
                    .associate { it.value to it.index }
                configurationIdList.clear()
                configurationIdList.addAll(configurationList.filter { (_, profile) ->
                    (lower.isEmpty() ||
                        profile.displayName().lowercase().contains(lower) ||
                        profile.displayType().lowercase().contains(lower) ||
                        profile.displayAddress().lowercase().contains(lower)) &&
                        (statusFilter == null ||
                            statusBucketOf(profile.status) == statusFilter) &&
                        (protocolFilter == null ||
                            safeDisplayType(profile) == protocolFilter) &&
                        (countryFilter == null || countryCodeOf(profile) == countryFilter)
                }.keys.sortedWith(
                    compareBy(
                        { orderIndex[it] ?: Int.MAX_VALUE },
                        { groupOrder[configurationList[it]?.groupId] ?: Int.MAX_VALUE },
                        { configurationList[it]?.userOrder ?: Long.MAX_VALUE }
                    )
                ))
                notifyDataSetChanged()
                updateFilterUi()
                // -99：可见行数变了，列表可能从能滑变滑不动（或反过来），
                // 迷你栏显隐要重算。syncScrollState 自带 post，布局后才读
                // range/height；文本查询与三组 chip 都走这里。
                (parentFragment as? ConfigurationFragment)?.syncScrollState()
            }

            fun move(from: Int, to: Int) {
                // 筛选中禁拖拽：getDragDirs 已拦住手势，这里再守一道——筛过
                // 的可视位置不是真实顺序，写 userOrder 会写乱。
                if (isFiltering()) return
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
                configurationIdList.removeAt(pos)
                notifyItemRemoved(pos)
            }

            override fun undo(actions: List<Pair<Int, ProxyEntity>>) {
                for ((index, item) in actions) {
                    configurationListView.post {
                        configurationList[item.id] = item
                        configurationIdList.add(index, item.id)
                        notifyItemInserted(index)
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
                    // I6：批量删节点也要汇总前置悬空数后一次 Toast。先数后删：
                    // countFrontReferrers 按删除目标逐个计，被删节点之间互指
                    // 的不算悬空（指它的节点本身也被删了），须减掉这部分。
                    val deletedIds = profiles.map { it.id }.toSet()
                    var orphanedFronts = 0
                    for (entity in profiles) {
                        orphanedFronts += ProfileManager.countFrontReferrers(entity.id)
                    }
                    orphanedFronts -= profiles.count { it.frontProxyId in deletedIds }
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
                    ProfileManager.toastOrphanedFronts(orphanedFronts)
                }
            }

            override suspend fun onAdd(profile: ProxyEntity) {
                if (profile.groupId != proxyGroup.id) return

                configurationListView.post {
                    if (::undoManager.isInitialized) {
                        undoManager.flush()
                    }
                    configurationList[profile.id] = profile
                    if (isFiltering()) {
                        // 筛选中新节点不一定在筛选范围内，重算一遍，不直插。
                        applyFilter()
                    } else {
                        val pos = itemCount
                        configurationIdList.add(profile.id)
                        notifyItemInserted(pos)
                    }
                    rebuildFilterChips()
                }
            }

            override suspend fun onUpdated(profile: ProxyEntity, noTraffic: Boolean) {
                if (profile.groupId != proxyGroup.id) return
                val index = configurationIdList.indexOf(profile.id)
                if (index < 0) {
                    // 筛选中：刚测完的节点可能新落进筛选范围（或掉出去），重算一遍。
                    if (isFiltering()) {
                        configurationListView.post {
                            configurationList[profile.id] = profile
                            applyFilter()
                            rebuildFilterChips()
                        }
                    }
                    return
                }
                configurationListView.post {
                    if (::undoManager.isInitialized) {
                        undoManager.flush()
                    }
                    configurationList[profile.id] = profile
                    notifyItemChanged(index)
                    //
                    val oldProfile = configurationList[profile.id]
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
                    rebuildFilterChips()
                }
            }

            override suspend fun onUpdated(data: TrafficData) {
                try {
                    val index = configurationIdList.indexOf(data.id)
                    if (index != -1) {
                        val holder = layoutManager.findViewByPosition(index)
                            ?.let { configurationListView.getChildViewHolder(it) } as ConfigurationHolder?
                        if (holder != null) {
                            onMainDispatcher {
                                holder.bind(holder.entity, data)
                            }
                        }
                    }
                } catch (e: Exception) {
                    Logs.w(e)
                }
            }

            override suspend fun onRemoved(groupId: Long, profileId: Long) {
                if (groupId != proxyGroup.id) return
                val index = configurationIdList.indexOf(profileId)
                configurationListView.post {
                    configurationList.remove(profileId)
                    if (index >= 0) {
                        configurationIdList.removeAt(index)
                        notifyItemRemoved(index)
                    }
                    rebuildFilterChips()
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
                // -114 A8：跨分组开着时数据源是全库节点，按分组在页签里
                // 的顺序、组内按 userOrder 排；关着时只取本组。分组顺序
                // 取 groupDao.allGroups()（与页签同源）；getAll() 无序，
                // 故按 (groupIndex, userOrder) 再排一次。组名映射随数据源
                // 一起刷，供跨分组结果行标注。
                val parentCrossGroup =
                    (parentFragment as? ConfigurationFragment)?.crossGroupSearch == true
                crossGroup = parentCrossGroup
                var newProfiles = if (parentCrossGroup) {
                    val groups = RiftDatabase.groupDao.allGroups()
                    groupNames = groups.associate { it.id to it.displayName() }
                    val groupIndex = groups.mapIndexed { index, group -> group.id to index }.toMap()
                    groupOrder = groupIndex
                    RiftDatabase.proxyDao.getAll().sortedWith(
                        compareBy(
                            { groupIndex[it.groupId] ?: Int.MAX_VALUE },
                            { it.userOrder }
                        )
                    )
                } else {
                    groupNames = emptyMap()
                    groupOrder = emptyMap()
                    RiftDatabase.proxyDao.getByGroup(proxyGroup.id)
                }
                when (proxyGroup.order) {
                    GroupOrder.BY_NAME -> {
                        newProfiles = newProfiles.sortedBy { it.displayName() }

                    }

                    GroupOrder.BY_DELAY -> {
                        newProfiles =
                            newProfiles.sortedBy { if (it.status == 1) it.ping else 114514 }
                    }
                }

                configurationList.clear()
                configurationList.putAll(newProfiles.associateBy { it.id })
                val newProfileIds = newProfiles.map { it.id }

                var selectedProfileIndex = -1

                if (selected) {
                    val selectedProxy = selectedItem?.id ?: DataStore.selectedProxy
                    selectedProfileIndex = newProfileIds.indexOf(selectedProxy)
                }

                configurationListView.post {
                    configurationIdList.clear()
                    configurationIdList.addAll(newProfileIds)
                    // 筛选状态不随重载丢：重载先铺全量，再按现有筛选重算一遍。
                    if (isFiltering()) applyFilter() else notifyDataSetChanged()
                    rebuildFilterChips()
                    updateFilterUi()

                    if (selectedProfileIndex != -1) {
                        configurationListView.scrollTo(selectedProfileIndex, true)
                    } else if (newProfiles.isNotEmpty()) {
                        configurationListView.scrollTo(0, true)
                    }

                    // A reload ends multi-select (step ②); sync the menu.
                    (parentFragment as? ConfigurationFragment)?.refreshSelectionMenu()
                    // -99：重载后可见行数可能变了（清筛选回满、订阅更新后
                    // 增删节点），迷你栏显隐要重算；已在 post 里，布局后才读。
                    (parentFragment as? ConfigurationFragment)?.syncScrollState()
                    // -114 A8：跳到分组后认领待闪的节点（列表刚铺好，位置可算）。
                    this@GroupFragment.consumePendingFlash()
                }
            }

        }

        val profileAccess = Mutex()
        val reloadAccess = Mutex()

        inner class ConfigurationHolder(val view: View) : RecyclerView.ViewHolder(view),
            PopupMenu.OnMenuItemClickListener {

            lateinit var entity: ProxyEntity

            val profileName: TextView = view.findViewById(R.id.profile_name)
            val profileFlag: TextView = view.findViewById(R.id.profile_flag)
            val profileType: TextView = view.findViewById(R.id.profile_type)
            // -114 A8：跨分组结果行的分组标注（layout_profile.xml 的
            // profile_group，默认 gone，只在跨分组结果里显示）。
            val profileGroup: TextView = view.findViewById(R.id.profile_group)
            val profilePrimary: TextView = view.findViewById(R.id.profile_primary)
            // -115 A10：无加密/明文红色标记（layout_profile.xml 的
            // profile_insecure，默认 gone，只在无加密或明文节点显示）。
            val profileInsecure: TextView = view.findViewById(R.id.profile_insecure)
            val profileStatus: TextView = view.findViewById(R.id.profile_status)
            val profileCheckbox: CheckBox = view.findViewById(R.id.profile_checkbox)

            val trafficText: TextView = view.findViewById(R.id.traffic_text)
            val profileSpeed: TextView = view.findViewById(R.id.profile_speed)
            val selectedView: LinearLayout = view.findViewById(R.id.selected_view)
            val overflowButton: ImageView = view.findViewById(R.id.overflow)

            // 只刷延时/流量：测速完成（payload）时调用。两行卡（2026-11-13，0.2.23 -4）：
            // 第一行右边是延时（测过才显示，20sp，按延时着色），第二行右边是流量；
            // 地址行已删，不再把流量挪进延时位。
            private fun bindStatusTraffic(proxyEntity: ProxyEntity, trafficData: TrafficData? = null) {
                var rx = proxyEntity.rx
                var tx = proxyEntity.tx
                if (trafficData != null) {
                    // use new data
                    tx = trafficData.tx
                    rx = trafficData.rx
                }

                val showTraffic = rx + tx != 0L
                trafficText.isVisible = showTraffic
                if (showTraffic) {
                    trafficText.text = view.context.getString(
                        R.string.traffic,
                        Formatter.formatFileSize(view.context, tx),
                        Formatter.formatFileSize(view.context, rx)
                    )
                }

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
            private fun bindFlag(proxyEntity: ProxyEntity) {
                // 列表旗优先用出口（2026-11-17，PRE -23）：正连着且这行就是当前
                // 节点、出口国家已查到时，用出口画旗；断开或没查到时走下面
                // 名字/入口那套。
                if (DataStore.serviceState.connected) {
                    val exitCountry = (parentFragment as? ConfigurationFragment)
                        ?.exitCountryForCurrentNode(proxyEntity.id)
                    if (exitCountry != null) {
                        setFlag(exitCountry)
                        return
                    }
                }
                // 记住的出口（PRE -24）：以前连过这台、记下了出口国家，断开也
                // 显示真实出口；重连会刷新。
                val recorded = DataStore.nodeEgressCountry(proxyEntity.id)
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
                val cached = NodeFlag.cachedCountryCode(server)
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

            // 选中高亮（-97）：卡片背景 + 描边与左侧竖条同步。默认值只在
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
                    card.setStrokeColor(
                        requireContext().getColour(R.color.color_rift_selected_card_border)
                    )
                    card.strokeWidth = dp2px(1)
                } else if (bg != null && stroke != null && width >= 0) {
                    card.setCardBackgroundColor(bg)
                    card.setStrokeColor(stroke)
                    card.strokeWidth = width
                }
            }

            fun bind(proxyEntity: ProxyEntity, trafficData: TrafficData? = null) {
                if (parentFragment !is ConfigurationFragment) return

                entity = proxyEntity

                view.setOnClickListener {
                    if (adapter?.selectionMode == true) {
                        toggleSelection(proxyEntity.id)
                    } else if (adapter?.crossGroup == true) {
                        // -114 A8：跨分组结果行——点一下跳到其分组并闪一下
                        // 标出（不是选节点）；多选模式仍优先于跳转。
                        (parentFragment as? ConfigurationFragment)?.jumpToProfile(proxyEntity)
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
                // -114 A8：跨分组结果行标所在分组；单分组视图不显示。
                // holder 复用要每行重算，跨分组关了的旧标注不能留。
                if (adapter?.crossGroup == true) {
                    val groupName = adapter?.groupNames?.get(proxyEntity.groupId)
                    profileGroup.isVisible = groupName != null
                    profileGroup.text = groupName.orEmpty()
                } else {
                    profileGroup.isGone = true
                }
                // 主备组（2026-11-17，PRE -22）：本组主节点显示“主”标记。
                profilePrimary.isVisible =
                    DataStore.groupPrimaryProfile(proxyGroup.id) == proxyEntity.id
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
                bindFlag(proxyEntity)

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

                runOnDefaultDispatcher {
                    val selected = (selectedItem?.id ?: DataStore.selectedProxy) == proxyEntity.id
                    onMainDispatcher {
                        selectedView.visibility = if (selected) View.VISIBLE else View.INVISIBLE
                        // -114 A8：跳到分组后的闪一下与选中态共用琥珀卡；
                        // flashNodeId 由 consumePendingFlash 在 1.5 秒后清掉
                        // 并重刷本行，闪态不残留。
                        applySelectedCard(selected || adapter?.flashNodeId == proxyEntity.id)
                    }
                }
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
                runOnDefaultDispatcher {
                    var update: Boolean
                    var lastSelected: Long
                    profileAccess.withLock {
                        update = DataStore.selectedProxy != proxyEntity.id
                        lastSelected = DataStore.selectedProxy
                        DataStore.selectedProxy = proxyEntity.id
                        onMainDispatcher {
                            selectedView.visibility = View.VISIBLE
                            // 新行不等重绑就先上高亮（postUpdate 只重绑旧行）；
                            // 旧行靠下面的 postUpdate(lastSelected) 重绑后恢复默认。
                            applySelectedCard(true)
                        }
                    }

                    if (update) {
                        ProfileManager.postUpdate(lastSelected)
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

            /** ⋮ 菜单（2026-11-13，0.2.23 -4）。链式节点没有链接，分享/二维码去掉；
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
                    popup.menu.removeItem(R.id.action_item_share)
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
                popup.setOnMenuItemClickListener { item ->
                    when (item.itemId) {
                        R.id.action_item_connect -> selectProfile(proxyEntity)
                        R.id.action_item_test -> (parentFragment as? ConfigurationFragment)
                            ?.testSingleProfile(proxyEntity)
                        R.id.action_item_set_primary -> {
                            runOnDefaultDispatcher {
                                DataStore.setGroupPrimaryProfile(proxyGroup.id, proxyEntity.id)
                                onMainDispatcher {
                                    Toast.makeText(
                                        view.context, R.string.primary_set, Toast.LENGTH_SHORT
                                    ).show()
                                    adapter?.notifyDataSetChanged()
                                }
                            }
                        }
                        R.id.action_item_edit -> editProfile(proxyEntity)
                        R.id.action_item_set_dns -> showSetDnsDialog(proxyEntity)
                        R.id.action_item_share -> showShare(anchor, proxyEntity)
                        R.id.action_item_qr -> showQrCode(proxyEntity)
                        R.id.action_item_delete -> deleteProfile(proxyEntity)
                    }
                    true
                }
                popup.show()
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
                if (proxyEntity.type == ProxyEntity.TYPE_WG) {
                    alert(getString(R.string.wireguard_removed)).tryToShow()
                    return
                }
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

            /** ⋮ 菜单“分享”：原来卡上分享按钮弹的分享菜单。 */
            private fun showShare(anchor: View, proxyEntity: ProxyEntity) {
                val popup = PopupMenu(requireContext(), anchor)
                popup.menuInflater.inflate(R.menu.profile_share_menu, popup.menu)

                when {
                    !proxyEntity.haveStandardLink() -> {
                        popup.menu.findItem(R.id.action_group_qr).subMenu?.removeItem(R.id.action_standard_qr)
                        popup.menu.findItem(R.id.action_group_clipboard).subMenu?.removeItem(
                            R.id.action_standard_clipboard
                        )
                    }

                    !proxyEntity.haveLink() -> {
                        popup.menu.removeItem(R.id.action_group_qr)
                        popup.menu.removeItem(R.id.action_group_clipboard)
                    }
                }

                popup.setOnMenuItemClickListener(this@ConfigurationHolder)
                popup.show()
            }

            /** ⋮ 菜单“二维码”：有标准链接就出标准码，没有就出通用码。 */
            private fun showQrCode(proxyEntity: ProxyEntity) {
                try {
                    currentName = proxyEntity.displayName()!!
                    when {
                        proxyEntity.haveStandardLink() -> showCode(proxyEntity.toStdLink())
                        proxyEntity.haveLink() -> showCode(proxyEntity.requireBean().toUniversalLink())
                    }
                } catch (e: Exception) {
                    Logs.w(e)
                    (activity as MainActivity).snackbar(e.readableMessage).show()
                }
            }

            var currentName = ""
            fun showCode(link: String) {
                QRCodeDialog(link, currentName).showAllowingStateLoss(parentFragmentManager)
            }

            fun export(link: String) {
                val success = RiftApp.trySetPrimaryClip(link)
                (activity as MainActivity).snackbar(if (success) R.string.action_export_msg else R.string.action_export_err)
                    .show()
            }

            override fun onMenuItemClick(item: MenuItem): Boolean {
                try {
                    currentName = entity.displayName()!!
                    when (item.itemId) {
                        R.id.action_standard_qr -> showCode(entity.toStdLink())
                        R.id.action_standard_clipboard -> export(entity.toStdLink())
                        R.id.action_universal_qr -> showCode(entity.requireBean().toUniversalLink())
                        R.id.action_universal_clipboard -> export(
                            entity.requireBean().toUniversalLink()
                        )

                        R.id.action_config_export_clipboard -> export(entity.exportConfig().first)
                        R.id.action_config_export_file -> {
                            val cfg = entity.exportConfig()
                            DataStore.serverConfig = cfg.first
                            startFilesForResult(
                                (parentFragment as ConfigurationFragment).exportConfig, cfg.second
                            )
                        }
                    }
                } catch (e: Exception) {
                    Logs.w(e)
                    (activity as MainActivity).snackbar(e.readableMessage).show()
                    return true
                }
                return true
            }
        }

    }

    private val exportConfig =
        registerForActivityResult(ActivityResultContracts.CreateDocument()) { data ->
            if (data != null) {
                runOnDefaultDispatcher {
                    try {
                        (requireActivity() as MainActivity).contentResolver.openOutputStream(data)!!
                            .bufferedWriter()
                            .use {
                                it.write(DataStore.serverConfig)
                            }
                        onMainDispatcher {
                            snackbar(getString(R.string.action_export_msg)).show()
                        }
                    } catch (e: Exception) {
                        Logs.w(e)
                        onMainDispatcher {
                            snackbar(e.readableMessage).show()
                        }
                    }

                }
            }
        }

    private fun cancelSearch(searchView: SearchView) {
        searchView.onActionViewCollapsed()
        searchView.clearFocus()
    }

}
