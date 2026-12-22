package light.rift.ui

import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.widget.Toolbar
import androidx.core.view.isInvisible
import androidx.core.view.isVisible
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.shape.ShapeAppearanceModel
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.delay
import light.rift.PROXY_APPS_FILE
import light.rift.R
import light.rift.RiftApp
import light.rift.bg.BaseService
import light.rift.bg.RuleAutoUpdater
import light.rift.core.RuleSetAssets
import light.rift.core.ServiceMap
import light.rift.database.DataStore
import light.rift.database.RiftDatabase
import light.rift.databinding.LayoutAssetItemBinding
import light.rift.databinding.LayoutAssetsBinding
import light.rift.ktx.*
import light.rift.widget.UndoSnackbarManager
import java.io.File
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.atomic.AtomicInteger

// Routing rule-sets (2026-10-31 migration): local .srs files, NOT the old
// geoip.db / geosite.db. Bundled files are extracted at install; this page
// is the manual update path (Harmony model, Android layout unchanged):
// each .srs shows its precise version "<date> <branch-sha>", updates are
// downloaded only when the user taps, verified before replacing, the
// replaced file is kept as a versioned backup, and the new file takes
// effect on the next connection — never silently, never automatically.
// proxy-apps.txt (the per-app preset list) is updated on this page too,
// from the same repo and branch, with the same manual-only rule.
// Service-map rule-sets (2026-12-03) share one pack row instead of 21:
// the 21 geosite-<id>.srs files stay separate on disk (the config
// references each by tag), only the list groups them — one version line,
// one update button for all 21, tap the row to expand the members.
class AssetsActivity : ThemedActivity() {

    lateinit var adapter: AssetAdapter
    lateinit var layout: LayoutAssetsBinding
    lateinit var undoManager: UndoSnackbarManager<File>

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val binding = LayoutAssetsBinding.inflate(layoutInflater)
        layout = binding
        setContentView(binding.root)

        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.apply {
            setTitle(R.string.route_assets)
            setDisplayHomeAsUpEnabled(true)
            setHomeAsUpIndicator(R.drawable.ic_navigation_close)
        }

        binding.recyclerView.layoutManager = FixedLinearLayoutManager(binding.recyclerView)
        adapter = AssetAdapter()
        binding.recyclerView.adapter = adapter

        binding.refreshLayout.setOnRefreshListener {
            adapter.reloadAssets()
            binding.refreshLayout.isRefreshing = false
        }
        binding.refreshLayout.setColorSchemeColors(getColorAttr(R.attr.primaryOrTextPrimary))

