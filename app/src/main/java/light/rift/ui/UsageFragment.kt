package light.rift.ui

import android.os.Bundle
import android.text.TextUtils
import android.text.format.Formatter
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import light.rift.ktx.RiftAlertDialogBuilder
import light.rift.R
import light.rift.database.DataStore
import light.rift.database.RiftDatabase
import light.rift.database.TrafficStatsStore
import light.rift.ktx.getColorAttr
import light.rift.ktx.onMainDispatcher
import light.rift.ktx.runOnDefaultDispatcher
import light.rift.widget.SparklineView
import light.rift.widget.UsageChartView
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import java.util.Locale

/**
 * 284：各节点流量同名区分。输入 (节点名, 分组名) 列表（已按流量排序）：
 * 名字不重复原样；重复的带上分组名；同组还重名再加序号。
 * 不合并行——每个节点自己的账分开列，只是把身份说清。
 * 返回 (名字, 区分后缀)：后缀单独成列不参与省略号截断，
 * 长名节点截断后分组/序号仍看得见（审查 M1）。
 */
internal fun disambiguateNodeNames(
    entries: List<Pair<String, String?>>,
): List<Pair<String, String>> {
    val nameCounts = entries.groupingBy { it.first }.eachCount()
    val labelled = entries.map { (name, group) ->
        if ((nameCounts[name] ?: 0) > 1 && !group.isNullOrBlank()) {
            name to " · $group"
        } else name to ""
    }
    val seen = mutableMapOf<Pair<String, String>, Int>()
    val labelCounts = labelled.groupingBy { it }.eachCount()
    return labelled.map { label ->
        if ((labelCounts[label] ?: 0) <= 1) label
        else {
            val n = (seen[label] ?: 0) + 1
            seen[label] = n
            label.first to label.second + " #$n"
        }
    }
}

/**
 * 用量统计页（2026-11-12，0.2.21）：今日 / 本月（B1，自然月）/
 * 本期（可设结算日）/ 最近 30 天柱状图 / 各节点累计流量。抽屉第二组（工具组）。
 * 结算日=1 时本月卡隐藏（与本期重复，2026-12-01 用户让我定）。
 *
 * 每节点流量取库里的累计 tx/rx：0.2.21 起链式只记链本身一次，
 * 但 0.2.21 之前已记下的三倍数还在库里，不会自动清掉——
 * 想从干净数开始，用首页菜单里的“清除流量统计”清一次。
 */
class UsageFragment : ToolbarFragment(R.layout.layout_usage) {

    companion object {
        // 各节点流量收起时露出的靠前节点数（201 第 5 批）。
        private const val TOP_NODE_COUNT = 3
    }

    private lateinit var todayValue: TextView
    private lateinit var todayRx: TextView
    private lateinit var todayTx: TextView
    private lateinit var chart7d: UsageChartView
    private lateinit var cpuValue: TextView
    private lateinit var memoryValue: TextView
    private lateinit var connectionsValue: TextView
    private lateinit var connectionsSub: TextView
    private lateinit var uptimeValue: TextView
    private var backendJob: Job? = null
    private lateinit var monthCard: View
    private lateinit var monthValue: TextView
    private lateinit var monthSub: TextView
    private lateinit var periodValue: TextView
    private lateinit var periodSub: TextView
    private lateinit var billingValue: TextView
    private lateinit var chart: UsageChartView
    private lateinit var realtimeChart: SparklineView
    private lateinit var dayList: LinearLayout
    private lateinit var dayChevron: View
    private lateinit var last7Value: TextView
    private lateinit var nodeList: LinearLayout
    private lateinit var nodeChevron: View
    private lateinit var nodeEmpty: TextView
    // 实时曲线只种一次历史（与首页 ConfigurationFragment 同款守卫）。
    private var realtimeSeeded = false
    // 201 第 5 批：按日期明细与各节点流量默认收起（只露近 7 天
    // 合计与流量靠前节点），点标题展开/收起，服务分流同款路子。
    // 状态只记在内存：每次进用量页默认收起，页内 refresh/onResume
    // 重刷不复位。收起时节点只露前 TOP_NODE_COUNT 个。
    private var dayExpanded = false
    private var nodeExpanded = false
    private var nodeTotal = 0

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        toolbar.setTitle(R.string.traffic_title)

