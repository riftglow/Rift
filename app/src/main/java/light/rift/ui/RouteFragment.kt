package light.rift.ui

import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.widget.Toolbar
import androidx.core.view.ViewCompat
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import light.rift.R
import light.rift.core.ServiceMap
import light.rift.database.DataStore
import light.rift.database.ProfileManager
import light.rift.database.RuleEntity
import light.rift.database.RiftDatabase
import light.rift.databinding.LayoutEmptyRouteBinding
import light.rift.databinding.LayoutRouteItemBinding
import light.rift.databinding.LayoutServiceMapBinding
import light.rift.databinding.LayoutServiceMapItemBinding
import light.rift.fmt.groupOutboundId
import light.rift.fmt.outboundGroupId
import light.rift.ktx.*
import light.rift.widget.ListListener
import light.rift.widget.UndoSnackbarManager

/**
 * 服务分流 apply 跑完后，排队的最新选择是否还要接着应用
 * （纯判定）：有排队且与刚应用的不同才跑，相同直接清掉
 * 不重复应用。299 复核 L1：页面 detach 时同样按此判定
 * 应用排队选择的数据侧——旧代码完成回调里先 remove 排队
 * 再 `if (!isAdded) return`，用户连改两次又立刻切走页面，
 * 第二次选择被静默丢弃、库里留的是第一次的值。
 */
internal fun shouldApplyPendingSelection(
    hasPending: Boolean,
    pending: Long?,
    appliedTarget: Long?,
): Boolean = hasPending && pending != appliedTarget

class RouteFragment : ToolbarFragment(R.layout.layout_route), Toolbar.OnMenuItemClickListener {

    lateinit var activity: MainActivity
    lateinit var ruleListView: RecyclerView
    lateinit var ruleAdapter: RuleAdapter
    lateinit var undoManager: UndoSnackbarManager<RuleEntity>

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        activity = requireActivity() as MainActivity

        ViewCompat.setOnApplyWindowInsetsListener(view, ListListener)
        toolbar.setTitle(R.string.menu_route)
        toolbar.inflateMenu(R.menu.add_route_menu)
        toolbar.setOnMenuItemClickListener(this)

        ruleListView = view.findViewById(R.id.route_list)
        ruleListView.layoutManager = FixedLinearLayoutManager(ruleListView)
        ruleAdapter = RuleAdapter()
        ProfileManager.addListener(ruleAdapter)
        ruleListView.adapter = ruleAdapter
        undoManager = UndoSnackbarManager(activity, ruleAdapter)

        RuleTouchCallback().attachToRecyclerView(ruleListView)

