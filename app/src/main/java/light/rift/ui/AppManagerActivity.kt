package light.rift.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.util.SparseBooleanArray
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.Filter
import android.widget.Filterable
import android.widget.LinearLayout
import android.widget.Toast
import androidx.annotation.UiThread
import androidx.core.util.contains
import androidx.core.util.set
import androidx.core.view.ViewCompat
import androidx.core.widget.addTextChangedListener
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DefaultItemAnimator
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.chip.Chip
import light.rift.ktx.dp2px
import light.rift.ktx.RiftAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.simplecityapps.recyclerview_fastscroll.views.FastScrollRecyclerView
import light.rift.BuildConfig
import light.rift.PROXY_APPS_FILE
import light.rift.ProxyAppPresets
import light.rift.parseProxyAppsFile
import light.rift.R
import light.rift.RiftApp
import light.rift.database.DataStore
import light.rift.databinding.LayoutAppsBinding
import light.rift.databinding.LayoutAppsItemBinding
import light.rift.ktx.Logs
import light.rift.ktx.app
import light.rift.ktx.crossFadeFrom
import light.rift.ktx.onMainDispatcher
import light.rift.ktx.runOnDefaultDispatcher
import light.rift.utils.PackageCache
import light.rift.widget.ListListener
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import light.rift.Key
import light.rift.core.utils.NGUtil
import light.rift.database.ProxyEntity
import light.rift.database.RiftDatabase
import light.rift.fmt.outboundGroupId
import kotlin.coroutines.coroutineContext
import java.io.File

class AppManagerActivity : ThemedActivity() {
    companion object {
        @SuppressLint("StaticFieldLeak")
        private var instance: AppManagerActivity? = null
        /** Payload marking a row whose checkbox state changed. */
        private const val PAYLOAD_SELECTION = "switch"

        /** Payload marking a row whose recommendation line changed. */
        private const val PAYLOAD_RECOMMEND = "recommend"

        private val installedAppMap
            get() = PackageCache.installedPackages.toMutableMap().apply {
                remove(BuildConfig.APPLICATION_ID)
            }
    }

    private class ProxiedApp(
        private val pm: PackageManager, private val appInfo: ApplicationInfo,
        val packageName: String,
    ) {
        val name: CharSequence = appInfo.loadLabel(pm)    // cached: sorting reads it often
        val icon: Drawable get() = appInfo.loadIcon(pm)
        val uid get() = appInfo.uid
        val sys get() = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
    }

    private inner class AppViewHolder(val binding: LayoutAppsItemBinding) : RecyclerView.ViewHolder(
        binding.root
    ),
        View.OnClickListener {
        private lateinit var item: ProxiedApp

        init {
            binding.root.setOnClickListener(this)
        }

        fun bind(app: ProxiedApp) {
            item = app
            binding.itemicon.setImageDrawable(app.icon)
            binding.title.text = app.name
            binding.desc.text = "${app.packageName} (${app.uid})"
            binding.itemcheck.isChecked = isProxiedApp(app)
            bindRecommend(app)
        }

        // C1（-116）：推荐行只读内存 Map，不查库；快照没算好或仅代理模式下隐藏。
        private fun bindRecommend(app: ProxiedApp) {
            val text = recommendTexts[app.packageName]
            if (recommendVisible && text != null) {
                binding.recommend.visibility = View.VISIBLE
                binding.recommend.text = text
            } else {
                binding.recommend.visibility = View.GONE
                binding.recommend.text = ""
            }
        }

        fun handlePayload(payloads: List<String>) {
            if (payloads.contains(PAYLOAD_SELECTION)) binding.itemcheck.isChecked = isProxiedApp(item)
            if (payloads.contains(PAYLOAD_RECOMMEND)) bindRecommend(item)
        }

        override fun onClick(v: View?) {
            toggleProxied(item)
            refreshIndividual()
            // 勾选翻了，TUN 层进出变了，该行推荐文案要跟着变（纯内存重算，不查库）。
            refreshRecommendTexts(notify = false)

            appsAdapter.notifyItemRangeChanged(0, appsAdapter.itemCount, PAYLOAD_SELECTION)
            appsAdapter.notifyItemRangeChanged(0, appsAdapter.itemCount, PAYLOAD_RECOMMEND)
        }
    }

