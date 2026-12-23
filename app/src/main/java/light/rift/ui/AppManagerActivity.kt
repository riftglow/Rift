package light.rift.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.os.Process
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
import androidx.core.view.isVisible
import androidx.core.widget.addTextChangedListener
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DefaultItemAnimator
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.chip.Chip
import light.rift.core.utils.normalizeLineList
import light.rift.ktx.dp2px
import light.rift.ktx.RiftAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.simplecityapps.recyclerview_fastscroll.views.FastScrollRecyclerView
import light.rift.BuildConfig
import light.rift.R
import light.rift.RiftApp
import light.rift.database.DataStore
import light.rift.databinding.LayoutAppsBinding
import light.rift.databinding.LayoutAppsItemBinding
import light.rift.ktx.Logs
import light.rift.ktx.crossFadeFrom
import light.rift.ktx.onMainDispatcher
import light.rift.ktx.runOnDefaultDispatcher
import light.rift.utils.PackageCache
import light.rift.widget.ListListener
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/**
 * uid 归一化到 appId 口径（% PER_USER_RANGE）：行 uid、proxiedUids
 * 键、回填/自动选择塞入值必须同一口径。Rift 装在分身时全量 uid
 * 带 userId 段（userId*100000+appId），一处塞全量、一处按取模查，
 * 勾选查不到、refresh 时被当未勾选洗掉存值。存值本身是包名、
 * 不受影响；主用户 uid < 100000，归一化恒等，存量零变化。
 */
private fun normalizeUid(uid: Int): Int = uid % 100000

class AppManagerActivity : ThemedActivity() {
    companion object {
        @SuppressLint("StaticFieldLeak")
        private var instance: AppManagerActivity? = null
        /** Payload marking a row whose checkbox state changed. */
        private const val PAYLOAD_SELECTION = "switch"

        private val installedAppMap
            get() = PackageCache.installedPackages.toMutableMap().apply {
                remove(BuildConfig.APPLICATION_ID)
            }
    }

    private class ProxiedApp(
        private val pm: PackageManager, private val appInfo: ApplicationInfo,
        val packageName: String,
        // 250：分身/私密空间标签（空 = 只有主用户）。
        val cloneLabels: List<String> = emptyList(),
        // H1：只装在分身/私密空间、主用户没有。主用户 VPN 的
        // addAllowed/DisallowedApplication 管不到分身 uid，开关
        // 勾了也不覆盖分身流量——行置灰明示，不给假保证。
        val cloneOnly: Boolean = false,
    ) {
        val name: CharSequence = appInfo.loadLabel(pm)    // cached: sorting reads it often
        val icon: Drawable get() = appInfo.loadIcon(pm)
        val uid get() = normalizeUid(appInfo.uid)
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
            // 180：绕过模式 + 系统流量保护开启时，android 行明确标受保护、
            // 开关置灰且恒未勾——它不会进直连名单，勾了不生效不如直接锁住。
            val protected = isSystemTrafficProtected(app)
            // H1 话说实：主+分身同包，开关只管主用户那份，分身
            // 不覆盖要明示；clone-only 整行置灰、开关禁用。
            val cloneSuffix = if (app.cloneLabels.isEmpty()) "" else
                " · ${app.cloneLabels.joinToString("/")}" +
                    " · ${getString(R.string.clone_not_covered_by_vpn)}"
            binding.desc.text = if (protected) {
                "${app.packageName} (${app.uid}) · ${getString(R.string.system_traffic_protection)}$cloneSuffix"
            } else {
                "${app.packageName} (${app.uid})$cloneSuffix"
            }
            binding.itemcheck.isEnabled = !protected && !app.cloneOnly
            binding.itemcheck.isChecked =
                !protected && !app.cloneOnly && isProxiedApp(app)
            binding.root.alpha = if (protected || app.cloneOnly) 0.72f else 1f
        }

        fun handlePayload(payloads: List<String>) {
            if (payloads.contains(PAYLOAD_SELECTION)) bind(item)
        }

