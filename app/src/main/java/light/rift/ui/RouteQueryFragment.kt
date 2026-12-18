package light.rift.ui

import android.os.Bundle
import android.view.View
import androidx.core.view.isVisible
import light.rift.R
import light.rift.database.DataStore
import light.rift.databinding.LayoutRouteQueryBinding
import light.rift.ktx.app
import light.rift.ktx.onMainDispatcher
import light.rift.ktx.readableMessage
import light.rift.ktx.runOnLifecycleDispatcher
import android.graphics.Typeface
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import light.rift.ktx.snackbar
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Route path query: ask the running core which rule a domain/IP + port
 * would hit, and show the matched rule, action, outbound and resolved IP.
 *
 * The match runs in the service process through AIDL, mirroring urlTest:
 * the service lives in the :bg process and the UI process holds no box
 * instance, so Libcore.routeMatch cannot be called from here directly —
 * MainActivity.routeMatch forwards to BaseService.Binder.routeMatch,
 * which passes the running box (data.proxy.box). Service not connected
 * shows "please connect first" instead of starting a throwaway core.
 *
 * First version is domain/IP only: sing-box rules match on domain/IP,
 * while per-app routing is a VPN-layer uid mechanism, not rule matching.
 */
class RouteQueryFragment : NamedFragment(R.layout.layout_route_query) {

    override fun name0() = app.getString(R.string.route_query)

