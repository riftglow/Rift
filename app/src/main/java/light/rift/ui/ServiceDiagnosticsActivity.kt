package light.rift.ui

import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import light.rift.R
import light.rift.database.DataStore
import light.rift.databinding.LayoutDiagnosticsBinding
import light.rift.ktx.onMainDispatcher
import light.rift.ktx.getColorAttr
import light.rift.ktx.readableMessage
import light.rift.core.utils.Socks5Tunnel
import light.rift.ktx.runOnIoDispatcher

/**
 * 服务诊断页（239）：流媒体解锁的独立精致版，不再是工具卡下拉列表。
 * 进页自动测一轮，「全部重测」再测；判定在 [StreamingUnlock]
 * （状态码 + 特征串，判不了报无法判断）。行按设计图：灰底图标
 * 34dp、服务名 + 地区·延时小字、右状态胶囊，彩色只给状态。
 */
class ServiceDiagnosticsActivity : ThemedActivity() {

    private lateinit var binding: LayoutDiagnosticsBinding
    private var testJob: Job? = null
    private var testing = false
    // 服务名 -> (小字, 胶囊)，结果回来原地更新，不重建行。
    private val rowViews = HashMap<String, Pair<TextView, TextView>>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = LayoutDiagnosticsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.apply {
            setTitle(R.string.diagnostics_title)
            // 明示测的是节点还是直连，未连接时结果不是节点解锁结论。
            subtitle = getString(
                if (DataStore.serviceState.connected) R.string.url_check_via_node
                else R.string.url_check_direct
            )
            setDisplayHomeAsUpEnabled(true)
            setHomeAsUpIndicator(R.drawable.baseline_arrow_back_24)
        }
        buildRows()
        binding.diagRetest.setOnClickListener { doTest() }
        doTest()
    }

    override fun onDestroy() {
        testJob?.cancel()
        // 取消不停阻塞 IO：关活跃 socket 让探测线程立即退出（247 H3）。
        Socks5Tunnel.closeActiveSockets()
        super.onDestroy()
    }

    private fun brandIconRes(name: String): Int = when (name) {
        "ChatGPT" -> R.drawable.ic_brand_chatgpt
        "Claude" -> R.drawable.ic_brand_claude
        "Gemini" -> R.drawable.ic_brand_googlegemini
        "YouTube" -> R.drawable.ic_brand_youtube
        "Netflix" -> R.drawable.ic_brand_netflix
        "Disney+" -> R.drawable.ic_brand_disneyplus
        "Spotify" -> R.drawable.ic_brand_spotify
        "Google" -> R.drawable.ic_brand_google
        "GitHub" -> R.drawable.ic_brand_github
        "Telegram" -> R.drawable.ic_brand_telegram
        "X" -> R.drawable.ic_brand_x
        "Reddit" -> R.drawable.ic_brand_reddit
        "Wikipedia" -> R.drawable.ic_brand_wikipedia
        // L4：未知服务用中性地球图标，不借 Google 品牌块冒充。
        else -> R.drawable.ic_brand_unknown
    }

    private fun containerOf(category: StreamingUnlock.Category): LinearLayout = when (category) {
        StreamingUnlock.Category.AI -> binding.diagAiList
        StreamingUnlock.Category.STREAMING -> binding.diagStreamingList
        StreamingUnlock.Category.COMMON -> binding.diagCommonList
    }

    private fun buildRows() {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        for (service in StreamingUnlock.SERVICES) {
            val container = containerOf(service.category)
            if (container.childCount > 0) {
                container.addView(View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, dp(1)
                    )
                    setBackgroundColor(
                        ContextCompat.getColor(this@ServiceDiagnosticsActivity, R.color.color_rift_card_stroke)
                    )
                })
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(10), 0, dp(10))
            }
            // 250：品牌色圆角底块 + 白色品牌图形（Simple Icons
            // CC0 路径，商标归品牌方、仅作指代；ChatGPT/Disney+
            // 无标记走品牌色底 + 自绘近似符号兜底）。
            val icon = ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
                setImageResource(brandIconRes(service.name))
                contentDescription = null
            }
            val nameColumn = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                ).apply { marginStart = dp(11) }
            }
            val name = TextView(this).apply {
                text = service.name
                textSize = 15f
                setTextColor(ContextCompat.getColor(this@ServiceDiagnosticsActivity, R.color.color_rift_icon))
                maxLines = 1
            }
            val sub = TextView(this).apply {
                text = getString(R.string.diagnostics_testing)
                textSize = 11f
                setTextColor(getColorAttr(android.R.attr.textColorSecondary))
            }
            nameColumn.addView(name)
            nameColumn.addView(sub)
            val pill = TextView(this).apply {
                background = ContextCompat.getDrawable(
                    this@ServiceDiagnosticsActivity, R.drawable.bg_grey_pill
                )
                setPadding(dp(9), dp(3), dp(9), dp(3))
                text = getString(R.string.diagnostics_testing)
                textSize = 11f
            }
            row.addView(icon)
            row.addView(nameColumn)
            row.addView(pill)
            container.addView(row)
            rowViews[service.name] = sub to pill
        }
    }

    private fun doTest() {
        if (testing) return
        testing = true
        binding.diagRetest.alpha = 0.5f
        for ((sub, pill) in rowViews.values) {
            sub.text = getString(R.string.diagnostics_testing)
            pill.text = getString(R.string.diagnostics_testing)
            pill.background = ContextCompat.getDrawable(this, R.drawable.bg_grey_pill)
            pill.setTextColor(getColorAttr(android.R.attr.textColorSecondary))
        }
        testJob = runOnIoDispatcher {
            try {
                val results = StreamingUnlock.checkAll()
                onMainDispatcher { render(results) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onMainDispatcher {
                    for ((sub, pill) in rowViews.values) {
                        sub.text = e.readableMessage
                        pill.text = getString(R.string.streaming_unknown)
                    }
                }
            } finally {
                // 取消后 onMainDispatcher 会抛 CancellationException，
                // testing 不复位页面永久卡「检测中」（247 M1 同款）。
                withContext(NonCancellable) {
                    onMainDispatcher {
                        testing = false
                        binding.diagRetest.alpha = 1f
                    }
                }
            }
        }
    }

    private fun render(results: List<StreamingUnlock.Result>) {
        for (result in results) {
            val (sub, pill) = rowViews[result.service.name] ?: continue
            sub.text = when {
                result.verdict == StreamingUnlock.Verdict.PRIMARY_ISSUE ->
                    getString(R.string.streaming_primary_issue, result.fallbackCode)
                result.verdict == StreamingUnlock.Verdict.ADDRESS_UNREACHABLE ->
                    getString(R.string.streaming_both_unreachable)
                result.region != null -> "${result.region} · ${result.latencyMs}ms"
                result.state == StreamingUnlock.State.UNKNOWN ->
                    "${result.detail} · ${result.latencyMs}ms"
                else -> "${result.detail} · ${result.latencyMs}ms"
            }
            val (textRes, bgRes, colorRes) = when (result.state) {
                StreamingUnlock.State.AVAILABLE -> Triple(
                    R.string.streaming_available,
                    R.drawable.bg_state_pill_success,
                    R.color.color_rift_success,
                )
                StreamingUnlock.State.RESTRICTED -> Triple(
                    R.string.streaming_restricted,
                    R.drawable.bg_state_pill_danger,
                    R.color.color_rift_danger,
                )
                StreamingUnlock.State.UNAVAILABLE -> Triple(
                    R.string.streaming_unavailable,
                    R.drawable.bg_state_pill_danger,
                    R.color.color_rift_danger,
                )
                StreamingUnlock.State.UNKNOWN -> Triple(
                    R.string.streaming_unknown,
                    R.drawable.bg_grey_pill,
                    android.R.attr.textColorSecondary,
                )
            }
            pill.text = getString(textRes)
            pill.background = ContextCompat.getDrawable(this, bgRes)
            if (result.state == StreamingUnlock.State.UNKNOWN) {
                pill.setTextColor(getColorAttr(android.R.attr.textColorSecondary))
            } else {
                pill.setTextColor(ContextCompat.getColor(this, colorRes))
            }
        }
    }
}
