package light.rift.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.format.Formatter
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.widget.Toolbar
import androidx.core.view.*
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import light.rift.GroupType
import light.rift.R
import light.rift.RiftApp
import light.rift.database.*
import light.rift.databinding.LayoutGroupItemBinding
import light.rift.fmt.toUniversalLink
import light.rift.group.GroupUpdater
import light.rift.ktx.*
import light.rift.widget.ListListener
import light.rift.widget.QRCodeDialog
import light.rift.widget.UndoSnackbarManager
import kotlinx.coroutines.delay
import light.rift.core.utils.Util
import light.rift.core.utils.toBytesString
import java.lang.NumberFormatException
import java.util.*


/** 284 设计图分组分类图标：订阅云朵、链式链接、中转双向箭头、自建服务器。
 * 分类按组类型与名字关键词（链式优先于中转），认不出归自建。 */
internal enum class GroupCategory { RELAY, CHAIN, SELF, SUBSCRIPTION }

internal fun groupCategory(name: String, isSubscription: Boolean): GroupCategory {
    if (isSubscription) return GroupCategory.SUBSCRIPTION
    val n = name.lowercase()
    return when {
        "链式" in n || "chain" in n -> GroupCategory.CHAIN
        "中转" in n || "relay" in n || "transit" in n -> GroupCategory.RELAY
        else -> GroupCategory.SELF
    }
}

/** 284：订阅流量进度（千分比），总量未知返回 null 不画条。 */
internal fun trafficProgressPermille(used: Long, total: Long): Int? {
    if (total <= 0L || used < 0L) return null
    return (used.coerceAtMost(total).toDouble() / total * 1000).toInt()
}

/**
 * SIP008/Open Online Config 形态：只有已用与剩余两个数，
 * 剩余 <= 0 是「未知/不限量」而非「已用完」——按总量 =
 * 已用 + 剩余算会画出满格，冒充流量耗尽。剩余未知不画条。
 */
internal fun trafficProgressPermilleWithRemaining(
    used: Long,
    remaining: Long,
): Int? {
    if (remaining <= 0L) return null
    return trafficProgressPermille(used, used + remaining)
}