    private inner class AppsAdapter : RecyclerView.Adapter<AppViewHolder>(),
        Filterable,
        FastScrollRecyclerView.SectionedAdapter {
        var filteredApps = apps

        suspend fun reload() {
            PackageCache.reload()
            apps = sortApps(installedAppMap.mapNotNull { (packageName, packageInfo) ->
                coroutineContext[Job]!!.ensureActive()
                packageInfo.applicationInfo?.let { ProxiedApp(packageManager, it, packageName) }
            })
        }

        override fun onBindViewHolder(holder: AppViewHolder, position: Int) =
            holder.bind(filteredApps[position])

        override fun onBindViewHolder(holder: AppViewHolder, position: Int, payloads: List<Any>) {
            if (payloads.isNotEmpty()) {
                @Suppress("UNCHECKED_CAST") holder.handlePayload(payloads as List<String>)
                return
            }

            onBindViewHolder(holder, position)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): AppViewHolder =
            AppViewHolder(LayoutAppsItemBinding.inflate(layoutInflater, parent, false))

        override fun getItemCount(): Int = filteredApps.size

        private val filterImpl = object : Filter() {
            override fun performFiltering(constraint: CharSequence) = FilterResults().apply {
                var filteredApps = if (constraint.isEmpty()) apps else apps.filter {
                    it.name.contains(constraint, true) || it.packageName.contains(
                        constraint, true
                    ) || it.uid.toString().contains(constraint)
                }
                if (!sysApps) filteredApps = filteredApps.filter { !it.sys }
                count = filteredApps.size
                values = filteredApps
            }

            override fun publishResults(constraint: CharSequence, results: FilterResults) {
                @Suppress("UNCHECKED_CAST")
                filteredApps = results.values as List<ProxiedApp>
                notifyDataSetChanged()
            }
        }

        override fun getFilter(): Filter = filterImpl

        override fun getSectionName(position: Int): String {
            return filteredApps[position].name.firstOrNull()?.toString() ?: ""
        }

    }

    private val loading by lazy { findViewById<View>(R.id.loading) }

    private lateinit var binding: LayoutAppsBinding
    private val proxiedUids = SparseBooleanArray()
    private var loader: Job? = null
    private var apps = emptyList<ProxiedApp>()
    private val appsAdapter = AppsAdapter()
    private var sysApps = true

    // C1（-116）：推荐快照与每应用推荐文案（包名 -> 行文本），后台一次算好，
    // bind() 只读这份内存，绝不查库。快照本身只含 DB 只读结果；bypass /
    // routeMode / 各应用是否进隧道是易变输入，重算文案时现读。
    private var recommendSnapshot: AppRecommend.Snapshot? = null
    private var recommendTexts = emptyMap<String, String>()
    private var recommendVisible = false
    private var recommendJob: Job? = null
    private var appsLoaded = false

    /** Selected apps first, then by name. */
    private fun sortApps(list: List<ProxiedApp>): List<ProxiedApp> =
        list.sortedWith(compareBy({ !isProxiedApp(it) }, { it.name.toString() }))

    private fun toggleProxied(app: ProxiedApp) {
        if (isProxiedApp(app)) proxiedUids.delete(app.uid) else proxiedUids[app.uid] = true
    }

    /** Writes the current selection back to the stored package list. */
    private fun refreshIndividual() {
        DataStore.individual = apps.filter { isProxiedApp(it) }
            .joinToString("\n") { it.packageName }
    }

    private fun applyFilter() {
        appsAdapter.filter.filter(binding.search.text?.toString() ?: "")
    }

    private fun initProxiedUids(str: String = DataStore.individual) {
        proxiedUids.clear()
        val installed = installedAppMap
        for (line in str.lineSequence()) {
            val app = (installed[line] ?: continue)
            val uid = app.applicationInfo?.uid ?: continue
            proxiedUids[uid] = true
        }
    }

    private fun isProxiedApp(app: ProxiedApp) = proxiedUids[app.uid]

    // C1（-116）：该应用流量是否进 TUN。注意开关态在两模式下意思相反，
    // 必须以 DataStore.bypass 为分支条件，别写反：
    // - 绕过模式：individual 是直连表，勾上 = 直连 = 不进隧道；
    // - 代理模式：individual 是代理表，勾上 = 走代理 = 进隧道。
    private fun isInTunnel(app: ProxiedApp): Boolean =
        if (DataStore.bypass) !isProxiedApp(app) else isProxiedApp(app)