    private var querying = false

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val binding = LayoutRouteQueryBinding.bind(view)
        binding.routeQueryButton.setOnClickListener { doQuery(binding) }
        buildPortChips(binding)
        buildUtilities(binding)
        renderHistory(binding)
    }

    private fun doQuery(binding: LayoutRouteQueryBinding) {
        if (querying) return
        val target = normalizeTarget(binding.routeQueryTarget.text.toString())
        if (target.isBlank()) {
            showStatus(binding, getString(R.string.route_query_empty_target))
            return
        }
        val port = parsePort(binding.routeQueryPort.text.toString())
        if (port == null) {
            showStatus(binding, getString(R.string.route_query_invalid_port))
            return
        }
        if (!DataStore.serviceState.connected) {
            showStatus(binding, getString(R.string.route_query_not_connected))
            return
        }
        val activity = requireActivity() as MainActivity
        querying = true
        binding.routeQueryButton.isEnabled = false
        showStatus(binding, getString(R.string.egress_check_testing))
        runOnLifecycleDispatcher {
            val result = runCatching {
                JSONObject(activity.routeMatch(target, port))
            }
            onMainDispatcher {
                if (!isAdded) return@onMainDispatcher
                querying = false
                binding.routeQueryButton.isEnabled = true
                result.onSuccess { showResult(binding, it); recordHistory(binding, target, port) }
                    .onFailure {
                        showStatus(
                            binding,
                            getString(R.string.egress_check_error, it.readableMessage)
                        )
                    }
            }
        }
    }

    /** Show [text] in the result card and hide the result rows. */
    private fun showStatus(binding: LayoutRouteQueryBinding, text: String) {
        binding.routeQueryResult.isVisible = true
        binding.routeQueryStatus.isVisible = true
        binding.routeQueryStatus.text = text
        binding.routeQueryRows.isVisible = false
    }

    /** Fill the result rows from the RouteMatch JSON. */
    private fun showResult(binding: LayoutRouteQueryBinding, json: JSONObject) {
        binding.routeQueryResult.isVisible = true
        binding.routeQueryStatus.isVisible = false
        binding.routeQueryRows.isVisible = true
        binding.routeQueryRuleValue.text = json.optString("rule").ifBlank { "-" }
        binding.routeQueryActionValue.text = json.optString("action").ifBlank { "-" }
        binding.routeQueryOutboundValue.text = json.optString("outbound").ifBlank { "-" }
        binding.routeQueryResolvedIpValue.text =
            json.optString("resolved_ip").ifBlank { "-" }
    }

    // Pasted URLs are common input: strip scheme and path, keep host only.
    private fun normalizeTarget(raw: String): String {
        var target = raw.trim()
        val scheme = target.indexOf("://")
        if (scheme >= 0) target = target.substring(scheme + 3)
        val slash = target.indexOf('/')
        if (slash >= 0) target = target.substring(0, slash)
        return target.trim().trimEnd('.')
    }

    // Blank port means the default 443 (same as the Go side).
    private fun parsePort(raw: String): Int? {
        val text = raw.trim()
        if (text.isEmpty()) return 443
        val port = text.toIntOrNull() ?: return null
        return if (port in 1..65535) port else null
    }


    // 设计图端口胶囊：点选填入端口框。
    private fun buildPortChips(binding: LayoutRouteQueryBinding) {
        val ctx = requireContext()
        for (port in listOf(80, 443, 8080, 22, 1080)) {
            val chip = TextView(ctx).apply {
                text = port.toString()
                gravity = Gravity.CENTER
                setPadding(dp(14), dp(6), dp(14), dp(6))
                setBackgroundResource(R.drawable.bg_grey_pill)
                setTextColor(ContextCompat.getColor(ctx, R.color.color_rift_accent_dark))
                isClickable = true; isFocusable = true
                setOnClickListener { binding.routeQueryPort.setText(port.toString()) }
            }
            binding.routeQueryPortChips.addView(chip, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) })
        }
    }

    // 常用工具占位：Ping/路由追踪/DNS/端口扫描后续批次，标明后续不做假功能。
    private fun buildUtilities(binding: LayoutRouteQueryBinding) {
        val ctx = requireContext()
        val items = listOf(R.string.ping_test, R.string.traceroute_test,
            R.string.dns_query_test, R.string.port_scan_test)
        for (row in items.chunked(2)) {
            val line = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            for (title in row) {
                val card = TextView(ctx).apply {
                    text = getString(title) + "  ·  " + getString(R.string.tools_later_badge)
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(16), dp(18), dp(16), dp(18))
                    setBackgroundResource(R.drawable.bg_grey_pill)
                    isClickable = true; isFocusable = true
                    setOnClickListener { snackbar(R.string.tools_coming_later).show() }
                }
                line.addView(card, LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    setMargins(dp(4), dp(4), dp(4), dp(4)) })
            }
            binding.routeQueryUtilities.addView(line)
        }
    }

    // 最近查询：只记真实查过的目标/端口/时间，不显示延时（设计图假延时已去掉）。
    private fun recordHistory(binding: LayoutRouteQueryBinding, target: String, port: Int) {
        val arr = runCatching { JSONArray(DataStore.routeQueryHistoryJson) }.getOrElse { JSONArray() }
        val out = JSONArray()
        out.put(JSONObject().put("t", target).put("p", port).put("at", System.currentTimeMillis()))
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("t") == target && o.optInt("p") == port) continue
            if (out.length() >= 5) break
            out.put(o)
        }
        DataStore.routeQueryHistoryJson = out.toString()
        renderHistory(binding)
    }

    private fun renderHistory(binding: LayoutRouteQueryBinding) {
        val arr = runCatching { JSONArray(DataStore.routeQueryHistoryJson) }.getOrElse { JSONArray() }
        binding.routeQueryRecentTitle.isVisible = arr.length() > 0
        binding.routeQueryRecentList.removeAllViews()
        val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val target = o.optString("t"); val port = o.optInt("p", 443)
            val row = TextView(requireContext()).apply {
                text = "$target : $port    " + fmt.format(Date(o.optLong("at")))
                setPadding(dp(16), dp(12), dp(16), dp(12))
                setTypeface(typeface, Typeface.NORMAL)
                isClickable = true; isFocusable = true
                setOnClickListener {
                    binding.routeQueryTarget.setText(target)
                    binding.routeQueryPort.setText(port.toString())
                }
            }
            binding.routeQueryRecentList.addView(row)
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