        override fun onClick(v: View?) {
            if (isSystemTrafficProtected(item) || item.cloneOnly) return
            toggleProxied(item)
            // 297：同步外部增删（壳自愈等），本次点按的 uid 除外。
            refreshIndividual(resyncExternal = true, excludeUid = item.uid)
            appsAdapter.notifyItemRangeChanged(0, appsAdapter.itemCount, PAYLOAD_SELECTION)
        }
    }

    private inner class AppsAdapter : RecyclerView.Adapter<AppViewHolder>(),
        Filterable,
        FastScrollRecyclerView.SectionedAdapter {
        var filteredApps = apps

        suspend fun reload() {
            PackageCache.reload()
            // 191：勾选态回填挪到应用表重查之后、排序之前（sortApps
            // 按勾选态排）。此前 onCreate 同步回填，进程被杀后任务
            // 恢复直达本页时 PackageCache 异步 register 可能还没灌
            // 完表，读未初始化 lateinit 直接崩。
            initProxiedUids()
            val mainApps = installedAppMap.mapNotNull { (packageName, packageInfo) ->
                coroutineContext[Job]!!.ensureActive()
                packageInfo.applicationInfo?.let {
                    ProxiedApp(
                        packageManager, it, packageName,
                        PackageCache.cloneProfiles[packageName].orEmpty()
                    )
                }
            }
            // 250/H1：只装在分身/私密空间的应用也出行，但主用户
            // VPN 管不到分身 uid，行置灰明示不受管辖，开关禁用，
            // 不给「勾了就覆盖分身」的假保证。
            val cloneOnly = PackageCache.cloneOnlyApps
                .filterKeys { it != BuildConfig.APPLICATION_ID }
                .map { (packageName, appInfo) ->
                    ProxiedApp(
                        packageManager, appInfo, packageName,
                        PackageCache.cloneProfiles[packageName].orEmpty(),
                        cloneOnly = true,
                    )
                }
            apps = sortApps(mainApps + cloneOnly)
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
                // H1：clone-only 行开关禁用、恒未勾，不进「只看已选」
                // ——它归一化 uid 可能与主用户同 uid 应用撞键，
                // isProxiedApp 会误判它已选。297：系统流量保护行
                // 同理恒未勾锁死，陈旧 uid1000 勾选态也不进已选。
                if (selectedOnly) filteredApps =
                    filteredApps.filter {
                        !it.cloneOnly && !isSystemTrafficProtected(it) && isProxiedApp(it)
                    }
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
    private var selectedOnly = false

    // 297：勾选态回填时的名单快照。页开着时外部（壳自愈/托管
    // 重算）改了名单，refreshIndividual 靠它认出外部增删并同步
    // 进 proxiedUids，不拿陈旧勾选态把外部补齐的壳洗掉。
    @Volatile
    private var individualBaseline: String? = null

    /**
     * 297：可操作行在前（已选优先、再按名），置灰行沉底——
     * 系统流量保护行（uid1000 一大片、开关锁死）混在中间看着
     * 像没生效，沉底后首屏只见可勾行；搜索/滚动仍找得到，
     * 「显示系统应用」开关口径不变，GMS/Gemini 等预设行是
     * 可操作行、位置不受影响。
     */
    private fun sortApps(list: List<ProxiedApp>): List<ProxiedApp> {
        // 开关只读一次：DataStore 读是查库，比较器逐次求值
        // 会把上万次查询塞进一次排序。
        val protectSystem = DataStore.bypass && DataStore.systemTrafficProtection
        return list.sortedWith(
            compareBy(
                {
                    PerAppSelection.rowRank(
                        protectSystem && it.uid == Process.SYSTEM_UID, it.cloneOnly
                    )
                },
                { !isProxiedApp(it) },
                { it.name.toString() },
            )
        )
    }

    private fun toggleProxied(app: ProxiedApp) {
        if (isProxiedApp(app)) proxiedUids.delete(app.uid) else proxiedUids[app.uid] = true
    }

    /**
     * 180 系统流量保护：绕过模式下锁住系统包行。188：VPN 按 uid 生效，
     * android 与大量系统包同 uid 1000，只锁字面 android 一行，手动勾任一
     * 同胞包都会把 uid 1000 整体划直连——按 uid 全锁。允许模式里勾选
     * 系统包是把它纳入 TUN，不锁；保护关闭后绕过模式可手动勾直连。
     */
    private fun isSystemTrafficProtected(app: ProxiedApp): Boolean =
        app.uid == Process.SYSTEM_UID && DataStore.bypass && DataStore.systemTrafficProtection

    /**
     * Writes the current selection back to the stored package list.
     * [clearRemembered]：仅绕过补集全量重算时清卸载记忆（M4）——
     * 补集是整表口径，旧记忆不该在重算后还留着，清掉的个数由
     * 调用方计数明示。代理模式只加不减，绝不清记忆。
     */
    private fun refreshIndividual(
        clearRemembered: Boolean = false,
        resyncExternal: Boolean = false,
        excludeUid: Int? = null,
        stampShellHeal: Boolean = false,
    ) {
        // 297：与自愈/补全/托管重算同锁串行，锁内读存值合并，
        // 外部写入不会在读-写之间插进来被陈旧勾选态覆盖。
        FirstLaunchPreset.withTakeoverLock {
            // 186：用户手动改名单即接管，首启预设待补全作废，
            // 之后补全流程绝不覆盖手动选择。
            FirstLaunchPreset.onManualTakeover()
            if (resyncExternal) resyncExternalChanges(excludeUid)
            // 250 卸载记忆：存值里已卸载的包名保留，重装自动恢复；
            // 显式清空走菜单 clear（直接写空），不受记忆影响。
            // H1：clone-only 行不进已装口径——它主用户没装，存值里
            // 若有同名包按记忆保留（装回主用户时恢复），不在此洗掉。
            val mainApps = apps.filter { !it.cloneOnly }
            val installedSelected = mainApps
                .filter { isProxiedApp(it) && !isSystemTrafficProtected(it) }
                .map { it.packageName }
            val installedPackages = mainApps.map { it.packageName }.toSet()
            val merged = PerAppSelection.mergeForStore(
                stored = if (clearRemembered) emptyList()
                else DataStore.individual.lineSequence().toList(),
                installedSelected = installedSelected,
                installedPackages = installedPackages,
            ).joinToString("\n")
            DataStore.individual = merged
            individualBaseline = merged
            // 显式整表操作（反选）与写名单同锁盖壳补齐章，
            // 自愈不再把壳勾回覆盖整表意图。
            if (stampShellHeal) {
                FirstLaunchPreset.stampShellHealForExplicitList()
            }
        }
        updateRememberedRow()
    }

    /**
     * 297：页开着时外部（壳自愈/托管重算）改了名单，把外部
     * 增删同步进勾选态再合并写回——否则随手拨一个应用，
     * mergeForStore 按陈旧勾选态把外部补齐的壳整体洗掉。
     * [excludeUid] 是本次点按刚翻动的 uid，它的去留以点按
     * 为准，不被外部同步拨回。调用方须持 takeoverLock。
     */
    private fun resyncExternalChanges(excludeUid: Int?) {
        val baseline = individualBaseline ?: return
        val current = DataStore.individual
        if (current == baseline) return
        fun packagesOf(value: String) = value.lineSequence()
            .map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val baselinePackages = packagesOf(baseline)
        val currentPackages = packagesOf(current)
        val installed = runCatching { installedAppMap }.getOrElse {
            Logs.e(it)
            return
        }
        fun uidOf(pkg: String) =
            installed[pkg]?.applicationInfo?.uid?.let { normalizeUid(it) }
        for (pkg in currentPackages - baselinePackages) {
            val uid = uidOf(pkg) ?: continue
            if (uid != excludeUid) proxiedUids[uid] = true
        }
        val currentUids = currentPackages.mapNotNull { uidOf(it) }.toSet()
        for (pkg in baselinePackages - currentPackages) {
            val uid = uidOf(pkg) ?: continue
            if (uid != excludeUid && uid !in currentUids) proxiedUids.delete(uid)
        }
    }

    /**
     * 卸载记忆包名：存值里当前用户未装的（clone-only 同名也算，
     * 它主用户没装）。判定用全量已装表 installedApps，不用列表
     * 口径 apps——已装但不联网、无启动器入口的应用不在列表里，
     * 按列表判会被误报「已卸载」，点按清除还会删掉它实际在装
     * 的存值选择。
     */
    private fun rememberedPackages(): List<String> {
        if (apps.isEmpty()) return emptyList()
        // 表未初始化（register 抛错）时宁可不出行、不给清除入口，
        // 也不能把全部存值误判成记忆。
        val installed = runCatching { PackageCache.installedApps.keys }.getOrElse {
            Logs.e(it)
            return emptyList()
        }
        return DataStore.individual.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && it !in installed }
            .distinct()
            .toList()
    }

    /** M4 可见出口：有记忆才出行，点按清除（见 setupSearch）。 */
    private fun updateRememberedRow() {
        if (!::binding.isInitialized) return
        binding.root.post {
            val remembered = rememberedPackages()
            binding.rememberedUninstalled.isVisible = remembered.isNotEmpty()
            if (remembered.isNotEmpty()) {
                binding.rememberedUninstalled.text = getString(
                    R.string.remembered_uninstalled_apps, remembered.size
                )
            }
        }
    }

    private fun applyFilter() {
        appsAdapter.filter.filter(binding.search.text?.toString() ?: "")
    }

    private fun initProxiedUids(str: String = DataStore.individual) {
        // 191：剪贴板导入在加载完成前也能走到这里，表未灌完时先等
        // register 落地再读，绝不读未初始化 lateinit（reload 路径
        // 刚重查过表，这里直接返回）。
        PackageCache.awaitLoadSync()
        // register 本身抛错时表仍可能未初始化：宁可勾选态陈旧
        // （已存名单不动），也不能崩；失败留日志不静默。
        val installed = runCatching { installedAppMap }.getOrElse {
            Logs.e(it)
            return
        }
        proxiedUids.clear()
        for (line in str.lineSequence()) {
            val pkg = line.trim()
            if (pkg.isEmpty()) continue
            // H1：只装在分身的应用不回填勾选态——主用户 VPN 管
            // 不到分身 uid，勾上是假保证；存值按卸载记忆保留，
            // 装回主用户时再恢复。
            // 与行 uid 同一归一化口径（见 normalizeUid）：塞全量
            // uid 时 Rift 在分身里行查不到勾选、存值被洗。
            val uid = normalizeUid(installed[pkg]?.applicationInfo?.uid ?: continue)
            // 存量绕过名单里的系统包（uid 1000，188 按 uid 不只认 android）
            // 在保护开启时不回填勾选态；下一次 refreshIndividual 会把它从
            // 存值里清掉，建 VPN 时也有兜底剔除。
            if (uid == Process.SYSTEM_UID && DataStore.bypass && DataStore.systemTrafficProtection) {
                continue
            }
            proxiedUids[uid] = true
        }
        // 297：记回填快照，refreshIndividual 靠它认外部增删。
        individualBaseline = str
    }

    private fun isProxiedApp(app: ProxiedApp) = proxiedUids[app.uid]

    @UiThread
    private fun loadApps() {
        loader?.cancel()
        loader = lifecycleScope.launchWhenCreated {
            loading.crossFadeFrom(binding.list)
            val adapter = binding.list.adapter as AppsAdapter
            try {
                withContext(Dispatchers.IO) {
                    adapter.reload()
                    // 297：进页先补齐存量手动名单漏掉的入口壳
                    // 直连（冷启动路的同一次自愈，复用刚重查的
                    // 表），补完重新回填勾选态，用户看到的就是
                    // 补齐后的名单，之后手动取消永不覆盖。
                    FirstLaunchPreset.healManualBypassShellsOnce(installedAppMap)
                    initProxiedUids()
                    apps = sortApps(apps)
                }
            } finally {
                // Only now is `apps` populated; auto-select before this point
                // would persist an empty selection (M-9).
                binding.autoSelectProxyApps.isEnabled = true
            }
            adapter.filter.filter(binding.search.text?.toString() ?: "")
            setupPresetChips()
            updateRememberedRow()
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
        // 191：initProxiedUids 不在这里同步跑，见 AppsAdapter.reload。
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
            FirstLaunchPreset.onManualTakeover()
            when (checkedId) {
                R.id.appProxyModeDisable -> {
                    DataStore.proxyApps = false
                    finish()
                }

                R.id.appProxyModeOn -> {
                    DataStore.bypass = false
                }

                R.id.appProxyModeBypass -> {
                    DataStore.bypass = true
                    // 切到绕过后 android 行变受保护态；顺手把存值里的它清掉
                    //（列表还没加载完时不能 refresh，会把已保存选择写空）。
                    if (apps.isNotEmpty()) refreshIndividual(resyncExternal = true)
                }
            }
            // 297：保护置灰行沉底依赖模式，页内切模式必须重排，
            // 只刷勾选态会让锁死行继续散在可操作行中间。
            if (apps.isNotEmpty()) {
                apps = sortApps(apps)
                applyFilter()
            } else if (appsAdapter.itemCount > 0) {
                appsAdapter.notifyItemRangeChanged(0, appsAdapter.itemCount, PAYLOAD_SELECTION)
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

        binding.showSelectedOnly.isChecked = selectedOnly
        binding.showSelectedOnly.setOnCheckedChangeListener { _, isChecked ->
            selectedOnly = isChecked
            applyFilter()
        }

        // M4：点按清除卸载记忆，只删存值里未装的包名，已装
        // 勾选不动。
        binding.rememberedUninstalled.setOnClickListener {
            val remembered = rememberedPackages().toSet()
            if (remembered.isEmpty()) return@setOnClickListener
            FirstLaunchPreset.onManualTakeover()
            DataStore.individual = DataStore.individual.lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() && it !in remembered }
                .distinct()
                .joinToString("\n")
            updateRememberedRow()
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
            // ⋮ 溢出换 GlassMenu 磨砂（2026-12-21 夜批②）。
            R.id.action_glass_overflow -> {
                binding.toolbar.showGlassOverflowMenu(
                    listOf(
                        R.id.action_invert_selections,
                        R.id.action_clear_selections,
                    )
                ) { onOptionsItemSelected(it) }
                return true
            }
            R.id.action_invert_selections -> {
                // 191：名单为空（加载未完/未授权占位页）时反选会把
                // 空集写进 individual 并清托管，已存名单被静默清空。
                if (apps.isEmpty()) return true
                runOnDefaultDispatcher {
                    // Snapshot first: several apps can share one uid, and every
                    // row must flip against the state before the inversion.
                    val proxiedUidsOld = proxiedUids.clone()
                    for (app in apps) {
                        // H1：clone-only 行开关禁用，反选也不碰。
                        if (app.cloneOnly) continue
                        // 反选也不能把受保护的 android 翻进直连名单。
                        if (isSystemTrafficProtected(app)) {
                            proxiedUids.delete(app.uid)
                        } else if (proxiedUidsOld.contains(app.uid)) {
                            proxiedUids.delete(app.uid)
                        } else {
                            proxiedUids[app.uid] = true
                        }
                    }
                    refreshIndividual(stampShellHeal = true)
                    apps = sortApps(apps)
                    onMainDispatcher {
                        applyFilter()
                    }
                }

                return true
            }

            R.id.action_clear_selections -> {
                // 191：同反选——看不见名单时不许盲清已存名单/托管。
                if (apps.isEmpty()) return true
                runOnDefaultDispatcher {
                    proxiedUids.clear()
                    // 显式清空与盖壳补齐章同锁：自愈盖章前清空
                    // 是整表意图，日后自愈不得把壳勾回。
                    FirstLaunchPreset.withTakeoverLock {
                        FirstLaunchPreset.onManualTakeover()
                        DataStore.individual = ""
                        FirstLaunchPreset.stampShellHealForExplicitList()
                    }
                    individualBaseline = ""
                    apps = sortApps(apps)
                    updateRememberedRow()
                    onMainDispatcher {
                        applyFilter()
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
                        // 审核 #32：CRLF 时首行是 "true\r"、包名带 \r，
                        // 归一化后模式与名单才都对得上。
                        val (enabled, apps) = if (i < 0) {
                            proxiedAppString.trim() to ""
                        } else proxiedAppString.substring(
                            0, i
                        ).trim() to proxiedAppString.substring(i + 1)
                            .normalizeLineList()
                        binding.bypassGroup.check(if (enabled.toBoolean()) R.id.appProxyModeBypass else R.id.appProxyModeOn)
                        // 显式导入整表与盖壳补齐章同锁（同清空）：
                        // 导入的绕过名单就是用户要的直连名单，
                        // 自愈不得再往里补壳。导入代理名单不盖，
                        // 日后切绕过仍自愈（stamp 内按模式判）。
                        FirstLaunchPreset.withTakeoverLock {
                            FirstLaunchPreset.onManualTakeover()
                            DataStore.individual = apps
                            FirstLaunchPreset.stampShellHealForExplicitList()
                        }
                        Snackbar.make(
                            binding.list, R.string.action_import_msg, Snackbar.LENGTH_LONG
                        ).show()
                        initProxiedUids(apps)
                        // Re-sort like invert/clear do, so imported selections
                        // move to the top (L-11). `apps` here is the imported
                        // package list; the field is `this.apps`.
                        this.apps = sortApps(this.apps)
                        applyFilter()
                        updateRememberedRow()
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
    // PerAppPreset.load()，排头“全部常用”= 全表并集，其余每分类一个 chip，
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
        val presets = PerAppPreset.load()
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
        val presets = PerAppPreset.load()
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
            // 绕过模式：直连表 = 全部已装应用 − 预设包名。补集算法与
            // 首启预设共用 PerAppPreset（含 180 系统流量保护：保护开启
            // 时 android 不进直连表，已勾上的也会被移出）。
            val directPackages =
                PerAppPreset.bypassDirectPackages(installed, needProxyAppsList)
            for (app in installed) {
                // 296：补集与列表同一口径，启动器应用一并按
                // directPackages 翻勾选态——不在预设的入口壳应用
                // 勾进直连，预设内的 Gemini 不在 directPackages 里、
                // 翻到代理侧（补集核心已把它的 uid 并入代理侧）。
                val uid = normalizeUid(app.value.applicationInfo?.uid ?: continue)
                if (app.key in directPackages) {
                    if (!proxiedUids[uid]) {
                        proxiedUids[uid] = true
                        changed++
                    }
                } else {
                    if (proxiedUids[uid]) {
                        proxiedUids.delete(uid)
                        changed++
                    }
                }
            }
        } else {
            for (app in installed) {
                if (!needProxyAppsList.contains(app.key)) continue
                val uid = normalizeUid(app.value.applicationInfo?.uid ?: continue)
                if (!proxiedUids[uid]) {
                    proxiedUids[uid] = true
                    changed++
                }
            }
        }
        // M4：只有绕过补集是整表重算、清卸载记忆；代理模式只加
        // 不减（-89），不清记忆——此前无条件清，代理模式点一次
        // 预设就静默抹掉卸载记忆，还可能报「无需调整」。
        // 补集清掉的记忆计数进 changed 并在提示里明示个数：按
        // 存值前后差算，只数列表外被清的（列表内翻动已计入
        // changed，不重复数；含 clone-only 同名与不在列表口径
        // 的已装存值，它们确实被整表重算清掉）。
        val storedBefore = if (bypass) {
            DataStore.individual.lineSequence()
                .map { it.trim() }.filter { it.isNotEmpty() }.distinct().toList()
        } else {
            emptyList()
        }
        refreshIndividual(clearRemembered = bypass)
        // 297：绕过补集已按列表口径整表重算（含入口壳），
        // 壳补齐迁移盖章，之后手动取消壳不被自愈补回。
        if (bypass) DataStore.perAppShellHealVersion = 1
        var clearedRemembered = 0
        if (bypass) {
            val mainPackages = apps.filter { !it.cloneOnly }
                .map { it.packageName }.toSet()
            val storedAfter = DataStore.individual.lineSequence()
                .map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            clearedRemembered = storedBefore.count {
                it !in mainPackages && it !in storedAfter
            }
            changed += clearedRemembered
        }
        apps = sortApps(apps)
        applyFilter()
        when {
            changed == 0 ->
                Toast.makeText(this, R.string.auto_select_no_change, Toast.LENGTH_SHORT).show()
            clearedRemembered > 0 -> Toast.makeText(
                this,
                getString(
                    R.string.auto_select_adjusted_cleared_remembered,
                    changed, clearedRemembered,
                ),
                Toast.LENGTH_SHORT
            ).show()
            else -> Toast.makeText(
                this,
                getString(R.string.auto_select_adjusted, changed),
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    override fun supportNavigateUpTo(upIntent: Intent) =
        super.supportNavigateUpTo(upIntent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))

    // MENU 硬件键开关 ⋮ 磨砂菜单（2026-12-21 夜批②，原系统溢出
    // 弹窗已换 GlassMenu，showOverflowMenu 不再有溢出项可弹）。
    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode != KeyEvent.KEYCODE_MENU) return super.onKeyUp(keyCode, event)
        if (!dismissGlassMenu()) {
            binding.toolbar.showGlassOverflowMenu(
                listOf(
                    R.id.action_invert_selections,
                    R.id.action_clear_selections,
                )
            ) { onOptionsItemSelected(it) }
        }
        return true
    }

    override fun onDestroy() {
        instance = null
        loader?.cancel()
        super.onDestroy()
    }
}
