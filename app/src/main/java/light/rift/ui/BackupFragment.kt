package light.rift.ui

import android.content.Intent
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.Parcel
import android.provider.OpenableColumns
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.format.DateUtils
import android.text.style.ForegroundColorSpan
import android.view.View
import android.view.ViewTreeObserver
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import com.jakewharton.processphoenix.ProcessPhoenix
import light.rift.BuildConfig
import light.rift.GroupType
import light.rift.Key
import light.rift.R
import light.rift.RiftApp
import light.rift.database.*
import light.rift.database.preference.KeyValuePair
import light.rift.database.preference.PublicDatabase
import light.rift.databinding.LayoutBackupBinding
import light.rift.databinding.LayoutImportBinding
import light.rift.databinding.LayoutProgressBinding
import light.rift.fmt.GROUP_OUTBOUND_BASE
import light.rift.fmt.internal.ChainBean
import light.rift.fmt.wireguard.WarpMetaIdentity
import light.rift.fmt.wireguard.WireGuardBean
import light.rift.ktx.*
import kotlinx.coroutines.delay
import light.rift.core.utils.Util
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.*

/**
 * 限量读备份文本：最多读 [maxBytes] + 1 字节，超限返回 null
 * 不把整份大文件读进内存（大小预查查不到/提供方报假大小时
 * readText 无上限会 OOM）。本地文件与 WebDAV 下载共用。
 * 纯函数，单测覆盖。
 */
internal fun readBackupTextLimited(input: InputStream, maxBytes: Long): String? {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    while (true) {
        // 只读到上限 +1：多出的 1 字节就是超限证据，不必读完。
        val want = minOf(buffer.size.toLong(), maxBytes + 1 - total)
        if (want <= 0) return null
        val read = input.read(buffer, 0, want.toInt())
        if (read < 0) break
        if (read == 0) continue
        total += read
        if (total > maxBytes) return null
        out.write(buffer, 0, read)
    }
    return String(out.toByteArray(), Charsets.UTF_8)
}

class BackupFragment : NamedFragment(R.layout.layout_backup) {

    companion object {
        // 分享缓存文件名前缀（审核 #24），清理时按此前缀扫 cacheDir。
        const val SHARE_CACHE_PREFIX = "share_backup_"

        // 本地备份文件读入上限（字节），与 importFromText 的
        // 64M 字符上限同档；真实备份远小于此。
        const val MAX_BACKUP_BYTES = 64L * 1024 * 1024
    }

    override fun name0() = app.getString(R.string.backup)

    // True only when a stored WebDAV ciphertext exists but could not be
    // decrypted at page load. While true and the password field is still
    // empty, readAndSaveWebdav() must refuse to save: the empty field is
    // "we could not read it", not "the user cleared it", and saving it
    // would permanently overwrite the stored ciphertext with "".
    private var webdavPasswordDecryptFailed = false

    // 审核 #24：导出内容不再放共用可变字段。旧写法导出与分享共用
    // 一个 content、分享共用固定缓存文件名：生成期间再点另一个，
    // 先点的那份会被后点的覆盖串档（匿名档点了、写出的却是完整
    // 档，是隐私事故方向）。现在：导出内容只存 pendingExportContent
    // 且同一时间只许一份在途（exportInFlight 守卫，含分享），
    // 回调消费后立即清空；分享用本地变量 + 唯一缓存文件名。
    @Volatile
    private var pendingExportContent: String? = null

    @Volatile
    private var exportInFlight = false

    // 导出代次：复位时递增，生成协程回来发现代次变了就丢弃
    // ——旋转复位后立刻再导出，旧生成不许覆盖新一份的待写
    // 内容/在途标记。
    @Volatile
    private var exportGeneration = 0

    // 导出在途状态复位：detach/视图销毁、生成完发现已脱离、
    // 文件选择器拉不起来时都走这里——不复位的话 exportInFlight
    // 永久为 true（旋转保留实例时回来永远报忙）、待写明文也
    // 一直留在内存字段里。
    private fun resetExportState() {
        exportGeneration++
        pendingExportContent = null
        exportInFlight = false
    }

    override fun onDestroyView() {
        resetExportState()
        super.onDestroyView()
    }

    override fun onDetach() {
        resetExportState()
        super.onDetach()
    }

    private val exportSettings =
        registerForActivityResult(ActivityResultContracts.CreateDocument()) { data ->
            // 无论选没选文件，在途标记与待写内容都清掉，不残留明文
            // 在内存字段里等下一次串档。
            val text = pendingExportContent
            pendingExportContent = null
            exportInFlight = false
            if (data != null && text != null) {
                runOnDefaultDispatcher {
                    try {
                        app.contentResolver.openOutputStream(
                            data
                        )!!.bufferedWriter().use {
                            it.write(text)
                        }
                        onMainDispatcher {
                            if (isAdded) snackbar(getString(R.string.action_export_msg)).show()
                        }
                    } catch (e: Exception) {
                        Logs.w(e)
                        onMainDispatcher {
                            if (isAdded) snackbar(e.readableMessage).show()
                        }
                    }
                }
            }
        }

