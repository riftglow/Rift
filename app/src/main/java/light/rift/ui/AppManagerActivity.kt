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
import androidx.annotation.UiThread
import androidx.core.util.contains
import androidx.core.util.set
import androidx.core.view.ViewCompat
import androidx.core.widget.addTextChangedListener
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DefaultItemAnimator
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import light.rift.ktx.RiftAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.simplecityapps.recyclerview_fastscroll.views.FastScrollRecyclerView
import light.rift.BuildConfig
import light.rift.PROXY_APPS_FILE
import light.rift.PROXY_APP_PACKAGE_REGEX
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
import kotlinx.coroutines.withContext
import light.rift.core.utils.NGUtil
import kotlin.coroutines.coroutineContext
import java.io.File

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
        }

        fun handlePayload(payloads: List<String>) {
            if (payloads.contains(PAYLOAD_SELECTION)) binding.itemcheck.isChecked = isProxiedApp(item)
        }

        override fun onClick(v: View?) {
            toggleProxied(item)
            refreshIndividual()

            appsAdapter.notifyItemRangeChanged(0, appsAdapter.itemCount, PAYLOAD_SELECTION)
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

                R.id.appProxyModeOn -> DataStore.bypass = false
                R.id.appProxyModeBypass -> DataStore.bypass = true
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
                        return true
                    } catch (_: IllegalArgumentException) {
                    }
                }
                Snackbar.make(binding.list, R.string.action_import_err, Snackbar.LENGTH_LONG).show()
            }
        }
        return super.onOptionsItemSelected(item)
    }

    private fun selectProxyApp() {
        // A1：自动选择改成预设分组多选——勾哪些分组就套哪些包名，
        // 全勾“全部常用”等于以前的一键全套。未勾任何分组时什么都不做。
        // 注意：AlertDialog 有 message 时不显示列表（AlertController.setupContent
        // 只在无 message 时才把 ListView 接进布局），所以说明不能放 setMessage。
        // -89 起套用是只加不减：只把预设里的应用翻成走代理，其他应用一概不碰，
        // 不再整批替换当前选择，所以也不再需要第二确认弹窗。
        val checked = BooleanArray(proxyPresets.size)
        RiftAlertDialogBuilder(this).setTitle(R.string.auto_select_proxy_apps)
            .setMultiChoiceItems(
                proxyPresets.map { getString(it.first) }.toTypedArray(),
                checked
            ) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton(R.string.yes) { _, _ ->
                try {
                    val packages = proxyPresets.filterIndexed { index, _ -> checked[index] }
                        .flatMap { packagesFromAsset(it.second) }.toSet()
                    if (packages.isEmpty()) return@setPositiveButton
                    applyAutoSelection(packages)
                } catch (e: Exception) {
                    Logs.e(e)
                }
            }
            .setNegativeButton(R.string.no, null)
            .show()
    }

    /** Preset groups for one-tap selection: (title, asset file). */
    private val proxyPresets = listOf(
        R.string.proxy_preset_all to "proxy_packagename.txt",
        R.string.proxy_preset_social to "proxy_preset_social.txt",
        R.string.proxy_preset_browser to "proxy_preset_browser.txt",
        R.string.proxy_preset_video to "proxy_preset_video.txt",
        R.string.proxy_preset_music to "proxy_preset_music.txt",
    )

    private fun packagesFromAsset(assetName: String): List<String> {
        // The "all" preset prefers the downloaded proxy-apps.txt (Assets
        // screen, manual update); the bundled asset is the fallback when
        // there is no download or it fails validation. Category presets
        // stay APK assets. The downloaded list only ever feeds this
        // auto-select, which is additive-only (-89) — it never applies
        // anything to the user's per-app settings on its own.
        if (assetName == "proxy_packagename.txt") {
            loadDownloadedMasterPreset()?.let { return it }
        }
        return try {
            NGUtil.readTextFromAssets(app, assetName).split("\n")
                .map { it.trim() }.filter { it.isNotEmpty() }
        } catch (_: Exception) {
            emptyList()
        }
    }

    // Downloaded master preset, or null when absent/invalid (caller falls
    // back to the bundled asset). Validated the same way the Assets screen
    // validates a download; a bad stored file is never used.
    private fun loadDownloadedMasterPreset(): List<String>? {
        return try {
            val dir = getExternalFilesDir(null) ?: filesDir
            val file = File(dir, PROXY_APPS_FILE)
            if (!file.isFile || file.length() == 0L || file.length() > 1024 * 1024) return null
            val lines = file.readLines().map { it.trim() }.filter { it.isNotEmpty() }
            if (lines.isEmpty() || lines.size !in 100..2000) return null
            if (lines.size != lines.toSet().size) return null
            if (lines.any { !PROXY_APP_PACKAGE_REGEX.matches(it) }) return null
            lines
        } catch (e: Exception) {
            Logs.e(e)
            null
        }
    }

    /**
     * Additive auto-select (-89): only flips preset-listed apps to the proxy
     * and never touches anything else, so the user's manual per-app choices
     * survive. The stored list (`DataStore.individual`) means different
     * things per mode, so "to the proxy" flips opposite ways:
     * - bypass mode: the list is the bypass (direct) list, so a preset app
     *   is REMOVED from it (toggle OFF = through the proxy);
     * - proxy mode: the list is the proxy list, so a preset app is ADDED to
     *   it (toggle ON = through the proxy).
     * A non-preset app is left exactly as it is: it is never forced direct,
     * so a preset gap can no longer silently break a foreign app, and a new
     * foreign app stays on the safe default (through the proxy in bypass
     * mode). The old uid-1000 special case is gone with the replacement
     * logic — it only ever made sense as part of a full rebuild.
     */
    private fun applyAutoSelection(needProxyAppsList: Collection<String>) {
        // M-9: 应用列表没加载出来（reload 抛错）时不要动已保存的选择，
        // 否则会把选择清空写回。
        if (apps.isEmpty()) return
        val bypass = DataStore.bypass
        for (app in installedAppMap) {
            if (!needProxyAppsList.contains(app.key)) continue
            val uid = app.value.applicationInfo?.uid ?: continue
            if (bypass) {
                proxiedUids.delete(uid)
            } else {
                proxiedUids[uid] = true
            }
        }
        refreshIndividual()
        apps = sortApps(apps)
        applyFilter()
    }

    override fun supportNavigateUpTo(upIntent: Intent) =
        super.supportNavigateUpTo(upIntent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))

    override fun onKeyUp(keyCode: Int, event: KeyEvent?) = if (keyCode == KeyEvent.KEYCODE_MENU) {
        if (binding.toolbar.isOverflowMenuShowing) binding.toolbar.hideOverflowMenu() else binding.toolbar.showOverflowMenu()
    } else super.onKeyUp(keyCode, event)

    override fun onDestroy() {
        instance = null
        loader?.cancel()
        super.onDestroy()
    }
}
