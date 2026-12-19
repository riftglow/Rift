package light.rift.ui

import android.os.Bundle
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import light.rift.R
import light.rift.database.DataStore
import light.rift.database.RiftDatabase
import light.rift.ktx.onMainDispatcher
import light.rift.ktx.runOnLifecycleDispatcher
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import kotlin.math.ceil

// 实时连接列表：只读本地 Clash API，不对外开端口。
// 入口只在 Clash API 开关打开时出现在抽屉里（见 MainActivity.refreshNavMenu），
// Clash API 本身默认关闭的策略不动；关着时这里只显示提示，不自动替用户打开。
// 数据来自 sing-box 内置 Clash API：GET 127.0.0.1:9090/connections，
// 关闭单条连接：DELETE 127.0.0.1:9090/connections/{id}。
// 注意：必须用 Proxy.NO_PROXY 直连本机，绝不能经 mixed 入站走代理，
// 否则查到的就是代理自己的连接，列表会自指。

// 出口 tag 里埋的节点 id（ConfigBuilder.buildChain 的 tag 规则）：
// g-<id> 全局/单节点；c-<链id>-<节点id> 链式出口成员，撞名再加 -<位置>。
// 其余 tag（proxy/bypass/block/selector 节点名）没有 id，返回 null。
// 规则胶囊只显规则名：核心 rule String 形如
// "rule_set=geosite-cn => route(proxy)" / "final => route(bypass)"，
// 去掉 " => route(...)" 后半截与 rule_set= 前缀（234）。
internal fun connRuleLabel(rule: String): String =
    // 先 trim 再去前缀：前导空格会让 removePrefix 匹配不上 rule_set=。
    rule.substringBefore(" =>").trim().removePrefix("rule_set=").trim()

internal fun outboundTagProfileId(leaf: String): Long? {
    val id = Regex("""^g-(\d+)$""").matchEntire(leaf)?.groupValues?.get(1)
        ?: Regex("""^c-\d+-(\d+)(?:-\d+)?$""").matchEntire(leaf)?.groupValues?.get(1)
    return id?.toLongOrNull()
}

class ConnectionsFragment : ToolbarFragment(R.layout.layout_connections) {

    private data class Conn(
        val id: String,
        val dest: String,
        val rule: String,
        val outbound: String,
        val upRate: Long,
        val downRate: Long,
    )

    private lateinit var adapter: ConnAdapter

