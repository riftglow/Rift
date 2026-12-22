package light.rift.ui

import android.graphics.Paint
import android.os.Build
import android.os.Process
import android.os.Bundle
import android.os.SystemClock
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.View
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import light.rift.Key
import light.rift.R
import light.rift.RiftApp
import light.rift.core.utils.Socks5Tunnel
import light.rift.database.DataStore
import light.rift.databinding.LayoutLeakCheckBinding
import light.rift.ktx.app
import light.rift.ktx.onMainDispatcher
import light.rift.ktx.readableMessage
import light.rift.ktx.runOnLifecycleDispatcher

/**
 * 统一泄露检测页（工具页新标签，网络标签之后）：
 * DNS / WebRTC / IPv6 / 出口 IP 四项并行跑，每项给状态 + 详情 +
 * 一行修复提示（点名要改的设置），不写说明段落。详情首行是 verdict，
 * 下面是证据行（-158 全量移植：网络页三张卡的详情行原样搬进来）。
 * -160：四项各一张卡（跟网络页一个做法，一项一卡）；之前一张卡塞四项
 * 只靠空行隔开，看不清楚。出口 IP 卡按旧出口自检卡摆法：国旗 + 大 IP 做主角。
 * 探针见 LeakChecks。
 * 288：头部改紧凑左右卡（左金色原盾牌、中状态标题 + 范围行、右淡焦糖
 * 胶囊开始/重新检测），未检测/检测中/检测后同一张卡，汇总并入标题；
 * 绿色只给通过状态（全部通过标题绿、通过胶囊绿底绿字），失败红、
 * 注意焦糖、未知/未检测灰，胶囊底色随状态换。WebRTC 详情默认收起
 * 只显摘要三行，右下展开看全文。
 * 检测中禁用开始按钮（NetworkFragment.setStartEnabled 同一做法：
 * TextView 禁用时字色不会自动变灰，手动换色并换灰底）。
 */
class LeakCheckFragment : NamedFragment(R.layout.layout_leak_check) {

    override fun name0() = app.getString(R.string.leak_check_title)

    private var checking = false

    // 已完成的四项结果（或失败态）：完成落在无 view 间隙里也不丢，
    // view 重建时 onViewCreated 同步渲染回来，不停在初始空白。
    private var lastItems: List<LeakChecks.Item>? = null
    private var lastCheckFailed = false

    // WebRTC 详情展开态（288 默认收起）：记在 fragment 字段里，
    // view 重建后 renderStored 按它恢复，不每次重建都收回去；
    // 新一轮检测开始时重置回默认收起。
    private var webrtcExpanded = false

    // 是否已完成过一轮（成功或失败）：头部按钮文案「开始检测/重新检测」
    // 的依据。检测中 view 重建时上一轮存量已被清掉，靠它恢复按钮文案。
    private var hasCheckedOnce = false

    // 当前 view 的 binding：检测跑在 fragment 生命周期里，view 可先销毁重建，
    // 完成只渲染当前 view。写旧 binding 看不见，新页按钮还会停在禁用/可点错态。
    private var currentBinding: LayoutLeakCheckBinding? = null

    // 出口 IP 卡的点按测速状态（网络页出口自检卡原样搬过来，-158）：
    // egressSpeedView 是测速行（初始“点 IP 测速”，点后变“测速中…”再变结果）；
    // egressSpeedLine 是它当前内容；egressReady 表示卡里已有可点的 IP。
    private var egressSpeedView: TextView? = null
    private var egressSpeedLine: String? = null
    private var speedTesting = false
    private var egressReady = false