    // C1（-116）：后台一次算好推荐快照（组最优节点 + 每应用当前出口的
    // 输入：规则、分组默认节点），bind() 只读内存 Map。进页算一次
    // （loadApps 末尾），onResume 再算一次（切主节点 / 改规则后返回
    // 页面要更新；loadApps 只在 onCreate 跑）。
    // 仅代理模式（serviceMode != MODE_VPN）下按应用勾选本身不生效，
    // 推荐行直接隐藏，不查库。
    private fun computeRecommendationsAsync() {
        recommendJob?.cancel()
        recommendJob = lifecycleScope.launch {
            if (DataStore.serviceMode != Key.MODE_VPN) {
                recommendSnapshot = null
                recommendVisible = false
                // 已显示的推荐行要通知隐藏（例如设置里切到仅代理后返回本页）。
                refreshRecommendTexts()
                return@launch
            }
            val snapshot = withContext(Dispatchers.IO) { loadRecommendSnapshot() }
            if (snapshot == null) {
                // 读库失败：藏起旧推荐行，别留着过期文案。
                recommendSnapshot = null
                recommendVisible = false
                refreshRecommendTexts()
                return@launch
            }
            recommendSnapshot = snapshot
            recommendVisible = true
            refreshRecommendTexts()
        }
    }

    // C1（-116）：纯内存重算每应用推荐文案（快照 + 现读的 bypass /
    // routeMode / 勾选态），不查库。勾选、模式 chip、预设套用、反选 /
    // 清空 / 导入改了勾选态后调它，推荐行跟着变；notify 时只刷推荐行
    // payload，不重绑图标。
    private fun refreshRecommendTexts(notify: Boolean = true) {
        val snapshot = recommendSnapshot
        recommendTexts = if (snapshot == null || !recommendVisible) {
            emptyMap()
        } else {
            val bypass = DataStore.bypass
            val routeMode = DataStore.routeMode
            apps.associate { app ->
                app.packageName to AppRecommend.recommendationText(
                    app.packageName, isInTunnel(app), snapshot, bypass, routeMode
                ) { resId, args -> getString(resId, *args) }
            }
        }
        if (notify && appsAdapter.itemCount > 0) {
            appsAdapter.notifyItemRangeChanged(0, appsAdapter.itemCount, PAYLOAD_RECOMMEND)
        }
    }