    private fun onCloseClicked(conn: Conn) {
        // 点关闭后先从列表里拿掉，DELETE 在后台跑；失败时下次轮询会把它带回来，
        // 不会假装关掉了实际没关。
        adapter.remove(conn.id)
        runOnLifecycleDispatcher {
            try {
                withContext(Dispatchers.IO) {
                    val url = URL("http://127.0.0.1:9090/connections/${conn.id}")
                    (url.openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
                        requestMethod = "DELETE"
                        // Clash API secret（0.2.29 -26）：9090 现在要 Bearer 认证。
                        setRequestProperty("Authorization", "Bearer ${DataStore.clashApiSecret}")
                        connectTimeout = 3000
                        readTimeout = 3000
                        connect()
                        responseCode
                        disconnect()
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun onCloseAllClicked() {
        // 全部断开（2026-11-15，0.2.29）：DELETE /connections（不带 id）是 sing-box
        // Clash API 的关全部接口（experimental/clashapi/connections.go 的
        // closeAllConnections）。注意它除了关连接，还会重置网络，点一下不只是
        // 断开列表里这几条，网络栈会重建一次，可能有短暂抖动。列表先清空，
        // 下次轮询会带回实际还活着的连接，不会假装全关掉了实际没关。
        adapter.submit(emptyList())
        runOnLifecycleDispatcher {
            try {
                withContext(Dispatchers.IO) {
                    val url = URL("http://127.0.0.1:9090/connections")
                    (url.openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
                        requestMethod = "DELETE"
                        // Clash API secret（0.2.29 -26）：9090 现在要 Bearer 认证。
                        setRequestProperty("Authorization", "Bearer ${DataStore.clashApiSecret}")
                        connectTimeout = 3000
                        readTimeout = 3000
                        connect()
                        responseCode
                        disconnect()
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    private val prevTraffic = mutableMapOf<String, Pair<Long, Long>>()
    private var prevTimeMs = 0L

    // 节点 id -> 名字缓存（2026-12-19）：出口要显示实际节点名，tag 里的
    // id 映射回名字。displayName 要解 bean，不能每行每轮都查库；
    // 整表建一次缓存，遇到缓存里没有的 id（新加/改名节点）才重建。
    // 只在 fetchConnections 的 IO 线程读写。
    private var nameCache: Map<Long, String> = emptyMap()
    private var nameCacheBuiltMs = 0L

    private fun profileName(id: Long): String? {
        nameCache[id]?.let { return it }
        // 已删节点还挂着连接时 id 永远查不到，限频重建防每轮整表扫。
        val now = System.currentTimeMillis()
        if (now - nameCacheBuiltMs < 10_000) return null
        nameCacheBuiltMs = now
        nameCache = RiftDatabase.proxyDao.getAll()
            .associate { it.id to it.displayName() }
        return nameCache[id]
    }

    // chains 第一项是实际出站（核心 tracker 把 OutboundChain 反转后下发，
    // [实际节点, ..., 组]；旧版取最后一项所以显示 proxy/g-1 这种 tag）。
    // tag 规则见 ConfigBuilder.buildChain：
    //  g-<id>            全局/单节点出站
    //  c-<链id>-<节点id>  链式出口（落地）成员，撞名时再加 -<位置> 后缀
    //  proxy             单节点/单链主代理（组模式下它在 chains 末尾，不会是第一项）
    //  selector 模式成员 tag 本身就是节点名，原样显示。
    private fun resolveOutboundName(leaf: String): String = when {
        leaf.isBlank() -> leaf
        leaf == "bypass" || leaf == "direct" -> getString(R.string.connections_direct)
        leaf == "block" -> getString(R.string.connections_block)
        leaf == "proxy" -> profileName(DataStore.currentProfile) ?: leaf
        else -> outboundTagProfileId(leaf)?.let { profileName(it) } ?: leaf
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        toolbar.setTitle(R.string.menu_connections)
        adapter = ConnAdapter(::onCloseClicked)
        val list = view.findViewById<RecyclerView>(R.id.connection_list)
        list.layoutManager = LinearLayoutManager(requireContext())
        list.adapter = adapter
        val closeAll = view.findViewById<TextView>(R.id.close_all)
        closeAll.setOnClickListener { onCloseAllClicked() }
        // L-1: status 只找一次，不要每 2 秒轮询都重新 findViewById。
        val status = view.findViewById<TextView>(R.id.connection_status)
        runOnLifecycleDispatcher {
            while (isAdded) {
                try {
                    when {
                        !DataStore.enableClashAPI -> {
                            onMainDispatcher {
                                if (isAdded) {
                                    status.text = getString(R.string.connections_clash_off)
                                    adapter.submit(emptyList())
                                    closeAll.isVisible = false
                                }
                            }
                        }

                        !DataStore.serviceState.connected -> {
                            onMainDispatcher {
                                if (isAdded) {
                                    status.text = getString(R.string.connections_vpn_off)
                                    adapter.submit(emptyList())
                                    closeAll.isVisible = false
                                }
                            }
                        }

                        else -> {
                            val conns = fetchConnections()
                            onMainDispatcher {
                                if (isAdded) {
                                    status.text = if (conns.isEmpty()) {
                                        getString(R.string.connections_empty)
                                    } else {
                                        getString(R.string.connections_count, conns.size)
                                    }
                                    adapter.submit(conns)
                                    closeAll.isVisible = conns.isNotEmpty()
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    onMainDispatcher {
                        if (isAdded) {
                            status.text = getString(R.string.connections_error, e.message ?: "")
                        }
                    }
                }
                delay(2000)
            }
        }
    }

    private suspend fun fetchConnections(): List<Conn> = withContext(Dispatchers.IO) {
        val url = URL("http://127.0.0.1:9090/connections")
        val conn = url.openConnection(Proxy.NO_PROXY) as HttpURLConnection
        conn.apply {
            requestMethod = "GET"
            setRequestProperty("Accept", "application/json")
            // Clash API secret（0.2.29 -26）：9090 现在要 Bearer 认证。
            setRequestProperty("Authorization", "Bearer ${DataStore.clashApiSecret}")
            connectTimeout = 3000
            readTimeout = 3000
        }
        val body = try {
            conn.inputStream.bufferedReader().readText()
        } finally {
            conn.disconnect()
        }
        val nowMs = System.currentTimeMillis()
        val elapsedSec = if (prevTimeMs == 0L) 0.0
            else ((nowMs - prevTimeMs) / 1000.0).coerceAtLeast(0.5)
        prevTimeMs = nowMs
        val arr = JSONObject(body).optJSONArray("connections") ?: return@withContext emptyList()
        val out = mutableListOf<Conn>()
        val seen = mutableSetOf<String>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optString("id")
            if (id.isBlank()) continue
            seen.add(id)
            val meta = obj.optJSONObject("metadata")
            val host = meta?.optString("host") ?: ""
            val destIp = meta?.optString("destinationIP") ?: ""
            val destPort = meta?.optString("destinationPort") ?: ""
            val dest = when {
                host.isNotBlank() -> if (destPort.isNotBlank()) "$host:$destPort" else host
                destIp.isNotBlank() -> if (destPort.isNotBlank()) "$destIp:$destPort" else destIp
                else -> id
            }
            val chains = obj.optJSONArray("chains")
            val outbound = if (chains != null && chains.length() > 0) {
                resolveOutboundName(chains.optString(0))
            } else ""
            val up = obj.optLong("upload")
            val down = obj.optLong("download")
            val prev = prevTraffic[id]
            val upRate = if (prev == null || elapsedSec == 0.0) 0L
                else ((up - prev.first) / elapsedSec).toLong().coerceAtLeast(0L)
            val downRate = if (prev == null || elapsedSec == 0.0) 0L
                else ((down - prev.second) / elapsedSec).toLong().coerceAtLeast(0L)
            prevTraffic[id] = up to down
            out.add(Conn(id, dest, obj.optString("rule"), outbound, upRate, downRate))
        }
        prevTraffic.keys.retainAll(seen)
        out.sortedByDescending { it.upRate + it.downRate }
    }

    private inner class ConnAdapter(
        private val onClose: (Conn) -> Unit,
    ) : RecyclerView.Adapter<ConnAdapter.Holder>() {

        private var items: List<Conn> = emptyList()

        // 算规则胶囊上限要行宽：首绑时 item 还没量宽，靠 RecyclerView
        // 实际宽（分屏/窗口模式下不是屏宽）反推，见 ruleMaxWidth。
        private var recyclerView: RecyclerView? = null

        override fun onAttachedToRecyclerView(rv: RecyclerView) {
            super.onAttachedToRecyclerView(rv)
            recyclerView = rv
        }

        override fun onDetachedFromRecyclerView(rv: RecyclerView) {
            if (recyclerView === rv) recyclerView = null
            super.onDetachedFromRecyclerView(rv)
        }

        fun submit(list: List<Conn>) {
            items = list
            notifyDataSetChanged()
        }

        fun remove(id: String) {
            items = items.filter { it.id != id }
            notifyDataSetChanged()
        }

        inner class Holder(v: View) : RecyclerView.ViewHolder(v) {
            val dest: TextView = v.findViewById(R.id.conn_dest)
            val rule: TextView = v.findViewById(R.id.conn_rule)
            val outbound: TextView = v.findViewById(R.id.conn_outbound)
            val up: TextView = v.findViewById(R.id.conn_up)
            val down: TextView = v.findViewById(R.id.conn_down)
            val close: ImageView = v.findViewById(R.id.conn_close)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val v = LayoutInflater.from(parent.context)
                .inflate(R.layout.layout_connection_item, parent, false)
            return Holder(v)
        }

        override fun getItemCount() = items.size

        // 规则胶囊上限 = 行宽 - 两段流量实测宽（含边距/内边距）。
        // 旧版固定预留 140dp：MB/s 两段实测约 151dp（含边距），长规则名
        // 时胶囊占满预留外空间，下行尾部被裁出卡片；大字号下更甚。
        // 改按 paint 实测当前文本反推，流量永不出框，长规则只省略自己，
        // 短规则 wrap_content 按内容收缩、不拉满。不设下限保底：保底宽
        // 本身就会把流量再挤出去（极窄行时胶囊让位给流量）。
        private fun ruleMaxWidth(holder: Holder, upText: String, downText: String): Int {
            fun marginStart(v: View) =
                (v.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart ?: 0
            val trafficWidth = ceil(holder.up.paint.measureText(upText)).toInt() +
                ceil(holder.down.paint.measureText(downText)).toInt() +
                marginStart(holder.up) + marginStart(holder.down) +
                holder.up.paddingStart + holder.up.paddingEnd +
                holder.down.paddingStart + holder.down.paddingEnd
            val metrics = holder.itemView.resources.displayMetrics
            // 行的父级是带 14dp 内边距的纵向容器，内边距从 view 上读，
            // 与 layout_connection_item.xml 改动自动同步。
            val row = holder.rule.parent as? View
            val containerPadding = (row?.parent as? View)
                ?.let { it.paddingStart + it.paddingEnd }
                ?: (28 * metrics.density).toInt()
            val itemMargins = (holder.itemView.layoutParams as? ViewGroup.MarginLayoutParams)
                ?.let { it.marginStart + it.marginEnd }
                ?: (32 * metrics.density).toInt()
            val itemPadding = holder.itemView.paddingStart + holder.itemView.paddingEnd
            val rv = recyclerView
            val rowWidth = when {
                // 复用 holder 已量宽：行宽即真值。
                row != null && row.width > 0 -> row.width
                holder.itemView.width > 0 ->
                    holder.itemView.width - itemPadding - containerPadding
                // 首绑 item 未量宽但 RecyclerView 已有实际宽（分屏/窗口
                // 模式下小于屏宽），扣卡片边距与容器内边距反推。
                rv != null && rv.width > 0 ->
                    rv.width - rv.paddingStart - rv.paddingEnd -
                        itemMargins - itemPadding - containerPadding
                // 都没量宽才用屏宽兜底；2 秒轮询重绑时会按真宽修正。
                else -> metrics.widthPixels - itemMargins - itemPadding - containerPadding
            }
            return (rowWidth - trafficWidth).coerceAtLeast(0)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = items[position]
            val context = holder.itemView.context
            holder.dest.text = item.dest
            holder.outbound.text = item.outbound.ifBlank { "-" }
            // 先定流量文本，规则胶囊上限按其实测宽反推（见 ruleMaxWidth）。
            // 速度着色：正在传的才上色（上行绿、下行琥珀），0 的灰掉。
            val upText = "▲${Formatter.formatFileSize(context, item.upRate)}/s"
            holder.up.text = upText
            holder.up.setTextColor(
                ContextCompat.getColor(
                    context,
                    if (item.upRate > 0) R.color.color_rift_success
                    else android.R.color.darker_gray
                )
            )
            val downText = "▼${Formatter.formatFileSize(context, item.downRate)}/s"
            holder.down.text = downText
            holder.down.setTextColor(
                ContextCompat.getColor(
                    context,
                    if (item.downRate > 0) R.color.color_rift_accent
                    else android.R.color.darker_gray
                )
            )
            // 胶囊不带「规则：」「出口：」前缀，颜色位置已能区分；
            // 规则只留规则名（去 " => route(...)" 与 rule_set=）。
            holder.rule.text = connRuleLabel(item.rule).ifBlank { "-" }
            holder.rule.maxWidth = ruleMaxWidth(holder, upText, downText)
            holder.close.setOnClickListener { onClose(item) }
        }
    }
}
