package light.rift.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.util.Linkify
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.recyclerview.widget.RecyclerView
import com.danielstone.materialaboutlibrary.MaterialAboutFragment
import com.danielstone.materialaboutlibrary.items.MaterialAboutActionItem
import com.danielstone.materialaboutlibrary.model.MaterialAboutCard
import com.danielstone.materialaboutlibrary.model.MaterialAboutList
import light.rift.R
import light.rift.databinding.LayoutAboutBinding
import light.rift.ktx.*
import light.rift.widget.ListListener
import libcore.Libcore
import androidx.core.net.toUri
import light.rift.RiftApp
import light.rift.database.DataStore

class AboutFragment : ToolbarFragment(R.layout.layout_about) {

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val binding = LayoutAboutBinding.bind(view)

        ViewCompat.setOnApplyWindowInsetsListener(view, ListListener)
        toolbar.setTitle(R.string.menu_about)

        parentFragmentManager.beginTransaction()
            .replace(R.id.about_fragment_holder, AboutContent())
            .commitAllowingStateLoss()

        // 关于页只显示简短声明，不再全文显示 LICENSE（GPL 全文太长）；
        // 完整 LICENSE 仍在 assets 里，随应用分发，合规不受影响。
        binding.license.setText(R.string.license_short)
        Linkify.addLinks(binding.license, Linkify.EMAIL_ADDRESSES or Linkify.WEB_URLS)
    }

    class AboutContent : MaterialAboutFragment() {

        val requestIgnoreBatteryOptimizations = registerForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) { _ ->
            // 201 第 5 批：入口改跳应用信息页后，改完返回多半是
            // RESULT_CANCELED（系统设置页不回 OK），不能再只认
            // RESULT_OK——无条件重建卡片，isIgnoring 重新判定，
            // 已设无限制则入口消失，没改则入口还在。
            parentFragmentManager.beginTransaction()
                .replace(R.id.about_fragment_holder, AboutContent())
                .commitAllowingStateLoss()
        }

        override fun getMaterialAboutList(activityContext: Context): MaterialAboutList {
            return MaterialAboutList.Builder()
                .addCard(
                    MaterialAboutCard.Builder()
                        .outline(false)
                        .addItem(
                            MaterialAboutActionItem.Builder()
                                .icon(R.drawable.ic_baseline_update_24)
                                .text(R.string.app_version)
                                .subText(RiftApp.appVersionNameForDisplay)
                                .setOnClickAction {
                                    requireContext().launchCustomTab(
                                        "https://github.com/riftglow/Rift/releases"
                                    )
                                }
                                .build())
                        .addItem(
                            MaterialAboutActionItem.Builder()
                                .text(R.string.check_update_release)
                                .setOnClickAction {
                                    // 只查正式版（0.2.29 -26）：预览版不进更新检查，走聊天发包。
                                    // 应用内下载安装，见 AppUpdater。
                                    AppUpdater.checkManually(requireActivity())
                                }
                                .build())
                        .addItem(
                            MaterialAboutActionItem.Builder()
                                .icon(R.drawable.ic_baseline_layers_24)
                                .text(getString(R.string.version_x, "sing-box"))
                                .subText(Libcore.versionBox())
                                .setOnClickAction { }
                                .build())
                        .apply {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                                val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
                                if (!pm.isIgnoringBatteryOptimizations(app.packageName)) {
                                    addItem(
                                        MaterialAboutActionItem.Builder()
                                            .icon(R.drawable.ic_baseline_running_with_errors_24)
                                            .text(R.string.ignore_battery_optimizations)
                                            .subText(R.string.ignore_battery_optimizations_sum)
                                            .setOnClickAction {
                                                openBatterySettings()
                                            }
                                            .build())
                                }
                            }
                        }
                        .build())
                .addCard(
                    MaterialAboutCard.Builder()
                        .outline(false)
                        .title(R.string.project)
                        .addItem(
                            MaterialAboutActionItem.Builder()
                                .icon(R.drawable.ic_baseline_sanitizer_24)
                                .text(R.string.github)
                                .setOnClickAction {
                                    requireContext().launchCustomTab(
                                        "https://github.com/riftglow/Rift"

                                    )
                                }
                                .build())
                        .addItem(
                            MaterialAboutActionItem.Builder()
                                .icon(R.drawable.ic_baseline_bug_report_24)
                                .text(R.string.feedback_issue)
                                .subText(R.string.feedback_issue_sum)
                                .setOnClickAction {
                                    requireContext().launchCustomTab(
                                        "https://github.com/riftglow/Rift/issues"
                                    )
                                }
                                .build())

                        .build())
                .build()

        }

        override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
            super.onViewCreated(view, savedInstanceState)

            view.findViewById<RecyclerView>(R.id.mal_recyclerview).apply {
                overScrollMode = RecyclerView.OVER_SCROLL_NEVER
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
        // 三条都走同一个 result launcher，回来无条件刷新卡片
        // （已忽略则入口消失）；全失败只记日志不崩。
        private fun openBatterySettings() {
            val pkg = "package:${app.packageName}".toUri()
            val candidates = listOf(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg),
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkg),
            )
            for (intent in candidates) {
                try {
                    requestIgnoreBatteryOptimizations.launch(intent)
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

}
