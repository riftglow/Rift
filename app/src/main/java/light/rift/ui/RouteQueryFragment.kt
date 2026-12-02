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
import org.json.JSONObject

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
                result.onSuccess { showResult(binding, it) }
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

}