    // C1（-116）：后台读库，拼推荐快照。规则顺序与 ConfigBuilder
    // orderedRules 一致（自定义在前、全家桶在后）；规则指向的节点与
    // 分组 selector 默认节点一次批量查回。PackageCache 在 loadApps 里
    // 已重载过，这里只 await 一下确保可用；规则按包名匹配（与
    // ConfigBuilder 的 package_name 同一路），不需要 uid 映射。
    // 坏实体（bean 为空导致 displayName 抛错）只跳过该节点，不丢整份快照。
    private fun loadRecommendSnapshot(): AppRecommend.Snapshot? {
        return try {
            PackageCache.awaitLoadSync()
            val group = DataStore.currentGroup()
            val entities = RiftDatabase.proxyDao.getByGroup(group.id)
            val nodes = entities.mapNotNull { it.toNodeInfoOrNull() }
            val mainNode = RiftDatabase.proxyDao.getById(DataStore.selectedProxy)
                ?.toNodeInfoOrNull()
            val enabledRules = RiftDatabase.rulesDao.enabledRules()
            val orderedRules =
                enabledRules.filter { it.family.isBlank() } +
                    enabledRules.filter { it.family.isNotBlank() }
            val resolvedRules = orderedRules.map { rule ->
                AppRecommend.ResolvedRule(
                    rule.packages,
                    when {
                        rule.outbound == 0L -> AppRecommend.RuleExit.ProxyMain
                        rule.outbound == -1L -> AppRecommend.RuleExit.Direct
                        rule.outbound == -2L -> AppRecommend.RuleExit.Blocked
                        outboundGroupId(rule.outbound) != null ->
                            AppRecommend.RuleExit.Group(outboundGroupId(rule.outbound)!!)
                        else -> AppRecommend.RuleExit.Node(rule.outbound)
                    },
                )
            }
            // 分组 selector 默认：groupPrimaryProfile，否则主节点、再否则组内首成员
            // （ConfigBuilder 建 selector 时的同一回落链；urltest 按 default 保守算）。
            val wantedIds = mutableSetOf<Long>()
            mainNode?.let { wantedIds += it.id }
            resolvedRules.forEach {
                if (it.exit is AppRecommend.RuleExit.Node) wantedIds += it.exit.nodeId
            }
            val groupDefaultNodeId = mutableMapOf<Long, Long>()
            resolvedRules.mapNotNull { (it.exit as? AppRecommend.RuleExit.Group)?.groupId }
                .distinct().forEach { groupId ->
                    val members = RiftDatabase.proxyDao.getByGroup(groupId)
                    val primary = DataStore.groupPrimaryProfile(groupId)
                    val defaultId = when {
                        primary != 0L && members.any { it.id == primary } -> primary
                        mainNode != null && members.any { it.id == mainNode.id } -> mainNode.id
                        members.isNotEmpty() -> members[0].id
                        else -> null
                    }
                    if (defaultId != null) {
                        groupDefaultNodeId[groupId] = defaultId
                        wantedIds += defaultId
                    }
                }
            val extraNodes = if (wantedIds.isEmpty()) emptyList()
            else RiftDatabase.proxyDao.getEntities(wantedIds.toList())
                .mapNotNull { it.toNodeInfoOrNull() }
            val nodeById = (nodes + extraNodes + listOfNotNull(mainNode))
                .associateBy { it.id }
            AppRecommend.Snapshot(
                groupId = group.id,
                nodes = nodes,
                recommended = AppRecommend.bestNode(nodes),
                mainNode = mainNode,
                nodeById = nodeById,
                groupDefaultNodeId = groupDefaultNodeId,
                rulesInOrder = resolvedRules,
            )
        } catch (e: Exception) {
            Logs.e(e)
            null
        }
    }

    private fun ProxyEntity.toNodeInfoOrNull(): AppRecommend.NodeInfo? = try {
        AppRecommend.NodeInfo(id, displayName(), status, ping, userOrder)
    } catch (_: Exception) {
        null
    }

    override fun onResume() {
        super.onResume()
        // C1：切主节点 / 改规则后返回页面要更新推荐；loadApps 只在 onCreate
        // 跑，所以这里重算一次。刚进页时 loadApps 还没跑完（appsLoaded 为
        // false），跳过——loadApps 末尾自会算一次，避免重复查库。
        if (appsLoaded) computeRecommendationsAsync()
    }

