package light.rift.ui

import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.SpannableString
import android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.view.LayoutInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.widget.Toolbar
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import light.rift.R
import light.rift.core.utils.SendLog
import light.rift.databinding.LayoutLogcatBinding
import light.rift.ktx.*
import light.rift.widget.ListListener
import libcore.Libcore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class LogcatFragment : ToolbarFragment(R.layout.layout_logcat),
    Toolbar.OnMenuItemClickListener {

    lateinit var binding: LayoutLogcatBinding

    // Export to local file via Storage Access Framework: no storage permission
    // needed, the user picks the folder and filename in the system picker.
    private val exportLogLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
            if (uri == null) return@registerForActivityResult
            runOnDefaultDispatcher {
                try {
                    val resolver = context?.contentResolver
                        ?: throw IllegalStateException("fragment detached")
                    var riftStatus = ""
                    resolver.openOutputStream(uri)?.use {
                        riftStatus = SendLog.writeFullLog(it)
                    } ?: throw IllegalStateException("cannot open output")
                    onMainDispatcher {
                        // 核心日志缺失要明说，不能只报“已导出”——以前就是这么
                        // 把缺段的导出当成功的（-74：writeFullLog 返回状态）。
                        if (isAdded) {
                            // 成功态形如 "rift.log: 123456 bytes"；失败态里
                            // "dropped N raw bytes" 也含 bytes，不能只含就判成功。
                            if (riftStatus.matches(Regex("rift\\.log: \\d+ bytes"))) {
                                snackbar(R.string.log_exported_redacted).show()
                            } else {
                                snackbar(riftStatus).show()
                            }
                        }
                    }
                } catch (e: Exception) {
                    onMainDispatcher {
                        try {
                            if (isAdded) snackbar(e.readableMessage).show()
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        }

    // ---- 日志页改版（2026-12-17）：搜索 + 分类 chips + 彩色模块标签 ----
    // 解析/过滤全在后台线程，RecyclerView 只绑可见行；50KB 约几百行，
    // 过滤结果用 DiffUtil 增量提交，不整表重绘。

    private enum class LogLevel { DEBUG, INFO, WARN, ERROR }

    private enum class Category { ROUTER, DNS, INBOUND, OUTBOUND, OTHER }

    private enum class Filter { ALL, INFO, ROUTER, DNS, INBOUND, OUTBOUND }

    private data class Entry(
        val id: Int,
        val level: LogLevel?,
        val levelText: String,
        val meta: String,
        val tag: String,
        val category: Category,
        val content: String,
        val rawLower: String,
        val highlights: List<IntRange>,
    )

    private var allEntries: List<Entry> = emptyList()
    private var filter = Filter.ALL
    private var keyword = ""
    private var autoScroll = true
    private val filterGeneration = AtomicInteger(0)
    // reload 代次：刷新在途时清空（或连点刷新），旧一轮读到的日志回来
    // 不能把已清的列表复活、也不能盖掉新一轮结果，回来先对代次。
    private val reloadGeneration = AtomicInteger(0)
    private val searchHandler = Handler(Looper.getMainLooper())
    private var searchRunnable: Runnable? = null
    private lateinit var adapter: LogAdapter

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        toolbar.setTitle(R.string.menu_log)

        toolbar.inflateMenu(R.menu.logcat_menu)
        toolbar.setOnMenuItemClickListener(this)

        binding = LayoutLogcatBinding.bind(view)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root, ListListener)

        adapter = LogAdapter()
        binding.logList.layoutManager = LinearLayoutManager(requireContext())
        binding.logList.adapter = adapter
        // 行高不一（内容换行），关掉固定尺寸优化免测量错位。
        binding.logList.setHasFixedSize(false)

        setupChips()
        setupSearch()
        setupAutoScroll()
        reloadSession()
    }

    override fun onDestroyView() {
        searchRunnable?.let { searchHandler.removeCallbacks(it) }
        super.onDestroyView()
    }

    private fun setupChips() {
        // chips 选中底按分类色：全部橙、INFO 绿、路由暖黄、DNS 蓝、入站青、出站紫。
        val chipColors = listOf(
            binding.logChipAll to R.color.color_rift_accent,
            binding.logChipInfo to R.color.color_rift_success,
            binding.logChipRouter to R.color.color_log_tag_router_text,
            binding.logChipDns to R.color.color_log_tag_dns_text,
            binding.logChipInbound to R.color.color_log_tag_inbound_text,
            binding.logChipOutbound to R.color.color_log_tag_outbound_text,
        )
        val uncheckedBg = ContextCompat.getColor(requireContext(), R.color.color_rift_card)
        val uncheckedText = ContextCompat.getColor(requireContext(), R.color.color_rift_primary_text)
        // 选中底白天是深色、白字可辨；夜间选中底是浅色（亮橙/浅绿/浅蓝等），
        // 白字对比只有 2.0-2.4:1 基本糊，夜间须深字——走昼夜颜色资源切换。
        val selectedText =
            ContextCompat.getColor(requireContext(), R.color.color_log_chip_selected_text)
        for ((chip, colorRes) in chipColors) {
            val selectedBg = ContextCompat.getColor(requireContext(), colorRes)
            chip.chipBackgroundColor = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(selectedBg, uncheckedBg),
            )
            chip.setTextColor(
                ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                    intArrayOf(selectedText, uncheckedText),
                )
            )
            chip.chipStrokeWidth = 0f
        }
        binding.logFilterGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            filter = when (checkedIds.firstOrNull()) {
                R.id.log_chip_info -> Filter.INFO
                R.id.log_chip_router -> Filter.ROUTER
                R.id.log_chip_dns -> Filter.DNS
                R.id.log_chip_inbound -> Filter.INBOUND
                R.id.log_chip_outbound -> Filter.OUTBOUND
                else -> Filter.ALL
            }
            applyFilter()
        }
    }

    private fun setupSearch() {
        binding.logSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                // 防抖 200ms：连续输入只过滤最后一次。
                searchRunnable?.let { searchHandler.removeCallbacks(it) }
                val runnable = Runnable {
                    keyword = s?.toString()?.trim()?.lowercase(Locale.ROOT) ?: ""
                    applyFilter()
                }
                searchRunnable = runnable
                searchHandler.postDelayed(runnable, 200)
            }
        })
    }

    private fun setupAutoScroll() {
        fun render() {
            binding.logAutoScroll.alpha = if (autoScroll) 1f else 0.45f
        }
        render()
        binding.logAutoScroll.setOnClickListener {
            autoScroll = !autoScroll
            render()
            if (autoScroll) scrollToBottom()
        }
    }

    private fun scrollToBottom() {
        val count = adapter.itemCount
        if (count > 0) binding.logList.scrollToPosition(count - 1)
    }

    // ANSI 转义码（sing-box 日志自带终端着色，如 [36mINFO [0m）：直接显示就是乱码。
    // 只去掉 SGR 颜色码（ESC [ ... m），不改其他内容。
    private val ansiRegex = Regex("\u001B\\[[0-9;]*m")

    // sing-box 行形如：INFO[0036] [519744591 0ms] inbound/tun[tun-in]: inbound DNS packet from ...
    // 级别[秒] [连接id 耗时] 模块: 内容。解析不出的行整行作内容、标签留空。
    private val headRegex =
        Regex("^(DEBUG|INFO|WARN|ERROR|FATAL|PANIC|TRACE)\\[(\\d+)]\\s*(?:\\[([^]]*)]\\s*)?(.*)$")
    private val moduleRegex =
        Regex("^([A-Za-z][\\w-]*(?:/[\\w-]+(?:\\[[^]]+])?)?):\\s*(.*)$", RegexOption.DOT_MATCHES_ALL)

    // 内容里 IP / 域名高亮（设计图同款）：IPv4、IPv6 粗匹配、带点域名。
    private val highlightRegex = Regex(
        "(?:\\d{1,3}\\.){3}\\d{1,3}(?::\\d+)?" +
            "|[0-9a-fA-F]{0,4}(?::[0-9a-fA-F]{0,4}){2,}(?::\\d+)?" +
            "|(?:[a-zA-Z0-9-]+\\.)+[a-zA-Z]{2,}(?::\\d+)?"
    )

    private fun levelOf(word: String): LogLevel = when (word) {
        "ERROR", "FATAL", "PANIC" -> LogLevel.ERROR
        "WARN" -> LogLevel.WARN
        "INFO" -> LogLevel.INFO
        else -> LogLevel.DEBUG
    }

    private fun categoryOf(tag: String): Category = when {
        tag == "router" -> Category.ROUTER
        tag == "dns" -> Category.DNS
        tag.startsWith("inbound") -> Category.INBOUND
        tag.startsWith("outbound") -> Category.OUTBOUND
        else -> Category.OTHER
    }

    private fun parseEntries(raw: String): List<Entry> {
        val entries = ArrayList<Entry>()
        var id = 0
        for (rawLine in raw.lines()) {
            val line = ansiRegex.replace(rawLine, "")
            if (line.isBlank()) continue
            val head = headRegex.matchEntire(line)
            var level: LogLevel? = null
            var levelText = ""
            var meta = ""
            var rest = line
            if (head != null) {
                level = levelOf(head.groupValues[1])
                levelText = "[${head.groupValues[1]}]"
                val conn = head.groupValues[3].trim()
                // meta 显示 [秒] 与耗时，连接 id 太长不占位（设计图同款）。
                val elapsed = conn.substringAfterLast(' ', "")
                meta = "[${head.groupValues[2]}]" +
                    if (elapsed.isNotEmpty() && elapsed != conn) " · $elapsed" else ""
                rest = head.groupValues[4]
            }
            var tag = ""
            var content = rest
            val module = moduleRegex.matchEntire(rest)
            if (module != null) {
                tag = module.groupValues[1]
                content = module.groupValues[2]
            }
            val highlights = highlightRegex.findAll(content).map { it.range }.toList()
            entries.add(
                Entry(
                    id = id++,
                    level = level,
                    levelText = levelText,
                    meta = meta,
                    tag = tag,
                    category = categoryOf(tag),
                    content = content,
                    rawLower = line.lowercase(Locale.ROOT),
                    highlights = highlights,
                )
            )
        }
        return entries
    }

    private fun matches(entry: Entry): Boolean {
        val byFilter = when (filter) {
            Filter.ALL -> true
            Filter.INFO -> entry.level == LogLevel.INFO
            Filter.ROUTER -> entry.category == Category.ROUTER
            Filter.DNS -> entry.category == Category.DNS
            Filter.INBOUND -> entry.category == Category.INBOUND
            Filter.OUTBOUND -> entry.category == Category.OUTBOUND
        }
        return byFilter && (keyword.isEmpty() || entry.rawLower.contains(keyword))
    }

    // 过滤在后台跑，代次号丢弃过期结果（快速切 chip/打字不回滚）。
    private fun applyFilter() {
        val generation = filterGeneration.incrementAndGet()
        val snapshot = allEntries
        runOnDefaultDispatcher {
            val filtered = snapshot.filter { matches(it) }
            onMainDispatcher {
                if (!isAdded || generation != filterGeneration.get()) return@onMainDispatcher
                adapter.submitList(filtered) {
                    if (autoScroll) scrollToBottom()
                }
            }
        }
    }

    // 50KB 日志读文件＋逐行解析放后台线程；期间 Fragment 可能已退出，
    // 回主线程先判 isAdded。
    private fun reloadSession() {
        val generation = reloadGeneration.incrementAndGet()
        runOnDefaultDispatcher {
            val raw = String(SendLog.getRiftLog(50 * 1024), Charsets.UTF_8)
            val parsed = parseEntries(raw)
            onMainDispatcher {
                // 代次对不上说明期间清空过或已有更新一轮刷新，本轮作废。
                if (!isAdded || generation != reloadGeneration.get()) return@onMainDispatcher
                allEntries = parsed
                applyFilter()
            }
        }
    }

    private inner class LogAdapter :
        ListAdapter<Entry, LogAdapter.Holder>(object : DiffUtil.ItemCallback<Entry>() {
            override fun areItemsTheSame(a: Entry, b: Entry) = a.id == b.id
            override fun areContentsTheSame(a: Entry, b: Entry) = a == b
        }) {

        // 标签底色按分类缓存 drawable 模板，bind 时克隆（见 onBindViewHolder）。
        private val tagBackgrounds = HashMap<Category, GradientDrawable>()
        private val tagTextColors = HashMap<Category, Int>()
        private val levelColors = HashMap<LogLevel?, Int>()
        private var highlightColor = 0

        private fun color(res: Int) = ContextCompat.getColor(requireContext(), res)

        private fun tagBackground(category: Category): GradientDrawable =
            tagBackgrounds.getOrPut(category) {
                val bgRes = when (category) {
                    Category.ROUTER -> R.color.color_log_tag_router_bg
                    Category.DNS -> R.color.color_log_tag_dns_bg
                    Category.INBOUND -> R.color.color_log_tag_inbound_bg
                    Category.OUTBOUND -> R.color.color_log_tag_outbound_bg
                    Category.OTHER -> R.color.color_log_tag_other_bg
                }
                GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 12f * resources.displayMetrics.density
                    setColor(color(bgRes))
                }
            }

        private fun tagTextColor(category: Category): Int =
            tagTextColors.getOrPut(category) {
                color(
                    when (category) {
                        Category.ROUTER -> R.color.color_log_tag_router_text
                        Category.DNS -> R.color.color_log_tag_dns_text
                        Category.INBOUND -> R.color.color_log_tag_inbound_text
                        Category.OUTBOUND -> R.color.color_log_tag_outbound_text
                        Category.OTHER -> R.color.color_log_tag_other_text
                    }
                )
            }

        private fun levelColor(level: LogLevel?): Int = levelColors.getOrPut(level) {
            color(
                when (level) {
                    LogLevel.INFO -> R.color.color_rift_success
                    LogLevel.WARN -> R.color.color_rift_accent_dark
                    LogLevel.ERROR -> R.color.color_rift_danger
                    LogLevel.DEBUG, null -> R.color.color_rift_secondary_text
                }
            )
        }

        inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
            val level: TextView = view.findViewById(R.id.log_level)
            val meta: TextView = view.findViewById(R.id.log_meta)
            val tag: TextView = view.findViewById(R.id.log_tag)
            val content: TextView = view.findViewById(R.id.log_content)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.layout_logcat_item, parent, false)
            return Holder(view)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val entry = getItem(position)
            holder.level.text = entry.levelText
            holder.level.setTextColor(levelColor(entry.level))
            holder.meta.text = entry.meta
            if (entry.tag.isEmpty()) {
                holder.tag.visibility = View.GONE
            } else {
                holder.tag.visibility = View.VISIBLE
                holder.tag.text = entry.tag
                // 缓存的 drawable 只是模板：同一实例挂多个 TextView 会共享
                // bounds，后绑的行把先绑的药丸宽度顶错位。每行克隆一份
                // （constantState 新建 + mutate 与模板断开共享状态）。
                holder.tag.background =
                    tagBackground(entry.category).constantState?.newDrawable()?.mutate()
                        ?: tagBackground(entry.category)
                holder.tag.setTextColor(tagTextColor(entry.category))
            }
            if (entry.highlights.isEmpty()) {
                holder.content.text = entry.content
            } else {
                if (highlightColor == 0) highlightColor = color(R.color.color_log_highlight)
                val span = SpannableString(entry.content)
                for (range in entry.highlights) {
                    span.setSpan(
                        ForegroundColorSpan(highlightColor),
                        range.first, range.last + 1, SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                }
                holder.content.text = span
            }
        }
    }

    override fun onMenuItemClick(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.action_clear_logcat -> {
                runOnDefaultDispatcher {
                    // rift.log 是自家文件：Go 侧 Truncate() 截自己文件，肯定有效。
                    // logcat -c 清的是系统日志缓冲：以前只 exec 不看退出码，
                    // 失败也静默当成清掉了。-110：接上退出码，失败时明说。
                    // 注意：普通应用没有 READ_LOGS 系统权限（signature 级），
                    // logcat -c 在真机上很可能被拒绝（退出码非 0）——本页显示
                    // 的是 rift.log，rift.log 已清、页面照常清空，这里只提示
                    // 系统日志那路没清掉；-c 到底能不能清，需真机确认。
                    try {
                        Libcore.riftLogClear()
                    } catch (e: Exception) {
                        onMainDispatcher {
                            snackbar(e.readableMessage).show()
                        }
                        return@runOnDefaultDispatcher
                    }
                    var logcatClearError: String? = null
                    try {
                        val proc = ProcessBuilder("/system/bin/logcat", "-c")
                            .redirectErrorStream(true)
                            .start()
                        // -c 成功时无输出、失败时一两行错误；排空管道到 EOF 再等退出，
                        // 避免 waitFor 堵在满管道上。
                        val drain = ByteArray(1024)
                        while (true) {
                            val n = try {
                                proc.inputStream.read(drain)
                            } catch (_: Exception) {
                                -1
                            }
                            if (n <= 0) break
                        }
                        // G2（175）：waitFor 原来无超时；logcat -c 一旦挂住就永久
                        // 占住一条 dispatcher 线程，清理流程卡死、无提示。5 秒
                        // 超时则 destroy 并按清理失败提示。
                        val exited = try {
                            proc.waitFor(5, TimeUnit.SECONDS)
                        } catch (_: Exception) {
                            false
                        }
                        if (!exited) {
                            try {
                                proc.destroy()
                            } catch (_: Exception) {
                            }
                            logcatClearError = getString(R.string.logcat_clear_timeout)
                        } else {
                            val exitCode = try {
                                proc.exitValue()
                            } catch (_: Exception) {
                                -1
                            }
                            if (exitCode != 0) {
                                logcatClearError = getString(R.string.logcat_clear_failed, exitCode)
                            }
                        }
                    } catch (e: Exception) {
                        logcatClearError = e.readableMessage
                    }
                    onMainDispatcher {
                        if (!isAdded) return@onMainDispatcher
                        // 顶掉在途 reload 的代次：它读的是清空前的日志，
                        // 回来不能把已清列表复活。
                        reloadGeneration.incrementAndGet()
                        allEntries = emptyList()
                        filterGeneration.incrementAndGet()
                        adapter.submitList(emptyList())
                        if (logcatClearError != null) {
                            snackbar(logcatClearError).show()
                        }
                    }
                }

            }

            R.id.action_send_logcat -> {
                val context = context ?: return true
                runOnDefaultDispatcher {
                    try {
                        SendLog.sendLog(context, "Rift")
                    } catch (e: Exception) {
                        onMainDispatcher {
                            try {
                                if (isAdded) snackbar(e.readableMessage).show()
                            } catch (_: Exception) {
                            }
                        }
                    }
                }
            }

            R.id.action_export_logcat -> {
                val name = "Rift-" + SimpleDateFormat(
                    "yyyyMMdd-HHmmss", Locale.US
                ).format(Date()) + ".log"
                exportLogLauncher.launch(name)
            }

            R.id.action_refresh -> {
                reloadSession()
            }
        }
        return true
    }

}