    /** 一行检测项的控件；expand 只 WebRTC 卡有（详情展开/收起，288）。 */
    private data class Row(
        val status: TextView, val detail: TextView, val hint: TextView,
        val expand: TextView? = null,
    )

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val binding = LayoutLeakCheckBinding.bind(view)
        currentBinding = binding
        egressSpeedView = binding.leakEgressSpeed
        // 出口 IP 下划线表示可点（旧出口自检卡同一做法），点按测速。
        binding.leakEgressIp.paintFlags =
            binding.leakEgressIp.paintFlags or Paint.UNDERLINE_TEXT_FLAG
        binding.leakEgressIp.setOnClickListener { onEgressIpClicked() }
        binding.leakCheckStart.setOnClickListener { runChecks() }
        binding.leakWebrtcExpand.setOnClickListener {
            webrtcExpanded = !webrtcExpanded
            // 只重渲染 WebRTC 行（摘要/全文 + 展开按钮文案），其余不动；
            // 无存量时按钮本就隐藏，点不到这里。
            lastItems?.getOrNull(1)?.let { renderRow(rows(binding)[1], it) }
        }
        updateScopeStatus(binding)
        // 检测中 view 重建：新页按钮同步禁用、四项状态同步“检测中”，
        // checking 完成渲染当前 view 时才恢复。非检测中则把已存的
        // 上一轮结果同步渲染回来（完成落在无 view 间隙时靠这条）。
        if (checking) {
            setStartEnabled(binding, false)
            renderChecking(binding)
        } else {
            renderStored(binding)
        }
    }

    override fun onDestroyView() {
        currentBinding = null
        egressSpeedView = null
        super.onDestroyView()
    }

    override fun onResume() {
        super.onResume()
        // 从设置页切模式/拨保护开关回来时，范围行要跟着变。
        currentBinding?.let { updateScopeStatus(it) }
    }

    /** 前三项的三个控件；出口 IP 卡是结构化展示，另走 renderEgressCard。 */
    private fun rows(binding: LayoutLeakCheckBinding) = listOf(
        Row(binding.leakDnsStatus, binding.leakDnsDetail, binding.leakDnsHint),
        Row(
            binding.leakWebrtcStatus, binding.leakWebrtcDetail, binding.leakWebrtcHint,
            binding.leakWebrtcExpand
        ),
        Row(binding.leakIpv6Status, binding.leakIpv6Detail, binding.leakIpv6Hint),
    )

    /**
     * 头部范围行（288 左右卡中栏第二行）：状态标题下只一行「范围：… · Private DNS：…」，
     * 两段都填真实状态（模式/分应用/系统保护、Private DNS 开关与服务器名），
     * 不再单独一张范围卡、不写解释。Private DNS 开时该段琥珀色提示，
     * 只提示、不判 FAIL、不拦截；系统包绕过警告多一行红字，不等四项 PASS。
     */
    private fun updateScopeStatus(binding: LayoutLeakCheckBinding) {
        val scope = when {
            DataStore.serviceMode == Key.MODE_PROXY ->
                getString(R.string.leak_scope_proxy_only)
            !DataStore.proxyApps -> getString(
                R.string.leak_scope_global,
                getString(
                    if (DataStore.systemTrafficProtection) R.string.leak_state_on
                    else R.string.leak_state_off
                )
            )
            else -> getString(R.string.leak_scope_per_app)
        }
        val privateDns = privateDnsState()
        val privateDnsText = when {
            privateDns == null -> getString(R.string.leak_private_dns_unknown)
            privateDns.first && !privateDns.second.isNullOrBlank() -> getString(
                R.string.leak_private_dns_active_server, privateDns.second
            )
            privateDns.first -> getString(R.string.leak_private_dns_active)
            else -> getString(R.string.leak_private_dns_off)
        }
        val text = SpannableStringBuilder(scope).append(" · ")
        val privateDnsStart = text.length
        text.append(privateDnsText)
        if (privateDns?.first == true) {
            text.setSpan(
                ForegroundColorSpan(
                    ContextCompat.getColor(requireContext(), R.color.color_rift_accent_dark)
                ),
                privateDnsStart, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        // 保护关闭且系统包还在绕过直连名单里：直接警告，不等四项 PASS。
        // 188：按 uid 1000 判（VPN 按 uid 生效，同胞包任一进名单即整体绕 TUN），
        // 不只认字面 android。
        if (DataStore.serviceMode == Key.MODE_VPN && DataStore.proxyApps && DataStore.bypass &&
            !DataStore.systemTrafficProtection &&
            DataStore.individual.lineSequence().any { line ->
                val pkg = line.trim()
                pkg == "android" || try {
                    requireContext().packageManager
                        .getApplicationInfo(pkg, 0).uid == Process.SYSTEM_UID
                } catch (_: Exception) {
                    false
                }
            }
        ) {
            text.append("\n")
            val warningStart = text.length
            text.append(getString(R.string.leak_scope_system_bypass_warning))
            text.setSpan(
                ForegroundColorSpan(
                    ContextCompat.getColor(requireContext(), R.color.color_rift_danger)
                ),
                warningStart, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        binding.leakScopeLine.text = text
    }

    /**
     * 系统 Private DNS 状态：null = 读不到（API < 28、无活动网络或无
     * LinkProperties）；否则 (是否开启, 服务器名)。isPrivateDnsActive 与
     * privateDnsServerName 都是 API 28，低版本直接回退未知，不崩。
     * 只读检测，不改任何流量路径。
     */
    private fun privateDnsState(): Pair<Boolean, String?>? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        return runCatching {
            val network = RiftApp.connectivity.activeNetwork ?: return null
            val linkProperties = RiftApp.connectivity.getLinkProperties(network) ?: return null
            linkProperties.isPrivateDnsActive to linkProperties.privateDnsServerName
        }.getOrNull()
    }

    /**
     * 头部左右卡的状态标题 + 按钮文案（288）：同一张卡四态——
     * 未检测「尚未检测」+「开始检测」、检测中「检测中…」（按钮只禁用变灰，
     * 文案按 hasCheckedOnce：首检「开始检测」、重检「重新检测」）、
     * 检测后汇总标题 +「重新检测」、
     * 失败「检测失败」+「重新检测」。绿色只给全部通过；有泄露红、
     * 无泄露但未全过（注意/未知）焦糖、未检测/检测中深棕。
     * 范围行不在这里，updateScopeStatus 单独填、警告红字保留。
     */
    private fun renderHeader(
        binding: LayoutLeakCheckBinding, title: String,
        titleColorRes: Int, buttonTextRes: Int,
    ) {
        binding.leakHeaderTitle.text = title
        binding.leakHeaderTitle.setTextColor(
            ContextCompat.getColor(binding.root.context, titleColorRes)
        )
        binding.leakCheckStart.text = getString(buttonTextRes)
    }

    private fun renderHeaderIdle(binding: LayoutLeakCheckBinding) = renderHeader(
        binding, getString(R.string.leak_header_idle),
        R.color.color_rift_icon,
        if (hasCheckedOnce) R.string.leak_check_restart else R.string.leak_check_start
    )

    /** 四项置“检测中…”（开始检测与检测中 view 重建同步共用）。 */
    private fun renderChecking(binding: LayoutLeakCheckBinding) {
        renderHeader(
            binding, getString(R.string.egress_check_testing),
            R.color.color_rift_icon,
            if (hasCheckedOnce) R.string.leak_check_restart else R.string.leak_check_start
        )
        for (row in rows(binding)) {
            setPillIdle(row.status, getString(R.string.egress_check_testing))
            row.detail.isVisible = false
            row.hint.isVisible = false
            row.expand?.isVisible = false
        }
        // 出口卡：状态置“检测中…”，内容区与提示藏起。
        setPillIdle(binding.leakEgressStatus, getString(R.string.egress_check_testing))
        binding.leakEgressBody.isVisible = false
        binding.leakEgressDetail.isVisible = false
        binding.leakEgressHint.isVisible = false
        egressReady = false
    }

    /** 取消后整页回未检测态：头部标题 + 四卡胶囊/详情一并复位，
     * 不留「检测中…」胶囊与未检测标题对不上。 */
    private fun renderIdle(binding: LayoutLeakCheckBinding) {
        renderHeaderIdle(binding)
        resetCards(binding)
    }

    /** 四卡复位未检测（取消/失败共用）：胶囊灰底、详情藏起。 */
    private fun resetCards(binding: LayoutLeakCheckBinding) {
        for (row in rows(binding)) {
            setPillIdle(row.status, getString(R.string.leak_status_idle))
            row.detail.isVisible = false
            row.hint.isVisible = false
            row.expand?.isVisible = false
        }
        setPillIdle(binding.leakEgressStatus, getString(R.string.leak_status_idle))
        binding.leakEgressBody.isVisible = false
        binding.leakEgressDetail.isVisible = false
        binding.leakEgressHint.isVisible = false
        egressReady = false
    }

    /**
     * 把已存的上一轮结果（或失败态）渲染到给定 view；无存量渲染未检测
     * 头部（首进页面走这条，头部标题/按钮文案一并落位）。
     * 汇总并入头部标题（288），不再单独一行居中汇总。
     */
    private fun renderStored(binding: LayoutLeakCheckBinding) {
        val items = lastItems
        if (items == null) {
            if (lastCheckFailed) {
                // 失败态四卡一并复位，不停在「检测中…」像还在跑；
                // view 重建后与原地失败态一致（288 审查）。
                resetCards(binding)
                renderHeader(
                    binding, getString(R.string.leak_header_failed),
                    R.color.color_rift_danger, R.string.leak_check_restart
                )
            } else {
                renderHeaderIdle(binding)
            }
            return
        }
        for ((row, item) in rows(binding).zip(items.take(3))) {
            renderRow(row, item)
        }
        renderEgressCard(binding, items[3], preserveSpeedLine = true)
        val pass = items.count { it.status == LeakChecks.Status.PASS }
        val fail = items.count { it.status == LeakChecks.Status.FAIL }
        when {
            fail == 0 && pass == items.size -> renderHeader(
                binding, getString(R.string.leak_summary_all_pass),
                R.color.color_rift_success, R.string.leak_check_restart
            )
            fail > 0 -> renderHeader(
                binding, getString(R.string.leak_summary, pass, items.size, fail),
                R.color.color_rift_danger, R.string.leak_check_restart
            )
            else -> renderHeader(
                binding, getString(R.string.leak_summary, pass, items.size, fail),
                R.color.color_rift_accent_dark, R.string.leak_check_restart
            )
        }
    }

    private fun runChecks() {
        if (checking) return
        val binding = currentBinding ?: return
        checking = true
        // 新一轮覆盖上一轮存量：取消后重建不摆旧结果冒充本轮。
        lastItems = null
        lastCheckFailed = false
        // 新一轮 WebRTC 详情回默认收起（288），不带上一轮展开态。
        webrtcExpanded = false
        egressSpeedLine = null
        updateScopeStatus(binding)
        setStartEnabled(binding, false)
        renderChecking(binding)
        // A12：MainActivity 引用在主线程取好再进后台协程，
        // 后台里调 requireActivity 可能在 detach 时抛错。
        val activity = requireActivity() as MainActivity
        runOnLifecycleDispatcher {
          try {
            val items: List<LeakChecks.Item>? = try {
                coroutineScope {
                    // 出口查询四项里三项共用（DNS 对照、WebRTC 对照、出口项本身），
                    // 只发一次；STUN 探针与它并行跑，不串行等。耗时随查询一起记，
                    // 出口项详情里显示“数据来源 + 请求耗时”。
                    val egressDeferred = async(Dispatchers.IO) {
                        val start = SystemClock.elapsedRealtime()
                        val json = runCatching { EgressIp.queryJson() }.getOrNull()
                        json to (SystemClock.elapsedRealtime() - start)
                    }
                    val dnsDeferred = async(Dispatchers.IO) {
                        // 审核 #14：FAIL 前 routeMatch 核探针域名是否
                        // 被规则判直连，合法直连不误报。
                        LeakChecks.dnsItemChecked(activity)
                    }
                    val ipv6Deferred = async(Dispatchers.IO) { LeakChecks.ipv6Item() }
                    val probeDeferred = async(Dispatchers.IO) { LeakChecks.probeWebrtc() }
                    // WebRTC 的两路附加取数与探针并行跑（网络页旧卡同一做法）：
                    // NAT 类型走核心 Go StunNATTest，经由节点是 routeMatch 离线复算，
                    // 各有自己的超时，总耗时有界；取不到时对应行显示“未测出/未知”，不阻塞 verdict。
                    val outboundDeferred = async(Dispatchers.IO) {
                        LeakChecks.fetchStunOutbound(activity)
                    }
                    val natDeferred = async(Dispatchers.IO) {
                        LeakChecks.fetchNatType(activity)
                    }
                    val webrtcDeferred = async(Dispatchers.IO) {
                        LeakChecks.webrtcItem(
                            probeDeferred.await(),
                            egressDeferred.await().first?.optString("query")?.ifBlank { null },
                            outboundDeferred.await(),
                            natDeferred.await()
                        )
                    }
                    val egressItemDeferred = async(Dispatchers.IO) {
                        val (json, elapsed) = egressDeferred.await()
                        LeakChecks.egressItem(json, elapsed)
                    }
                    listOf(
                        dnsDeferred.await(),
                        webrtcDeferred.await(),
                        ipv6Deferred.await(),
                        egressItemDeferred.await()
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            // 先存结果再渲染：完成落在无 view 间隙里，下一页
            // onViewCreated 靠存量同步渲染，不丢这一轮。
            lastItems = items
            lastCheckFailed = items == null
            hasCheckedOnce = true
            // 上一轮 IP 的测速行不带到这一轮（测速可能在本轮
            // 检测期间才完成、把旧结果写回来）。
            egressSpeedLine = null
            onMainDispatcher {
                // checking 先无条件清掉：完成落在无 view 间隙里也不能把
                // 下一页按钮永久禁用。渲染只写当前 view。
                checking = false
                val current = currentBinding ?: return@onMainDispatcher
                setStartEnabled(current, true)
                if (!isAdded) return@onMainDispatcher
                renderStored(current)
            }
          } catch (e: CancellationException) {
            // 被取消也要恢复 checking 与当前 view 按钮，不留永久禁用。
            checking = false
            withContext(NonCancellable) {
                onMainDispatcher {
                    // 按钮恢复不被 isAdded 门控：detach 间隙里
                    // currentBinding 还在却不恢复，回来按钮永久禁用。
                    // 头部标题一并回未检测态，不停在「检测中…」冒充还在跑
                    //（本轮存量已清，按钮文案按 hasCheckedOnce）。
                    currentBinding?.let {
                        setStartEnabled(it, true)
                        renderIdle(it)
                    }
                }
            }
            throw e
          }
        }
    }

    /**
     * 状态胶囊（四张卡共用，288）：字 + 字色 + 底色随状态一起换——
     * 通过绿底绿字（绿色只给通过）、泄露红底红字、注意焦糖底焦糖字、
     * 未知灰底灰字。底色 drawable 都走 color 资源，夜间色已在
     * values-night 对应（success/danger pill bg、焦糖按钮底、灰药丸底）。
     */
    private fun setStatus(statusView: TextView, status: LeakChecks.Status) {
        val (textRes, bgRes, colorRes) = when (status) {
            LeakChecks.Status.PASS -> Triple(
                R.string.leak_status_pass,
                R.drawable.bg_state_pill_success, R.color.color_rift_success
            )
            LeakChecks.Status.FAIL -> Triple(
                R.string.leak_status_fail,
                R.drawable.bg_state_pill_danger, R.color.color_rift_danger
            )
            LeakChecks.Status.WARN -> Triple(
                R.string.leak_status_warn,
                R.drawable.bg_caramel_light_pill, R.color.color_rift_accent_dark
            )
            LeakChecks.Status.UNKNOWN -> Triple(
                R.string.leak_status_unknown,
                R.drawable.bg_grey_pill, R.color.color_rift_secondary_text
            )
        }
        statusView.text = getString(textRes)
        statusView.background = ContextCompat.getDrawable(statusView.context, bgRes)
        statusView.setTextColor(ContextCompat.getColor(statusView.context, colorRes))
    }

    /** 未检测/检测中胶囊：灰底灰字（重检时把上一轮的绿/红底一并换掉）。 */
    private fun setPillIdle(statusView: TextView, text: String) {
        statusView.text = text
        statusView.background =
            ContextCompat.getDrawable(statusView.context, R.drawable.bg_grey_pill)
        statusView.setTextColor(
            ContextCompat.getColor(statusView.context, R.color.color_rift_secondary_text)
        )
    }

    private fun renderRow(row: Row, item: LeakChecks.Item) {
        setStatus(row.status, item.status)
        // 可折叠项（WebRTC）：收起显摘要三行、展开显 detail 全文
        //（verdict/NAT/服务器/结论都在全文里，不丢）；无摘要的早期
        // 返回（未连接/无响应）直接显全文、无展开按钮。
        val summary = item.summary
        if (summary != null && row.expand != null) {
            row.detail.text = if (webrtcExpanded) item.detail else summary
            row.expand.isVisible = true
            row.expand.text = getString(
                if (webrtcExpanded) R.string.leak_collapse_detail
                else R.string.leak_expand_detail
            )
        } else {
            row.detail.text = item.detail
            row.expand?.isVisible = false
        }
        row.detail.isVisible = true
        row.hint.isVisible = !item.hint.isNullOrBlank()
        row.hint.text = item.hint
    }

    /** 出口 IP 卡：结构化展示（旧出口自检卡摆法）——国旗 + 大 IP 做主角，
     * 下面再排地区、运营商、模式、来源耗时、点 IP 测速。查不到结构化数据
     *（查询失败）时详情原文兜底显示。 */
    private fun renderEgressCard(
        binding: LayoutLeakCheckBinding, item: LeakChecks.Item,
        preserveSpeedLine: Boolean = false
    ) {
        setStatus(binding.leakEgressStatus, item.status)
        binding.leakEgressHint.isVisible = !item.hint.isNullOrBlank()
        binding.leakEgressHint.text = item.hint
        val info = item.egress
        if (info == null || item.ip == null) {
            binding.leakEgressBody.isVisible = false
            binding.leakEgressDetail.isVisible = true
            binding.leakEgressDetail.text = item.detail
            egressReady = false
            return
        }
        binding.leakEgressDetail.isVisible = false
        binding.leakEgressBody.isVisible = true
        binding.leakEgressFlag.text = EgressIp.flagEmoji(info.countryCode)
        binding.leakEgressIp.text = item.ip
        binding.leakEgressIpVersion.text = info.ipVersion
        binding.leakEgressPlace.text =
            info.place.ifBlank { getString(R.string.egress_check_unknown) }
        binding.leakEgressIsp.text =
            info.isp.ifBlank { getString(R.string.egress_check_unknown) }
        binding.leakEgressMode.text = info.modeLine
        binding.leakEgressSource.isVisible = info.sourceLine != null
        binding.leakEgressSource.text = info.sourceLine
        // 重建同步渲染时保留已有测速行（结果/测速中）；新一轮
        // 开始时已清掉，存量渲染落到这里仍是「点 IP 测速」。
        if (!preserveSpeedLine || egressSpeedLine == null) {
            egressSpeedLine = getString(R.string.egress_speed_tap_hint)
        }
        binding.leakEgressSpeed.isVisible = true
        binding.leakEgressSpeed.text = egressSpeedLine
        egressReady = true
    }

    /** 点 IP 测速（网络页出口自检卡原样搬过来，-158）：测速结果复用测速行。 */
    private fun onEgressIpClicked() {
        if (speedTesting || !egressReady) return
        speedTesting = true
        egressSpeedLine = getString(R.string.egress_speed_testing)
        egressSpeedView?.text = egressSpeedLine
        runOnLifecycleDispatcher {
            val result = try {
                checkSpeed()
            } catch (e: CancellationException) {
                // 取消不吞成错误结果；speedTesting 必须恢复，
                // 否则重建后的新页点 IP 永远没反应。
                speedTesting = false
                throw e
            } catch (e: Exception) {
                getString(R.string.egress_check_error, e.readableMessage)
            }
            onMainDispatcher {
                // 先无条件恢复再渲染当前 view（egressSpeedView 随 view 更新/清理）。
                speedTesting = false
                egressSpeedLine = result
                if (!isAdded) return@onMainDispatcher
                egressSpeedView?.text = egressSpeedLine
            }
        }
    }

    // 点 IP 测速（网络页出口自检卡原样搬过来，-158）：5MB 下行测速。
    // Socks5Tunnel 走 mixed 入站（VPN 开时经节点，关时直连），与旧卡同一做法。
    private fun checkSpeed(): String {
        val connected = DataStore.serviceState.connected
        val mode = getString(if (connected) R.string.url_check_via_node else R.string.url_check_direct)
        val host = "speed.cloudflare.com"
        val path = "/__down?bytes=5000000"
        val start = SystemClock.elapsedRealtime()
        val socket = Socks5Tunnel.connect(host, 443, 10000)
        socket.use {
            val ssl = Socks5Tunnel.startTls(it, host, 443, 10000)
            ssl.use {
                val bytes = Socks5Tunnel.downloadBytes(it, host, path, 30000)
                val seconds = (SystemClock.elapsedRealtime() - start) / 1000.0
                if (seconds <= 0 || bytes <= 0) return getString(R.string.egress_check_error, "no data")
                val mbps = bytes * 8.0 / seconds / 1_000_000.0
                return getString(
                    R.string.egress_speed_result,
                    "%.1f Mbps".format(mbps),
                    "${bytes / 1024 / 1024}MB",
                    "%.1f s".format(seconds),
                ) + "（$mode）"
            }
        }
    }

    /** 开始/重新检测胶囊启用态：可用淡焦糖底焦糖字，检测中禁用变灰
     *（灰底 + 灰字，TextView 禁用不会自动变灰，手动换）。 */
    private fun setStartEnabled(binding: LayoutLeakCheckBinding, enabled: Boolean) {
        binding.leakCheckStart.isEnabled = enabled
        binding.leakCheckStart.background = ContextCompat.getDrawable(
            binding.root.context,
            if (enabled) R.drawable.bg_caramel_light_pill else R.drawable.bg_grey_pill
        )
        binding.leakCheckStart.setTextColor(
            ContextCompat.getColor(
                binding.root.context,
                if (enabled) R.color.color_rift_button_light_text
                else R.color.color_rift_secondary_text
            )
        )
    }
}