    @UiThread
    private fun loadApps() {
        loader?.cancel()
        loader = lifecycleScope.launchWhenCreated {
            loading.crossFadeFrom(binding.list)
            val adapter = binding.list.adapter as AppsAdapter
            try {
                withContext(Dispatchers.IO) { adapter.reload() }
            } finally {
                // Only now is `apps` populated; auto-select before this point
                // would persist an empty selection (M-9).
                binding.autoSelectProxyApps.isEnabled = true
            }
            adapter.filter.filter(binding.search.text?.toString() ?: "")
            setupPresetChips()
            appsLoaded = true
            computeRecommendationsAsync()
            if (apps.isEmpty()) {
                binding.list.visibility = View.GONE
                binding.appPlaceholder.root.crossFadeFrom(loading)
            } else {
                binding.list.crossFadeFrom(loading)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        binding = LayoutAppsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupToolbar()
        setupProxyMode()
        initProxiedUids()
        setupAppList()
        setupSearch()

        instance = this
        loadApps()
    }

    private fun setupToolbar() {
        binding.appPlaceholder.openSettings.setOnClickListener {
            openAppDetails()
        }

        setSupportActionBar(binding.toolbar)
        supportActionBar?.apply {
            setTitle(R.string.proxied_apps)
            setDisplayHomeAsUpEnabled(true)
            setHomeAsUpIndicator(R.drawable.ic_navigation_close)
        }
    }

    private fun setupProxyMode() {
        if (!DataStore.proxyApps) {
            DataStore.proxyApps = true
        }

        binding.bypassGroup.check(if (DataStore.bypass) R.id.appProxyModeBypass else R.id.appProxyModeOn)
        binding.bypassGroup.setOnCheckedChangeListener { _, checkedId ->
            when (checkedId) {
                R.id.appProxyModeDisable -> {
                    DataStore.proxyApps = false
                    finish()
                }

                R.id.appProxyModeOn -> {
                    DataStore.bypass = false
                    refreshRecommendTexts()
                }

                R.id.appProxyModeBypass -> {
                    DataStore.bypass = true
                    refreshRecommendTexts()
                }
            }
        }
        // Disabled until loadApps() finishes: tapping auto-select while `apps`
        // is still empty would wipe the stored selection (M-9).
        binding.autoSelectProxyApps.isEnabled = false
        binding.autoSelectProxyApps.setOnClickListener { selectProxyApp() }
    }

    private fun setupAppList() {
        binding.list.layoutManager = LinearLayoutManager(this, RecyclerView.VERTICAL, false)
        binding.list.itemAnimator = DefaultItemAnimator()
        binding.list.adapter = appsAdapter

        ViewCompat.setOnApplyWindowInsetsListener(binding.root, ListListener)
    }

    private fun setupSearch() {
        binding.search.addTextChangedListener {
            applyFilter()
        }

        binding.showSystemApps.isChecked = sysApps
        binding.showSystemApps.setOnCheckedChangeListener { _, isChecked ->
            sysApps = isChecked
            applyFilter()
        }
    }

    private fun openAppDetails() {
        val intent =
            Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = android.net.Uri.fromParts("package", packageName, null)
            }
        startActivity(intent)
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.per_app_proxy_menu, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.action_invert_selections -> {
                runOnDefaultDispatcher {
                    // Snapshot first: several apps can share one uid, and every
                    // row must flip against the state before the inversion.
                    val proxiedUidsOld = proxiedUids.clone()
                    for (app in apps) {
                        if (proxiedUidsOld.contains(app.uid)) {
                            proxiedUids.delete(app.uid)
                        } else {
                            proxiedUids[app.uid] = true
                        }
                    }
                    refreshIndividual()
                    apps = sortApps(apps)
                    onMainDispatcher {
                        applyFilter()
                        refreshRecommendTexts()
                    }
                }

                return true
            }

            R.id.action_clear_selections -> {
                runOnDefaultDispatcher {
                    proxiedUids.clear()
                    DataStore.individual = ""
                    apps = sortApps(apps)
                    onMainDispatcher {
                        applyFilter()
                        refreshRecommendTexts()
                    }
                }
            }

            R.id.action_export_clipboard -> {
                val success =
                    RiftApp.trySetPrimaryClip("${DataStore.bypass}\n${DataStore.individual}")
                Snackbar.make(
                    binding.list,
                    if (success) R.string.action_export_msg else R.string.action_export_err,
                    Snackbar.LENGTH_LONG
                ).show()
                return true
            }

            R.id.action_import_clipboard -> {
                val proxiedAppString =
                    RiftApp.clipboard.primaryClip?.getItemAt(0)?.text?.toString()
                if (!proxiedAppString.isNullOrEmpty()) {
                    val i = proxiedAppString.indexOf('\n')
                    try {
                        val (enabled, apps) = if (i < 0) {
                            proxiedAppString to ""
                        } else proxiedAppString.substring(
                            0, i
                        ) to proxiedAppString.substring(i + 1)
                        binding.bypassGroup.check(if (enabled.toBoolean()) R.id.appProxyModeBypass else R.id.appProxyModeOn)
                        DataStore.individual = apps
                        Snackbar.make(
                            binding.list, R.string.action_import_msg, Snackbar.LENGTH_LONG
                        ).show()
                        initProxiedUids(apps)
                        // Re-sort like invert/clear do, so imported selections
                        // move to the top (L-11). `apps` here is the imported
                        // package list; the field is `this.apps`.
                        this.apps = sortApps(this.apps)
                        applyFilter()
                        refreshRecommendTexts()
                        return true
                    } catch (_: IllegalArgumentException) {
                    }
                }
                Snackbar.make(binding.list, R.string.action_import_err, Snackbar.LENGTH_LONG).show()
            }
        }
        return super.onOptionsItemSelected(item)
    }