        todayValue = view.findViewById(R.id.usage_today_value)
        todayRx = view.findViewById(R.id.usage_today_rx)
        todayTx = view.findViewById(R.id.usage_today_tx)
        chart7d = view.findViewById(R.id.usage_chart_7d)
        cpuValue = view.findViewById(R.id.usage_cpu_value)
        memoryValue = view.findViewById(R.id.usage_memory_value)
        connectionsValue = view.findViewById(R.id.usage_connections_value)
        connectionsSub = view.findViewById(R.id.usage_connections_sub)
        uptimeValue = view.findViewById(R.id.usage_uptime_value)
        monthCard = view.findViewById(R.id.usage_month_card)
        monthValue = view.findViewById(R.id.usage_month_value)
        monthSub = view.findViewById(R.id.usage_month_sub)
        periodValue = view.findViewById(R.id.usage_period_value)
        periodSub = view.findViewById(R.id.usage_period_sub)
        billingValue = view.findViewById(R.id.usage_billing_value)
        chart = view.findViewById(R.id.usage_chart)
        realtimeChart = view.findViewById(R.id.usage_realtime_chart)
        // 双线：上行绿 + 下行琥珀；首页那支不调这个，仍是单线。
        realtimeChart.setDualLine(true)
        dayList = view.findViewById(R.id.usage_day_list)
        dayChevron = view.findViewById(R.id.usage_day_chevron)
        last7Value = view.findViewById(R.id.usage_last7_value)
        nodeList = view.findViewById(R.id.usage_node_list)
        nodeChevron = view.findViewById(R.id.usage_node_chevron)
        nodeEmpty = view.findViewById(R.id.usage_node_empty)

