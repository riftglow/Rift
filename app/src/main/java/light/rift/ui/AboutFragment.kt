package light.rift.ui

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.text.util.Linkify
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import libcore.Libcore
import light.rift.BuildConfig
import light.rift.R
import light.rift.RiftApp
import light.rift.database.DataStore
import light.rift.databinding.LayoutAboutBinding
import light.rift.ktx.Logs
import light.rift.ktx.app
import light.rift.ktx.isPreview
import light.rift.ktx.launchCustomTab
import light.rift.ktx.readableMessage
import light.rift.ktx.snackbar
import light.rift.widget.ListListener

/**
 * 关于页（284 按设计图重写自有布局，不再用 MaterialAbout 库）：
 * 图标+标题+版本胶囊 / 软件与内核（当前版本+检查更新胶囊、
 * 内核版本+查看（跳 sing-box 发布页）+内置胶囊一行、忽略电池优化+去设置）/
 * 项目（源代码/反馈问题）/ 授权协议。
 */
class AboutFragment : ToolbarFragment(R.layout.layout_about) {

    private var binding: LayoutAboutBinding? = null

    // 318：连点版本号解锁免费 WARP 入口的计数（见 onVersionTap）。
    private var versionTapCount = 0
    private var lastVersionTapTime = 0L

    // 电池设置回来无条件刷新该行显隐：系统设置页不回 RESULT_OK，
    // 已设无限制则行消失，没改则还在（201 第 5 批口径）。
    private val batterySettingsLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { _ -> binding?.let { refreshBatteryRow(it) } }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val binding = LayoutAboutBinding.bind(view)
        this.binding = binding
        ViewCompat.setOnApplyWindowInsetsListener(view, ListListener)
        toolbar.setTitle(R.string.menu_about)

        // 版本胶囊：正式版 v0.2.40，预览版 v0.2.40-pre（设计图）。
        binding.aboutVersionPill.text =
            "v" + BuildConfig.VERSION_NAME + if (isPreview) "-pre" else ""
        binding.aboutCurrentVersionValue.text = RiftApp.appVersionNameForDisplay
        binding.aboutKernelVersionValue.text = formatKernelVersion(Libcore.versionBox())

        // 318：版本胶囊与当前版本行都算点版本号（检查更新胶囊
        // 自己消费点击，不计数），连点 7 次解锁免费 WARP 入口。
        val versionTap = View.OnClickListener { onVersionTap() }
        binding.aboutVersionPill.setOnClickListener(versionTap)
        binding.aboutVersionRow.setOnClickListener(versionTap)

        binding.aboutCheckUpdate.setOnClickListener {
            // 只查正式版：预览版不进更新检查。应用内下载安装，见 AppUpdater。
            AppUpdater.checkManually(requireActivity())
        }
        binding.aboutKernelRow.setOnClickListener {
            requireContext().launchCustomTab(
                "https://github.com/SagerNet/sing-box/releases"
            )
        }
        binding.aboutBatteryRow.setOnClickListener { openBatterySettings() }
        refreshBatteryRow(binding)
        binding.aboutSourceRow.setOnClickListener {
            requireContext().launchCustomTab("https://github.com/riftglow/Rift")
        }
        binding.aboutFeedbackRow.setOnClickListener {
            requireContext().launchCustomTab("https://github.com/riftglow/Rift/issues")
        }

        // 关于页只显示简短声明，不再全文显示 LICENSE（GPL 全文太长）；
        // 完整 LICENSE 仍在 assets 里，随应用分发，合规不受影响。
        binding.license.setText(R.string.license_short)
        Linkify.addLinks(binding.license, Linkify.EMAIL_ADDRESSES or Linkify.WEB_URLS)
    }

    // 318：免费 WARP 入口默认隐藏，连点版本号 7 次解锁并
    // 持久化（DataStore.warpUnlocked），解锁后添加菜单才出现
    // 该入口。两次点击间隔超过 2 秒重新计数，免得日常点按
    // 慢慢攒够误解锁；解锁前不给任何提示，解锁后只提示一次，
    // 已解锁再点无反应。
    private fun onVersionTap() {
        if (DataStore.warpUnlocked) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastVersionTapTime > 2000) versionTapCount = 0
        lastVersionTapTime = now
        versionTapCount++
        if (versionTapCount >= 7) {
            versionTapCount = 0
            DataStore.warpUnlocked = true
            snackbar(R.string.warp_unlocked).show()
        }
    }

    override fun onDestroyView() {
        binding = null
        super.onDestroyView()
    }

    // 已忽略电池优化则整行隐藏（设计图是未设置时的样子）；
    // API < 23 无此概念，同样隐藏。
    private fun refreshBatteryRow(binding: LayoutAboutBinding) {
        binding.aboutBatteryRow.isVisible =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                !run {
                    val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
                    pm.isIgnoringBatteryOptimizations(app.packageName)
                }
    }

    // 201 第 5 批：忽略电池优化入口改跳能落盘的系统页。
    // 旧入口 ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS 在
    // HyperOS 上选「无限制」会弹回「智能限制」（2026-12-15
    // 用户视频实证，断开连接后选也一样）。fallback 链：
    // 1. 应用信息页（长按图标→应用信息同一页）：HyperOS 在此
    //    选省电策略→无限制，原生在此选电池→不受限制；
    // 2. 系统电池优化列表（ACTION_IGNORE_BATTERY_OPTIMIZATION_
    //    SETTINGS）：应用信息页打不开时，在列表里找到本应用改；
    // 3. 旧请求入口：前两条都打不开才用，聊胜于无。
    // 三条都走同一个 result launcher，回来无条件刷新行显隐；
    // 全失败只记日志不崩。
    private fun openBatterySettings() {
        val pkg = "package:${app.packageName}".toUri()
        val candidates = listOf(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg),
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkg),
        )
        for (intent in candidates) {
            try {
                batterySettingsLauncher.launch(intent)
                return
            } catch (e: Exception) {
                Logs.w(
                    "Battery settings entry ${intent.action} failed: " +
                        e.readableMessage
                )
            }
        }
    }
}

/**
 * 内核说明精炼成一行（285）：versionBox 原文是
 * "sing-box: v1.15.0-beta.2\ngo1.26.11@android/arm64\nwith_conntrack,..."，
 * 只留 "v1.15.0-beta.2 · go1.26.11 @ arm64"，with_ 一大堆去掉。
 * 解析不到就退回第一行（去掉 sing-box: 前缀），不谎报。
 */
internal fun formatKernelVersion(raw: String): String {
    val version = Regex("""v\d[^\s]*""").find(raw)?.value
    val go = Regex("""(go[\d.]+)@\w+/(\w+)""").find(raw)
    return when {
        version != null && go != null ->
            "$version · ${go.groupValues[1]} @ ${go.groupValues[2]}"
        version != null -> version
        else -> raw.lineSequence().firstOrNull()
            ?.removePrefix("sing-box:")?.trim().orEmpty()
    }
}