    // -115 A6：分类快捷勾选 chip 行。数据源与自动选择弹窗同一份
    // loadPresetFile()，排头“全部常用”= 全表并集，其余每分类一个 chip，
    // 分类名直接取文件里的分类名。只建本机 ≥1 个已装应用的分类；
    // 预设文件为空（master 为空，与 selectProxyApp 的 return 条件一致）
    // 或应用列表还没加载出来（apps 为空）时整行隐藏。点 chip 直接走
    // 现成的 applyAutoSelection()（代理只加不减、绕过补集，不重写语义），
    // 提示也沿用它已有的（0 → 无需调整，>0 → 已调整 N 个应用）。
    // 单向勾选：再点不取消，取消走单行点选或菜单清空。
    // 在 loadApps() 完成之后建：这时 PackageCache 刚重载过，过滤用的是
    // 最新已装表；reload 抛错导致 apps 为空时也不会误建。
    private fun setupPresetChips() {
        binding.presetChips.removeAllViews()
        if (apps.isEmpty()) {
            binding.presetChipScroll.visibility = View.GONE
            return
        }
        val presets = loadPresetFile()
        if (presets.master.isEmpty()) {
            binding.presetChipScroll.visibility = View.GONE
            return
        }
        val installed = installedAppMap
        val entries = listOf(getString(R.string.proxy_preset_all) to presets.master) +
            presets.categories.map { (name, packages) -> name to packages.toSet() }
        var shown = 0
        for ((label, packages) in entries) {
            if (packages.none { it in installed }) continue
            val chip = Chip(this).apply {
                text = label
                isCheckable = false
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = dp2px(8) }
                setOnClickListener {
                    applyAutoSelection(packages)
                    // 与行点击同路：只刷勾选态 payload；applyAutoSelection 里
                    // 的 applyFilter 随后还会整表重排重刷。搜索过滤到 0 结果
                    // 时 itemCount 为 0，不发空范围通知。
                    if (appsAdapter.itemCount > 0) {
                        appsAdapter.notifyItemRangeChanged(
                            0, appsAdapter.itemCount, PAYLOAD_SELECTION
                        )
                    }
                }
            }
            binding.presetChips.addView(chip)
            shown++
        }
        binding.presetChipScroll.visibility =
            if (shown > 0) View.VISIBLE else View.GONE
    }

    private fun selectProxyApp() {
        // A1：自动选择改成预设分组多选——勾哪些分组就套哪些包名，
        // 全勾“全部常用”等于以前的一键全套。未勾任何分组时什么都不做。
        // 分组列表取自 proxy-apps.txt 的 [分类] 小节（-90 起路由资源下发），
        // 不再写死在 APK 里；“全部常用”是全表并集。
        // 注意：AlertDialog 有 message 时不显示列表（AlertController.setupContent
        // 只在无 message 时才把 ListView 接进布局），所以说明不能放 setMessage。
        // -89 起代理模式套用是只加不减：只把预设里的应用翻成走代理，
        // 其他应用一概不碰，不再整批替换当前选择，所以也不再需要第二确认弹窗。
        // -91 起绕过模式套用是补集：直连表 = 全部已装应用 − 预设包名，
        // 预设应用移出直连表、不在预设里的勾进直连表（用户定）。
        val presets = loadPresetFile()
        if (presets.master.isEmpty()) return
        val entries = listOf(getString(R.string.proxy_preset_all) to presets.master) +
            presets.categories.map { (name, packages) -> name to packages.toSet() }
        val checked = BooleanArray(entries.size)
        RiftAlertDialogBuilder(this).setTitle(R.string.auto_select_proxy_apps)
            .setMultiChoiceItems(
                entries.map { it.first }.toTypedArray(),
                checked
            ) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton(R.string.yes) { _, _ ->
                try {
                    val packages = entries.filterIndexed { index, _ -> checked[index] }
                        .flatMap { it.second }.toSet()
                    if (packages.isEmpty()) return@setPositiveButton
                    applyAutoSelection(packages)
                } catch (e: Exception) {
                    Logs.e(e)
                }
            }
            .setNegativeButton(R.string.no, null)
            .show()
    }

    // Preset file: the downloaded proxy-apps.txt (Assets screen, manual
    // update) first; the bundled asset is the fallback when there is no
    // download or it fails validation. The file only ever feeds this
    // auto-select, which is additive-only (-89) — it never applies
    // anything to the user's per-app settings on its own.
    private fun loadPresetFile(): ProxyAppPresets {
        try {
            val dir = getExternalFilesDir(null) ?: filesDir
            val file = File(dir, PROXY_APPS_FILE)
            if (file.isFile && file.length() != 0L && file.length() <= 1024 * 1024) {
                parseProxyAppsFile(file.readText())?.let { return it }
            }
        } catch (e: Exception) {
            Logs.e(e)
        }
        return try {
            parseProxyAppsFile(NGUtil.readTextFromAssets(app, PROXY_APPS_FILE))
                ?: ProxyAppPresets(emptyList(), emptySet())
        } catch (_: Exception) {
            ProxyAppPresets(emptyList(), emptySet())
        }
    }

    /**
     * Auto-select (-89/-91): flips preset-listed apps to the proxy.
     * The stored list (`DataStore.individual`) means different things per
     * mode, so "to the proxy" flips opposite ways:
     * - proxy mode: the list is the proxy list, so a preset app is ADDED to
     *   it (toggle ON = through the proxy); non-preset apps are left alone
     *   (additive-only, -89: hand-set choices survive);
     * - bypass mode: the list is the bypass (direct) list, so it is set to
     *   the complement of the preset list (-91, user's call): a preset app
     *   is REMOVED from it (toggle OFF = through the proxy) and every other
     *   installed app is ADDED to it (toggle ON = direct). A uid shared by
     *   a preset and a non-preset app stays on the proxy (safe direction).
     *   Trade-off, stated plainly: a foreign app missing from the preset
     *   list gets ticked direct here, so gaps must be reported and added
     *   to the list (same maintenance deal as proxy mode).
     * The old uid-1000 special case is gone with the replacement logic —
     * it only ever made sense as part of a full rebuild.
     */
    private fun applyAutoSelection(needProxyAppsList: Collection<String>) {
        // M-9: 应用列表没加载出来（reload 抛错）时不要动已保存的选择，
        // 否则会把选择清空写回。
        if (apps.isEmpty()) return
        val bypass = DataStore.bypass
        // 实际翻动的个数：0 个时也要给个提示，否则点了像没反应。
        var changed = 0
        val installed = installedAppMap
        if (bypass) {
            // 绕过模式：直连表 = 全部已装应用 − 预设包名。
            val proxyUids = installed.values
                .filter { needProxyAppsList.contains(it.packageName) }
                .mapNotNull { it.applicationInfo?.uid }
                .toSet()
            for (app in installed) {
                val uid = app.value.applicationInfo?.uid ?: continue
                if (proxyUids.contains(uid)) {
                    if (proxiedUids[uid]) {
                        proxiedUids.delete(uid)
                        changed++
                    }
                } else {
                    if (!proxiedUids[uid]) {
                        proxiedUids[uid] = true
                        changed++
                    }
                }
            }
        } else {
            for (app in installed) {
                if (!needProxyAppsList.contains(app.key)) continue
                val uid = app.value.applicationInfo?.uid ?: continue
                if (!proxiedUids[uid]) {
                    proxiedUids[uid] = true
                    changed++
                }
            }
        }
        refreshIndividual()
        apps = sortApps(apps)
        applyFilter()
        // 勾选变了，TUN 层进出变了，推荐行跟着变（纯内存重算，不查库）。
        refreshRecommendTexts()
        if (changed == 0) {
            Toast.makeText(this, R.string.auto_select_no_change, Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(
                this,
                getString(R.string.auto_select_adjusted, changed),
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    override fun supportNavigateUpTo(upIntent: Intent) =
        super.supportNavigateUpTo(upIntent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))

    override fun onKeyUp(keyCode: Int, event: KeyEvent?) = if (keyCode == KeyEvent.KEYCODE_MENU) {
        if (binding.toolbar.isOverflowMenuShowing) binding.toolbar.hideOverflowMenu() else binding.toolbar.showOverflowMenu()
    } else super.onKeyUp(keyCode, event)

    override fun onDestroy() {
        instance = null
        loader?.cancel()
        recommendJob?.cancel()
        super.onDestroy()
    }
}