class GroupFragment : ToolbarFragment(R.layout.layout_group),
    Toolbar.OnMenuItemClickListener {

    lateinit var activity: MainActivity
    lateinit var groupListView: RecyclerView
    lateinit var layoutManager: LinearLayoutManager
    lateinit var groupAdapter: GroupAdapter
    lateinit var undoManager: UndoSnackbarManager<ProxyGroup>

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        activity = requireActivity() as MainActivity

        ViewCompat.setOnApplyWindowInsetsListener(view, ListListener)
        toolbar.setTitle(R.string.menu_group)
        toolbar.inflateMenu(R.menu.add_group_menu)
        toolbar.setOnMenuItemClickListener(this)

        groupListView = view.findViewById(R.id.group_list)
        layoutManager = FixedLinearLayoutManager(groupListView)
        groupListView.layoutManager = layoutManager
        groupAdapter = GroupAdapter()
        GroupManager.addListener(groupAdapter)
        groupListView.adapter = groupAdapter

        undoManager = UndoSnackbarManager(activity, groupAdapter)

        ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN, ItemTouchHelper.START
        ) {
            override fun getSwipeDirs(
                recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder
            ): Int {
                val proxyGroup = (viewHolder as GroupHolder).proxyGroup
                if (proxyGroup.ungrouped || proxyGroup.id in GroupUpdater.updating) {
                    return 0
                }
                return super.getSwipeDirs(recyclerView, viewHolder)
            }

            override fun getDragDirs(
                recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder
            ): Int {
                val proxyGroup = (viewHolder as GroupHolder).proxyGroup
                if (proxyGroup.ungrouped || proxyGroup.id in GroupUpdater.updating) {
                    return 0
                }
                return super.getDragDirs(recyclerView, viewHolder)
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
                val index = viewHolder.bindingAdapterPosition
                groupAdapter.remove(index)
                undoManager.remove(index to (viewHolder as GroupHolder).proxyGroup)
            }

            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder,
            ): Boolean {
                groupAdapter.move(viewHolder.bindingAdapterPosition, target.bindingAdapterPosition)
                return true
            }

            override fun clearView(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
            ) {
                super.clearView(recyclerView, viewHolder)
                groupAdapter.commitMove()
            }
        }).attachToRecyclerView(groupListView)

    }

    override fun onMenuItemClick(item: MenuItem): Boolean {
        when (item.itemId) {
            // ⋮ 溢出换 GlassMenu 磨砂（2026-12-21 夜批②）。
            R.id.action_glass_overflow -> toolbar.showGlassOverflowMenu(
                listOf(R.id.action_clean_dead_subscriptions)
            ) { onMenuItemClick(it) }
            R.id.action_new_group -> {
                startActivity(Intent(context, GroupSettingsActivity::class.java))
            }

            R.id.action_update_all -> {
                RiftAlertDialogBuilder(requireContext()).setTitle(R.string.confirm)
                    .setMessage(R.string.update_all_subscription)
                    .setPositiveButton(R.string.yes) { _, _ ->
                        RiftDatabase.groupDao.allGroups()
                            .filter { it.type == GroupType.SUBSCRIPTION }
                            .forEach {
                                GroupUpdater.startUpdate(it, true)
                            }
                    }
                    .setNegativeButton(R.string.no, null)
                    .show()
            }

            R.id.action_clean_dead_subscriptions -> {
                cleanDeadSubscriptions()
            }
        }
        return true
    }

    /** A3：批量清理失效订阅。失效 = 订阅组里一个节点都没了（且至少更新过一次，
     * 排除从未更新过的新订阅与正在更新的组），或已过期。先列清单复核勾选再删，
     * 删组走 GroupManager.deleteGroup（同事务删组内节点、清动态 key）。 */
    private fun cleanDeadSubscriptions() {
        runOnDefaultDispatcher {
            val nowSec = System.currentTimeMillis() / 1000
            val dead = RiftDatabase.groupDao.allGroups()
                .filter { it.type == GroupType.SUBSCRIPTION }
                .filter { it.id !in GroupUpdater.updating }
                .mapNotNull { group ->
                    val subscription = group.subscription ?: return@mapNotNull null
                    val empty = RiftDatabase.proxyDao.countByGroup(group.id) == 0L &&
                        subscription.lastUpdated > 0
                    val expired = (subscription.expiryDate > 0 &&
                        subscription.expiryDate < nowSec) ||
                        userinfoExpire(subscription.subscriptionUserinfo)
                            ?.let { it < nowSec } == true
                    if (!empty && !expired) return@mapNotNull null
                    val reasons = buildList {
                        if (empty) add(app.getString(R.string.dead_subscription_no_nodes))
                        if (expired) add(app.getString(R.string.dead_subscription_expired))
                    }
                    group to "${group.displayName()} (${reasons.joinToString(", ")})"
                }
            onMainDispatcher {
                if (dead.isEmpty()) {
                    snackbar(getString(R.string.no_dead_subscriptions)).show()
                    return@onMainDispatcher
                }
                val checked = BooleanArray(dead.size) { true }
                RiftAlertDialogBuilder(requireContext())
                    .setTitle(R.string.clean_dead_subscriptions_title)
                    .setMultiChoiceItems(
                        dead.map { it.second }.toTypedArray(), checked
                    ) { _, which, isChecked -> checked[which] = isChecked }
                    .setPositiveButton(R.string.delete) { _, _ ->
                        val selected = dead.filterIndexed { index, _ -> checked[index] }
                            .map { it.first }
                        if (selected.isEmpty()) return@setPositiveButton
                        runOnDefaultDispatcher {
                            GroupManager.deleteGroup(selected)
                            groupAdapter.reload()
                        }
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }
    }

    /** subscription-userinfo 里的 expire= 秒数（与 GroupHolder 展示用的同一字段）。 */
    private fun userinfoExpire(userinfo: String): Long? {
        if (userinfo.isBlank()) return null
        return "expire=([0-9]+)".toRegex().find(userinfo)
            ?.groupValues?.getOrNull(1)?.toLongOrNull()
    }

    private lateinit var selectedGroup: ProxyGroup

    private val exportProfiles =
        registerForActivityResult(ActivityResultContracts.CreateDocument()) { data ->
            if (data != null) {
                runOnDefaultDispatcher {
                    try {
                        val profiles = RiftDatabase.proxyDao.getByGroup(selectedGroup.id)
                        // 非法 host/端口导出抛 IllegalArgumentException：
                        // 单个坏节点只跳过它自己，不拖垮整组，并计数明示。
                        var skipped = 0
                        var dropped = 0
                        val links = profiles.mapNotNull { profile ->
                            try {
                                val link = profile.toStdLink(compact = true)
                                if (profile.haveStandardLink() &&
                                    profile.standardLinkDroppedFields()
                                        .isNotEmpty()
                                ) dropped++
                                link
                            } catch (e: Exception) {
                                Logs.w(e)
                                skipped++
                                null
                            }
                        }
                        // 整组全坏（links 空）不写空文件：不打开
                        // 输出流截断用户选中的已有文件，只报导出
                        // 失败（下方 links.isEmpty() 分支）。
                        if (links.isNotEmpty()) {
                            (requireActivity() as MainActivity).contentResolver
                                .openOutputStream(data)!!.bufferedWriter().use {
                                    it.write(links.joinToString("\n"))
                                }
                        }
                        onMainDispatcher {
                            when {
                                links.isEmpty() -> snackbar(
                                    getString(R.string.export_link_invalid)
                                ).show()

                                dropped > 0 -> snackbar(
                                    getString(
                                        R.string.export_links_dropped,
                                        links.size, dropped
                                    )
                                ).show()

                                skipped > 0 -> snackbar(
                                    getString(
                                        R.string.export_links_partial, links.size, skipped
                                    )
                                ).show()

                                else -> snackbar(
                                    getString(R.string.action_export_msg)
                                ).show()
                            }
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

    inner class GroupAdapter : RecyclerView.Adapter<GroupHolder>(),
        GroupManager.Listener,
        UndoSnackbarManager.Interface<ProxyGroup> {

        val groupList = ArrayList<ProxyGroup>()

        suspend fun reload() {
            val groups = RiftDatabase.groupDao.allGroups().toMutableList()
            // 未分组种子组始终显示（即使 0 节点）：空时若藏起来就没有卡片，
            // 铅笔改名入口就够不着；-30 已放出铅笔，这里不再按空隐藏。
            groupList.clear()
            groupList.addAll(groups)
            groupListView.post {
                notifyDataSetChanged()
            }
        }

        init {
            setHasStableIds(true)

            runOnDefaultDispatcher {
                reload()
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): GroupHolder {
            return GroupHolder(LayoutGroupItemBinding.inflate(layoutInflater, parent, false))
        }

        override fun onBindViewHolder(holder: GroupHolder, position: Int) {
            holder.bind(groupList[position])
        }

        override fun getItemCount(): Int {
            return groupList.size
        }

        override fun getItemId(position: Int): Long {
            return groupList[position].id
        }

        private val updated = HashSet<ProxyGroup>()

        fun move(from: Int, to: Int) {
            val first = groupList[from]
            var previousOrder = first.userOrder
            val (step, range) = if (from < to) Pair(1, from until to) else Pair(
                -1, from downTo to + 1
            )
            for (i in range) {
                val next = groupList[i + step]
                val order = next.userOrder
                next.userOrder = previousOrder
                previousOrder = order
                groupList[i] = next
                updated.add(next)
            }
            first.userOrder = previousOrder
            groupList[to] = first
            updated.add(first)
            notifyItemMoved(from, to)
        }

        fun commitMove() = runOnDefaultDispatcher {
            updated.forEach { RiftDatabase.groupDao.updateGroup(it) }
            updated.clear()
        }

        fun remove(index: Int) {
            // 审核 #19：holder 位置可能已过期，越界忽略不崩。
            if (index !in groupList.indices) return
            groupList.removeAt(index)
            notifyItemRemoved(index)
        }

        override fun undo(actions: List<Pair<Int, ProxyGroup>>) {
            for ((index, item) in actions) {
                // 审核 #19：夹紧位置、已在列表里的不重复插。
                if (groupList.any { it.id == item.id }) continue
                val at = index.coerceIn(0, groupList.size)
                groupList.add(at, item)
                notifyItemInserted(at)
            }
        }

        override fun commit(actions: List<Pair<Int, ProxyGroup>>) {
            val groups = actions.map { it.second }
            runOnDefaultDispatcher {
                GroupManager.deleteGroup(groups)
                reload()
            }
        }

        override suspend fun groupAdd(group: ProxyGroup) {
            groupList.add(group)
            delay(300L)

            onMainDispatcher {
                undoManager.flush()
                // 审核 #19：300ms 内列表可能已增删，位置按 id 重算，
                // 不拿 size-1 猜（猜错 notify 打错行甚至越界）。
                val index = groupList.indexOfFirst { it.id == group.id }
                if (index >= 0) notifyItemInserted(index)

                if (group.type == GroupType.SUBSCRIPTION) {
                    GroupUpdater.startUpdate(group, true)
                }
            }
        }

        override suspend fun groupRemoved(groupId: Long) {
            onMainDispatcher {
                undoManager.flush()
                if (RiftDatabase.groupDao.allGroups().size <= 2) {
                    runOnDefaultDispatcher {
                        reload()
                    }
                } else {
                    // 审核 #19：index 在主线程回调里重算（193 模式）。
                    val index = groupList.indexOfFirst { it.id == groupId }
                    if (index >= 0) {
                        groupList.removeAt(index)
                        notifyItemRemoved(index)
                    }
                }
            }
        }

        override suspend fun groupUpdated(group: ProxyGroup) {
            if (groupList.none { it.id == group.id }) {
                reload()
                return
            }
            onMainDispatcher {
                undoManager.flush()
                // 审核 #19：index 与回写都在主线程回调里做，不拿
                // 排队前算好的位置写错行。
                val index = groupList.indexOfFirst { it.id == group.id }
                if (index >= 0) {
                    groupList[index] = group
                    notifyItemChanged(index)
                }
            }
        }

        override suspend fun groupUpdated(groupId: Long) {
            if (groupList.none { it.id == groupId }) {
                reload()
                return
            }
            onMainDispatcher {
                val index = groupList.indexOfFirst { it.id == groupId }
                if (index >= 0) notifyItemChanged(index)
            }
        }

    }

    override fun onDestroy() {
        if (::groupAdapter.isInitialized) {
            GroupManager.removeListener(groupAdapter)
        }

        super.onDestroy()

        if (!::undoManager.isInitialized) return
        undoManager.flush()
    }

    inner class GroupHolder(binding: LayoutGroupItemBinding) :
        RecyclerView.ViewHolder(binding.root) {

        lateinit var proxyGroup: ProxyGroup

        private fun openProviderUrl(url: String) {
            // 解析层已校验 http/https；这里再挡一层 scheme，
            // 防旁路被旧备份塞进异 scheme 后借点击注入。
            // 失败明示 Toast，不只记日志——点了没反应用户无从判断
            // 是链接坏了还是没点中。
            val uri = Uri.parse(url)
            if (uri.scheme != "http" && uri.scheme != "https") {
                Toast.makeText(
                    activity, R.string.subscription_provider_open_failed,
                    Toast.LENGTH_SHORT,
                ).show()
                return
            }
            try {
                activity.startActivity(Intent(Intent.ACTION_VIEW, uri))
            } catch (e: Exception) {
                Logs.w(e)
                Toast.makeText(
                    activity, R.string.subscription_provider_open_failed,
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }

        val groupName = binding.groupName
        val groupStatus = binding.groupStatus
        val groupTraffic = binding.groupTraffic
        val groupTrafficProgress = binding.groupTrafficProgress
        val groupCategoryIcon = binding.groupCategoryIcon
        val groupProvider = binding.groupProvider
        val groupPlanName = binding.groupPlanName
        val groupProviderWeb = binding.groupProviderWeb
        val groupProviderSupport = binding.groupProviderSupport
        val groupUser = binding.groupUser
        val editButton = binding.edit
        val optionsButton = binding.options
        val updateButton = binding.groupUpdate
        val subscriptionUpdateProgress = binding.subscriptionUpdateProgress

        private fun handleGroupAction(itemId: Int): Boolean {

            fun export(link: String) {
                val success = RiftApp.trySetPrimaryClip(link)
                activity.snackbar(if (success) R.string.action_export_msg else R.string.action_export_err)
                    .show()
            }

            when (itemId) {
                R.id.action_universal_qr -> {
                    QRCodeDialog(
                        proxyGroup.toUniversalLink(), proxyGroup.displayName()
                    ).showAllowingStateLoss(parentFragmentManager)
                }

                R.id.action_universal_clipboard -> {
                    export(proxyGroup.toUniversalLink())
                }

                R.id.action_export_clipboard -> {
                    runOnDefaultDispatcher {
                        val profiles = RiftDatabase.proxyDao.getByGroup(selectedGroup.id)
                        // 非法 host/端口导出抛 IllegalArgumentException：
                        // 单个坏节点只跳过它自己，不拖垮整组，并计数明示。
                        var skipped = 0
                        var dropped = 0
                        val links = profiles.mapNotNull { profile ->
                            try {
                                val link = profile.toStdLink(compact = true)
                                if (profile.haveStandardLink() &&
                                    profile.standardLinkDroppedFields()
                                        .isNotEmpty()
                                ) dropped++
                                link
                            } catch (e: Exception) {
                                Logs.w(e)
                                skipped++
                                null
                            }
                        }
                        onMainDispatcher {
                            when {
                                links.isEmpty() -> snackbar(
                                    getString(R.string.export_link_invalid)
                                ).show()

                                !RiftApp.trySetPrimaryClip(links.joinToString("\n")) ->
                                    snackbar(getString(R.string.action_export_err)).show()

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
                                    getString(
                                        R.string.export_links_partial, links.size, skipped
                                    )
                                ).show()

                                else -> snackbar(
                                    getString(R.string.copy_toast_msg)
                                ).show()
                            }
                        }
                    }
                }

                R.id.action_export_file -> {
                    startFilesForResult(exportProfiles, "profiles_${proxyGroup.displayName()}.txt")
                }

                R.id.action_clear -> {
                    RiftAlertDialogBuilder(requireContext()).setTitle(R.string.confirm)
                        .setMessage(R.string.clear_profiles_message)
                        .setPositiveButton(R.string.yes) { _, _ ->
                            runOnDefaultDispatcher {
                                GroupManager.clearGroup(proxyGroup.id)
                            }
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                }
            }

            return true
        }


        fun bind(group: ProxyGroup) {
            proxyGroup = group

            itemView.setOnClickListener { }

            // -30：未分组也可以改名（名字和未分组身份分开，改名只换显示）。
            editButton.isGone = false
            updateButton.isGone = proxyGroup.type != GroupType.SUBSCRIPTION
            groupName.text = proxyGroup.displayName()
            // 284 设计图分类图标；状态行普通组琥珀、订阅组灰。
            groupCategoryIcon.setImageResource(
                when (groupCategory(
                    proxyGroup.displayName(),
                    proxyGroup.type == GroupType.SUBSCRIPTION,
                )) {
                    GroupCategory.RELAY -> R.drawable.ic_baseline_swap_horiz_24
                    GroupCategory.CHAIN -> R.drawable.ic_baseline_link_24
                    GroupCategory.SELF -> R.drawable.ic_action_dns
                    GroupCategory.SUBSCRIPTION -> R.drawable.ic_baseline_cloud_24
                }
            )
            groupStatus.setTextColor(
                androidx.core.content.ContextCompat.getColor(
                    itemView.context,
                    if (proxyGroup.type == GroupType.SUBSCRIPTION) {
                        R.color.color_rift_secondary_text
                    } else {
                        R.color.color_rift_accent_dark
                    },
                )
            )

            editButton.setOnClickListener {
                startActivity(Intent(it.context, GroupSettingsActivity::class.java).apply {
                    putExtra(GroupSettingsActivity.EXTRA_GROUP_ID, group.id)
                })
            }

            updateButton.setOnClickListener {
                GroupUpdater.startUpdate(proxyGroup, true)
            }

            optionsButton.setOnClickListener { anchor ->
                selectedGroup = proxyGroup
                // 分组 ⋮ 玻璃菜单（2026-12-21 改玻璃、2026-12-30
                // 扁平化）：分享订阅/导出不再套子菜单，四项直达，
                // 点击仍回 handleGroupAction 原处理，行为不变。
                val ctx = anchor.context
                val items = mutableListOf<GlassMenuItem>()
                if (proxyGroup.type == GroupType.SUBSCRIPTION) {
                    items += GlassMenuItem(
                        R.id.action_universal_clipboard,
                        ctx.getString(R.string.copy_subscription_link),
                        R.drawable.ic_baseline_content_paste_24,
                    )
                    items += GlassMenuItem(
                        R.id.action_universal_qr,
                        ctx.getString(R.string.subscription_qr),
                        R.drawable.ic_image_camera_alt,
                    )
                }
                items += GlassMenuItem(
                    R.id.action_export_clipboard,
                    ctx.getString(R.string.export_links_clipboard),
                    R.drawable.ic_social_share,
                )
                items += GlassMenuItem(
                    R.id.action_export_file,
                    ctx.getString(R.string.export_links_file),
                    R.drawable.ic_action_description,
                )
                items += GlassMenuItem(
                    R.id.action_clear,
                    ctx.getString(R.string.clear_profiles),
                    R.drawable.ic_action_delete,
                )
                showGlassMenu(
                    anchor, listOf(GlassMenuSection(null, items)),
                    fillAlpha = 0xE6,
                    alignToAnchorEnd = true,
                ) { id -> handleGroupAction(id) }
            }

            if (proxyGroup.id in GroupUpdater.updating) {
                (groupName.parent as LinearLayout).apply {
                    setPadding(paddingLeft, dp2px(11), paddingRight, paddingBottom)
                }

                subscriptionUpdateProgress.isVisible = true

                if (!GroupUpdater.progress.containsKey(proxyGroup.id)) {
                    subscriptionUpdateProgress.isIndeterminate = true
                } else {
                    subscriptionUpdateProgress.isIndeterminate = false
                    GroupUpdater.progress[proxyGroup.id]?.let {
                        subscriptionUpdateProgress.max = it.max
                        subscriptionUpdateProgress.progress = it.progress
                    }
                }

                updateButton.isGone = true
                editButton.isGone = true
            } else {
                (groupName.parent as LinearLayout).apply {
                    setPadding(paddingLeft, dp2px(15), paddingRight, paddingBottom)
                }

                subscriptionUpdateProgress.isVisible = false
                updateButton.isGone = proxyGroup.type != GroupType.SUBSCRIPTION
                editButton.isGone = false
            }

            val subscription = proxyGroup.subscription
            var trafficPermille: Int? = null
            if (subscription != null && subscription.bytesUsed > 0L) { // SIP008 & Open Online Config
                trafficPermille = trafficProgressPermilleWithRemaining(
                    subscription.bytesUsed,
                    subscription.bytesRemaining,
                )
                groupTraffic.isVisible = true
                groupTraffic.text = if (subscription.bytesRemaining > 0L) {
                    app.getString(
                        R.string.subscription_traffic, Formatter.formatFileSize(
                            app, subscription.bytesUsed
                        ), Formatter.formatFileSize(
                            app, subscription.bytesRemaining
                        )
                    )
                } else {
                    app.getString(
                        R.string.subscription_used, Formatter.formatFileSize(
                            app, subscription.bytesUsed
                        )
                    )
                }
                groupStatus.setPadding(0)
            } else if (subscription != null && !subscription.subscriptionUserinfo.isNullOrBlank()) { // Raw
                var text = ""

                fun get(regex: String): String? {
                    return regex.toRegex().findAll(subscription.subscriptionUserinfo).mapNotNull {
                        if (it.groupValues.size > 1) it.groupValues[1] else null
                    }.firstOrNull()
                }

                try {
                    var used: Long = 0
                    get("upload=([0-9]+)")?.apply {
                        used += toLong()
                    }
                    get("download=([0-9]+)")?.apply {
                        used += toLong()
                    }
                    val total = get("total=([0-9]+)")?.toLong() ?: 0
                    trafficPermille = trafficProgressPermille(used, total)
                    val remain = total - used
                    if (used > 0 || total > 0) {
                        text += if (remain > 0) {
                            getString(
                                R.string.subscription_traffic,
                                used.toBytesString(),
                                remain.toBytesString()
                            )
                        } else {
                            getString(R.string.subscription_used, used.toBytesString())
                        }
                    }
                    get("expire=([0-9]+)")?.apply {
                        text += "\n"
                        text += getString(
                            R.string.subscription_expire,
                            Util.timeStamp2Text(this.toLong() * 1000)
                        )
                    }
                } catch (_: NumberFormatException) {
                    // ignore
                }

                if (text.isNotEmpty()) {
                    groupTraffic.isVisible = true
                    groupTraffic.text = text
                    groupStatus.setPadding(0)
                } else {
                    groupTraffic.isVisible = false
                    trafficPermille = null
                }
            } else {
                groupTraffic.isVisible = false
                groupStatus.setPadding(0, 0, 0, dp2px(4))
            }

            // 284：细进度条只在总量已知时画；回收复用先藏再显。
            groupTrafficProgress.isVisible = trafficPermille != null &&
                groupTraffic.isVisible
            trafficPermille?.let { groupTrafficProgress.progress = it }

            groupUser.text = subscription?.username ?: ""

            // 250：服务商入口（响应头解析存旁路）。有才显示，
            // 点开浏览器；链接已在解析层校验 http/https。
            val provider = if (proxyGroup.type == GroupType.SUBSCRIPTION) {
                SubscriptionExtras.providerInfo(proxyGroup.id)
            } else {
                SubscriptionExtras.ProviderInfo()
            }
            groupProvider.isVisible = !provider.isEmpty ||
                proxyGroup.type == GroupType.SUBSCRIPTION
            groupPlanName.isVisible = provider.planName != null
            groupPlanName.text = provider.planName ?: ""
            groupProviderWeb.isVisible = provider.webPageUrl != null
            groupProviderSupport.isVisible = provider.supportUrl != null
            groupProviderWeb.setOnClickListener {
                provider.webPageUrl?.let { openProviderUrl(it) }
            }
            groupProviderSupport.setOnClickListener {
                provider.supportUrl?.let { openProviderUrl(it) }
            }

            runOnDefaultDispatcher {
                val size = RiftDatabase.proxyDao.countByGroup(group.id)
                onMainDispatcher {
                    // 回收复用守卫：迟到回调不写到别的组卡上。
                    if (proxyGroup.id != group.id) return@onMainDispatcher
                    @Suppress("DEPRECATION") when (group.type) {
                        GroupType.BASIC -> {
                            if (size == 0L) {
                                groupStatus.setText(R.string.group_status_empty)
                            } else {
                                groupStatus.text = getString(R.string.group_status_proxies, size)
                            }
                        }

                        GroupType.SUBSCRIPTION -> {
                            groupStatus.text = if (size == 0L) {
                                getString(R.string.group_status_empty_subscription)
                            } else {
                                val date = Date(group.subscription!!.lastUpdated * 1000L)
                                getString(
                                    R.string.group_status_proxies_subscription,
                                    size,
                                    "${date.month + 1} - ${date.date}"
                                )
                            }

                        }
                    }
                }

            }

        }
    }

}