    /**
     * 清理 cacheDir 里旧的分享备份文件（审核 #24）：分享文件含
     * 完整节点凭据（完整档），不能长期明文躺在缓存里。每次进
     * 备份页与每次分享前清掉旧的 share_backup_* 文件；正在被
     * 接收方读取的那份在下次清理时删（分享已完成足够久）。
     */
    private fun cleanShareCache() {
        runCatching {
            // 旧版分享用固定名（导出文件名）写 cacheDir，一并清掉。
            val legacyNames = setOf(
                WebDavBackup.exportFileName(false),
                WebDavBackup.exportFileName(true)
            )
            app.cacheDir.listFiles()
                ?.filter {
                    it.isFile && (it.name.startsWith(SHARE_CACHE_PREFIX) ||
                        it.name in legacyNames)
                }
                ?.forEach { it.delete() }
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        // 审核 #24：进备份页先清旧分享缓存，不留明文备份在 cacheDir。
        cleanShareCache()

        val binding = LayoutBackupBinding.bind(view)

        // 本地卡（设计图首屏）：只露两行——“备份到文件 >”点开是勾选 +
        // 导出/分享，“从文件恢复 >”直接选文件导入。细节藏在入口后面。
        binding.localContent.isVisible = false
        binding.localBackupRow.setOnClickListener {
            binding.localContent.isVisible = !binding.localContent.isVisible
        }
        binding.localRestoreRow.setOnClickListener {
            startFilesForResult(importFile, "*/*")
        }

        // Keyboard: on Android 15 edge-to-edge is enforced, so the manifest
        // adjustResize alone no longer shrinks this window (verified on the
        // user's Xiaomi 15: #14 still left the download button under the
        // keyboard). The ScrollView must therefore consume the IME inset
        // itself: paddingBottom = keyboard height gives the page room to
        // scroll the buttons above the keyboard.
        val scrollView = view as ScrollView
        var lastKeyboardPadding = -1
        fun applyKeyboardPadding(height: Int) {
            if (height != lastKeyboardPadding) {
                lastKeyboardPadding = height
                scrollView.updatePadding(bottom = height)
            }
        }
        ViewCompat.setOnApplyWindowInsetsListener(view) { _, insets ->
            val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            val navBottom =
                insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            applyKeyboardPadding(maxOf(imeBottom, navBottom))
            insets
        }
        // Fallback in case insets do not reach this fragment through
        // ViewPager2/CoordinatorLayout: measure the keyboard directly from
        // the decor view's visible frame. Only applies when a real keyboard
        // is up (>15% of the screen), so it cannot fight the insets path
        // when the keyboard is hidden.
        val decorView = requireActivity().window.decorView
        val globalLayoutListener = ViewTreeObserver.OnGlobalLayoutListener {
            val rect = Rect()
            decorView.getWindowVisibleDisplayFrame(rect)
            val keypadHeight = (decorView.height - rect.bottom).coerceAtLeast(0)
            if (keypadHeight > decorView.height * 0.15) {
                applyKeyboardPadding(keypadHeight)
            }
        }
        view.viewTreeObserver.addOnGlobalLayoutListener(globalLayoutListener)
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) {
                v.viewTreeObserver.removeOnGlobalLayoutListener(globalLayoutListener)
            }
        })
        // When a WebDAV field gains focus, scroll it above the keyboard
        // once the keyboard (and the padding above) is in place. The
        // field's rect is converted to ScrollView coordinates, because
        // the field now sits inside the collapsible WebDAV container,
        // not directly under the ScrollView's child.
        fun scrollFieldIntoView(field: View) {
            scrollView.postDelayed({
                val rect = Rect()
                field.getDrawingRect(rect)
                scrollView.offsetDescendantRectToMyCoords(field, rect)
                val visibleHeight = scrollView.height - scrollView.paddingBottom
                val target = (rect.bottom - visibleHeight).coerceAtLeast(0)
                if (target > scrollView.scrollY) {
                    scrollView.smoothScrollTo(0, target)
                }
            }, 300)
        }

        binding.resetSettings.setOnClickListener {
            RiftAlertDialogBuilder(requireContext()).setTitle(R.string.confirm)
                .setMessage(R.string.reset_settings_message)
                .setNegativeButton(R.string.no, null)
                .setPositiveButton(R.string.yes) { _, _ ->
                    DataStore.configurationStore.reset()
                    // 对话框按钮回调也可能在 Fragment detach 后才点到，同 needRestart
                    triggerFullRestart(if (isAdded) requireContext() else app)
                }
                .show()
        }

        // 导出内容（2026-11-10，规划第 5 项）：完整 / 匿名，只影响导出与
        // 分享；WebDAV 上传与自动备份永远用完整档。本次打开页面内有效，
        // 默认完整，不存盘。
        var exportAnonymous = false
        binding.exportTierGroup.setOnCheckedChangeListener { _, checkedId ->
            exportAnonymous = checkedId == R.id.export_tier_anonymous
        }

        binding.actionExport.setOnClickListener {
            // 审核 #24：在途守卫——上一份导出/分享没落地前不接受
            // 新的，防两份内容串档。
            if (exportInFlight) {
                snackbar(getString(R.string.backup_export_busy)).show()
                return@setOnClickListener
            }
            exportInFlight = true
            val generation = exportGeneration
            val anonymous = exportAnonymous
            runOnDefaultDispatcher {
                // 188：备份密码读不出来时 encryptIfNeeded 抛错防静默降级，
                // 这里必须接住提示，不能崩（与手动 WebDAV 上传同等处理）。
                // 内容先放本地变量，代次核对过才进 pending 字段。
                val content = try {
                    doBackup(
                        binding.backupConfigurations.isChecked,
                        binding.backupRules.isChecked,
                        binding.backupSettings.isChecked,
                        anonymous
                    )
                } catch (e: Exception) {
                    Logs.w(e)
                    onMainDispatcher {
                        if (generation != exportGeneration) {
                            return@onMainDispatcher
                        }
                        resetExportState()
                        if (isAdded) snackbar(e.readableMessage).show()
                    }
                    return@runOnDefaultDispatcher
                }
                onMainDispatcher {
                    // 已被复位/新导出接管：旧生成直接丢弃。
                    if (generation != exportGeneration) {
                        return@onMainDispatcher
                    }
                    // 生成期间页面已脱离（旋转/切页）：复位在途
                    // 状态，不把明文留给保留下来的实例顶下一次。
                    if (!isAdded) {
                        resetExportState()
                        return@onMainDispatcher
                    }
                    pendingExportContent = content
                    val launched = startFilesForResult(
                        exportSettings,
                        WebDavBackup.exportFileName(anonymous)
                    )
                    // 选择器拉不起来（无文件管理器等）不会有回调，
                    // 不复位就永久报忙。
                    if (!launched) resetExportState()
                }
            }
        }

        binding.actionShare.setOnClickListener {
            // 完整档含全部节点密钥与订阅链接，分享即外发：先弹一次确认，
            // 写明内容。匿名档已去掉隐私值，直接分享。
            if (!exportAnonymous) {
                RiftAlertDialogBuilder(requireContext()).setTitle(R.string.confirm)
                    .setMessage(R.string.share_full_backup_message)
                    .setNegativeButton(R.string.no, null)
                    .setPositiveButton(R.string.yes) { _, _ ->
                        shareBackup(
                            binding.backupConfigurations.isChecked,
                            binding.backupRules.isChecked,
                            binding.backupSettings.isChecked,
                            exportAnonymous
                        )
                    }
                    .show()
            } else {
                shareBackup(
                    binding.backupConfigurations.isChecked,
                    binding.backupRules.isChecked,
                    binding.backupSettings.isChecked,
                    exportAnonymous
                )
            }
        }

        // （本地“从文件恢复 >”行已接管选文件导入，见 local_restore_row。）

        // WebDAV backup (manual only, Nutstore by default)
        // Like Legado: the server field takes the bare root (/dav/),
        // Rift creates and uses the Rift subfolder itself. Older builds
        // stored the full .../dav/Rift/ address; normalize it back to
        // the root so the field matches what other apps show, without
        // changing where the file actually lives.
        if (DataStore.webdavServer.trimEnd('/') == WebDavBackup.LEGACY_FOLDER_SERVER.trimEnd('/')) {
            DataStore.webdavServer = WebDavBackup.DEFAULT_SERVER
        }
        binding.webdavServer.setText(DataStore.webdavServer)
        binding.webdavUsername.setText(DataStore.webdavUsername)
        val webdavDecrypted =
            WebDavBackup.decryptPassword(DataStore.webdavPasswordEncrypted)
        webdavPasswordDecryptFailed =
            DataStore.webdavPasswordEncrypted.isNotBlank() && webdavDecrypted == null
        if (webdavDecrypted != null) {
            binding.webdavPassword.setText(webdavDecrypted)
        }
        // 远程卡（设计图首屏）：标题“远程备份”固定；副标题按服务器显示
        // “WebDAV · 坚果云”或通用 WebDAV。圆点 + 状态；备份文件；
        // 立即备份（琥珀按钮 + 上次状态）；从云端恢复 >。
        // 点“编辑”才展开字段。
        val webdavConfigured = DataStore.webdavUsername.isNotBlank() &&
            !webdavDecrypted.isNullOrBlank()
        // 副标题：坚果云（默认服务器）时显示“WebDAV · 坚果云”，否则通用。
        val serverHost = runCatching {
            Uri.parse(DataStore.webdavServer).host
        }.getOrNull().orEmpty()
        binding.webdavSubtitle.text = if (serverHost.contains("jianguoyun")) {
            getString(R.string.backup_remote_subtitle)
        } else {
            getString(R.string.webdav_title)
        }
        binding.webdavFileNameValue.text = WebDavBackup.currentFileName()
        // “最近备份”两条（选项卡，设计图）：自动一条、手动一条。
        // 放在 updateWebdavLastBackup 之前定义——Kotlin 局部函数
        // 只能在声明点之后调用，updateWebdavLastBackup 里要调它。
        fun updateRecentBackups() {
            val autoTime = DataStore.autoBackupLastTime
            binding.recentBackupAuto.text = when {
                autoTime <= 0 -> getString(R.string.auto_backup_never)
                DataStore.autoBackupLastResult == AutoBackup.RESULT_SUCCESS ->
                    getString(
                        R.string.auto_backup_last_success,
                        formatAutoBackupTime(autoTime)
                    )
                // 审核 #25：没配 WebDAV 的跳过单独明示，不冒充失败
                // 更不冒充成功。
                DataStore.autoBackupLastResult ==
                    AutoBackup.RESULT_SKIPPED_NO_WEBDAV ->
                    getString(R.string.auto_backup_skipped_no_webdav)
                else -> getString(
                    R.string.auto_backup_last_failed,
                    formatAutoBackupTime(autoTime)
                )
            }
            val manualTime = DataStore.webdavLastUploadTime
            binding.recentBackupManual.text = when {
                manualTime <= 0 -> getString(R.string.webdav_last_backup_never)
                DataStore.webdavLastUploadResult == "success" ->
                    getString(
                        R.string.webdav_last_backup_success,
                        formatAutoBackupTime(manualTime)
                    )
                else -> getString(
                    R.string.webdav_last_backup_failed,
                    formatAutoBackupTime(manualTime)
                )
            }
            // autoBackupStatus 仍保留（gone），供旧逻辑复用；首屏看
            // 最近备份两条就够了。
            binding.autoBackupStatus.text = binding.recentBackupAuto.text
        }
        // “上次”行（设计图）：“成功”绿字、“失败”红字；分隔用“·”。
        // 颜色只上在结果词上——用“·”定位，中文“成功/失败”与英文
        // “OK/failed”都适用；没“·”就原样返回，不崩。
        fun lastBackupText(time: Long, result: String): CharSequence {
            if (time <= 0) return getString(R.string.webdav_last_backup_never)
            // 审核 #25：自动备份因未配 WebDAV 跳过时明示，不显示成
            // 一次失败（更不是成功）。
            if (result == AutoBackup.RESULT_SKIPPED_NO_WEBDAV) {
                return getString(R.string.auto_backup_skipped_no_webdav)
            }
            val ok = result == "success"
            val raw = getString(
                if (ok) R.string.webdav_last_backup_success
                else R.string.webdav_last_backup_failed,
                formatAutoBackupTime(time)
            )
            val start = raw.lastIndexOf('·') + 2
            if (start <= 1 || start >= raw.length) return raw
            return SpannableString(raw).apply {
                setSpan(
                    ForegroundColorSpan(
                        requireContext().getColor(
                            if (ok) R.color.color_rift_success
                            else R.color.color_rift_danger
                        )
                    ),
                    start, raw.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
        }
        // “立即备份”行右端：最近一次 WebDAV 备份（手动或自动取较新的）。
        // 同时刷新选项卡的“最近备份”两条（自动一条、手动一条）。
        fun updateWebdavLastBackup() {
            val manualTime = DataStore.webdavLastUploadTime
            val autoTime = DataStore.autoBackupLastTime
            val (time, result) = if (manualTime >= autoTime) {
                manualTime to DataStore.webdavLastUploadResult
            } else {
                autoTime to DataStore.autoBackupLastResult
            }
            binding.webdavLastBackup.text = lastBackupText(time, result)
            updateRecentBackups()
        }
        updateWebdavLastBackup()
        // 状态行（设计图）：状态词在左、域名在右，分两栏；域名为空时右栏隐藏。
        var webdavProbeResult: Boolean? = null
        fun updateWebdavStatus() {
            binding.webdavHost.text = serverHost
            binding.webdavHost.isVisible = serverHost.isNotBlank()
            binding.webdavStatus.text = when {
                webdavPasswordDecryptFailed -> getString(R.string.webdav_decrypt_failed)
                !webdavConfigured -> getString(R.string.webdav_bind)
                webdavProbeResult == null -> getString(R.string.webdav_configured)
                webdavProbeResult == true -> getString(R.string.webdav_probe_ok)
                else -> getString(R.string.webdav_probe_failed)
            }
        }
        updateWebdavStatus()
        // WebDAV connectivity dot: probe once on page load when an
        // account is configured (so the first glance already shows it).
        // Gray = not probed, green = reachable, red = failed. A failed
        // probe never blocks the manual rows below it.
        var webdavProbed = false
        fun probeWebdav() {
            if (webdavProbed || !webdavConfigured) return
            webdavProbed = true
            binding.webdavStatus.text = getString(R.string.webdav_probe_checking)
            val server = binding.webdavServer.text.toString().trim()
            val username = binding.webdavUsername.text.toString().trim()
            val password = binding.webdavPassword.text.toString()
            if (username.isBlank() || password.isBlank()) return
            runOnDefaultDispatcher {
                val ok = runCatching {
                    WebDavBackup.probe(server, username, password)
                }.getOrDefault(false)
                onMainDispatcher {
                    if (!isAdded) return@onMainDispatcher
                    webdavProbeResult = ok
                    binding.webdavDot.setTextColor(
                        requireContext().getColor(
                            if (ok) R.color.color_rift_success
                            else R.color.color_rift_danger
                        )
                    )
                    updateWebdavStatus()
                }
            }
        }
        probeWebdav()
        // “编辑”打开抽屉：服务器/账号/密码字段。未配置时它就是绑定入口。
        binding.webdavContent.isVisible = false
        binding.webdavEditButton.setOnClickListener {
            binding.webdavContent.isVisible = !binding.webdavContent.isVisible
        }
        listOf(
            binding.webdavServer, binding.webdavUsername, binding.webdavPassword
        ).forEach { field ->
            field.setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) scrollFieldIntoView(field)
            }
        }

        // 立即备份（设计图：琥珀按钮）。点之前先保存编辑框里的账号密码
        // （若用户刚改过），再上传。上传后刷新“上次”与最近备份。
        binding.webdavUploadButton.setOnClickListener {
            val saved = readAndSaveWebdav(binding) ?: run {
                snackbar(getString(R.string.webdav_decrypt_failed)).show()
                return@setOnClickListener
            }
            val (server, username, password) = saved
            runOnDefaultDispatcher {
                try {
                    // 191: WebDAV 永远完整档（与自动备份同口径）。
                    // 本地导出的三勾选只影响本地文件/分享，绝不能
                    // 带上云——取消勾选后点立即备份会把云端主文件
                    // 覆盖成部分备份。
                    // 201：手动与自动同走 uploadWithHistory——先写
                    // 历史副本（保留份数同自动备份）、再写主文件。
                    // 历史/主文件任一步失败都抛错进下面 catch 明示
                    // 且记 failed，主文件不会在历史没留住时被顶掉；
                    // 只有轮转清理失败时备份已成功，单独弹提示说明，
                    // 不记 failed 骗用户重传。
                    val backup = doBackup(true, true, true)
                    val uploadResult = WebDavBackup.uploadWithHistory(
                        server, username, password, backup,
                        AutoBackup.HISTORY_KEEP
                    )
                    DataStore.webdavLastUploadTime = System.currentTimeMillis()
                    DataStore.webdavLastUploadResult = "success"
                    onMainDispatcher {
                        if (!isAdded) return@onMainDispatcher
                        webdavProbeResult = true
                        binding.webdavDot.setTextColor(
                            requireContext().getColor(R.color.color_rift_success)
                        )
                        updateWebdavStatus()
                        updateWebdavLastBackup()
                        snackbar(
                            if (uploadResult.pruneError != null) {
                                getString(
                                    R.string.webdav_upload_prune_failed,
                                    uploadResult.pruneError
                                )
                            } else {
                                getString(R.string.webdav_upload_success)
                            }
                        ).show()
                    }
                } catch (e: Exception) {
                    Logs.w(e)
                    DataStore.webdavLastUploadTime = System.currentTimeMillis()
                    DataStore.webdavLastUploadResult = "failed"
                    onMainDispatcher {
                        if (!isAdded) return@onMainDispatcher
                        updateWebdavLastBackup()
                        snackbar(e.readableMessage).show()
                    }
                }
            }
        }

        binding.webdavRestoreRow.setOnClickListener {
            val saved = readAndSaveWebdav(binding) ?: run {
                snackbar(getString(R.string.webdav_decrypt_failed)).show()
                return@setOnClickListener
            }
            val (server, username, password) = saved
            // A9: the download leads into the import dialog, so it
            // shares the import's lifecycle scope.
            runOnLifecycleDispatcher {
                try {
                    val text = WebDavBackup.download(server, username, password)
                    importFromJsonText(text)
                } catch (e: Exception) {
                    Logs.w(e)
                    onMainDispatcher {
                        if (isAdded) snackbar(e.readableMessage).show()
                    }
                }
            }
        }

        // ---- Options card：默认收起，卡头副标题一行摘要（自动备份
        // 开/关 · 备份密码已设置/未设置），点卡头展开开关、文件名、
        // 备份密码、保留策略、最近备份。与远程/本地两卡同模式：
        // 细节容器 gone、点入口切换，收起状态不记忆。恢复策略
        // （覆盖/合并）不在此卡，改到导入对话框里选。----
        // updateRecentBackups 定义在前面（updateWebdavLastBackup 之前），
        // 这里直接调。
        binding.optionsContent.isVisible = false
        binding.optionsHeader.setOnClickListener {
            binding.optionsContent.isVisible = !binding.optionsContent.isVisible
            binding.optionsChevron.rotation =
                if (binding.optionsContent.isVisible) 90f else 0f
        }
        // 摘要行随自动备份开关与备份密码状态实时更新（开关监听与
        // updatePassphraseRow 里各调一次，初始化由后者带出）。
        fun updateOptionsSummary() {
            binding.optionsSummary.text = getString(
                R.string.backup_options_summary,
                getString(
                    if (DataStore.autoBackupEnabled) R.string.backup_options_on
                    else R.string.backup_options_off
                ),
                getString(
                    if (BackupCrypto.hasPassphrase()) R.string.backup_passphrase_is_set
                    else R.string.backup_passphrase_not_set
                )
            )
        }
        // 备份文件名（选项卡）：本地导出、手动上传与自动备份共用。
        // 失焦或按完成时校验并存盘；非法名字弹提示、恢复旧值。
        fun saveBackupFileName() {
            val normalized = WebDavBackup.normalizeFileName(
                binding.backupFileNameInput.text.toString()
            )
            if (normalized == null) {
                snackbar(getString(R.string.backup_file_name_invalid)).show()
                binding.backupFileNameInput.setText(DataStore.backupFileName)
                binding.backupFileNameInput.setSelection(
                    binding.backupFileNameInput.text.length
                )
                return
            }
            if (normalized != DataStore.backupFileName) {
                DataStore.backupFileName = normalized
            }
            // 补了 .json 后缀时把规范化后的名字写回输入框与远程卡。
            binding.backupFileNameInput.setText(normalized)
            binding.backupFileNameInput.setSelection(
                binding.backupFileNameInput.text.length
            )
            binding.webdavFileNameValue.text = normalized
        }
        binding.backupFileNameInput.setText(DataStore.backupFileName)
        binding.backupFileNameInput.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) scrollFieldIntoView(binding.backupFileNameInput)
            else saveBackupFileName()
        }
        binding.backupFileNameInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                saveBackupFileName()
                binding.backupFileNameInput.clearFocus()
                true
            } else false
        }
        // 备份密码（181，选项卡，文件名行下方）：未设 = 明文备份；
        // 设了 = 完整备份全部加密（匿名档仍明文）。点行设置/修改/清除，
        // 行尾只显示已设置/未设置，密码本身永不回显。
        fun updatePassphraseRow() {
            binding.backupPassphraseValue.text = getString(
                if (BackupCrypto.hasPassphrase()) R.string.backup_passphrase_is_set
                else R.string.backup_passphrase_not_set
            )
            updateOptionsSummary()
        }
        updatePassphraseRow()
        binding.backupPassphraseRow.setOnClickListener {
            showPassphraseDialog { updatePassphraseRow() }
        }
        binding.autoBackupSwitch.isChecked = DataStore.autoBackupEnabled
        binding.autoBackupSwitch.setOnCheckedChangeListener { _, checked ->
            DataStore.autoBackupEnabled = checked
            if (!checked) AutoBackup.cancel()
            updateOptionsSummary()
        }
        updateRecentBackups()
    }

    private fun formatAutoBackupTime(timeMillis: Long): String {
        // 设计图只写时间（上次 06:20）；当天内只显示 HH:mm，
        // 跨天才带日期，避免“昨天几点”说不清。
        val pattern = if (DateUtils.isToday(timeMillis)) "HH:mm" else "MM-dd HH:mm"
        return SimpleDateFormat(pattern, Locale.getDefault())
            .format(Date(timeMillis))
    }

    /**
     * Saves the current WebDAV fields and returns them, or null when
     * saving must not happen. Null happens in two cases, both of which
     * must leave the stored ciphertext untouched: (1) decryption failed
     * at load and the user has not typed a new password yet, so the
     * empty field is not an intentional clear; (2) encryption itself
     * failed, so there is no safe ciphertext to store.
     */
    private fun readAndSaveWebdav(binding: LayoutBackupBinding): Triple<String, String, String>? {
        val server = binding.webdavServer.text.toString().trim()
            .ifEmpty { WebDavBackup.DEFAULT_SERVER }
        val username = binding.webdavUsername.text.toString().trim()
        val password = binding.webdavPassword.text.toString()
        if (webdavPasswordDecryptFailed && password.isEmpty()) {
            return null
        }
        // 先校验、后存盘：空账号/空密码误点上传时，旧的有效配置
        // 绝不能被空值覆盖。校验失败仍返回 Triple，让调用方走
        // WebDavBackup 的 require 报错并提示用户，但不写盘。
        if (username.isBlank() || password.isBlank()) {
            return Triple(server, username, password)
        }
        val encrypted = try {
            WebDavBackup.encryptPassword(password)
        } catch (e: Exception) {
            Logs.w(e)
            return null
        }
        webdavPasswordDecryptFailed = false
        DataStore.webdavServer = server
        DataStore.webdavUsername = username
        DataStore.webdavPasswordEncrypted = encrypted
        return Triple(server, username, password)
    }

    // Backup content lives in BackupContent so the auto-backup worker
    // builds byte-identical files without a UI. Same sections, same order.
    // anonymous (plan item 5) is export/share only; WebDAV upload and
    // auto backup call this without it and always get the full backup.
    // 181: a set backup passphrase encrypts the full backup here, so
    // local export, share and manual WebDAV upload all write the
    // envelope (auto backup does the same in AutoBackupWorker). The
    // anonymous tier stays plain on purpose: it carries no credentials
    // and exists to be shared — encrypting it would force the user to
    // hand out the very passphrase that protects the real backups.
    // No passphrase set = the plain JSON, unchanged. Callers all run
    // this on a background dispatcher (key derivation is expensive).
    fun doBackup(
        profile: Boolean, rule: Boolean, setting: Boolean,
        anonymous: Boolean = false
    ): String {
        val json = BackupContent.build(profile, rule, setting, anonymous)
        return if (anonymous) json else BackupCrypto.encryptIfNeeded(json)
    }

    /**
     * Set / change / clear the backup passphrase (181). The dialog
     * always carries the forgot-passphrase warning; clearing asks
     * once more. No current-passphrase check: the WebDAV password is
     * shown in plain text on this same page, and a forgotten
     * passphrase must never lock the user into encrypting every
     * future backup with a passphrase they no longer know. Phone
     * unlock is the gate, same as the rest of this page.
     */
    private fun showPassphraseDialog(onChanged: () -> Unit) {
        if (!isAdded) return
        val context = requireContext()
        val newInput = EditText(context).apply {
            hint = getString(R.string.backup_passphrase_new)
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_PASSWORD
            maxLines = 1
        }
        val confirmInput = EditText(context).apply {
            hint = getString(R.string.backup_passphrase_confirm)
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_PASSWORD
            maxLines = 1
        }
        val warning = TextView(context).apply {
            text = getString(R.string.backup_passphrase_warning)
        }
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp2px(24), dp2px(4), dp2px(24), dp2px(4))
            addView(warning)
            addView(newInput.withPasswordToggle())
            addView(confirmInput.withPasswordToggle())
        }
        val builder = RiftAlertDialogBuilder(context)
            .setTitle(R.string.backup_passphrase_set_title)
            .setView(container)
            .setPositiveButton(R.string.confirm) { _, _ -> }
            .setNegativeButton(android.R.string.cancel, null)
        if (BackupCrypto.hasPassphrase()) {
            builder.setNeutralButton(R.string.backup_passphrase_clear) { _, _ ->
                RiftAlertDialogBuilder(context)
                    .setTitle(R.string.confirm)
                    .setMessage(R.string.backup_passphrase_clear_message)
                    .setNegativeButton(R.string.no, null)
                    .setPositiveButton(R.string.yes) { _, _ ->
                        BackupCrypto.clearPassphrase()
                        // 188：清/换密码后调度自动备份，让云端主文件尽快
                        // 跟上新状态（历史副本仍是旧状态，随轮转挤掉）。
                        AutoBackup.schedule(force = true)
                        onChanged()
                        snackbar(getString(R.string.backup_passphrase_cleared)).show()
                    }
                    .show()
            }
        }
        val dialog = builder.create()
        dialog.show()
        // 校验不过不关对话框（同设置 DNS 的做法）：接管确定按钮，
        // 空/不一致只提示，校验通过才存盘关框。
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
            val passphrase = newInput.text.toString()
            when {
                passphrase.isEmpty() ->
                    snackbar(getString(R.string.backup_passphrase_empty)).show()
                passphrase.length < 8 || passphrase.isBlank() ->
                    snackbar(getString(R.string.backup_passphrase_too_short)).show()
                passphrase != confirmInput.text.toString() ->
                    snackbar(getString(R.string.backup_passphrase_mismatch)).show()
                else -> {
                    try {
                        BackupCrypto.setPassphrase(passphrase)
                        // 188：设/换密码后调度自动备份，云端明文/旧密码
                        // 主文件尽快换成新密码加密（历史副本随轮转挤掉）。
                        AutoBackup.schedule(force = true)
                        dialog.dismiss()
                        onChanged()
                        snackbar(getString(R.string.backup_passphrase_saved)).show()
                    } catch (e: Exception) {
                        Logs.w(e)
                        snackbar(e.readableMessage).show()
                    }
                }
            }
        }
    }

    // 生成备份文件并调系统分享。由 actionShare 与完整档确认框共用。
    private fun shareBackup(
        backupConfigurations: Boolean, backupRules: Boolean, backupSettings: Boolean,
        exportAnonymous: Boolean
    ) {
        // 审核 #24：与导出共用在途守卫，内容走本地变量，缓存文件
        // 唯一命名（旧固定名会被下一次分享覆盖、接收方读到串档
        // 内容），写新文件前先清旧分享缓存不留明文残留。
        if (exportInFlight) {
            snackbar(getString(R.string.backup_export_busy)).show()
            return
        }
        exportInFlight = true
        val generation = exportGeneration
        runOnDefaultDispatcher {
            // 188：同导出，密码读不出来抛错要接住，不能崩。
            val text = try {
                doBackup(
                    backupConfigurations,
                    backupRules,
                    backupSettings,
                    exportAnonymous
                )
            } catch (e: Exception) {
                Logs.w(e)
                if (generation == exportGeneration) exportInFlight = false
                onMainDispatcher {
                    if (isAdded && generation == exportGeneration) {
                        snackbar(e.readableMessage).show()
                    }
                }
                return@runOnDefaultDispatcher
            }
            app.cacheDir.mkdirs()
            cleanShareCache()
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US)
                .format(Date())
            val cacheFile = File(
                app.cacheDir,
                SHARE_CACHE_PREFIX + stamp + "_" +
                    WebDavBackup.exportFileName(exportAnonymous)
            )
            try {
                cacheFile.writeText(text)
            } catch (e: Exception) {
                Logs.w(e)
                if (generation == exportGeneration) exportInFlight = false
                cacheFile.delete()
                onMainDispatcher {
                    if (isAdded && generation == exportGeneration) {
                        snackbar(e.readableMessage).show()
                    }
                }
                return@runOnDefaultDispatcher
            }
            if (generation == exportGeneration) exportInFlight = false
            onMainDispatcher {
                if (!isAdded || generation != exportGeneration) {
                    return@onMainDispatcher
                }
                startActivity(
                    Intent.createChooser(
                        Intent(Intent.ACTION_SEND).setType("application/json")
                            .setFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            .putExtra(
                                Intent.EXTRA_STREAM, FileProvider.getUriForFile(
                                    app, BuildConfig.APPLICATION_ID + ".cache", cacheFile
                                )
                            ), app.getString(R.string.abc_shareactionprovider_share_with)
                    )
                )
            }
        }
    }

    val importFile = registerForActivityResult(ActivityResultContracts.GetContent()) { file ->
        if (file != null) {
            // A9: import callbacks run in the fragment's lifecycle
            // scope, not GlobalScope, so a destroyed page cannot be
            // hit by requireContext() in a late callback.
            runOnLifecycleDispatcher {
                try {
                    startImport(file)
                } catch (e: Exception) {
                    Logs.w(e)
                    onMainDispatcher {
                        try {
                            if (isAdded) snackbar(e.readableMessage).show()
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        }
    }

    suspend fun startImport(file: Uri) {
        val resolver = context?.contentResolver ?: return
        // 不按文件名把关：浏览器/系统下载重名会加「 (1)」后缀
        // （rift_backup.json (1)），微信等转发也会改扩展名，
        // 名字对不对不说明内容是不是备份。是否备份由内容校验
        // 定（importFromText 的 JSON 解析＋版本＋结构识别，
        // 与 WebDAV 下载路同一口径）。只在读入前按大小拦一道，
        // 防误选大文件整读进内存；大小查不到时靠读后长度上限。
        val fileSize = try {
            resolver.query(file, null, null, null, null)
                ?.use { cursor ->
                    if (!cursor.moveToFirst()) return@use null
                    val idx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (idx < 0 || cursor.isNull(idx)) null else cursor.getLong(idx)
                }
        } catch (e: Exception) {
            Logs.w(e)
            null
        }
        if (fileSize != null && fileSize > MAX_BACKUP_BYTES) {
            onMainDispatcher {
                if (isAdded) snackbar(getString(R.string.invalid_backup_file)).show()
            }
            return
        }

        val text = try {
            (resolver.openInputStream(file) ?: run {
                onMainDispatcher {
                    if (isAdded) snackbar(getString(R.string.invalid_backup_file)).show()
                }
                return
            }).use {
                // 大小预查查不到/提供方报假大小时也不能无上限
                // readText：限量读 64MB+1，超限按无效文件处理。
                readBackupTextLimited(it, MAX_BACKUP_BYTES)
            } ?: run {
                onMainDispatcher {
                    if (isAdded) snackbar(getString(R.string.invalid_backup_file)).show()
                }
                return
            }
        } catch (e: Exception) {
            Logs.w(e)
            onMainDispatcher {
                if (isAdded) snackbar(getString(R.string.invalid_backup_file)).show()
            }
            return
        }
        importFromText(text)
    }

    /** WebDAV download path: same content-checked import as a local file. */
    suspend fun importFromJsonText(text: String) {
        importFromText(text)
    }

    /**
     * Shared restore entry (181): an encrypted envelope is decrypted
     * first — silently with the stored passphrase when it matches,
     * otherwise by prompting — and only the decrypted JSON reaches
     * the existing parse/version/dialog path. Plain backups take
     * exactly the old path. A wrong passphrase imports nothing.
     * Runs on the lifecycle Default dispatcher; dialogs hop to main.
     */
    private suspend fun importFromText(text: String) {
        if (text.length > 64 * 1024 * 1024) {
            onMainDispatcher {
                if (isAdded) snackbar(getString(R.string.invalid_backup_file)).show()
            }
            return
        }
        if (!BackupCrypto.isEncrypted(text)) {
            parseAndShowImport(text)
            return
        }
        val stored = BackupCrypto.storedPassphrase()
        if (stored != null) {
            val plain = try {
                BackupCrypto.decrypt(text, stored)
            } catch (e: Exception) {
                Logs.w(e)
                null
            }
            if (plain != null) {
                parseAndShowImport(plain)
                return
            }
        }
        onMainDispatcher {
            if (isAdded) showDecryptPrompt(text)
        }
    }

    private suspend fun parseAndShowImport(text: String) {
        suspend fun invalid() = onMainDispatcher {
            if (isAdded) snackbar(getString(R.string.invalid_backup_file)).show()
        }
        val content = try {
            JSONObject(text)
        } catch (e: Exception) {
            Logs.w(e)
            invalid()
            return
        }
        val version = content.optInt("version", 0)
        // 审核 #33：区分「需升级」与「损坏」——版本高于本版是备份
        // 来自更新的 Rift，提示升级；版本缺失/非正才是文件损坏。
        // 以前两者同一句「无效的备份文件」，用户无从判断该升级
        // 还是该换文件。
        if (version > BackupContent.BACKUP_VERSION) {
            onMainDispatcher {
                if (isAdded) {
                    snackbar(
                        getString(R.string.backup_version_too_new, version)
                    ).show()
                }
            }
            return
        }
        if (version < 1) {
            invalid()
            return
        }
        // v4：version 合法但既无 sections 段、又无旧版顶层段的
        // 是损坏文件，不进对话框。v1–v3 旧备份走顶层段迁移路。
        if (!BackupContainer.isRecognized(content)) {
            invalid()
            return
        }
        showImportDialog(content)
    }

    /**
     * Passphrase prompt for an encrypted backup. Confirm decrypts on
     * the lifecycle dispatcher; a wrong passphrase keeps the dialog
     * open for another try and imports nothing. Cancel aborts the
     * restore before anything is written, including a cancel that
     * lands while decryption is still running.
     */
    private fun showDecryptPrompt(encryptedText: String) {
        if (!isAdded) return
        val context = requireContext()
        val input = EditText(context).apply {
            hint = getString(R.string.backup_passphrase_title)
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_PASSWORD
            maxLines = 1
        }
        val message = TextView(context).apply {
            text = getString(R.string.backup_encrypted_message)
        }
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp2px(24), dp2px(4), dp2px(24), dp2px(4))
            addView(message)
            addView(input.withPasswordToggle())
        }
        var cancelled = false
        val dialog = RiftAlertDialogBuilder(context)
            .setTitle(R.string.backup_encrypted_title)
            .setView(container)
            .setPositiveButton(R.string.backup_import) { _, _ -> }
            .setNegativeButton(android.R.string.cancel) { _, _ -> cancelled = true }
            .create()
        dialog.setOnCancelListener { cancelled = true }
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener { button ->
            val passphrase = input.text.toString()
            if (passphrase.isEmpty()) {
                snackbar(getString(R.string.backup_passphrase_empty)).show()
                return@setOnClickListener
            }
            button.isEnabled = false
            runOnLifecycleDispatcher {
                val plain = try {
                    BackupCrypto.decrypt(encryptedText, passphrase)
                } catch (e: Exception) {
                    Logs.w(e)
                    null
                }
                if (cancelled) return@runOnLifecycleDispatcher
                if (plain == null) {
                    onMainDispatcher {
                        button.isEnabled = true
                        if (isAdded) {
                            snackbar(getString(R.string.backup_passphrase_wrong)).show()
                        }
                    }
                } else {
                    if (cancelled) return@runOnLifecycleDispatcher
                    onMainDispatcher { dialog.dismiss() }
                    parseAndShowImport(plain)
                }
            }
        }
    }

    // Set by finishImport when a later transaction fails after an
    // earlier one already committed (A10). Two Room databases cannot
    // share one transaction, so a part-way failure is reported as
    // "partially applied" instead of a generic failure.
    private var importPartiallyApplied = false

    // 审核 #5：finishImport 清理失效引用/合并跳过的汇总提示。
    // 非空时恢复后先弹窗告知再重启，不静默清理、不静默跳过。
    private var importNotice: String? = null

    private suspend fun showImportDialog(content: JSONObject) {
        onMainDispatcher {
            // A9: no dialog, no requireContext(), on a dead page.
            if (!isAdded) return@onMainDispatcher
            val import = LayoutImportBinding.inflate(layoutInflater)
            // 审核 #12：匿名备份恢复前明示——凭据/订阅链接/名单已被
            // 抹除，覆盖恢复会用空值顶掉现有配置，节点连不上。
            import.backupAnonymousWarning.isVisible =
                content.optBoolean("anonymous", false)
            // v4 分段容器与 v1–v3 顶层段都认（BackupContainer）。
            if (!BackupContainer.hasSection(
                    content, BackupContainer.SECTION_PROFILES
                )
            ) {
                import.backupConfigurations.isVisible = false
            }
            if (!BackupContainer.hasSection(
                    content, BackupContainer.SECTION_RULES
                )
            ) {
                import.backupRules.isVisible = false
            }
            if (!BackupContainer.hasSection(
                    content, BackupContainer.SECTION_SETTINGS
                )
            ) {
                import.backupSettings.isVisible = false
            }
            // 恢复范围（2026-11-10，规划第 2 项）：先二选一，再由勾选微调。
            // 仅恢复配置 = 节点、分组与规则，不动应用设置；恢复全部数据 =
            // 再加设置。没有设置段可排时，范围选择没有意义，整组隐藏。
            // 单选只是预设勾选的快捷方式，不与勾选双向同步。
            val hasProfiles = BackupContainer.hasSection(
                content, BackupContainer.SECTION_PROFILES
            )
            val hasRules = BackupContainer.hasSection(
                content, BackupContainer.SECTION_RULES
            )
            val hasSettings = BackupContainer.hasSection(
                content, BackupContainer.SECTION_SETTINGS
            )
            import.restoreScopeGroup.isVisible =
                hasSettings && (hasProfiles || hasRules)
            import.restoreScopeGroup.setOnCheckedChangeListener { _, checkedId ->
                if (checkedId == R.id.restore_scope_config_only) {
                    import.backupConfigurations.isChecked = hasProfiles
                    import.backupRules.isChecked = hasRules
                    import.backupSettings.isChecked = false
                } else {
                    import.backupConfigurations.isChecked = hasProfiles
                    import.backupRules.isChecked = hasRules
                    import.backupSettings.isChecked = hasSettings
                }
            }
            // 恢复策略（设计图实施，0.2.24 -9）：覆盖/合并，挪到导入对话框。
            // 默认取上次存的值；点“恢复”时把本次选择存回 DataStore，
            // finishImport 读它决定是清空重建还是合并。
            import.restoreStrategyGroup.check(
                if (DataStore.restoreStrategy == 1) R.id.restore_strategy_merge
                else R.id.restore_strategy_overwrite
            )
            RiftAlertDialogBuilder(requireContext()).setTitle(R.string.backup_import)
                .setView(import.root)
                .setPositiveButton(R.string.backup_import) { _, _ ->
                    // A9: aborting here is safe — finishImport has not
                    // run yet, so nothing has been written.
                    if (!isAdded) return@setPositiveButton
                    DataStore.restoreStrategy =
                        if (import.restoreStrategyGroup.checkedRadioButtonId ==
                            R.id.restore_strategy_merge
                        ) 1 else 0
                    // S-B8: remember whether the VPN was running
                    // before stopping it for the import, so a failed
                    // import can try to bring it back up.
                    val vpnWasRunning = DataStore.serviceState.canStop
                    RiftApp.stopService()

                    val binding = LayoutProgressBinding.inflate(layoutInflater)
                    binding.content.text = getString(R.string.backup_importing)
                    val dialog = RiftAlertDialogBuilder(requireContext())
                        .setView(binding.root)
                        .setCancelable(false)
                        .show()
                    dialog.applyRiftGlass()
                    runOnLifecycleDispatcher {
                        var webdavKept = false
                        runCatching {
                            webdavKept = finishImport(
                                content,
                                import.backupConfigurations.isChecked,
                                import.backupRules.isChecked,
                                import.backupSettings.isChecked
                            )
                            // A config change landed: schedule an auto backup.
                            AutoBackup.schedule()
                            // 审核 #5：有清理/跳过提示时先弹窗再重启，
                            // 与 webdavKept 同一条路，不被重启吞掉。
                            if (!webdavKept && importNotice == null) {
                                triggerFullRestart(if (isAdded) requireContext() else app)
                            }
                        }.onFailure {
                            Logs.w(it)
                            // S-B8: a failed import must not leave the
                            // VPN stopped. Best effort — if the stop
                            // broadcast is still propagating, the
                            // start may race it, but leaving it
                            // stopped for certain is worse.
                            if (vpnWasRunning) RiftApp.startService()
                            onMainDispatcher {
                                if (isAdded) {
                                    val message = if (importPartiallyApplied) {
                                        getString(R.string.backup_import_partial) +
                                            "\n" + it.readableMessage
                                    } else {
                                        it.readableMessage
                                    }
                                    alert(message).tryToShow()
                                }
                            }
                        }

                        onMainDispatcher {
                            try {
                                if (dialog.isShowing) dialog.dismiss()
                            } catch (_: Exception) {
                            }
                            // A8: a decrypt-failure restore must reach
                            // the user as its own notice, before the
                            // restart that would otherwise swallow it.
                            // 审核 #5：清理/跳过提示同理合并进这个弹窗。
                            if ((webdavKept || importNotice != null) && isAdded) {
                                val message = listOfNotNull(
                                    importNotice,
                                    if (webdavKept) {
                                        getString(R.string.backup_import_webdav_kept)
                                    } else null
                                ).joinToString("\n")
                                RiftAlertDialogBuilder(requireContext())
                                    .setMessage(message)
                                    .setCancelable(false)
                                    .setPositiveButton(android.R.string.ok) { _, _ ->
                                        // 同 needRestart：按钮回调可能在 detach 后才点到
                                        triggerFullRestart(if (isAdded) requireContext() else app)
                                    }
                                    .create()
                                    .tryToShow()
                            }
                        }
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    fun finishImport(
        content: JSONObject, profile: Boolean, rule: Boolean, setting: Boolean
    ): Boolean {
        importPartiallyApplied = false
        importNotice = null
        // 先全量解析再写库（解析一段就 reset 一段会让后段失败时
        // 前段已被清空）。v4 容忍口径：单条损坏/重复只跳过该条
        // 并计数（skippedItems，恢复后弹窗告知），不整包失败；
        // 不认识的段与字段从不被索取，自然跳过。v1–v3 旧备份
        // 经 BackupContainer.sectionItems 顶层段兼容读。
        var profiles: List<ProxyEntity>? = null
        var groups: List<ProxyGroup>? = null
        var rules: List<RuleEntity>? = null
        var settings: List<KeyValuePair>? = null
        var skippedItems = 0
        var movedToUngrouped = 0
        // 壳补齐标记本次导入被重置（见 settings 恢复处）：
        // 恢复提示里明示下次启动会补齐一次，不静默改名单。
        var shellHealReset = false
        // JSON 旁路（subscriptionExtras 段）：null = 备份里没有
        // 这一段（v3 旧备份/未导节点段），不动本机旁路；非 null
        // （含空 map）在写库后按覆盖/合并语义应用，见文末。
        var subscriptionExtras: Map<Long, JSONObject>? = null
        // 手动节点标记（随节点段的 manualProfiles 段）：null =
        // 备份里没有这一段（旧备份），此时回退读 settings 段
        // 的 manualProfile_ 镜像（legacyManualProfileIds）；
        // 非 null（含空集）以本段为准。两者都只在恢复节点段
        // 时应用并校验目标（存在且在订阅组）；只恢复设置时
        // 一律不应用——源机 id 撞上本机订阅节点会误标护住它、
        // 订阅更新再也管不了。settings 段里的标记键在下面
        // 统一剥离，不走 settings 写入路。
        var manualProfileIds: Set<Long>? = null
        var legacyManualProfileIds: Set<Long>? = null
        // H1：逐段记原始条数与解析跳过数，写库前过
        // BackupContainer.sectionLossIsSuspicious 守卫——整段
        // 损坏/未来版本全跳过时中止，不让覆盖 reset 清本机。
        val sectionRawCounts = mutableMapOf<String, Int>()
        val sectionSkippedCounts = mutableMapOf<String, Int>()
        fun <T> parseSection(
            name: String, create: (Parcel) -> T
        ): List<T>? {
            val items = BackupContainer.sectionItems(content, name)
                ?: return null
            sectionRawCounts[name] = items.length()
            val parsed = BackupContainer.parseItems(items) { encoded ->
                val data = Util.b64Decode(encoded)
                val parcel = Parcel.obtain()
                try {
                    parcel.unmarshall(data, 0, data.size)
                    parcel.setDataPosition(0)
                    create(parcel)
                } finally {
                    parcel.recycle()
                }
            }
            skippedItems += parsed.skipped
            sectionSkippedCounts[name] = parsed.skipped
            if (parsed.skipped > 0) {
                Logs.w(
                    "Backup import: skipped ${parsed.skipped} bad " +
                        "item(s) in section $name"
                )
            }
            return parsed.items
        }
        if (profile) {
            profiles = parseSection(BackupContainer.SECTION_PROFILES) {
                ProxyEntity.CREATOR.createFromParcel(it)
            }
            if (profiles != null) {
                groups = parseSection(BackupContainer.SECTION_GROUPS) {
                    ProxyGroup.CREATOR.createFromParcel(it)
                }
                if (groups == null) {
                    // 备份里只有节点、没有分组（旧备份/只导节点的
                    // 备份）：节点改到未分组种子组，不让整个导入
                    // 失败；groups 留 null，写库时不动现有分组表。
                    val ungroupedId = GroupManager.ensureUngroupedGroup().id
                    for (p in profiles) p.groupId = ungroupedId
                }
                val extras = BackupContainer.parseSubscriptionExtras(content)
                if (extras != null) {
                    subscriptionExtras = extras.items
                    skippedItems += extras.skipped
                    // H1：旁路段同过守卫——全坏时覆盖应用会清掉
                    // 导入分组的本机镜像/过滤，中止保本机。
                    sectionRawCounts[BackupContainer.SECTION_SUBSCRIPTION_EXTRAS] =
                        extras.items.size + extras.skipped
                    sectionSkippedCounts[BackupContainer.SECTION_SUBSCRIPTION_EXTRAS] =
                        extras.skipped
                }
                // 手动标记段：items 是节点 id（数字，容忍数字
                // 字符串）；坏条逐条跳过计数，同 v4 容忍口径。
                // 段不存在（旧备份）留 null，走 settings 镜像
                // 回退；段在但为空是空集，以本段为准不回退。
                // 本段同过 H1 整段损坏守卫（下方 keptCounts）：
                // 整段全坏时覆盖恢复会先清本机全部标记再重打
                // 空集，等于静默丢保护，须中止保本机。
                val manualItems = BackupContainer.sectionItems(
                    content, BackupContent.SECTION_MANUAL_PROFILES
                )
                if (manualItems != null) {
                    val ids = LinkedHashSet<Long>()
                    var manualSkipped = 0
                    for (i in 0 until manualItems.length()) {
                        val id = when (val raw = manualItems.opt(i)) {
                            // 浮点 id 不截断：1.5 截成 1 会误标
                            // 另一个节点；超 Long 范围同样坏条。
                            is Number -> {
                                val d = raw.toDouble()
                                if (d % 1.0 == 0.0 &&
                                    d >= -9223372036854775808.0 &&
                                    d < 9223372036854775808.0
                                ) {
                                    raw.toLong()
                                } else {
                                    null
                                }
                            }
                            is String -> raw.trim().toLongOrNull()
                            else -> null
                        }
                        if (id == null || id <= 0L) {
                            skippedItems++
                            manualSkipped++
                        } else {
                            ids.add(id)
                        }
                    }
                    sectionRawCounts[BackupContent.SECTION_MANUAL_PROFILES] =
                        manualItems.length()
                    sectionSkippedCounts[BackupContent.SECTION_MANUAL_PROFILES] =
                        manualSkipped
                    manualProfileIds = ids
                }
            }
        }
        if (rule) {
            rules = parseSection(BackupContainer.SECTION_RULES) {
                ParcelizeBridge.createRule(it)
            }
        }
        if (setting) {
            settings = parseSection(BackupContainer.SECTION_SETTINGS) {
                KeyValuePair.CREATOR.createFromParcel(it)
            }
            // -114 A1：手改的备份里若带了别人的 HWID UUID 也丢掉——恢复后
            // 本机 UUID 由第一次开开关拉订阅时重新生成，不认外来的。
            // 181：备份密码同理丢掉（导出本就过滤，这里防手改备份）；
            // 本机密码在下面写设置时单独保留，合并模式不动它、
            // 覆盖模式 reset 后带回，恢复永远不静默清掉密码。
            // 手动标记旧路回退：旧备份没有 manualProfiles 段，
            // 标记只在 settings 镜像里——先把 id 摘出来留作
            // 回退（仅恢复节点段时校验应用），键本身随下面
            // 过滤剥离，永不走 settings 写入路（只恢复设置时
            // 应用它会误标本机同 id 订阅节点）。
            if (manualProfileIds == null) {
                legacyManualProfileIds = settings
                    ?.filter {
                        it.key.startsWith(DataStore.MANUAL_PROFILE_PREFIX)
                    }
                    ?.mapNotNull {
                        it.key.removePrefix(DataStore.MANUAL_PROFILE_PREFIX)
                            .toLongOrNull()
                    }
                    ?.toSet()
            }
            settings = settings?.filterNot {
                it.key == Key.SUBSCRIPTION_HWID_UUID ||
                    it.key == Key.BACKUP_PASSPHRASE ||
                    // 路由查询历史是本机使用痕迹，导出本就不带（见
                    // BackupContent）；手改/旧备份里塞入的也丢弃——
                    // 合并模式不会被导入覆盖，覆盖模式在下面单独
                    // 保留本机那对（同备份密码做法）。
                    it.key == "routeQueryHistoryJson" ||
                    it.key == "lastServiceError" ||
                    it.key == "lastRouteWarning" ||
                    // 中7：出口 tag 表导出不带，手改塞入的也
                    // 丢弃——外来 id 对不上本机节点。
                    it.key == "profileTagMapJson" ||
                    // v4 旁路键只认 subscriptionExtras 段，settings
                    // 段里手改塞入的 subExtras_ 丢弃，防两路打架。
                    it.key.startsWith(DataStore.SUB_EXTRAS_PREFIX) ||
                    // WARP 元数据含 token，导出本就不带；手改备份
                    // 塞入的也丢弃，不认外来凭据。
                    it.key.startsWith(DataStore.WARP_META_PREFIX) ||
                    // 手动标记只认节点段的 manualProfiles 段
                    // （旧备份回退已在上面摘出 id）；settings
                    // 里的镜像键一律剥离，覆盖/合并都不直写，
                    // 防只恢复设置时误标本机订阅节点。
                    it.key.startsWith(DataStore.MANUAL_PROFILE_PREFIX) ||
                    // 188：首启预设标记是设备本地状态，不跨机——源机
                    // pending/prompted 带过来会让新机授权引导永不弹、
                    // 补全覆盖恢复的名单。导入一律丢弃，写完设置后
                    // 统一落 handled=true（恢复过配置就不是全新安装）。
                    it.key == Key.FIRST_LAUNCH_PRESET_HANDLED ||
                    it.key == Key.FIRST_LAUNCH_PRESET_PENDING ||
                    it.key == Key.FIRST_LAUNCH_PRESET_MANAGED ||
                    it.key == Key.FIRST_LAUNCH_PRESET_PERMISSION_PROMPTED ||
                    // 297：壳应用补齐迁移标记不跨机——恢复的旧
                    // 手动名单仍要在本机补齐一次。
                    it.key == Key.PER_APP_SHELL_HEAL_VERSION ||
                    // 318：WARP 解锁标记导出不带，手改备份塞入
                    // 的也丢弃——恢复不解锁，本机状态在覆盖
                    // 恢复时单独保留（见下面 warpUnlockedPair）。
                    it.key == Key.WARP_UNLOCKED
            }
        }
        // 只恢复配置（不勾设置）的旧备份：标记只在 settings
        // 段镜像里，设置不恢复也得把标记摘出来，否则手动
        // 节点恢复回来却没了保护。只摘 manualProfile_ 键、
        // 其余设置条目不解析不应用；坏条忽略（标记回退是
        // 尽力而为，不让一条坏设置毁掉节点恢复）。
        if (!setting && profiles != null && manualProfileIds == null &&
            legacyManualProfileIds == null
        ) {
            val rawSettings = BackupContainer.sectionItems(
                content, BackupContainer.SECTION_SETTINGS
            )
            if (rawSettings != null) {
                val parsed = BackupContainer.parseItems(rawSettings) { encoded ->
                    val data = Util.b64Decode(encoded)
                    val parcel = Parcel.obtain()
                    try {
                        parcel.unmarshall(data, 0, data.size)
                        parcel.setDataPosition(0)
                        KeyValuePair.CREATOR.createFromParcel(parcel)
                    } finally {
                        parcel.recycle()
                    }
                }
                legacyManualProfileIds = parsed.items
                    .filter {
                        it.key.startsWith(DataStore.MANUAL_PROFILE_PREFIX)
                    }
                    .mapNotNull {
                        it.key.removePrefix(DataStore.MANUAL_PROFILE_PREFIX)
                            .toLongOrNull()
                    }
                    .toSet()
            }
        }
        // A10 + v4 容忍：Dao.insert 无冲突策略，同段重复 id/key
        // 会让该段事务整体回滚（且前段可能已提交）。旧写法整包
        // 报错；现在去重保留第一条、重复计入 skippedItems 告知，
        // 与单条损坏同等对待，不让一条重复毁掉整份恢复。
        profiles = profiles?.let {
            val deduped = BackupContainer.dedup(it) { p -> p.id }
            skippedItems += deduped.skipped
            deduped.items
        }
        groups = groups?.let {
            val deduped = BackupContainer.dedup(it) { g -> g.id }
            skippedItems += deduped.skipped
            deduped.items
        }
        rules = rules?.let {
            val deduped = BackupContainer.dedup(it) { r -> r.id }
            skippedItems += deduped.skipped
            deduped.items
        }
        settings = settings?.let {
            val deduped = BackupContainer.dedup(it) { s -> s.key }
            skippedItems += deduped.skipped
            deduped.items
        }
        // Restore strategy (2026-11-10): overwrite (default) resets each
        // table before inserting; merge skips the reset and inserts with
        // conflict-ignore/replace instead.
        val merge = DataStore.restoreStrategy == 1
        // S-B7 + v4 容忍：节点指向不存在的分组（分组条损坏被
        // 跳过、或手改备份）时不再整包失败——有种子组可落就改
        // 到未分组（节点保留、用户看得见），无处可落才跳过该
        // 节点并计入 skippedItems 告知。绝不留界面看不见的孤儿。
        if (profiles != null && groups != null) {
            // Merge mode: a profile may belong to a group that already
            // exists on this device, so current groups count too.
            val importedGroups = groups
            val groupIds = (importedGroups.map { it.id } +
                if (merge) RiftDatabase.groupDao.allGroups().map { it.id }
                else emptyList()).toSet()
            val orphaned = profiles.filter { it.groupId !in groupIds }
            if (orphaned.isNotEmpty()) {
                val seedId = importedGroups.firstOrNull { it.ungrouped }?.id
                    ?: if (merge) {
                        RiftDatabase.groupDao.getUngrouped()?.id
                    } else {
                        null
                    }
                if (seedId != null) {
                    orphaned.forEach { it.groupId = seedId }
                    Logs.w(
                        "Backup import: ${orphaned.size} profile(s) " +
                            "moved to ungrouped (missing group)"
                    )
                    movedToUngrouped += orphaned.size
                } else {
                    profiles = profiles.filter { it.groupId in groupIds }
                    skippedItems += orphaned.size
                    Logs.w(
                        "Backup import: skipped ${orphaned.size} " +
                            "profile(s) with missing group"
                    )
                }
            }
        }
        // 审核 #5：恢复跨引用校验。以前只校验规则出站，节点的
        // frontProxyId、链式成员、分组前后置全不校验：指向不存在
        // 节点的前置下次连接直接抛错起不来，链静默缩短。现在写库
        // 前统一清理失效引用并计数，恢复后弹窗告知（importNotice）。
        // 有效 id 集：导入段覆盖时以导入的为准、合并时并上本机
        // 现有；没导入的段以本机现有为准（只导规则时规则引用
        // 本机节点是合法的，旧代码覆盖模式会把它们全重置）。
        // 改到未分组的孤儿节点与失效引用同类，一并计入清理提示。
        var cleanedRefs = movedToUngrouped
        val existingProfileIds = RiftDatabase.proxyDao.getAll().map { it.id }.toSet()
        val existingGroupIds = RiftDatabase.groupDao.allGroups().map { it.id }.toSet()
        val validProfileIds: Set<Long> = when {
            profiles == null -> existingProfileIds
            merge -> profiles.map { it.id }.toSet() + existingProfileIds
            else -> profiles.map { it.id }.toSet()
        }
        val validGroupIds: Set<Long> = when {
            groups == null -> existingGroupIds
            merge -> groups.map { it.id }.toSet() + existingGroupIds
            else -> groups.map { it.id }.toSet()
        }
        if (profiles != null) {
            for (profile in profiles) {
                if (profile.frontProxyId != 0L &&
                    (profile.frontProxyId == profile.id ||
                        profile.frontProxyId !in validProfileIds)
                ) {
                    profile.frontProxyId = 0L
                    cleanedRefs++
                }
                val bean = profile.requireBean()
                if (bean is ChainBean) {
                    val kept = bean.proxies.filter {
                        it != profile.id && it in validProfileIds
                    }
                    if (kept.size != bean.proxies.size) {
                        cleanedRefs += bean.proxies.size - kept.size
                        bean.proxies = kept
                    }
                }
            }
            // 前置环（A→B→A）：逐个引用都存在但连起来成环，连接时
            // ConfigBuilder 抛错。DFS 找环上节点，清掉它们的
            // frontProxyId（环外指向环的节点保留，链到环成员为止）。
            val frontOf = profiles.associate { it.id to it.frontProxyId }
            val state = HashMap<Long, Int>() // 1=在当前路径 2=已查完
            val inCycle = HashSet<Long>()
            fun visit(id: Long, path: MutableList<Long>) {
                state[id] = 1
                path.add(id)
                val next = frontOf[id] ?: 0L
                if (next != 0L && next in frontOf) {
                    when (state[next]) {
                        1 -> inCycle.addAll(path.subList(path.indexOf(next), path.size))
                        null -> visit(next, path)
                    }
                }
                path.removeAt(path.lastIndex)
                state[id] = 2
            }
            for (profile in profiles) {
                if (state[profile.id] == null) visit(profile.id, mutableListOf())
            }
            if (inCycle.isNotEmpty()) {
                for (profile in profiles) {
                    if (profile.id in inCycle && profile.frontProxyId != 0L) {
                        profile.frontProxyId = 0L
                        cleanedRefs++
                    }
                }
                Logs.w("Backup import: cleared front-proxy cycle on ${inCycle.size} profile(s)")
            }
        }
        if (groups != null) {
            for (group in groups) {
                if (group.frontProxy != -1L && group.frontProxy !in validProfileIds) {
                    group.frontProxy = -1L
                    cleanedRefs++
                }
                if (group.landingProxy != -1L && group.landingProxy !in validProfileIds) {
                    group.landingProxy = -1L
                    cleanedRefs++
                }
            }
        }
        if (settings != null) {
            // 设置里的动态引用键：分组模式/主节点/优先节点指向的
            // 分组或节点不存在时丢掉该键（合并模式丢导入值、本机
            // 原值保留；覆盖模式缺键即默认），不留悬空引用。
            val groupKeyPrefixes = listOf(
                "groupOutboundMode_", "groupPrimaryProfile_",
                "groupFailoverPreferred_"
            )
            val before = settings.size
            settings = settings.filter { pair ->
                val prefix = groupKeyPrefixes.firstOrNull { pair.key.startsWith(it) }
                    ?: return@filter true
                val gid = pair.key.removePrefix(prefix).toLongOrNull()
                if (gid == null || gid !in validGroupIds) return@filter false
                if (prefix != "groupOutboundMode_") {
                    val pid = pair.long ?: 0L
                    if (pid != 0L && pid !in validProfileIds) return@filter false
                }
                true
            }
            cleanedRefs += before - settings.size
        }
        // 审核 #5：合并模式 insertIgnore 跳过同 id 行以前完全静默，
        // 用户以为恢复了、其实本机旧记录还在。写库前数清跳过数，
        // 恢复后弹窗告知。种子组重映射丢弃的那行不算跳过（已并入
        // 本机种子组）。
        var mergeSkippedProfiles = 0
        var mergeSkippedGroups = 0
        var mergeSkippedRules = 0
        if (merge) {
            mergeSkippedProfiles =
                profiles?.count { it.id in existingProfileIds } ?: 0
            val liveUngroupedId = RiftDatabase.groupDao.getUngrouped()?.id
            mergeSkippedGroups = groups?.count {
                it.id in existingGroupIds &&
                    !(it.ungrouped && liveUngroupedId != null && it.id != liveUngroupedId)
            } ?: 0
            val existingRuleIds = RiftDatabase.rulesDao.allRules().map { it.id }.toSet()
            mergeSkippedRules = rules?.count { it.id in existingRuleIds } ?: 0
        }
        // 校验规则的出站引用：正数是节点 id，<= -10000 是分组 id（编码为
        // GROUP_OUTBOUND_BASE - groupId），0/-1/-2 是内置出站（代理/直连/拦截）。
        // 引用不存在的分组/节点时，规则会静默失效或配出坏配置；改回 0（走主代理），
        // 规则本身保留。合并模式下本机已有的分组/节点也算有效。
        if (rules != null) {
            // G6（-108）：family 为空白但非空（如 " "）的规则既不在自定义列表、
            // 也不在服务分流，却照常进配置——恢复时统一归一化为 ""，消灭幽灵规则。
            var blankFamilyCount = 0
            for (rule in rules) {
                if (rule.family.isBlank()) {
                    if (rule.family.isNotEmpty()) blankFamilyCount++
                    rule.family = ""
                }
            }
            if (blankFamilyCount > 0) {
                Logs.w("Backup import: $blankFamilyCount rule(s) with blank family normalized to empty")
            }
            // 有效集与跨引用校验共用（审核 #5）：没导入节点/分组段
            // 时以本机现有为准，只导规则不误重置引用本机节点的规则。
            var resetCount = 0
            for (rule in rules) {
                val out = rule.outbound
                val valid = when {
                    out == 0L || out == -1L || out == -2L -> true
                    out > 0L -> out in validProfileIds
                    out <= GROUP_OUTBOUND_BASE -> {
                        val gid = GROUP_OUTBOUND_BASE - out
                        gid in validGroupIds
                    }
                    else -> false
                }
                if (!valid) {
                    rule.outbound = 0L
                    resetCount++
                }
            }
            if (resetCount > 0) {
                Logs.w("Backup import: $resetCount rule outbound(s) reset to proxy (missing group/profile)")
                cleanedRefs += resetCount
            }
        }
        // H1（2026-12-18 正式版前审核）：覆盖恢复写库前守卫。
        // 任一段原始 >0 而最终能恢复的为 0、或解析跳过数多于
        // 保留数（整段损坏/未来版本全跳过），在此抛错中止——
        // 此时还没 reset 任何表，本机数据原样保留，调用方弹窗
        // 报错并尝试拉回 VPN。合并模式不清本机，残缺段只少加
        // 不丢数据，不拦，用户可改用合并导入残缺备份。
        if (!merge) {
            val keptCounts = listOf(
                BackupContainer.SECTION_PROFILES to profiles?.size,
                BackupContainer.SECTION_GROUPS to groups?.size,
                BackupContainer.SECTION_RULES to rules?.size,
                BackupContainer.SECTION_SETTINGS to settings?.size,
                BackupContainer.SECTION_SUBSCRIPTION_EXTRAS to
                    subscriptionExtras?.size,
                BackupContent.SECTION_MANUAL_PROFILES to
                    manualProfileIds?.size
            )
            for ((name, kept) in keptCounts) {
                if (kept == null) continue
                val raw = sectionRawCounts[name] ?: continue
                val skipped = sectionSkippedCounts[name] ?: 0
                if (BackupContainer.sectionLossIsSuspicious(
                        raw, kept, skipped
                    )
                ) {
                    Logs.w(
                        "Backup import aborted: section $name " +
                            "kept $kept of $raw item(s), " +
                            "skipped $skipped; nothing written"
                    )
                    val label = app.getString(
                        when (name) {
                            BackupContainer.SECTION_RULES ->
                                R.string.backup_rules
                            BackupContainer.SECTION_SETTINGS ->
                                R.string.settings
                            else ->
                                R.string.backup_groups_and_configurations
                        }
                    )
                    throw IllegalStateException(
                        app.getString(
                            R.string.backup_import_section_unreadable,
                            label, raw - kept, raw
                        )
                    )
                }
            }
        }
        // S-B7 (cross-library honesty): RiftDatabase and
        // PublicDatabase are two Room databases and cannot share one
        // transaction. Each section above is fully parsed and
        // validated before its own transaction runs, and each
        // transaction is atomic on its own — but a later section can
        // still fail after an earlier one committed. That case is
        // reported, not hidden: finishImport sets
        // importPartiallyApplied, and the failure dialog tells the
        // user the import was only partially applied.

        // 合并时种子组 id 重映射（备份种子 -> 本机种子），旁路
        // 应用时同此映射，免得旁路挂到不存在的分组 id 上。
        var seedRemap: Pair<Long, Long>? = null
        // warpMeta 清理计数（清理紧跟节点段，见下；提示在尾部）。
        var warpMetaDropped = 0
        if (profiles != null || groups != null) {
            RiftDatabase.instance.runInTransaction {
                if (merge) {
                    // 合并恢复：备份里的种子组 id 与现库不同时，insertIgnore
                    // 只按主键去重，会多插一行种子组（分组页出现两个“未分组”，
                    // 168）。先把指向备份种子组的节点与规则出站重映射到现库
                    // 种子组，再跳过备份种子组那一行不插；S-B7 与规则校验已
                    // 在前面用原 id 跑过，重映射后的目标 id 也在有效集里，
                    // 不影响校验。
                    val liveUngrouped = RiftDatabase.groupDao.getUngrouped()
                    val incomingSeed = groups?.firstOrNull { it.ungrouped }
                    val dropIncomingSeed = liveUngrouped != null &&
                        incomingSeed != null && incomingSeed.id != liveUngrouped.id
                    if (dropIncomingSeed) {
                        val fromId = incomingSeed!!.id
                        val toId = liveUngrouped!!.id
                        seedRemap = fromId to toId
                        profiles?.forEach { if (it.groupId == fromId) it.groupId = toId }
                        rules?.forEach {
                            if (it.outbound <= GROUP_OUTBOUND_BASE) {
                                val gid = GROUP_OUTBOUND_BASE - it.outbound
                                if (gid == fromId) it.outbound = GROUP_OUTBOUND_BASE - toId
                            }
                        }
                    }
                    profiles?.let { RiftDatabase.proxyDao.insertIgnore(it) }
                    groups?.let { incoming ->
                        val toInsert = if (dropIncomingSeed) {
                            incoming.filter { it.id != incomingSeed!!.id }
                        } else incoming
                        RiftDatabase.groupDao.insertIgnore(toInsert)
                    }
                } else {
                    // 覆盖模式：只重置实际导入的表。groups 缺失时不重置分组表，
                    // 否则会把现有分组全清掉、只剩被改到未分组的节点。
                    profiles?.let {
                        RiftDatabase.proxyDao.reset()
                        RiftDatabase.proxyDao.insert(it)
                    }
                    groups?.let {
                        RiftDatabase.groupDao.reset()
                        RiftDatabase.groupDao.insert(it)
                    }
                }
            }
            importPartiallyApplied = true
        }
        // 263 审核 H-B2：节点段覆盖/合并恢复后统一清 warpMeta
        // 孤儿与身份不符（含无 key_hash 的旧 meta）。清理紧跟
        // 节点段事务、不放尾部：后面规则/设置/旁路段中途失败
        // 抛错时尾部清理会被跳过，已换掉的节点 id 上留着含
        // token 的旧 meta。覆盖模式 settings 保留路随后按
        // 身份过滤带回匹配的，这里先清不影响它；合并模式与
        // 只恢复节点段（settings 没 reset）也靠这条。
        // 清掉的计数进尾部恢复提示。
        if (profiles != null) {
            val finalById = RiftDatabase.proxyDao.getAll()
                .associateBy { it.id }
            for (pair in PublicDatabase.kvPairDao.all()) {
                if (!pair.key.startsWith(DataStore.WARP_META_PREFIX)) continue
                val pid = pair.key.removePrefix(DataStore.WARP_META_PREFIX)
                    .toLongOrNull()
                val bean = pid?.let { finalById[it] }?.let {
                    try {
                        it.requireBean() as? WireGuardBean
                    } catch (e: Exception) {
                        null
                    }
                }
                val keep = pid != null && bean != null &&
                    WarpMetaIdentity.matches(pair.string, bean.privateKey)
                if (!keep) {
                    // 非数字后缀的 warpMeta 孤儿键 setWarpMeta
                    // 够不着（要 Long id），按原键名直接删，
                    // 不留含 token 的孤儿凭据。
                    if (pid != null) {
                        DataStore.setWarpMeta(pid, null)
                    } else {
                        DataStore.configurationStore.remove(pair.key)
                    }
                    warpMetaDropped++
                }
            }
        }
        // 旧备份里若已带两个种子组（恢复前就重复了），上面原样写进去；
        // 开库自愈只在启动时跑，这里恢复完立即并一次，免得等到下次启动。
        if (groups != null) GroupManager.dedupUngroupedGroups(RiftDatabase.instance)
        // 手动标记应用（紧跟节点段，同 warpMeta 清理的理由：
        // 后段失败抛错时标记也不能错位留在已换掉的节点上）。
        // 覆盖：先清全部旧标记再按备份重打——旧标记指向的
        // 节点已被整表替换，留着会按 id 误护恢复进来的订阅
        // 节点；备份无标记信息（旧配置档）也清，不赌撞 id。
        // 合并：本机标记保留，只给本次新插入的节点打备份
        // 标记——同 id 已存在被跳过的节点是本机原有节点，
        // 给它打标等于把订阅节点误标成手动、更新再也管不了。
        // 两种模式都校验目标：恢复后节点存在、且其分组是
        // 订阅组（孤儿改到未分组/分组类型对不上的一律不打，
        // 计入清理提示）；本机残留的无效标记顺手清掉。
        // 只恢复设置/规则（profiles == null）不进这里：本机
        // 标记原样保留，settings 覆盖路单独带回（见下）。
        if (profiles != null) {
            val finalProfiles = RiftDatabase.proxyDao.getAll()
                .associateBy { it.id }
            val subscriptionGroupIds = RiftDatabase.groupDao.allGroups()
                .filter { it.type == GroupType.SUBSCRIPTION }
                .map { it.id }
                .toSet()
            fun isValidManualTarget(id: Long): Boolean {
                val target = finalProfiles[id] ?: return false
                return target.groupId in subscriptionGroupIds
            }
            if (!merge) {
                DataStore.clearManualProfiles()
            } else {
                for (id in DataStore.manualProfileIds()) {
                    if (!isValidManualTarget(id)) {
                        DataStore.unmarkManualProfile(id)
                    }
                }
            }
            val candidates = manualProfileIds ?: legacyManualProfileIds
            if (candidates != null) {
                val importedIds = profiles.map { it.id }.toSet()
                var dropped = 0
                for (id in candidates) {
                    when {
                        // 合并时同 id 本机已有、导入行被跳过：
                        // 不打标也不计数，本机原标记状态为准。
                        merge && id in existingProfileIds -> Unit
                        id !in importedIds || !isValidManualTarget(id) ->
                            dropped++
                        else -> DataStore.markManualProfile(id)
                    }
                }
                if (dropped > 0) {
                    cleanedRefs += dropped
                    Logs.w(
                        "Backup import: dropped $dropped manual " +
                            "profile mark(s) with missing/non-subscription target"
                    )
                }
            }
        }
        if (rules != null) {
            RiftDatabase.instance.runInTransaction {
                if (merge) {
                    RiftDatabase.rulesDao.insertIgnore(rules)
                } else {
                    RiftDatabase.rulesDao.reset()
                    RiftDatabase.rulesDao.insert(rules)
                }
            }
            importPartiallyApplied = true
        }
        // A8: WebDAV restore, decided before the settings write and
        // carried out inside the settings transaction itself — not as
        // three writes after it, where a killed process could lose the
        // restore. The old behaviour for the normal case is unchanged:
        // a complete imported WebDAV configuration still wins.
        // Restore triggers: the current configuration exists, and
        // either the backup carries no WebDAV keys at all (an old
        // backup from before WebDAV was configured, or one from a
        // device without WebDAV — without this, reset() would
        // silently delete the working configuration), or the
        // imported server, username, or password is blank, or the
        // imported password ciphertext cannot be decrypted on this
        // device (e.g. a backup from another device's KeyStore).
        var webdavKept = false
        if (settings != null) {
            val curWebdavConfigured = DataStore.webdavUsername.isNotBlank() &&
                DataStore.webdavPasswordEncrypted.isNotBlank()
            val importedServer = settings.find { it.key == Key.WEBDAV_SERVER }
            val importedUsername = settings.find { it.key == Key.WEBDAV_USERNAME }
            val importedPassword = settings.find { it.key == Key.WEBDAV_PASSWORD }
            val hasWebdavKeys = importedServer != null ||
                importedUsername != null || importedPassword != null
            val importedPasswordValue = importedPassword?.string
            val importedDecryptFailed = importedPasswordValue != null &&
                importedPasswordValue.isNotBlank() &&
                WebDavBackup.decryptPassword(importedPasswordValue) == null
            val shouldRestore = curWebdavConfigured && (!hasWebdavKeys ||
                importedServer?.string.isNullOrBlank() ||
                importedUsername?.string.isNullOrBlank() ||
                importedPasswordValue.isNullOrBlank() ||
                importedDecryptFailed)
            webdavKept = shouldRestore && importedDecryptFailed
            if (merge) {
                // No reset: keep everything, imported settings win on
                // the same key. When the WebDAV config must be kept,
                // the imported WebDAV keys are dropped instead of
                // overwriting the working ones.
                val settingsToInsert = if (shouldRestore) {
                    settings.filterNot {
                        it.key == Key.WEBDAV_SERVER ||
                            it.key == Key.WEBDAV_USERNAME ||
                            it.key == Key.WEBDAV_PASSWORD
                    }
                } else {
                    settings
                }
                PublicDatabase.instance.runInTransaction {
                    PublicDatabase.kvPairDao.insertOrReplace(settingsToInsert)
                }
            } else {
                // 181：备份密码永不进备份，覆盖恢复 reset 全表时必须
                // 把本机密码对带回来，否则恢复一次就静默清掉密码、
                // 下一次自动备份变明文上云。合并模式不 reset 且导入
                // 列表里没有这个键，本来就不会动它。
                val passphrasePair = PublicDatabase.kvPairDao[Key.BACKUP_PASSPHRASE]
                // 路由查询历史同理：不进备份、导入已过滤，覆盖
                // reset 全表时把本机那对带回来，不静默清掉历史。
                val routeHistoryPair =
                    PublicDatabase.kvPairDao["routeQueryHistoryJson"]
                // 318：WARP 解锁标记同理——不进备份、导入已
                // 过滤，覆盖 reset 时把本机那对带回来，已解锁
                // 的不因恢复一次又藏回去（未解锁的本就没这对）。
                val warpUnlockedPair =
                    PublicDatabase.kvPairDao[Key.WARP_UNLOCKED]
                // H2（2026-12-18 正式版前审核）：订阅旁路
                // subExtras_* 也在 kv 表里，只恢复设置（覆盖）
                // 时 reset 会把它一并清掉，而旁路段只在勾节点
                // 段时才解析回填——镜像/过滤开关静默丢失。旁路
                // 属于节点/分组、不属于设置：设置事务保留本机
                // 旁路对（同密码/WebDAV 的保留路，导入 settings
                // 里 subExtras_ 已在上面过滤掉，不会撞键）。分组
                // 同时被覆盖时只留导入分组的（已删分组不留孤
                // 儿；导入分组最终值随后由旁路段应用覆盖/清除，
                // 备份无旁路段时保留同 id 分组的本机值）。
                val importedGroupIds = groups?.map { it.id }?.toSet()
                val preservedExtrasPairs = PublicDatabase.kvPairDao.all()
                    .filter { pair ->
                        if (!pair.key.startsWith(
                                DataStore.SUB_EXTRAS_PREFIX
                            )
                        ) {
                            false
                        } else {
                            val groupId = pair.key
                                .removePrefix(DataStore.SUB_EXTRAS_PREFIX)
                                .toLongOrNull()
                            groupId != null &&
                                BackupContainer
                                    .preserveLocalSubscriptionExtras(
                                        groupId, importedGroupIds
                                    )
                        }
                    }
                // WARP 批（263 审核 H-B2）：warpMeta_*（含 token）
                // 不进备份、导入已过滤，覆盖 reset 全表时把本机
                // 那份带回来（同密码/旁路保留路）。保留前核身份：
                // 节点段已写库，此刻库里就是恢复后最终节点集，
                // meta 的 key_hash 必须与该节点 privateKey 匹配
                // 才留；孤儿/身份不符/无哈希旧 meta 一律不带回。
                val finalProfilesById = RiftDatabase.proxyDao.getAll()
                    .associateBy { it.id }
                val preservedWarpMetaPairs = PublicDatabase.kvPairDao.all()
                    .filter { pair ->
                        if (!pair.key.startsWith(DataStore.WARP_META_PREFIX)) {
                            return@filter false
                        }
                        val pid = pair.key
                            .removePrefix(DataStore.WARP_META_PREFIX)
                            .toLongOrNull() ?: return@filter false
                        val bean = finalProfilesById[pid]?.let {
                            try {
                                it.requireBean() as? WireGuardBean
                            } catch (e: Exception) {
                                null
                            }
                        } ?: return@filter false
                        WarpMetaIdentity.matches(pair.string, bean.privateKey)
                    }
                // 手动标记同走保留路：导入 settings 里的标记键
                // 已剥离，覆盖 reset 若不带回当前标记，只恢复
                // 设置会把本机手动保护清光、节点+设置全恢复会
                // 把刚按节点段校验打上的标记清光。当前标记此刻
                // 已是最终态（节点段恢复时已清旧重打/合并校验，
                // 未恢复节点段时是本机原标记），保留前再按
                // 最终节点/分组校验一遍，孤儿与非订阅组目标
                // 不带回。
                val finalSubscriptionGroupIds =
                    RiftDatabase.groupDao.allGroups()
                        .filter { it.type == GroupType.SUBSCRIPTION }
                        .map { it.id }
                        .toSet()
                val preservedManualPairs = PublicDatabase.kvPairDao.all()
                    .filter { pair ->
                        if (!pair.key.startsWith(
                                DataStore.MANUAL_PROFILE_PREFIX
                            )
                        ) {
                            return@filter false
                        }
                        val pid = pair.key
                            .removePrefix(DataStore.MANUAL_PROFILE_PREFIX)
                            .toLongOrNull() ?: return@filter false
                        val target = finalProfilesById[pid]
                            ?: return@filter false
                        target.groupId in finalSubscriptionGroupIds
                    }
                val settingsToInsert = if (shouldRestore) {
                    // The settings transaction resets the whole table
                    // first, so "keep current" cannot mean "leave the keys
                    // out" — the current stored pairs must be re-inserted
                    // in the same transaction, or reset would delete them.
                    val currentPairs = listOfNotNull(
                        PublicDatabase.kvPairDao[Key.WEBDAV_SERVER],
                        PublicDatabase.kvPairDao[Key.WEBDAV_USERNAME],
                        PublicDatabase.kvPairDao[Key.WEBDAV_PASSWORD],
                        passphrasePair,
                        routeHistoryPair,
                        warpUnlockedPair
                    ) + preservedExtrasPairs + preservedWarpMetaPairs + preservedManualPairs
                    settings.filterNot {
                        it.key == Key.WEBDAV_SERVER ||
                            it.key == Key.WEBDAV_USERNAME ||
                            it.key == Key.WEBDAV_PASSWORD
                    } + currentPairs
                } else {
                    settings + listOfNotNull(
                        passphrasePair, routeHistoryPair, warpUnlockedPair
                    ) + preservedExtrasPairs + preservedWarpMetaPairs + preservedManualPairs
                }
                PublicDatabase.instance.runInTransaction {
                    PublicDatabase.kvPairDao.reset()
                    PublicDatabase.kvPairDao.insert(settingsToInsert)
                }
            }
            // 2026-11-22 -59: 读缓存已删，直接读库，不用再清缓存。
            // 188：预设标记不进备份（见上过滤），恢复设置后统一盖章，
            // pending/managed/prompted 清零，补全流程不再覆盖恢复名单。
            DataStore.firstLaunchPresetHandled = true
            DataStore.firstLaunchPresetPending = false
            DataStore.firstLaunchPresetManaged = false
            DataStore.firstLaunchPresetPermissionPrompted = false
            // 297：壳补齐标记不随备份迁移（导出过滤、导入丢弃，
            // 与首启预设标记同口径），恢复的名单可能是旧口径
            // 手动名单，标记清零，下次冷启动补齐一次后重新
            // 盖章；重置会动名单，恢复提示里明示（见文末
            // shellHealReset），不静默。合并恢复且备份没带
            // 名单时本机名单原样保留，不清标记——否则已补齐后
            // 手动取消的壳会被重新勾上。
            if (!merge || settings.any { it.key == Key.INDIVIDUAL }) {
                DataStore.perAppShellHealVersion = 0
                shellHealReset = true
            }
            // 审核 #29：旧备份带回 mtu=1500 且无迁移标记时立即迁，
            // 不等下次启动；已迁过的备份带标记、手动 1500 不动。
            DataStore.migrateMtu1500To1400()
        }
        // v4 JSON 旁路应用：必须在 settings 写完之后——旁路存在
        // kv 表里，覆盖恢复 reset 全表会把它清掉，顺序反了旁路
        // 就没了。备份里没有这一段（v3 旧备份）时不动本机旁路；
        // 有段时：覆盖以备份为准（导入分组无旁路条目的清掉本机
        // 旧值，防已删镜像/过滤复活；备份里指向不存在分组的条
        // 目丢弃），合并只填本机还没有的（与节点/分组合并跳过
        // 同口径，本机原有保留）。未知键原样存，旧版不用不丢。
        if (subscriptionExtras != null) {
            val remap = seedRemap
            val incoming = subscriptionExtras.entries.associate { (id, data) ->
                (if (remap != null && id == remap.first) remap.second else id) to data
            }
            val liveGroupIds = RiftDatabase.groupDao.allGroups()
                .map { it.id }.toSet()
            if (merge || groups == null) {
                // 合并、或备份无分组段（旁路挂靠的分组不在本次
                // 恢复范围）：只填本机还没有的，不清任何旧值。
                for ((groupId, data) in incoming) {
                    if (groupId in liveGroupIds &&
                        DataStore.subscriptionExtras(groupId) == null
                    ) {
                        DataStore.setSubscriptionExtras(groupId, data)
                    }
                }
            } else {
                val importedGroupIds = groups?.map { it.id }?.toSet()
                    ?: liveGroupIds
                for (groupId in importedGroupIds) {
                    DataStore.setSubscriptionExtras(
                        groupId, incoming[groupId]
                    )
                }
                // 备份里有、导入分组里没有的条目（分组条损坏被
                // 跳过等）不挂悬空 id，计数告知。
                val dangling = incoming.keys.count { it !in importedGroupIds }
                if (dangling > 0) {
                    skippedItems += dangling
                    Logs.w(
                        "Backup import: skipped $dangling subscription " +
                            "extras entr(ies) with missing group"
                    )
                }
            }
        }
        // 188：导入分组的订阅校验头清掉——过滤正则/订阅内容可能已变，
        // 旧 ETag 命中 304 会跳过解析，新正则长期不生效。
        groups?.forEach { group ->
            DataStore.setSubEtag(group.id, "")
            DataStore.setSubLastModified(group.id, "")
        }
        // 188：恢复后无有效选中时自动选第一个节点（同 187 导入自动
        // 选中语义，不覆盖有效选中）。
        // 审核 #5：选中校验不再只挂在导入节点时——只导入 settings
        // 时选中 id 可能指向本机不存在的节点/分组（源机 id），以前
        // 悬空留着，连接与界面都对不上。现在任何段恢复后都校验
        // selectedProxy/selectedGroup/currentProfile，悬空改选
        // 现有第一个并计入清理提示。
        run {
            val allProfiles = RiftDatabase.proxyDao.getAll()
            val allGroups = RiftDatabase.groupDao.allGroups()
            val selected = DataStore.selectedProxy
            if (selected != 0L && allProfiles.none { it.id == selected }) {
                DataStore.selectedProxy = allProfiles.firstOrNull()?.id ?: 0L
                cleanedRefs++
            } else if (selected == 0L && profiles != null && profiles.isNotEmpty()) {
                DataStore.selectedProxy = profiles.first().id
            }
            val current = DataStore.currentProfile
            if (current != 0L && allProfiles.none { it.id == current }) {
                DataStore.currentProfile = DataStore.selectedProxy
                cleanedRefs++
            }
            val selectedGroup = DataStore.configurationStore
                .getLong(Key.PROFILE_GROUP, -1L)
            if (selectedGroup > 0L && allGroups.none { it.id == selectedGroup }) {
                DataStore.selectedGroup =
                    allGroups.firstOrNull()?.id
                        ?: GroupManager.ensureUngroupedGroup().id
                cleanedRefs++
            }
        }
        // 审核 #5：清理/跳过汇总成提示，调用方弹窗后再重启。
        val noticeLines = mutableListOf<String>()
        if (cleanedRefs > 0) {
            Logs.w("Backup import: cleaned $cleanedRefs dangling reference(s)")
            noticeLines.add(
                app.getString(R.string.backup_import_refs_cleaned, cleanedRefs)
            )
        }
        val mergeSkippedTotal =
            mergeSkippedProfiles + mergeSkippedGroups + mergeSkippedRules
        if (mergeSkippedTotal > 0) {
            Logs.w(
                "Backup import merge skipped: profiles=$mergeSkippedProfiles " +
                    "groups=$mergeSkippedGroups rules=$mergeSkippedRules"
            )
            noticeLines.add(
                app.getString(
                    R.string.backup_import_merge_skipped,
                    mergeSkippedTotal, mergeSkippedProfiles,
                    mergeSkippedGroups, mergeSkippedRules
                )
            )
        }
        // WARP 注册信息不随备份迁移明示：恢复的节点里有 WG
        // 节点、或清掉了不匹配的 meta 时提示，免得用户以为
        // license 绑定入口丢了是 bug。
        val restoredHasWireGuard = profiles?.any {
            try {
                it.requireBean() is WireGuardBean
            } catch (e: Exception) {
                false
            }
        } == true
        if (restoredHasWireGuard || warpMetaDropped > 0) {
            noticeLines.add(app.getString(R.string.backup_import_warp_meta))
        }
        // 壳补齐标记重置明示：只在自愈真会跑（分应用开 +
        // 绕过模式）时提示，代理模式/分应用关时名单不会被
        // 动，报了反而误导。
        if (shellHealReset && DataStore.proxyApps && DataStore.bypass) {
            noticeLines.add(
                app.getString(R.string.backup_import_shell_heal)
            )
        }
        // v4：损坏/重复/无处可落被逐条跳过的条目明示，不静默。
        if (skippedItems > 0) {
            Logs.w("Backup import: skipped $skippedItems bad item(s) total")
            noticeLines.add(
                app.getString(R.string.backup_import_items_skipped, skippedItems)
            )
        }
        importNotice = noticeLines.takeIf { it.isNotEmpty() }?.joinToString("\n")
        return webdavKept
    }

}