        // 服务分流预取（三个时机之一：打开分流页）。
        ServiceMap.prefetch()
    }

    /**
     * Drag to reorder, swipe to delete. The two header rows (service map,
     * position 0; route warning, position 1) are not rules, so they can
     * neither be dragged nor swiped; a drop onto either is refused and the
     * new order is only written to the database once the drag ends.
     */
    private inner class RuleTouchCallback : ItemTouchHelper(
        object : SimpleCallback(UP or DOWN, START) {
            private fun isHeader(viewHolder: RecyclerView.ViewHolder) =
                viewHolder is RuleAdapter.RouteWarningHolder ||
                    viewHolder is RuleAdapter.ServiceMapHolder

            override fun getSwipeDirs(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
            ) = if (isHeader(viewHolder)) {
                0
            } else {
                super.getSwipeDirs(recyclerView, viewHolder)
            }

            override fun getDragDirs(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
            ) = if (isHeader(viewHolder)) {
                0
            } else {
                super.getDragDirs(recyclerView, viewHolder)
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
                val index = viewHolder.bindingAdapterPosition
                ruleAdapter.remove(index)
                undoManager.remove(index to (viewHolder as RuleAdapter.RuleHolder).rule)
            }

            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder,
            ): Boolean {
                return if (target is RuleAdapter.RouteWarningHolder ||
                    target is RuleAdapter.ServiceMapHolder
                ) {
                    false
                } else {
                    ruleAdapter.move(viewHolder.bindingAdapterPosition, target.bindingAdapterPosition)
                    true
                }
            }

            override fun clearView(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
            ) {
                super.clearView(recyclerView, viewHolder)
                ruleAdapter.commitMove()
            }
        }
    )

    override fun onDestroyView() {
        // 切去别的页面时把服务分流收起：21 行顶着会把下面的自定义规则
        // 埋住。只改存值，不碰保存逻辑——展开是即时保存的，收起不丢
        // 任何设置；下次进分流页直接是收起状态。
        // 转屏（Activity 重建）不收，免得正看着地图一转屏就没了；
        // 别的 Activity 盖上来不触发 onDestroyView，不影响中途选节点。
        if (!requireActivity().isChangingConfigurations) {
            DataStore.serviceMapExpanded = false
        }
        super.onDestroyView()
    }

    override fun onDestroy() {
        if (::ruleAdapter.isInitialized) {
            ProfileManager.removeListener(ruleAdapter)
        }
        super.onDestroy()
    }

    override fun onMenuItemClick(item: MenuItem): Boolean {
        when (item.itemId) {
            // ⋮ 溢出换 GlassMenu 磨砂（2026-12-21 夜批②）。
            R.id.action_glass_overflow -> toolbar.showGlassOverflowMenu(
                listOf(
                    R.id.action_add_direct_domain,
                    R.id.action_reset_route,
                    R.id.action_manage_assets,
                )
            ) { onMenuItemClick(it) }
            R.id.action_new_route -> {
                startActivity(Intent(context, RouteSettingsActivity::class.java))
            }
            R.id.action_add_direct_domain -> {
                // 自定义直连域名（0.2.29 -26，分流修法第一步）：域名表里没有的国内站，
                // 在这里加一条直连规则，不用等补充表。outbound -1 = 直连；enabled 必须
                // 显式置 true（RuleEntity 默认 false，新建规则默认是关着的）。
                // 位置在列表末尾（userOrder 自动取最大值+1），与 geosite-cn 同为直连，
                // 顺序不影响结果；想往前放可长按拖动。
                val input = EditText(activity).apply {
                    hint = getString(R.string.route_add_direct_domain_hint)
                    // 一行一个域名是真多行（312 审核）：不设
                    // minLines 会被弹窗中央单行化打断，回车
                    // 不再换行、手动逐行输入只收第一个。
                    minLines = 3
                    gravity = android.view.Gravity.TOP or
                        android.view.Gravity.START
                }
                RiftAlertDialogBuilder(activity)
                    .setTitle(R.string.route_add_direct_domain)
                    .setView(input)
                    .setPositiveButton(R.string.yes) { _, _ ->
                        // 校验 + 去重：之前什么都往里塞（带 scheme、带路径、带空格、
                        // 连续点都进了规则表），重复域名也会反复建规则。
                        val raw = input.text.toString()
                            .lineSequence()
                            .map { it.trim().trimEnd('.') }
                            .filter { it.isNotBlank() }
                            .toList()
                        val invalid = raw.filter { !isValidDomain(it) }
                        if (invalid.isNotEmpty()) {
                            Toast.makeText(
                                activity,
                                getString(R.string.route_invalid_domain, invalid.first()),
                                Toast.LENGTH_SHORT
                            ).show()
                            return@setPositiveButton
                        }
                        val existing = HashSet<String>()
                        if (::ruleAdapter.isInitialized) {
                            for (rule in ruleAdapter.ruleList) {
                                rule.domains.lineSequence()
                                    .map { it.trim().lowercase() }
                                    .filter { it.isNotBlank() }
                                    .forEach { existing.add(it) }
                            }
                        }
                        val domains = raw
                            .distinctBy { it.lowercase() }
                            .filter { it.lowercase() !in existing }
                        if (domains.isEmpty()) {
                            Toast.makeText(
                                activity,
                                getString(R.string.route_domain_exists),
                                Toast.LENGTH_SHORT
                            ).show()
                            return@setPositiveButton
                        }
                        val joined = domains.joinToString("\n")
                        runOnDefaultDispatcher {
                            ProfileManager.createRule(
                                RuleEntity(
                                    name = domains.first(),
                                    domains = joined,
                                    outbound = -1L,
                                    enabled = true,
                                )
                            )
                        }
                    }
                    .setNegativeButton(R.string.no, null)
                    .show()
            }
            R.id.action_reset_route -> {
                RiftAlertDialogBuilder(activity).setTitle(R.string.confirm)
                    .setMessage(R.string.clear_profiles_message)
                    .setPositiveButton(R.string.yes) { _, _ ->
                        runOnDefaultDispatcher {
                            RiftDatabase.rulesDao.reset()
                            DataStore.rulesFirstCreate = false
                            ruleAdapter.reload()
                            // reset() 是裸 DAO 调用，不经过 RuleListener，
                            // 服务分流也要在这里直接刷（I4）。
                            ruleAdapter.refreshServiceMap()
                        }
                    }
                    .setNegativeButton(R.string.no, null)
                    .show()
            }
            R.id.action_manage_assets -> {
                startActivity(Intent(requireContext(), AssetsActivity::class.java))
            }
        }
        return true
    }

    inner class RuleAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>(), ProfileManager.RuleListener, UndoSnackbarManager.Interface<RuleEntity> {

        val ruleList = ArrayList<RuleEntity>()

        // 当前绑定的服务分流 holder（0 号位只有一个）：外部改动 family 规则
        // 后靠它直接刷地图，不用等重绑（I4）。
        private var serviceMapHolder: ServiceMapHolder? = null

        // 让 holder 重读各分类目标（投递到主线程；读库在 holder.refresh 里做）。
        fun refreshServiceMap() {
            ruleListView.post {
                if (isAdded) serviceMapHolder?.refresh()
            }
        }
        suspend fun reload() {
            val rules = ProfileManager.getRules()
            ruleListView.post {
                ruleList.clear()
                ruleList.addAll(rules)
                ruleAdapter.notifyDataSetChanged()
            }
        }

        init {
            runOnDefaultDispatcher {
                reload()
            }
        }

        override fun onCreateViewHolder(
            parent: ViewGroup,
            viewType: Int,
        ): RecyclerView.ViewHolder {
            return when (viewType) {
                0 -> ServiceMapHolder(
                    LayoutServiceMapBinding.inflate(layoutInflater, parent, false)
                ).also { serviceMapHolder = it }
                1 -> RouteWarningHolder(
                    LayoutEmptyRouteBinding.inflate(layoutInflater, parent, false)
                )
                else -> RuleHolder(
                    LayoutRouteItemBinding.inflate(layoutInflater, parent, false)
                )
            }
        }

        // View types: 0 = service map section, 1 = route warning,
        // 2 = custom rule. Rules live at ruleList[position - 2].
        override fun getItemViewType(position: Int): Int {
            return when (position) {
                0 -> 0
                1 -> 1
                else -> 2
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            if (holder is ServiceMapHolder) {
                holder.bind()
            } else if (holder is RouteWarningHolder) {
                holder.bind()
            } else if (holder is RuleHolder) {
                holder.bind(ruleList[position - 2])
            }
        }

        override fun getItemCount(): Int {
            return ruleList.size + 2
        }

        override fun getItemId(position: Int): Long {
            if (position == 0) return -1L
            if (position == 1) return 0L
            return ruleList[position - 2].id
        }

        private val updated = HashSet<RuleEntity>()
        fun move(from: Int, to: Int) {
            val first = ruleList[from - 2]
            var previousOrder = first.userOrder
            val (step, range) = if (from < to) Pair(1, from - 2 until to - 2) else Pair(-1, from - 2 downTo to - 1)
            for (i in range) {
                val next = ruleList[i + step]
                val order = next.userOrder
                next.userOrder = previousOrder
                previousOrder = order
                ruleList[i] = next
                updated.add(next)
            }
            first.userOrder = previousOrder
            ruleList[to - 2] = first
            updated.add(first)
            notifyItemMoved(from, to)
        }

        fun commitMove() = runOnDefaultDispatcher {
            if (updated.isNotEmpty()) {
                RiftDatabase.rulesDao.updateRules(updated.toList())
                updated.clear()
                needReload()
            }
        }

        fun remove(index: Int) {
            // 审核 #19：调用方传的是 holder 位置，列表变动后可能
            // 越界；守一道，越界直接忽略不崩。
            if (index - 2 !in ruleList.indices) return
            ruleList.removeAt(index - 2)
            notifyItemRemoved(index)
        }

        override fun undo(actions: List<Pair<Int, RuleEntity>>) {
            for ((index, item) in actions) {
                // 审核 #19：undo 窗口内列表可能已增删，夹紧位置、
                // 已在列表里的不重复插。
                if (ruleList.any { it.id == item.id }) continue
                val at = (index - 2).coerceIn(0, ruleList.size)
                ruleList.add(at, item)
                notifyItemInserted(at + 2)
            }
        }

        override fun commit(actions: List<Pair<Int, RuleEntity>>) {
            val rules = actions.map { it.second }
            runOnDefaultDispatcher {
                ProfileManager.deleteRules(rules)
            }
        }

        override suspend fun onAdd(rule: RuleEntity) {
            ruleListView.post {
                ruleList.add(rule)
                ruleAdapter.notifyItemInserted(ruleList.size + 1)
                needReload()
            }
        }

        override suspend fun onUpdated(rule: RuleEntity) {
            // family 规则不在自定义列表里（只在服务分流里改）：改了目标只刷地图。
            if (rule.family.isNotBlank()) {
                refreshServiceMap()
                return
            }
            ruleListView.post {
                // 审核 #19：index 在 post 里重算（193 模式）。
                val index = ruleList.indexOfFirst { it.id == rule.id }
                if (index == -1) return@post
                ruleList[index] = rule
                ruleAdapter.notifyItemChanged(index + 2)
                needReload()
            }
        }

        override suspend fun onRemoved(ruleId: Long) {
            ruleListView.post {
                // 审核 #19：index 在 post 里重算（193 模式），批量删
                // 排队的多个 post 不互相错位。
                val index = ruleList.indexOfFirst { it.id == ruleId }
                if (index == -1) {
                    needReload()
                    // 不在自定义列表里，很可能是 family 规则被删：刷服务分流。
                    refreshServiceMap()
                } else {
                    ruleList.removeAt(index)
                    ruleAdapter.notifyItemRemoved(index + 2)
                    needReload()
                }
            }
        }

        override suspend fun onCleared() {
            ruleListView.post {
                ruleList.clear()
                ruleAdapter.notifyDataSetChanged()
                needReload()
            }
            // 清空含 family 规则：服务分流的下拉框也要回到未设置。
            refreshServiceMap()
        }

        // 服务分流段（2026-12-02）：21 个全家桶各一行，下拉框选目标。
        // 目标分六档：未设置 / 代理 / 直连 / 拦截 / 分组… / 节点…；
        // 选分组…/节点…再弹一层选分组/节点。当前目标记在 targets 里，
        // 改完立即写库并刷新摘要；下载失败时 Toast 并把下拉框拨回原位。
        inner class ServiceMapHolder(binding: LayoutServiceMapBinding) :
            RecyclerView.ViewHolder(binding.root) {

            private val header = binding.serviceMapHeader
            private val chevron = binding.serviceMapChevron
            private val summary = binding.serviceMapSummary
            private val rowsContainer = binding.serviceMapRows

            // 分类 id -> 当前 outbound（null = 未设置）。
            private val targets = HashMap<String, Long?>()
            private val rowSpinners = HashMap<String, Spinner>()
            // 行根视图与分割线（285：已设置排前、末行藏分割线）。
            private val rowViews = HashMap<String, View>()
            private val rowDividers = HashMap<String, View>()
            private var rowOrder: List<String> = emptyList()
            private var rowsBuilt = false
            // 程序化 setSelection / 换 adapter 时不触发选择逻辑。
            private var suppressSelection = false
            // 程序化拨动的位置 + 拨动时间：setSelection 的回调在下一次 layout 才到，
            // 那时 suppressSelection 早已复位，所以只靠它拦不住——这里按
            // 分类记一笔，回调里对上号就吃掉（只吃一次）。没有这笔账，
            // 取消节点选择器后的 revert 会立刻再把选择器弹回来，关不掉。
            // 拨动若始终没等来回调（setSelection 到同一位置不发回调、holder 在
            // layout 前被回收），残留条目会吞掉用户下一次点同一档的操作；
            // refresh() 时清掉过期（>1s）的条目，新鲜的留着吃回调（G1）。
            private val pendingSelection = HashMap<String, Pair<Int, Long>>()
            // 同一分类正在跑的 applyTarget（I1）：数据侧的串行
            // 由 ServiceMap 内的锁管。跑的过程中用户又改选不
            // 静默吞掉：记下最新一次选择排队，当前跑完接着
            // 应用最新值（中间值直接覆盖，不逐个跑）。
            private val applyInFlight = HashSet<String>()
            private val applyPendingLatest = HashMap<String, Long?>()
            // 选择器/刷新异步代次守卫：连点两个选择器、或选
            // 节点后又改选直连时，旧回调不许把过期弹窗弹回来；
            // 多次 refresh 只认最新一次，旧数据不盖新数据。
            private val pickerGuard = GenerationGuard()
            private val refreshGuard = GenerationGuard()
            // 分组/节点名缓存（G2）：refresh() 的后台段一次读好，spinnerItems
            // 只查这张表，不在主线程碰数据库；key 在 = 分组/节点目标，value
            // 为 null = 该分组/节点已被删。
            private val targetNames = HashMap<String, String?>()
            // 236：目标分组已空的分类 id（与已删同为失效，构建时规则
            // 被跳过）。与 targetNames 同在后台段读好（countByGroup），
            // spinner 只查集合，不在主线程数成员。
            private val targetGroupEmpty = HashSet<String>()

            fun bind() {
                if (!rowsBuilt) {
                    rowsBuilt = true
                    for (cat in ServiceMap.CATEGORIES) {
                        val row = LayoutServiceMapItemBinding.inflate(
                            layoutInflater, rowsContainer, true
                        )
                        row.serviceMapName.text = cat.label
                        rowViews[cat.id] = row.root
                        rowDividers[cat.id] = row.serviceMapDivider
                        rowSpinners[cat.id] = row.serviceMapTarget
                        setupSpinner(cat, row.serviceMapTarget)
                    }
                }
                header.setOnClickListener {
                    DataStore.serviceMapExpanded = !DataStore.serviceMapExpanded
                    // 展开瞬间排一次（已设置排前）；展开中操作不重排，
                    // 行不从手指下跳走、焦点不丢（285 审查）。
                    if (DataStore.serviceMapExpanded) reorderRows(force = true)
                    applyExpanded()
                }
                refresh()
            }

            private fun applyExpanded() {
                val expanded = DataStore.serviceMapExpanded
                rowsContainer.visibility = if (expanded) View.VISIBLE else View.GONE
                chevron.rotation = if (expanded) 90f else 0f
            }

            // 外部调用（RuleAdapter 的 family 规则回调）：只读库、不写库，
            // 不会触发监听回环。
            fun refresh() {
                applyExpanded()
                val token = refreshGuard.next()
                runOnDefaultDispatcher {
                    val current = ServiceMap.currentTargets()
                    // G2：分组/节点名在后台段一次读好，再上主线程。
                    val names = HashMap<String, String?>()
                    val emptyGroups = HashSet<String>()
                    try {
                        for ((id, outbound) in current) {
                            val target = ServiceMap.targetOf(outbound)
                            if (target is ServiceMap.Target.Group ||
                                target is ServiceMap.Target.Profile
                            ) {
                                val (name, groupEmpty) =
                                    resolveTargetLabel(target)
                                names[id] = name
                                if (groupEmpty) emptyGroups.add(id)
                            }
                        }
                    } catch (e: Exception) {
                        Logs.e(e)
                    }
                    onMainDispatcher {
                        if (!isAdded) return@onMainDispatcher
                        // 旧 refresh 回调作废，不拿旧库状态盖新操作。
                        if (!refreshGuard.isCurrent(token)) return@onMainDispatcher
                        // 正在 apply/排队的分类以 apply 结果为准，
                        // refresh 读到的可能是写库前的旧目标。
                        val busy = applyInFlight + applyPendingLatest.keys
                        for (cat in ServiceMap.CATEGORIES) {
                            if (cat.id in busy) continue
                            targets[cat.id] = current[cat.id]
                            if (cat.id in names) {
                                targetNames[cat.id] = names[cat.id]
                            } else {
                                targetNames.remove(cat.id)
                            }
                            if (cat.id in emptyGroups) {
                                targetGroupEmpty.add(cat.id)
                            } else {
                                targetGroupEmpty.remove(cat.id)
                            }
                        }
                        // G1：清掉过期的程序化拨动记录（>1s 没等来回调的）；
                        // 新鲜的留着，让在途回调能对上号吃掉。
                        val now = SystemClock.uptimeMillis()
                        pendingSelection.entries.removeAll { now - it.value.second > 1000 }
                        refreshSummary()
                        reorderRows()
                        for (cat in ServiceMap.CATEGORIES) {
                            if (cat.id in busy) continue
                            rowSpinners[cat.id]?.let {
                                refreshSpinner(cat, it, targets[cat.id])
                            }
                        }
                    }
                }
            }

            // 后台线程调用：把单个分组/节点目标的名字读出来（其余档位
            // 不需要名字）；分组目标另带「已空」标记（236，与规则列表/
            // 状态卡同口径：空分组建不出出站，规则连接时被跳过）。
            // 成员数复用 countByGroup（索引 COUNT），分组已删时短路。
            private fun resolveTargetLabel(
                target: ServiceMap.Target
            ): Pair<String?, Boolean> = when (target) {
                is ServiceMap.Target.Group -> {
                    val group = RiftDatabase.groupDao.getById(target.groupId)
                    if (group == null) {
                        null to false
                    } else {
                        group.displayName() to
                            (RiftDatabase.proxyDao
                                .countByGroup(target.groupId) == 0L)
                    }
                }
                is ServiceMap.Target.Profile ->
                    ProfileManager.getProfile(target.profileId)
                        ?.displayName() to false
                else -> null to false
            }

            // 285：已设置的排前面（组内保持原顺序，stable sort），
            // 扫一眼就知道改过哪几个；顺序没变不重排，免得闪。
            // 末行分割线隐藏，其余显示。
            private fun reorderRows(force: Boolean = false) {
                // 展开中（且已排过一次）不重排：改目标/取消设置行不跳、
                // 焦点不丢；下次收起再展开或重进页面才按新状态排。
                if (!force && rowOrder.isNotEmpty() &&
                    DataStore.serviceMapExpanded
                ) {
                    updateDividers(rowOrder)
                    return
                }
                val order = ServiceMap.CATEGORIES
                    .sortedByDescending { targets[it.id] != null }
                    .map { it.id }
                if (order != rowOrder) {
                    rowOrder = order
                    rowsContainer.removeAllViews()
                    for (id in order) {
                        rowViews[id]?.let { rowsContainer.addView(it) }
                    }
                }
                updateDividers(order)
            }

            // 分割线：末行隐藏；已设置/未设置边界那条加深一档，
            // 扫一眼知道排前区到哪结束。
            private fun updateDividers(order: List<String>) {
                val boundary = order.indexOfLast { targets[it] != null }
                order.forEachIndexed { index, id ->
                    val divider = rowDividers[id] ?: return@forEachIndexed
                    divider.visibility =
                        if (index == order.lastIndex) View.GONE else View.VISIBLE
                    divider.setBackgroundColor(
                        androidx.core.content.ContextCompat.getColor(
                            divider.context,
                            if (index == boundary && boundary != order.lastIndex) {
                                R.color.color_rift_accent_dark
                            } else {
                                R.color.color_rift_card_stroke
                            },
                        )
                    )
                    divider.alpha =
                        if (index == boundary && boundary != order.lastIndex) {
                            0.45f
                        } else {
                            1f
                        }
                }
            }

            private fun refreshSummary() {
                val count = targets.values.count { it != null }
                summary.text = if (count > 0) {
                    getString(R.string.service_map_summary_set, count)
                } else {
                    getString(R.string.service_map_summary_none)
                }
                summary.setTextColor(
                    androidx.core.content.ContextCompat.getColor(
                        summary.context,
                        if (count > 0) R.color.color_rift_accent_dark
                        else R.color.color_rift_secondary_text,
                    )
                )
            }

            private fun spinnerPosition(current: Long?): Int = when {
                current == null -> 0
                current == 0L -> 1
                current == -1L -> 2
                current == -2L -> 3
                outboundGroupId(current) != null -> 4
                else -> 5
            }

            private fun spinnerItems(cat: ServiceMap.Category, current: Long?): List<String> {
                val target = current?.let { ServiceMap.targetOf(it) }
                // G2：名字取 refresh() 后台读好的缓存，不在主线程查库；
                // key 不在 = 名字还没读到（不谎报已删除），value 为 null = 已删。
                val groupLabel = when (target) {
                    is ServiceMap.Target.Group -> {
                        if (cat.id in targetNames) {
                            val name = targetNames[cat.id]
                            when {
                                name == null ->
                                    // 236：失效目标加 ⚠，与规则列表同标记。
                                    "⚠ " + getString(R.string.route_group_deleted)
                                cat.id in targetGroupEmpty ->
                                    // 236：分组还在但已空，同样失效被跳过。
                                    "⚠ " + getString(
                                        R.string.route_group_name_empty, name
                                    )
                                else -> getString(
                                    R.string.service_map_target_group_name, name
                                )
                            }
                        } else {
                            getString(R.string.service_map_target_group)
                        }
                    }
                    else -> getString(R.string.service_map_target_group)
                }
                val profileLabel = when (target) {
                    is ServiceMap.Target.Profile -> {
                        if (cat.id in targetNames) {
                            targetNames[cat.id]
                                ?: ("⚠ " + getString(R.string.route_profile_deleted))
                        } else {
                            getString(R.string.service_map_target_profile)
                        }
                    }
                    else -> getString(R.string.service_map_target_profile)
                }
                return listOf(
                    getString(R.string.service_map_target_unset),
                    getString(R.string.service_map_target_proxy),
                    getString(R.string.service_map_target_direct),
                    getString(R.string.service_map_target_block),
                    groupLabel,
                    profileLabel,
                )
            }

            private fun refreshSpinner(cat: ServiceMap.Category, spinner: Spinner, current: Long?) {
                pendingSelection[cat.id] = spinnerPosition(current) to SystemClock.uptimeMillis()
                suppressSelection = true
                try {
                    // 285/291：已设置浅暖杏胶囊+焦糖字，未设置浅灰
                    // 胶囊+次要字，两态同尺寸同内边距（统一胶囊
                    // 规范，失效淡红保留）；只染选中态 getView，
                    // 下拉走玻璃菜单规范（36dp 行高/选中✓/右缘对齐）。
                    val setPosition = if (current != null) spinnerPosition(current) else -1
                    // 失效目标（分组/节点已删、分组已空）不套焦糖高亮，
                    // 换淡红，免得看着像设置好了（285 审查）。
                    val targetInvalid = current != null && cat.id in targetNames &&
                        (targetNames[cat.id] == null || cat.id in targetGroupEmpty)
                    spinner.adapter = object : ArrayAdapter<String>(
                        activity, android.R.layout.simple_spinner_item,
                        spinnerItems(cat, current)
                    ) {
                        override fun getView(
                            position: Int, convertView: View?, parent: ViewGroup
                        ): View {
                            val view = super.getView(position, convertView, parent)
                            (view as? TextView)?.let { text ->
                                val density = text.resources.displayMetrics.density
                                fun dp(value: Int) = (value * density).toInt()
                                if (position == setPosition) {
                                    text.setBackgroundResource(
                                        if (targetInvalid) {
                                            R.drawable.bg_state_pill_danger
                                        } else {
                                            R.drawable.bg_caramel_light_pill
                                        }
                                    )
                                    text.setTextColor(
                                        androidx.core.content.ContextCompat.getColor(
                                            text.context,
                                            if (targetInvalid) {
                                                R.color.color_rift_danger
                                            } else {
                                                R.color.color_rift_button_light_text
                                            },
                                        )
                                    )
                                    text.setPadding(dp(10), dp(4), dp(10), dp(4))
                                } else {
                                    text.setBackgroundResource(
                                        R.drawable.bg_grey_pill
                                    )
                                    text.setTextColor(
                                        androidx.core.content.ContextCompat.getColor(
                                            text.context,
                                            R.color.color_rift_secondary_text,
                                        )
                                    )
                                    text.setPadding(dp(10), dp(4), dp(10), dp(4))
                                }
                                text.gravity = Gravity.CENTER
                                // 292：箭头进胶囊内 [未设置 ▾] 一体，
                                // 不再胶囊+外置箭头两段式。只改选中态
                                // 显示文本，菜单项与存值不变；无障碍
                                // 读原标签不读箭头字形。
                                val label = text.text?.toString().orEmpty()
                                text.contentDescription = label
                                text.text = "$label ▾"
                            }
                            return view
                        }
                    }.apply {
                        setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
                    }
                    spinner.setSelection(spinnerPosition(current))
                } finally {
                    suppressSelection = false
                }
            }

            private fun revertSpinner(cat: ServiceMap.Category, spinner: Spinner) {
                // 弹窗取消回调可能在 fragment detach 后到（锚点
                // detach 触发 dismiss），此时刷新会碰已毁页面。
                if (!isAdded) return
                refreshSpinner(cat, spinner, targets[cat.id])
            }

            private fun setupSpinner(cat: ServiceMap.Category, spinner: Spinner) {
                // 下拉改玻璃菜单（2026-12-21，同 SimpleMenuPreference）：
                // 拦截触摸不弹 Spinner 系统白框，选中走同一套
                // applyTarget/pick 逻辑，存值与档位不变。
                // 注意：Spinner 是 AdapterView，setOnClickListener
                // 直接抛 RuntimeException（265 点路由页崩溃）——
                // 无障碍点击走 AccessibilityDelegate 拦截 ACTION_CLICK，
                // 键盘确认键走 OnKeyListener，都不挂 click listener。
                // 292：箭头已进胶囊内（getView 带 ▾），Spinner
                // 自带下拉箭头背景去掉免双箭头；左右各留 3dp
                // 给锚点高亮光晕，胶囊贴右缘一体显示。
                spinner.background = null
                val halo = (3 * spinner.resources.displayMetrics.density)
                    .toInt()
                spinner.setPadding(halo, 0, halo, 0)
                spinner.setOnTouchListener { view, event ->
                    if (event.action == MotionEvent.ACTION_UP) {
                        showTargetMenu(cat, spinner)
                    }
                    true
                }
                spinner.accessibilityDelegate = object : View.AccessibilityDelegate() {
                    override fun performAccessibilityAction(
                        host: View, action: Int, args: Bundle?
                    ): Boolean {
                        if (action == AccessibilityNodeInfo.ACTION_CLICK) {
                            showTargetMenu(cat, spinner)
                            return true
                        }
                        return super.performAccessibilityAction(host, action, args)
                    }
                }
                spinner.setOnKeyListener { _, keyCode, event ->
                    if (event.action == KeyEvent.ACTION_UP && keyCode in intArrayOf(
                            KeyEvent.KEYCODE_DPAD_CENTER,
                            KeyEvent.KEYCODE_ENTER,
                            KeyEvent.KEYCODE_NUMPAD_ENTER,
                            KeyEvent.KEYCODE_SPACE,
                        )
                    ) {
                        showTargetMenu(cat, spinner)
                        true
                    } else {
                        false
                    }
                }
                spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                    override fun onItemSelected(
                        parent: AdapterView<*>?, view: View?, position: Int, id: Long
                    ) {
                        if (suppressSelection) return
                        // 吃掉程序化拨动带来的那一次回调（见 pendingSelection）；
                        // 位置对不上说明是用户真点了别的档，正常走。
                        if (pendingSelection.remove(cat.id)?.first == position) return
                        val current = targets[cat.id]
                        // 分组…/节点…两档每次都要弹选择器：当前已是某分组时，
                        // 再点“分组：xxx”也得能换到另一个分组，同位跳过会把路堵死。
                        if (position == spinnerPosition(current) && position < 4) return
                        when (position) {
                            0 -> applyTarget(cat, null)
                            1 -> applyTarget(cat, 0L)
                            2 -> applyTarget(cat, -1L)
                            3 -> applyTarget(cat, -2L)
                            4 -> pickGroup(cat)
                            5 -> pickProfile(cat)
                        }
                    }

                    override fun onNothingSelected(parent: AdapterView<*>?) {}
                }
            }

            // 292：锚点高亮按选中胶囊子视图实际边界算内收，
            // 收短到胶囊同宽口径不伸长色块；每边外扩 3dp 成
            // 光晕（Spinner 左右 padding 正好留这 3dp）——
            // 同 bounds 会被实色胶囊全盖住、打开态等于没标示
            // （292 审查）。子视图还没布局时传 null 回默认
            // 四周 4dp。目标菜单与分组/节点选择器共用。
            private fun capsuleHighlightInsets(spinner: Spinner): IntArray? {
                val capsule = spinner.selectedView
                return capsule?.takeIf {
                    spinner.width > 0 && spinner.height > 0 &&
                        it.width > 0 && it.height > 0
                }?.let {
                    val halo = (3 * spinner.resources.displayMetrics.density)
                        .toInt()
                    // 长名字胶囊被 Spinner 裁边/外扩越界时内收钳到 0，
                    // 不传负值让高亮回退成长色块。
                    intArrayOf(
                        (it.left - halo).coerceAtLeast(0),
                        (it.top - halo).coerceAtLeast(0),
                        (spinner.width - it.right - halo).coerceAtLeast(0),
                        (spinner.height - it.bottom - halo).coerceAtLeast(0),
                    )
                }
            }

            private fun showTargetMenu(cat: ServiceMap.Category, spinner: Spinner) {
                if (!isAdded) return
                val current = targets[cat.id]
                val highlightInsets = capsuleHighlightInsets(spinner)
                showGlassChoiceMenu(
                    spinner,
                    spinnerItems(cat, current),
                    spinnerPosition(current),
                    anchorHighlightInsets = highlightInsets,
                ) { position ->
                    // 分组…/节点…两档每次都要弹选择器（同原
                    // onItemSelected 口径）：同位也放行换组/换节点。
                    if (position == spinnerPosition(targets[cat.id]) && position < 4) {
                        return@showGlassChoiceMenu
                    }
                    // 新选择作废在途的旧选择器回调（选节点加载中
                    // 又改选直连，旧弹窗不许再弹回来）。
                    if (position < 4) pickerGuard.invalidate()
                    when (position) {
                        0 -> applyTarget(cat, null)
                        1 -> applyTarget(cat, 0L)
                        2 -> applyTarget(cat, -1L)
                        3 -> applyTarget(cat, -2L)
                        4 -> pickGroup(cat)
                        5 -> pickProfile(cat)
                    }
                }
            }

            private fun applyTarget(cat: ServiceMap.Category, target: Long?) {
                // I1：同一分类已有操作在跑时不静默吞掉这次选择：
                // 记为排队最新值，当前跑完接着应用（连改多次只
                // 跑最后一次）；标志在主线程增减。
                if (!applyInFlight.add(cat.id)) {
                    applyPendingLatest[cat.id] = target
                    return
                }
                runOnDefaultDispatcher {
                    // G4：setFamilyTarget 中途抛异常也要走 revertSpinner，
                    // 不能让异常穿出 GlobalScope。
                    val ok = try {
                        ServiceMap.setFamilyTarget(cat.id, target)
                    } catch (e: Throwable) {
                        Logs.e(e)
                        false
                    }
                    // G2：成功时把新目标的显示名在后台一并读好（含 236
                    // 空分组标记——选了个空分组也要当场显 ⚠ 已空）。
                    val (name, groupEmpty) = if (ok) {
                        try {
                            target?.let {
                                resolveTargetLabel(ServiceMap.targetOf(it))
                            } ?: (null to false)
                        } catch (e: Exception) {
                            Logs.e(e)
                            null to false
                        }
                    } else null to false
                    onMainDispatcher {
                        applyInFlight.remove(cat.id)
                        // 跑的过程中排队的最新选择：与刚应用的不同
                        // 就接着跑，相同直接清掉不重复应用。
                        val hasPending = applyPendingLatest.containsKey(cat.id)
                        val pending = applyPendingLatest.remove(cat.id)
                        // 数据侧状态先记下（detach 时也记，页面回来
                        // refresh 前 targets 不留旧值）。
                        if (ok) targets[cat.id] = target
                        if (!isAdded) {
                            // L1：detach 只跳过 UI 刷新，排队选择
                            // 的数据侧照常应用，不静默丢弃用户
                            // 最后一次选择（needReload 提示随 UI
                            // 一起跳过，下次连接自然生效）。
                            if (shouldApplyPendingSelection(
                                    hasPending, pending, target
                                )
                            ) {
                                applyTarget(cat, pending)
                            }
                            return@onMainDispatcher
                        }
                        if (ok) {
                            // 新目标是分组/节点时记下刚读到的名字（读不到就
                            // 不记，spinnerItems 会显示通用档位，不谎报已删除）。
                            when (target?.let { ServiceMap.targetOf(it) }) {
                                is ServiceMap.Target.Group,
                                is ServiceMap.Target.Profile -> {
                                    if (name != null) {
                                        targetNames[cat.id] = name
                                        if (groupEmpty) {
                                            targetGroupEmpty.add(cat.id)
                                        } else {
                                            targetGroupEmpty.remove(cat.id)
                                        }
                                    } else {
                                        targetNames.remove(cat.id)
                                        targetGroupEmpty.remove(cat.id)
                                    }
                                }
                                else -> {
                                    targetNames.remove(cat.id)
                                    targetGroupEmpty.remove(cat.id)
                                }
                            }
                            rowSpinners[cat.id]?.let { refreshSpinner(cat, it, target) }
                            refreshSummary()
                            needReload()
                        } else if (!shouldApplyPendingSelection(
                                hasPending, pending, target
                            )
                        ) {
                            // G3：失败提示用 application context，不拿已毁
                            // 页面的 activity 引用。已有排队的新选择时
                            // 不弹旧失败、不拨回，直接跑新选择。
                            Toast.makeText(
                                app,
                                R.string.service_map_download_failed,
                                Toast.LENGTH_SHORT
                            ).show()
                            rowSpinners[cat.id]?.let { revertSpinner(cat, it) }
                        }
                        if (shouldApplyPendingSelection(
                                hasPending, pending, target
                            )
                        ) {
                            applyTarget(cat, pending)
                        }
                    }
                }
            }

            // 295：选分组/选节点都走磨砂弹窗，不再平铺对话框；
            // 选节点先按分组归拢（组名 · 个数 ›），点分组再看
            // 组内节点。取消把胶囊拨回原目标。
            private fun pickGroup(cat: ServiceMap.Category) {
                val spinner = rowSpinners[cat.id] ?: return
                val token = pickerGuard.next()
                runOnDefaultDispatcher {
                    val groups = RiftDatabase.groupDao.allGroups()
                    onMainDispatcher {
                        if (!isAdded || !pickerGuard.isCurrent(token)) {
                            return@onMainDispatcher
                        }
                        if (groups.isEmpty()) {
                            Toast.makeText(
                                activity, R.string.route_group_none, Toast.LENGTH_SHORT
                            ).show()
                            revertSpinner(cat, spinner)
                            return@onMainDispatcher
                        }
                        val currentGroupId = targets[cat.id]
                            ?.let { outboundGroupId(it) }
                        showGlassChoiceMenu(
                            spinner,
                            groups.map { it.displayName() },
                            groups.indexOfFirst { it.id == currentGroupId },
                            header = getString(R.string.route_group_pick),
                            anchorHighlightInsets =
                                capsuleHighlightInsets(spinner),
                            onDismiss = { revertSpinner(cat, spinner) },
                        ) { which ->
                            applyTarget(cat, groupOutboundId(groups[which].id))
                        }
                    }
                }
            }

            private fun pickProfile(cat: ServiceMap.Category) {
                val spinner = rowSpinners[cat.id] ?: return
                val token = pickerGuard.next()
                runOnDefaultDispatcher {
                    val profiles = ServiceMap.eligibleProfiles()
                        .sortedWith(compareBy({ it.groupId }, { it.userOrder }))
                    val groups = RiftDatabase.groupDao.allGroups()
                    // 同名副标题素材在后台读好（协议·地址），
                    // 主线程只组装弹窗。
                    val subtitles = profiles.associate { profile ->
                        profile.id to runCatching {
                            if (profile.type ==
                                light.rift.database.ProxyEntity.TYPE_CHAIN
                            ) {
                                profile.displayType()
                            } else {
                                "${profile.displayType()} · " +
                                    profile.displayAddress()
                            }
                        }.getOrDefault("")
                    }
                    onMainDispatcher {
                        if (!isAdded || !pickerGuard.isCurrent(token)) {
                            return@onMainDispatcher
                        }
                        if (profiles.isEmpty()) {
                            Toast.makeText(
                                activity, R.string.service_map_profile_none, Toast.LENGTH_SHORT
                            ).show()
                            revertSpinner(cat, spinner)
                            return@onMainDispatcher
                        }
                        val grouped = groupProfilesForPicker(
                            groups.map { it.id to it.displayName() },
                            profiles.map {
                                Triple(it.id, it.groupId, it.displayName())
                            },
                            getString(R.string.group_default),
                            subtitles,
                        )
                        val current = targets[cat.id]
                        val selectedId = current?.takeIf {
                            it > 0 && outboundGroupId(it) == null
                        }
                        showGlassGroupedProfileMenu(
                            spinner,
                            getString(R.string.service_map_profile_pick),
                            grouped,
                            selectedId,
                            anchorHighlightInsets =
                                capsuleHighlightInsets(spinner),
                            onDismiss = { revertSpinner(cat, spinner) },
                        ) { id -> applyTarget(cat, id) }
                    }
                }
            }
        }

        inner class RouteWarningHolder(binding: LayoutEmptyRouteBinding) : RecyclerView.ViewHolder(binding.root) {
            fun bind() {
                // 纯警告卡，不跳转：仓库首页没有对应说明，点了像点错。
                itemView.setOnClickListener(null)
                itemView.isClickable = false
                itemView.isFocusable = false
            }
        }

        inner class RuleHolder(binding: LayoutRouteItemBinding) : RecyclerView.ViewHolder(binding.root) {

            lateinit var rule: RuleEntity
            val profileName = binding.profileName
            val profileType = binding.profileType
            val routeOutbound = binding.routeOutbound
            val editButton = binding.edit
            val shareLayout = binding.share
            val enableSwitch = binding.enable

            fun bind(ruleEntity: RuleEntity) {
                rule = ruleEntity
                profileName.text = rule.displayName()
                profileType.text = rule.mkSummary()
                profileType.isVisible = profileType.text.isNotEmpty()
                // 236：失效规则行加警告标记——「节点已删除」与正常
                // 行同色同形容易漏看。⚠ 前缀 + 红色出口文字；
                // Holder 复用，正常行必须把颜色写回默认。
                val stale = rule.isOutboundStale()
                routeOutbound.text =
                    if (stale) "⚠ ${rule.displayOutbound()}"
                    else rule.displayOutbound()
                // 284 设计图动作词胶囊三色：屏蔽淡红、绕过灰、代理/节点琥珀；
                // 失效行红字红底。回收复用每绑必写全。
                val (pillBg, pillText) = when {
                    stale -> R.drawable.bg_state_pill_danger to R.color.color_rift_danger
                    rule.outbound == -2L ->
                        R.drawable.bg_state_pill_danger to R.color.color_rift_danger
                    rule.outbound == -1L ->
                        R.drawable.bg_grey_pill to R.color.color_rift_secondary_text
                    else ->
                        R.drawable.bg_caramel_light_pill to
                            R.color.color_rift_button_light_text
                }
                routeOutbound.setBackgroundResource(pillBg)
                routeOutbound.setTextColor(
                    androidx.core.content.ContextCompat.getColor(
                        itemView.context, pillText
                    )
                )
                itemView.setOnClickListener {
                    enableSwitch.performClick()
                }
                enableSwitch.isChecked = rule.enabled
                enableSwitch.setOnCheckedChangeListener { _, isChecked ->
                    runOnDefaultDispatcher {
                        rule.enabled = isChecked
                        RiftDatabase.rulesDao.updateRule(rule)
                        onMainDispatcher {
                            needReload()
                        }
                    }
                }
                editButton.setOnClickListener {
                    startActivity(Intent(it.context, RouteSettingsActivity::class.java).apply {
                        putExtra(RouteSettingsActivity.EXTRA_ROUTE_ID, rule.id)
                    })
                }
            }
        }

    }

    // 域名校验：至少两段（label.label），每段 1-63 个 ASCII 字母/数字/连字符，
    // 首尾不能是连字符。带 scheme、带路径、带空格、连续点的一律不合法。
    private fun isValidDomain(s: String): Boolean {
        if (s.contains("://") || s.contains('/') || s.contains(' ') || s.contains("..")) return false
        val labels = s.split(".")
        if (labels.size < 2) return false
        return labels.all { label ->
            label.isNotEmpty() && label.length <= 63 &&
                label.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' } &&
                !label.startsWith('-') && !label.endsWith('-')
        }
    }

}