        view.findViewById<View>(R.id.usage_billing_row).setOnClickListener {
            showBillingDayPicker()
        }
        view.findViewById<View>(R.id.usage_day_header).setOnClickListener {
            dayExpanded = !dayExpanded
            applyDayExpanded()
        }
        view.findViewById<View>(R.id.usage_node_header).setOnClickListener {
            // 节点不超过靠前数时无可展开，不拨状态免得 chevron
            // 转了却没多出行。
            if (nodeTotal <= TOP_NODE_COUNT) return@setOnClickListener
            nodeExpanded = !nodeExpanded
            applyNodeExpanded()
        }
        applyDayExpanded()
        refresh()
    }

    override fun onResume() {
        super.onResume()
        refresh()
        startBackendPolling()
        // 回到用量页时把 service 记的下行历史种进实时曲线（与首页同款），
        // 后台流过的量也有记录；只种一次，live 样本不断就不再重种。
        seedRealtimeFromHistory()
    }

    override fun onPause() {
        backendJob?.cancel()
        backendJob = null
        super.onPause()
    }

    // 后台四格 2 秒一刷（239）：CPU 是两次采样差值，首刷显「—」。
    private fun startBackendPolling() {
        backendJob?.cancel()
        val appContext = context?.applicationContext ?: return
        backendJob = runOnDefaultDispatcher {
            while (true) {
                val reported = (activity as? MainActivity)?.backendStats()
                val sample = BackendStats.sample(appContext, reported)
                onMainDispatcher {
                    if (!isAdded) return@onMainDispatcher
                    cpuValue.text = sample.cpuPercent?.let {
                        String.format(Locale.US, "%.1f%%", it)
                    } ?: "—"
                    memoryValue.text = sample.memoryMb?.let { "$it MB" } ?: "—"
                    connectionsValue.text = sample.connections?.toString() ?: "—"
                    connectionsSub.text = when {
                        sample.tcpCount != null ->
                            "TCP ${sample.tcpCount} · UDP ${sample.udpCount ?: 0}"
                        !DataStore.enableClashAPI ->
                            getString(R.string.connections_clash_off_short)
                        else -> " "
                    }
                    uptimeValue.text = sample.uptimeMs?.let { formatUptime(it) } ?: "—"
                }
                delay(2000)
            }
        }
    }

    private fun formatUptime(ms: Long): String {
        val totalMinutes = ms / 60000
        val hours = totalMinutes / 60
        val minutes = totalMinutes % 60
        return if (hours > 0) String.format(Locale.US, "%d:%02d", hours, minutes)
        else "${minutes}m"
    }

    // MainActivity.cbSpeedUpdate 每秒转发一次（只在连接着时推；未连接
    // 时不推，曲线停在原样）。只喂曲线自己 invalidate，不重刷整页。
    fun onSpeedUpdate(txRate: Long, rxRate: Long) {
        if (!::realtimeChart.isInitialized || !isAdded) return
        seedRealtimeFromHistory()
        realtimeChart.addSamples(txRate, rxRate)
    }

    // 首页 seedSparklineFromHistory 同款：service 每 60 秒把最近 60 个
    // 下行速率写进 DataStore；第一个 live 样本（或回页）时读一次当初始
    // 样本。上行没有历史记录，从 live 样本起攒。只种一次。
    private fun seedRealtimeFromHistory() {
        if (realtimeSeeded || !::realtimeChart.isInitialized || !isAdded) return
        if (!DataStore.serviceState.connected) return
        val history = TrafficStatsStore.getSparklineHistory()
        if (history.isEmpty()) return
        realtimeChart.setSamples(history)
        realtimeSeeded = true
    }

    private fun refresh() {
        if (!isAdded) return
        // 后台服务在另一个进程写桶，界面显示前重载一次。
        TrafficStatsStore.refresh()

        val (todayTxBytes, todayRxBytes) = TrafficStatsStore.getToday()
        val ctx = requireContext()
        todayValue.text = Formatter.formatFileSize(ctx, todayTxBytes + todayRxBytes)
        todayRx.text = Formatter.formatFileSize(ctx, todayRxBytes)
        todayTx.text = Formatter.formatFileSize(ctx, todayTxBytes)
        chart7d.setData(TrafficStatsStore.getLast30Days().takeLast(7), labelEveryDay = true)

        val billingDay = DataStore.trafficBillingDay
        // 结算日=1 时本月与本期是同一区间、数字完全相同，本月卡隐藏，免得两张重复卡。
        monthCard.visibility = if (billingDay == 1) View.GONE else View.VISIBLE
        // 284：总流量大数字，上行/下行降为副行。
        val (monthTx, monthRx) = TrafficStatsStore.getThisMonth()
        monthValue.text = Formatter.formatFileSize(ctx, monthTx + monthRx)
        monthSub.text = trafficText(monthTx, monthRx)

        val (periodTx, periodRx) = TrafficStatsStore.getThisPeriod(billingDay)
        periodValue.text = Formatter.formatFileSize(ctx, periodTx + periodRx)
        val start = TrafficStatsStore.periodStart(billingDay)
        periodSub.text = getString(
            R.string.usage_period_from,
            start.monthValue, start.dayOfMonth
        ) + " · " + trafficText(periodTx, periodRx)
        billingValue.text = getString(R.string.usage_billing_day_value, billingDay)

        chart.setData(TrafficStatsStore.getLast30Days())
        refreshDayList()
        refreshNodeList()
    }

    private fun trafficText(tx: Long, rx: Long): String {
        val ctx = requireContext()
        return getString(
            R.string.traffic,
            Formatter.formatFileSize(ctx, tx),
            Formatter.formatFileSize(ctx, rx)
        )
    }

    private fun refreshNodeList() {
        runOnDefaultDispatcher {
            val profiles = RiftDatabase.proxyDao.getAll()
                .filter { it.tx > 0L || it.rx > 0L }
                .sortedByDescending { it.tx + it.rx }
            // 284：同名节点带分组名区分（同组重名再加序号），不合并账。
            val groupNames = RiftDatabase.groupDao.allGroups()
                .associate { it.id to it.displayName() }
            val labels = disambiguateNodeNames(
                profiles.map { it.displayName() to groupNames[it.groupId] }
            )
            onMainDispatcher {
                if (!isAdded) return@onMainDispatcher
                nodeList.removeAllViews()
                nodeEmpty.visibility = if (profiles.isEmpty()) View.VISIBLE else View.GONE
                for ((index, profile) in profiles.withIndex()) {
                    addTrafficRow(nodeList, labels[index].first, profile.tx, profile.rx, labels[index].second)
                }
                nodeTotal = profiles.size
                applyNodeExpanded()
            }
        }
    }

    // 按日期明细（-117 A5/C2）：最近 30 天逐日上行/下行/合计，最新一天在上；
    // 无记录的天也列一行 0 B，与柱状图 30 根一一对应。第一行是最近 7 天合计。
    // 同步读已重载的内存镜像，30 行程序化建，不走后台线程。
    private fun refreshDayList() {
        val days = TrafficStatsStore.getLast30DaysDetail()
        var last7Tx = 0L
        var last7Rx = 0L
        for ((_, tx, rx) in days.takeLast(7)) {
            last7Tx += tx
            last7Rx += rx
        }
        val ctx = requireContext()
        last7Value.text = getString(
            R.string.usage_last_7_days_total,
            Formatter.formatFileSize(ctx, last7Tx),
            Formatter.formatFileSize(ctx, last7Rx)
        )
        dayList.removeAllViews()
        for ((date, tx, rx) in days.asReversed()) {
            // 日桶 key 是 yyyy-MM-dd，取后 5 位当 MM-dd。
            addTrafficRow(dayList, date.substring(5), tx, rx)
        }
    }

    // 程序化流量行（节点列表与日期明细共用）：左名右数，与 refreshNodeList
    // 原来那套做法一致。
    private fun addTrafficRow(
        container: LinearLayout, name: String, tx: Long, rx: Long, suffix: String = "",
    ) {
        val ctx = requireContext()
        val padY = (6 * resources.displayMetrics.density).toInt()
        val secondary = ctx.getColorAttr(android.R.attr.textColorSecondary)
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, padY, 0, padY)
        }
        val nameView = TextView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            )
            text = name
            textSize = 15f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val traffic = TextView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            text = trafficText(tx, rx)
            textSize = 14f
            setTextColor(secondary)
        }
        row.addView(nameView)
        if (suffix.isNotEmpty()) {
            // 284 审查 M1：区分后缀单独一列，长名省略号吃不到它。
            row.addView(TextView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                text = suffix
                textSize = 13f
                maxLines = 1
                setTextColor(secondary)
            })
        }
        row.addView(traffic)
        container.addView(row)
    }

    // 服务分流 applyExpanded 同款：容器显隐 + chevron 旋转 90°。
    private fun applyDayExpanded() {
        dayList.visibility = if (dayExpanded) View.VISIBLE else View.GONE
        dayChevron.rotation = if (dayExpanded) 90f else 0f
    }

    // 节点行全建在容器里，收起时只露靠前 TOP_NODE_COUNT 行，
    // 展开全露；节点总数不超过靠前数时 chevron 隐藏（无可展开）。
    private fun applyNodeExpanded() {
        for (i in 0 until nodeList.childCount) {
            nodeList.getChildAt(i).visibility =
                if (nodeExpanded || i < TOP_NODE_COUNT) View.VISIBLE else View.GONE
        }
        nodeChevron.visibility =
            if (nodeTotal > TOP_NODE_COUNT) View.VISIBLE else View.GONE
        nodeChevron.rotation = if (nodeExpanded) 90f else 0f
    }

    private fun showBillingDayPicker() {
        val days = (1..28).map { getString(R.string.usage_billing_day_n, it) }.toTypedArray()
        RiftAlertDialogBuilder(requireContext())
            .setTitle(R.string.usage_billing_day)
            .setSingleChoiceItems(days, DataStore.trafficBillingDay - 1) { dialog, which ->
                DataStore.trafficBillingDay = which + 1
                dialog.dismiss()
                refresh()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