        undoManager = UndoSnackbarManager(this, adapter)

        ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            0, ItemTouchHelper.START
        ) {

            override fun getSwipeDirs(
                recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder
            ): Int {
                // Bundled rule-sets are protected by identity, not by
                // position: the list order must never decide what is
                // undeletable (G24).
                if ((viewHolder as AssetHolder).file.name in assetNames) return 0
                // The preset list is protected like the bundled rule-sets:
                // deleting it would only force a re-download, and its
                // fallback is the bundled asset, so there is no reason
                // to let a swipe remove it (and its version sidecars).
                if ((viewHolder as AssetHolder).file.name == PROXY_APPS_FILE) return 0
                // The service-map pack row is a placeholder, not a file.
                if ((viewHolder as AssetHolder).file.name == serviceMapGroupName) return 0
                return super.getSwipeDirs(recyclerView, viewHolder)
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
                val index = viewHolder.bindingAdapterPosition
                adapter.remove(index)
                undoManager.remove(index to (viewHolder as AssetHolder).file)
            }

            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ) = false

        }).attachToRecyclerView(binding.recyclerView)
    }

    override fun snackbarInternal(text: CharSequence): Snackbar {
        return Snackbar.make(layout.coordinator, text, Snackbar.LENGTH_LONG)
    }

    // Bundled rule-sets, shown first and protected from swipe-delete.
    val assetNames = arrayOf("geoip-cn.srs", "geosite-cn.srs", "geosite-category-ads-all.srs")

    // 服务地图规则包（2026-12-03）：21 个 geosite-<id>.srs 在磁盘上仍是
    // 21 个独立文件（配置要逐个引用），只在列表里收成一行；点开才把
    // 成员逐条插进来。行本身是个不存在的哨兵文件，只用来占位。
    val serviceMapFileNames: Set<String> =
        ServiceMap.CATEGORIES.map { "geosite-${it.id}.srs" }.toSet()
    val serviceMapGroupName = "service-map-group"

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.import_asset_menu, menu)
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        menu.findItem(R.id.action_rule_auto_update)?.isChecked = DataStore.ruleAutoUpdate
        return super.onPrepareOptionsMenu(menu)
    }

    val importFile = registerForActivityResult(ActivityResultContracts.GetContent()) { file ->
        if (file != null) {
            val rawName = contentResolver.query(file, null, null, null, null)?.use { cursor ->
                cursor.moveToFirst()
                cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME).let(cursor::getString)
            }?.takeIf { it.isNotBlank() } ?: file.pathSegments.lastOrNull()
                ?.substringAfterLast('/')
                ?.substringAfter(':')
                .orEmpty()
            // A3: never let a display name carry a path — only the bare
            // file name may reach the assets directory.
            val fileName = rawName.substringAfterLast('/').substringAfterLast('\\')
            if (fileName.isBlank() || fileName.contains("..") || !fileName.endsWith(".srs")) {
                alert(getString(R.string.route_not_asset, rawName)).show()
                return@registerForActivityResult
            }
            val filesDir = getExternalFilesDir(null) ?: filesDir
            val outFile = File(filesDir, fileName)
            val versionFile = File(
                filesDir, "${outFile.nameWithoutExtension}.version.txt"
            )

            // The actual install runs through the same verified,
            // backed-up, atomic path as an update (A3). A bundled file
            // that is not already Custom needs an explicit confirmation
            // before an import may overwrite it.
            fun installImported(tmpFile: File) {
                runOnDefaultDispatcher {
                    runCatching {
                        RuleSetAssets.verifySrsFile(tmpFile)
                        RuleSetAssets.backupCurrentFile(outFile, versionFile)
                        RuleSetAssets.replaceSrsFile(tmpFile, outFile)
                        RuleSetAssets.writeTextAtomic(versionFile, "Custom")
                    }.onSuccess {
                        onMainDispatcher { adapter.reloadAssets() }
                    }.onFailure {
                        tmpFile.delete()
                        onMainDispatcher { alert(it.readableMessage).tryToShow() }
                    }
                }
            }

            runOnDefaultDispatcher {
                val tmpFile = File(filesDir, "$fileName.tmp")
                try {
                    contentResolver.openInputStream(file)?.use { input ->
                        tmpFile.outputStream().use { output -> input.copyTo(output) }
                    } ?: error("Cannot open imported file")
                    RuleSetAssets.verifySrsFile(tmpFile)
                } catch (e: Throwable) {
                    tmpFile.delete()
                    Logs.e(e)
                    onMainDispatcher { alert(e.readableMessage).tryToShow() }
                    return@runOnDefaultDispatcher
                }
                val currentVersion = try {
                    if (versionFile.isFile) versionFile.readText().trim() else ""
                } catch (_: Throwable) {
                    ""
                }
                val isBundled = fileName in assetNames
                if (isBundled && outFile.isFile && currentVersion != "Custom") {
                    onMainDispatcher {
                        RiftAlertDialogBuilder(this@AssetsActivity)
                            .setMessage(getString(R.string.route_import_overwrite, fileName))
                            .setPositiveButton(android.R.string.ok) { _, _ ->
                                installImported(tmpFile)
                            }
                            .setNegativeButton(android.R.string.cancel) { _, _ ->
                                tmpFile.delete()
                                adapter.reloadAssets()
                            }
                            .create()
                            .tryToShow()
                    }
                } else {
                    installImported(tmpFile)
                }
            }
        }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            // ⋮ 溢出换 GlassMenu 磨砂（2026-12-21 夜批②）：勾选
            // 状态组装前按 DataStore 刷新，同 onPrepareOptionsMenu。
            R.id.action_glass_overflow -> {
                findViewById<Toolbar>(R.id.toolbar).showGlassOverflowMenu(
                    listOf(R.id.action_update_all_srs, R.id.action_rule_auto_update),
                    prepare = { menu ->
                        menu.findItem(R.id.action_rule_auto_update)?.isChecked =
                            DataStore.ruleAutoUpdate
                    },
                ) { onOptionsItemSelected(it) }
                return true
            }
            R.id.action_import_file -> {
                startFilesForResult(importFile, "*/*")
                return true
            }
            R.id.action_update_all_srs -> {
                updateAllSrs()
                return true
            }
            R.id.action_rule_auto_update -> {
                DataStore.ruleAutoUpdate = !DataStore.ruleAutoUpdate
                item.isChecked = DataStore.ruleAutoUpdate
                RuleAutoUpdater.reconfigure()
                return true
            }
        }
        return false
    }

    inner class AssetAdapter : RecyclerView.Adapter<AssetHolder>(),
        UndoSnackbarManager.Interface<File> {

        val assets = ArrayList<File>()

        // 服务地图规则包是否展开（只在内存里，默认收起）。
        var serviceMapExpanded = false

        init {
            reloadAssets()
        }

        fun reloadAssets() {
            val filesDir = getExternalFilesDir(null) ?: filesDir
            val files = filesDir.listFiles()
                ?.filter {
                    it.isFile && it.name.endsWith(".srs") && it.name !in assetNames &&
                        it.name !in serviceMapFileNames &&
                        !it.name.contains(".bak-") && !it.name.endsWith(".bak") &&
                        !it.name.endsWith(".tmp")
                }
            assets.clear()
            assetNames.forEach { assets.add(File(filesDir, it)) }
            // The downloaded preset list sits with the rule-sets: same
            // screen, same manual update, same version sidecars.
            assets.add(File(filesDir, PROXY_APPS_FILE))
            // 服务地图规则包：一行代替 21 行；点开才把成员逐条插进来。
            assets.add(File(filesDir, serviceMapGroupName))
            if (files != null) assets.addAll(files)
            if (serviceMapExpanded) {
                val groupIndex = assets.indexOfFirst { it.name == serviceMapGroupName }
                if (groupIndex >= 0) {
                    assets.addAll(groupIndex + 1, serviceMapMemberFiles(filesDir))
                }
            }

            layout.refreshLayout.post {
                notifyDataSetChanged()
            }
        }

        fun toggleServiceMap() {
            // Commit any staged swipe-delete first (C4): collapsing the
            // list shrinks it, so a stale undo index would insert past
            // the end. flush() dismisses the snackbar, which commits
            // through the same path as its timeout.
            undoManager.flush()
            val groupIndex = assets.indexOfFirst { it.name == serviceMapGroupName }
            if (groupIndex < 0) return
            serviceMapExpanded = !serviceMapExpanded
            if (serviceMapExpanded) {
                val filesDir = getExternalFilesDir(null) ?: filesDir
                val members = serviceMapMemberFiles(filesDir)
                assets.addAll(groupIndex + 1, members)
                notifyItemRangeInserted(groupIndex + 1, members.size)
            } else {
                val count = assets.subList(groupIndex + 1, assets.size)
                    .takeWhile { it.name in serviceMapFileNames }.size
                repeat(count) { assets.removeAt(groupIndex + 1) }
                notifyItemRangeRemoved(groupIndex + 1, count)
            }
            // Chevron ▸/▾ on the group row itself.
            notifyItemChanged(groupIndex)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): AssetHolder {
            return AssetHolder(LayoutAssetItemBinding.inflate(layoutInflater, parent, false))
        }

        override fun onBindViewHolder(holder: AssetHolder, position: Int) {
            val file = assets[position]
            val isMember = file.name in serviceMapFileNames
            // 展开子项包进父卡：末个子项才收底圆角，其余与下一行拼平。
            val isLastMember = isMember &&
                assets.getOrNull(position + 1)?.name !in serviceMapFileNames
            val groupJoined = file.name == serviceMapGroupName &&
                assets.getOrNull(position + 1)?.name in serviceMapFileNames
            holder.bind(file, isMember, isLastMember, groupJoined)
        }

        override fun getItemCount(): Int {
            return assets.size
        }

        fun remove(index: Int) {
            assets.removeAt(index)
            notifyItemRemoved(index)
            // 拼卡圆角按位置算：相邻段要重绑复位（285 审查）。
            if (index - 1 >= 0) notifyItemChanged(index - 1)
            if (index < assets.size) notifyItemChanged(index)
        }

        override fun undo(actions: List<Pair<Int, File>>) {
            for ((index, item) in actions) {
                // The list may have shrunk since the delete was staged
                // (C4): clamp the stale index instead of crashing.
                val safeIndex = index.coerceIn(0, assets.size)
                assets.add(safeIndex, item)
                notifyItemInserted(safeIndex)
                if (safeIndex - 1 >= 0) notifyItemChanged(safeIndex - 1)
                if (safeIndex + 1 < assets.size) notifyItemChanged(safeIndex + 1)
            }
        }

        override fun commit(actions: List<Pair<Int, File>>) {
            val groups = actions.map { it.second }.toTypedArray()
            runOnDefaultDispatcher {
                // A3: never swipe-delete a .srs that stored rules still
                // reference — deleting it would break the next start
                // (the missing-file case in generateRuleSet). Blocked
                // files are left on disk and the list is reloaded so the
                // row comes back instead of silently disappearing.
                val referenced = referencedSrsNames()
                val blocked = ArrayList<String>()
                groups.forEach {
                    if (it.name in referenced) {
                        blocked.add(it.name)
                    } else {
                        it.deleteRecursively()
                        // Also drop the orphaned sidecar files, so a
                        // later same-name file does not resurrect stale
                        // version/checked/backup entries.
                        val dir = it.parentFile
                        if (dir != null) {
                            File(dir, "${it.nameWithoutExtension}.version.txt").delete()
                            File(dir, "${it.nameWithoutExtension}.checked.txt").delete()
                            dir.listFiles()
                                ?.filter { f -> f.name.startsWith(it.name + ".bak-") }
                                ?.forEach { f -> f.delete() }
                        }
                    }
                }
                onMainDispatcher {
                    adapter.reloadAssets()
                    if (blocked.isNotEmpty()) {
                        snackbar(
                            getString(R.string.route_delete_blocked, blocked.joinToString(", "))
                        ).show()
                    }
                }
            }
        }

    }

    val updating = AtomicInteger()

    // Single-flight guard for the three update routes (I11): only one
    // of single-file / pack / update-all may run at a time. compareAndSet
    // makes the check-and-claim atomic, so two taps in the same frame
    // cannot both start. Every route ends with endUpdate(), which is
    // the exact pairing of this claim — never set(0).
    private fun tryBeginUpdate(): Boolean {
        if (!updating.compareAndSet(0, 1)) return false
        layout.refreshLayout.isEnabled = false
        return true
    }

    private fun endUpdate() {
        if (updating.decrementAndGet() == 0) {
            layout.refreshLayout.isEnabled = true
        }
    }

    inner class AssetHolder(val binding: LayoutAssetItemBinding) :
        RecyclerView.ViewHolder(binding.root) {
        lateinit var file: File

        fun bind(file: File, isMember: Boolean, isLastMember: Boolean, groupJoined: Boolean) {
            this.file = file

            // I12: a recycled holder may carry a stale update spinner
            // from its previous row — always reset it here, for both
            // bind paths below (the group path returns early).
            binding.subscriptionUpdateProgress.isVisible = false
            applyRowShape(isMember, isLastMember, groupJoined)

            if (file.name == serviceMapGroupName) {
                bindServiceMapGroup()
                return
            }
            // Recycled holder may carry the group row's root click listener.
            binding.root.setOnClickListener(null)

            binding.assetName.text = file.name
            val versionFile = File(file.parentFile, "${file.nameWithoutExtension}.version.txt")

            // 285：去 Unknown——没版本文件就统一显文件日期
            // yyyy-MM-dd，与有版本的行同格式；文件不在显未下载。
            val localVersion = if (file.isFile) {
                if (versionFile.isFile) {
                    try {
                        versionFile.readText().trim().ifEmpty { isoDate(file) }
                    } catch (e: Throwable) {
                        snackbar(e.readableMessage)
                        isoDate(file)
                    }
                } else {
                    isoDate(file)
                }
            } else {
                ""
            }

            // Status shows the precise version plus staleness, never just a
            // coarse label: "Local version: 2026-10-31 · a1b2c3d".
            var status = if (localVersion.isEmpty()) {
                getString(R.string.route_asset_not_downloaded)
            } else {
                getString(R.string.route_asset_status, displayVersion(localVersion))
            }
            val checkedFile = File(file.parentFile, "${file.nameWithoutExtension}.checked.txt")
            var checkedDate: String? = null
            var checkedSha: String? = null
            if (checkedFile.isFile) {
                try {
                    val parts = checkedFile.readText().trim().split(" ")
                    if (parts.size >= 2) {
                        checkedDate = parts[0]
                        checkedSha = parts[1]
                    }
                } catch (_: Throwable) {
                }
            }
            if (checkedDate != null && checkedDate != versionDate(localVersion)) {
                status += " · checked $checkedDate"
            }
            binding.assetStatus.text = status

            val isSrs = file.name.endsWith(".srs") &&
                (file.name.startsWith("geoip-") || file.name.startsWith("geosite-"))
            val isProxyApps = file.name == PROXY_APPS_FILE
            binding.rulesUpdate.isVisible = isSrs || isProxyApps
            binding.rulesUpdate.setOnClickListener {
                // G23：单个导入的 Custom 文件不静默覆盖（与 pack 更新一致）：
                // 点更新只提示，不下载；想换仓库版先左滑删掉该文件再更新。
                if (localVersion == "Custom") {
                    snackbar(getString(R.string.route_asset_skipped_custom, 1)).show()
                    return@setOnClickListener
                }
                // I11: an update already running means this tap is a
                // no-op, not a second concurrent update.
                if (!tryBeginUpdate()) return@setOnClickListener
                binding.subscriptionUpdateProgress.isVisible = true
                binding.rulesUpdate.isInvisible = true
                runOnDefaultDispatcher {
                    runCatching {
                        if (isProxyApps) RuleSetAssets.updateProxyAppsFile(file, versionFile)
                        else RuleSetAssets.updateSrsFile(file, versionFile)
                    }.onSuccess { newVersion ->
                        onMainDispatcher {
                            if (newVersion == null) {
                                snackbar(R.string.route_asset_no_update).show()
                            } else if (!isProxyApps) {
                                showTakesEffectDialog()
                            }
                            // proxy-apps.txt: the reloaded row shows the new
                            // date, and presets are read at the next
                            // auto-select — there is nothing to reconnect for.
                        }
                    }.onFailure {
                        onMainDispatcher {
                            alert(it.readableMessage).tryToShow()
                        }
                    }

                    onMainDispatcher {
                        adapter.reloadAssets()
                        binding.rulesUpdate.isInvisible = false
                        binding.subscriptionUpdateProgress.isVisible = false
                        endUpdate()
                    }
                }
            }

            val backups = listBackups(file)
            binding.rulesRollback.isVisible = backups.isNotEmpty()
            binding.rulesRollback.setOnClickListener {
                showRollbackDialog(file, versionFile, backups)
            }

        }

        // 285 设计图：展开子项包进父卡——父卡展开时底圆角收平，
        // 子项无上边距、浅暖底、顶分割线、文字内缩，末子项收底
        // 圆角。回收 holder 每 bind 全量复位，不留残形。
        private fun applyRowShape(isMember: Boolean, isLastMember: Boolean, groupJoined: Boolean) {
            val density = binding.root.resources.displayMetrics.density
            fun dp(value: Int) = (value * density).toInt()
            val joinedTop = isMember
            val joinedBottom = groupJoined || (isMember && !isLastMember)
            (binding.root.layoutParams as? ViewGroup.MarginLayoutParams)?.let { params ->
                params.marginStart = dp(8)
                params.leftMargin = dp(8)
                params.marginEnd = dp(8)
                params.rightMargin = dp(8)
                params.topMargin = if (isMember) 0 else dp(8)
                params.bottomMargin = 0
                binding.root.layoutParams = params
            }
            val radius = 20f * density
            binding.root.shapeAppearanceModel = ShapeAppearanceModel.builder()
                .setTopLeftCornerSize(if (joinedTop) 0f else radius)
                .setTopRightCornerSize(if (joinedTop) 0f else radius)
                .setBottomLeftCornerSize(if (joinedBottom) 0f else radius)
                .setBottomRightCornerSize(if (joinedBottom) 0f else radius)
                .build()
            binding.root.setCardBackgroundColor(
                androidx.core.content.ContextCompat.getColor(
                    binding.root.context,
                    if (isMember) {
                        R.color.color_rift_asset_child_bg
                    } else {
                        R.color.color_rift_card
                    },
                )
            )
            binding.assetTextColumn.setPaddingRelative(
                if (isMember) dp(24) else 0, 0, 0, 0
            )
        }

        // 服务分流规则包行：一个版本号、一把更新键；点整行展开/收起。
        // 版本只在全部已下载成员一致时才显示（它们本就是一次同步发出
        // 来的，正常总是一致）；不一致时明说，不挑一个顶上去。展开后
        // 各成员行照常带自己的版本、更新与回滚；过期提示也只在成员行上。
        private fun bindServiceMapGroup() {
            // I12: reset here too — this path returns early from bind(),
            // and a recycled member-row holder may carry a spinner.
            binding.subscriptionUpdateProgress.isVisible = false
            val filesDir = file.parentFile ?: return
            val members = serviceMapMemberFiles(filesDir)
            val expanded = adapter.serviceMapExpanded
            val total = ServiceMap.CATEGORIES.size
            binding.assetName.text = getString(
                R.string.route_asset_service_map_group,
                total
            ) + if (expanded) " ▾" else " ▸"
            // I13/G8: the pack version is only meaningful when every
            // member is on disk; a partial pack shows how many are
            // downloaded instead of passing one member's version off
            // as the pack's. Null versions (missing version file) are
            // ignored in the comparison. Comparison is by SHA, not the
            // full "<date> <sha>" string: the date is only the download
            // date, so members downloaded on different days at the same
            // branch commit are the same version, not "versions differ".
            // A version with no SHA (e.g. "Custom") falls back to its
            // full string, distinct from any SHA.
            val versions = members.mapNotNull { member ->
                val versionFile = File(
                    member.parentFile, "${member.nameWithoutExtension}.version.txt"
                )
                try {
                    versionFile.takeIf { it.isFile }?.readText()?.trim()
                        ?.takeIf { it.isNotEmpty() }
                } catch (_: Throwable) {
                    null
                }
            }
            // One comparison key per member: the branch SHA when present,
            // else the full version string. All members on one key = one
            // version; display the newest download date with that SHA
            // (ISO dates compare lexicographically, so max() is newest).
            val keys = versions.map { RuleSetAssets.versionSha(it) ?: it }.distinct()
            val packVersion: String? = when {
                keys.size == 1 -> {
                    val sha = RuleSetAssets.versionSha(versions[0])
                    if (sha != null) {
                        val newest = versions.mapNotNull(::versionDate).maxOrNull()
                        if (newest != null) "$newest $sha" else versions[0]
                    } else {
                        versions[0]
                    }
                }
                else -> null
            }
            var status = when {
                members.size < total -> getString(
                    R.string.route_asset_status,
                    getString(
                        R.string.route_asset_service_map_partial,
                        members.size, total, total - members.size
                    )
                )
                packVersion != null ->
                    getString(R.string.route_asset_status, displayVersion(packVersion))
                versions.isEmpty() ->
                    // 成员都在但没版本文件：统一显最新文件日期，不写 Unknown。
                    getString(
                        R.string.route_asset_status,
                        members.maxOfOrNull { isoDate(it) }
                            ?: getString(R.string.route_asset_not_downloaded)
                    )
                else -> getString(
                    R.string.route_asset_status,
                    getString(R.string.route_asset_versions_differ)
                )
            }
            binding.assetStatus.text = status
            // No rollback for the pack itself: members keep their own
            // in the expanded list.
            binding.rulesRollback.isVisible = false
            binding.rulesRollback.setOnClickListener(null)
            binding.rulesUpdate.isVisible = true
            binding.rulesUpdate.setOnClickListener {
                startServiceMapUpdate(binding)
            }
            binding.root.setOnClickListener {
                // G20: an empty pack has nothing to expand — tapping
                // it downloads the members instead of flipping a
                // chevron over an empty list. An expanded-but-empty
                // row still collapses on tap.
                if (members.isEmpty() && !expanded) {
                    startServiceMapUpdate(binding)
                } else {
                    adapter.toggleServiceMap()
                }
            }
        }

    }

    // Version helpers. A version string is "<YYYY-MM-DD> <short-sha>"
    // (or "Custom" / "<unknown>" for imported / missing files), with an
    // optional third field "downloaded" for manually downloaded files
    // (Go I-1, -79: libcore never overwrites those). All parsers below
    // only read fields 0/1, so the marker changes nothing here.
    private fun isoDate(file: File): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(file.lastModified()))

    private fun versionDate(version: String): String? {
        val first = version.trim().split(" ").firstOrNull() ?: return null
        return if (first.matches(Regex("\\d{4}-\\d{2}-\\d{2}"))) first else null
    }

    private fun displayVersion(version: String): String {
        val date = versionDate(version)
        val sha = RuleSetAssets.versionSha(version)
        return if (date != null && sha != null) "$date · $sha" else version
    }


    private fun listBackups(file: File): List<File> {
        val dir = file.parentFile ?: return emptyList()
        return dir.listFiles()
            ?.filter { it.isFile && it.name.startsWith(file.name + ".bak-") }
            ?.sortedByDescending { it.name }
            ?: emptyList()
    }

    // Backup filename "<name>.bak-<YYYY-MM-DD>-<sha>" -> display
    // "<YYYY-MM-DD> · <sha>"; "unknown" stays "unknown".
    private fun backupDisplayName(backup: File, file: File): String {
        val rest = backup.name.removePrefix(file.name + ".bak-")
        return if (rest.length > 11 && rest[10] == '-') {
            "${rest.substring(0, 10)} · ${rest.substring(11)}"
        } else {
            rest
        }
    }

    private fun backupVersionString(backup: File, file: File): String {
        val rest = backup.name.removePrefix(file.name + ".bak-")
        return if (rest.length > 11 && rest[10] == '-') {
            "${rest.substring(0, 10)} ${rest.substring(11)}"
        } else {
            rest
        }
    }

    // .srs file names referenced by stored rules (domains + ip fields,
    // "private" excluded — it has no file). Used before swipe-delete.
    // On a DB read failure the set is empty and deletion proceeds as
    // before; failing open here must not trap the user on this page.
    private fun referencedSrsNames(): Set<String> {
        return try {
            val names = HashSet<String>()
            for (rule in RiftDatabase.rulesDao.allRules()) {
                for (field in listOf(rule.domains, rule.ip)) {
                    if (field.isNullOrBlank()) continue
                    for (entry in field.split(",", "\n")) {
                        val item = entry.trim()
                        when {
                            item.startsWith("geosite:") -> {
                                val tag = item.removePrefix("geosite:")
                                if (tag.isNotBlank() && tag != "private") {
                                    names.add("geosite-$tag.srs")
                                }
                            }
                            item.startsWith("geoip:") -> {
                                val tag = item.removePrefix("geoip:")
                                if (tag.isNotBlank() && tag != "private") {
                                    names.add("geoip-$tag.srs")
                                }
                            }
                        }
                    }
                }
            }
            names
        } catch (e: Throwable) {
            Logs.e(e)
            emptySet()
        }
    }

    private fun showRollbackDialog(file: File, versionFile: File, backups: List<File>) {
        val labels = backups.map { backupDisplayName(it, file) }.toTypedArray()
        RiftAlertDialogBuilder(this)
            .setTitle(R.string.route_rollback_title)
            .setItems(labels) { _, which ->
                val backup = backups[which]
                runOnDefaultDispatcher {
                    runCatching {
                        val tmpFile = File(file.parentFile, file.name + ".tmp")
                        backup.copyTo(tmpFile, overwrite = true)
                        try {
                            RuleSetAssets.verifySrsFile(tmpFile)
                        } catch (e: Throwable) {
                            tmpFile.delete()
                            throw e
                        }
                        // Keep the file being rolled back from, if it
                        // parses, so a rollback never permanently loses
                        // an imported Custom file (which import never
                        // backed up on its own).
                        RuleSetAssets.backupCurrentFile(file, versionFile)
                        RuleSetAssets.replaceSrsFile(tmpFile, file)
                        // The backup itself is kept, so this rollback can
                        // be undone by rolling back again to another version.
                        RuleSetAssets.writeTextAtomic(versionFile, backupVersionString(backup, file))
                    }.onSuccess {
                        onMainDispatcher {
                            adapter.reloadAssets()
                            showTakesEffectDialog()
                        }
                    }.onFailure {
                        onMainDispatcher {
                            alert(it.readableMessage).tryToShow()
                        }
                    }
                }
            }
            .setNegativeButton(R.string.route_later, null)
            .create()
            .tryToShow()
    }

    // Plain statement, not small print: the update is on disk and the
    // running core watches local .srs files (sing-box LocalRuleSet
    // fswatch) and reloads them for new connections, so no reconnect
    // is required. The reconnect button is still offered: it applies
    // the new rules to existing connections too; "Later" leaves the
    // current connection alone.
    private fun showTakesEffectDialog() {
        RiftAlertDialogBuilder(this)
            .setMessage(R.string.route_rules_updated)
            .setPositiveButton(R.string.route_reconnect_now) { _, _ ->
                reconnect()
            }
            .setNegativeButton(R.string.route_later, null)
            .create()
            .tryToShow()
    }

    private fun reconnect() {
        runOnDefaultDispatcher {
            if (DataStore.serviceState == BaseService.State.Stopped ||
                DataStore.serviceState == BaseService.State.Idle
            ) {
                RiftApp.startService()
                return@runOnDefaultDispatcher
            }
            RiftApp.stopService()
            var waited = 0
            while (DataStore.serviceState != BaseService.State.Stopped && waited < 10_000) {
                delay(500)
                waited += 500
            }
            RiftApp.startService()
        }
    }

    // Present service-map members, in service-map order (not disk order).
    private fun serviceMapMemberFiles(filesDir: File): List<File> =
        ServiceMap.CATEGORIES.mapNotNull { cat ->
            File(filesDir, "geosite-${cat.id}.srs").takeIf { it.isFile }
        }

    // Pack update entry point from both the pack update button and a
    // tap on an empty pack row (G20): claims the single-flight guard
    // first (I11), so a tap during another update is a no-op and the
    // spinner is never shown for an update that never starts.
    private fun startServiceMapUpdate(holderBinding: LayoutAssetItemBinding) {
        if (!tryBeginUpdate()) return
        holderBinding.subscriptionUpdateProgress.isVisible = true
        holderBinding.rulesUpdate.isInvisible = true
        updateServiceMapGroup(holderBinding)
    }

    // 服务地图规则包：一次更完 21 个成员（不存在的由下载新建，与
    // updateAllSrs 的 Missing files are created by the download 一致）。
    // 结果与单文件更新一致：有更新就弹一次重连提示，全失败就报错。
    // G23: members imported one by one carry version "Custom" and are
    // skipped, never silently overwritten; the count is reported below.
    private fun updateServiceMapGroup(holderBinding: LayoutAssetItemBinding) {
        runOnDefaultDispatcher {
            val filesDir = getExternalFilesDir(null) ?: filesDir
            val failed = ArrayList<String>()
            var updated = 0
            var skippedCustom = 0
            for (cat in ServiceMap.CATEGORIES) {
                val target = File(filesDir, "geosite-${cat.id}.srs")
                val versionFile = File(filesDir, "geosite-${cat.id}.version.txt")
                val currentVersion = try {
                    if (versionFile.isFile) versionFile.readText().trim() else ""
                } catch (_: Throwable) {
                    ""
                }
                if (currentVersion == "Custom") {
                    skippedCustom++
                    continue
                }
                try {
                    if (RuleSetAssets.updateSrsFile(target, versionFile) != null) updated++
                } catch (e: Throwable) {
                    failed.add(target.name)
                    Logs.e(e)
                }
            }
            onMainDispatcher {
                adapter.reloadAssets()
                endUpdate()
                holderBinding.rulesUpdate.isInvisible = false
                holderBinding.subscriptionUpdateProgress.isVisible = false
                val skippedNote = if (skippedCustom > 0) {
                    getString(R.string.route_asset_skipped_custom, skippedCustom)
                } else {
                    null
                }
                when {
                    updated == 0 && failed.isNotEmpty() -> {
                        alert(getString(R.string.route_update_failed, failed.joinToString(", "))).tryToShow()
                        if (skippedNote != null) snackbar(skippedNote).show()
                    }
                    updated > 0 -> {
                        val notes = ArrayList<String>()
                        if (failed.isNotEmpty()) {
                            notes.add(getString(R.string.route_update_partial, failed.joinToString(", ")))
                        }
                        if (skippedNote != null) notes.add(skippedNote)
                        if (notes.isNotEmpty()) snackbar(notes.joinToString(" · ")).show()
                        showTakesEffectDialog()
                    }
                    skippedNote != null -> snackbar(skippedNote).show()
                    else -> snackbar(R.string.route_asset_no_update).show()
                }
            }
        }
    }

    // Updates every rule-set actually in use: the bundled three plus any
    // code referenced by the stored rules (e.g. a user-added country).
    // Missing files are created by the download, so a rule whose .srs was
    // never bundled can be fixed from here. Takes effect on next
    // connection; one dialog at the end covers the whole batch.
    private fun updateAllSrs() {
        // I11: never start a second update route while one is running.
        if (!tryBeginUpdate()) return
        runOnDefaultDispatcher {
            val filesDir = getExternalFilesDir(null) ?: filesDir
            val targets = LinkedHashSet<File>()
            assetNames.forEach { targets.add(File(filesDir, it)) }
            // The preset list updates with the rule-sets, from the same
            // repo and branch, through the same manual-only path.
            targets.add(File(filesDir, PROXY_APPS_FILE))
            try {
                val rules = RiftDatabase.rulesDao.allRules()
                for (rule in rules) {
                    for (field in listOf(rule.domains, rule.ip)) {
                        if (field.isNullOrBlank()) continue
                        for (entry in field.split(",", "\n")) {
                            val item = entry.trim()
                            if (item.startsWith("geosite:")) {
                                val tag = item.removePrefix("geosite:")
                                if (tag.isNotBlank() && tag != "private") {
                                    targets.add(File(filesDir, "geosite-$tag.srs"))
                                }
                            } else if (item.startsWith("geoip:")) {
                                val tag = item.removePrefix("geoip:")
                                if (tag.isNotBlank() && tag != "private") {
                                    targets.add(File(filesDir, "geoip-$tag.srs"))
                                }
                            }
                        }
                    }
                }
            } catch (e: Throwable) {
                // DB read failure must not block updating the bundled sets.
                Logs.e(e)
            }

            val failed = ArrayList<String>()
            var updated = 0
            var proxyAppsUpdated = 0
            var skippedCustom = 0
            for (target in targets) {
                val versionFile = File(
                    target.parentFile,
                    "${target.nameWithoutExtension}.version.txt"
                )
                // G23：单个导入的 Custom 成员不静默覆盖（与 pack 更新一致），
                // 只记数、最后在结果里说明；proxy-apps 没有 Custom 形态。
                if (target.name != PROXY_APPS_FILE) {
                    val currentVersion = try {
                        if (versionFile.isFile) versionFile.readText().trim() else ""
                    } catch (_: Throwable) {
                        ""
                    }
                    if (currentVersion == "Custom") {
                        skippedCustom++
                        continue
                    }
                }
                try {
                    val newVersion = if (target.name == PROXY_APPS_FILE) {
                        RuleSetAssets.updateProxyAppsFile(target, versionFile)
                    } else {
                        RuleSetAssets.updateSrsFile(target, versionFile)
                    }
                    if (newVersion != null) {
                        updated++
                        if (target.name == PROXY_APPS_FILE) proxyAppsUpdated++
                    }
                } catch (e: Throwable) {
                    failed.add(target.name)
                    Logs.e(e)
                }
            }

            onMainDispatcher {
                adapter.reloadAssets()
                endUpdate()
                val skippedNote = if (skippedCustom > 0) {
                    getString(R.string.route_asset_skipped_custom, skippedCustom)
                } else {
                    null
                }
                when {
                    updated == 0 && failed.isNotEmpty() -> {
                        alert(getString(R.string.route_update_failed, failed.joinToString(", "))).tryToShow()
                        if (skippedNote != null) snackbar(skippedNote).show()
                    }
                    updated > 0 -> {
                        val notes = ArrayList<String>()
                        if (failed.isNotEmpty()) {
                            notes.add(getString(R.string.route_update_partial, failed.joinToString(", ")))
                        }
                        if (skippedNote != null) notes.add(skippedNote)
                        if (notes.isNotEmpty()) snackbar(notes.joinToString(" · ")).show()
                        // The reconnect dialog is about rule-sets taking
                        // effect on connections; a proxy-apps-only update
                        // has nothing to reconnect for (presets are read
                        // at the next auto-select).
                        if (updated > proxyAppsUpdated) {
                            showTakesEffectDialog()
                        }
                    }
                    skippedNote != null -> snackbar(skippedNote).show()
                    else -> {
                        snackbar(R.string.route_asset_no_update).show()
                    }
                }
            }
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    override fun onBackPressed() {
        finish()
    }

    override fun onResume() {
        super.onResume()

        if (::adapter.isInitialized) {
            adapter.reloadAssets()
        }
    }

}
