package light.rift.ui

import android.annotation.SuppressLint
import android.os.Bundle
import android.text.InputType
import android.util.Log
import android.view.MenuItem
import android.view.View
import android.webkit.*
import android.widget.EditText
import androidx.appcompat.widget.Toolbar
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import light.rift.ktx.RiftAlertDialogBuilder
import light.rift.BuildConfig
import light.rift.R
import light.rift.database.DataStore
import light.rift.databinding.LayoutWebviewBinding
import light.rift.core.utils.WebViewUtil

// A fragment must keep a public no-arg constructor, or state restore will crash.

class WebviewFragment : ToolbarFragment(R.layout.layout_webview), Toolbar.OnMenuItemClickListener {

    lateinit var mWebView: WebView

    /** Set once the WebView is destroyed; destroy() must only run once per instance. */
    private var webViewDestroyed = false

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        toolbar.setTitle(R.string.menu_dashboard)
        toolbar.inflateMenu(R.menu.yacd_menu)
        toolbar.setOnMenuItemClickListener(this)

        mWebView = setupWebView(LayoutWebviewBinding.bind(view).webview)
        webViewDestroyed = false
        loadDashboard()
    }

    /** 加载仪表盘。Clash API secret（0.2.29 -26）放 URL 参数里带过去；不改存着的 yacdURL。
     * 注意：secret 只能放 query——yacd 只从 query（或它自己的 cookie）读 secret，
     * localStorage/cookie 的键又是 yacd 版本私有的。所以加载时仍带 secret。
     * -122：不再用 replaceState 抹 query。抹除是竞态：onPageFinished 会触发多次，
     * 每次都排一个 10 秒抹除，最早那个能在 yacd 的 module 初始化（g3 读 query）
     * 完成前把 query 抹掉，首载存着的口令就是空的，只能靠 -120 的 repair 重载
     * 救回来（-121 日志：首查 LEN=0 QUERY=false）。WebView 没有地址栏，query
     * 留在 URL 里不可见，Referer 也只发给本机 Clash API（口令本就是给它的），
     * 抹不抹无实际意义；留着 query，g3 无论何时初始化都能读到。
     * 另见 shouldInterceptRequest（-55）：WebView 自己的请求到 127.0.0.1:9090
     * 会经 mixed 入站走代理而失败，根因见 ConnectionsFragment 的 NO_PROXY 注释；
     * 故无 body 的 API 请求（GET/DELETE）在拦截里用原生 HttpURLConnection
     * （Proxy.NO_PROXY＋Bearer）代取。POST/PUT/PATCH 带 JSON body、拦截拿不到
     * body，暂放行（切节点 PUT /proxies 的 body 是 {"name": ...}）。 */
    private fun loadDashboard() {
        // C7（-113）：仪表盘“关闭”后 WebView 已销毁，再点“设置面板地址”→确定
        // 会在已销毁的 WebView 上 loadUrl 而闪退。-108 声称修过但没落地，
        // 这里补上守卫；关闭后重进仪表盘页会重建 WebView。
        if (webViewDestroyed) return
        // -122：每次加载都重新允许一次 secret 检查（见 onPageFinished 的守卫）。
        dashboardSecretCheckScheduled = false
        val url = DataStore.yacdURL
        val secret = DataStore.clashApiSecret
        // -121 根因修复：yacdURL 是 .../ui（不带斜杠），服务端 301 到 /ui/ 时会
        // 丢掉 ?secret=（sing-box server.go:140 的 RedirectHandler 不保留 query，
        // 本机 Go 实测：/ui?secret=xxx → Location: /ui/）。于是 yacd 的 m3()
        // 读到空的 location.search，g3() 永远拿不到口令，localStorage 里存着的
        // 口令一直是空；yacd 自己发的所有认证请求（WS ?token=、fetch Bearer、
        // POST）全部 401，概览永远全 0。onPageFinished 拿到的是重定向后的 /ui/
        //（无 secret=），所以 -120 的检查与抹除（都守在 "secret=" in url 后面）
        // 永远不会被调度——-120 日志里一行 secret-check 都没有的原因。
        // 修法：先把路径补成 / 结尾再挂 query，query 才能活着到达 yacd；
        // .../ui/?secret=xxx 不触发重定向，直接走 FileServer。一次加载就把
        // 存量空口令覆盖掉，-120 的检查与抹除也恢复正常调度。
        val base = url.substringBefore("?").let { if (it.endsWith("/")) it else "$it/" }
        val rest = url.substringAfter("?", "")
        // -121 的本意是 .../ui/?secret=xxx（见上），但这行重构时漏了 "?"，
        // 实际拼出的是 .../ui/secret=xxx：FileServer 把 secret=xxx 当文件名
        // 找，自然 404（-174 根因；外部浏览器直接开 /ui/ 能进，正是这个差别）。
        // "?" 绝不能省：没有它，query 就变成路径段。
        mWebView.loadUrl(
            if (secret.isNotBlank()) base + "?secret=" + secret + if (rest.isNotEmpty()) "&$rest" else ""
            else if (rest.isNotEmpty()) "$base?$rest" else base
        )
    }

    /** -120：yacd 存着的 secret 是否就是当前 Clash API 用的那个。
     * 2026-12-05 诊断已定：-119 的日志里 yacd 的 POST（清 FakeIP、重载配置）
     * 直接报 Unauthorized，说明 yacd 自己的口令不对/没有——拦截补的 Bearer
     * 只救得了 GET，WebSocket 与 fetch 流、POST 全靠 yacd 自己的口令。
     * 查法：在 JS 里读 yacd 的 localStorage（键 yacd.metacubex.one），把存着
     * 的 secret 长度与是否匹配带回日志；secret 本身绝不出 WebView。 */
    private var dashboardSecretRepairDone = false

    // -122：secret 检查每 load 一次只排一次。onPageFinished 会触发多次（-121
    // 日志里同一秒成对出现），不守卫会排几十个检查、打几十行日志。loadDashboard
    // 与 repair 重载前把它清掉，下次 onPageFinished 才能再排。
    private var dashboardSecretCheckScheduled = false

    private fun checkDashboardSecret() {
        if (webViewDestroyed) return
        val expected = DataStore.clashApiSecret
        if (expected.isBlank() || "'" in expected || "\\" in expected) {
            Log.d("RiftDashboard", "secret-check skipped: no usable secret configured")
            return
        }
        val js = "(function(){try{" +
            "var raw=localStorage.getItem('yacd.metacubex.one');" +
            "if(!raw) return 'NOCONFIG';" +
            "var s=JSON.parse(raw);" +
            "var idx=s.selectedClashAPIConfigIndex||0;" +
            "var cfg=(s.clashAPIConfigs||[])[idx];" +
            "if(!cfg) return 'NOCFG';" +
            "var sec=cfg.secret||'';" +
            "var hasQuery=(window.location.search||'').indexOf('secret=')!==-1;" +
            "return 'LEN='+sec.length+' MATCH='+(sec==='" + expected + "')+' QUERY='+hasQuery+' BASE='+cfg.baseURL;" +
            "}catch(e){return 'ERR '+e.message;}})()"
        mWebView.evaluateJavascript(js) { result ->
            Log.d("RiftDashboard", "secret-check $result")
            val match = result?.contains("MATCH=true") == true
            if (!match && !dashboardSecretRepairDone) {
                // 存着的口令不对（或没有），URL 里的没落到位：直接把对的写进
                // yacd 的 localStorage 再重载一次页面，让它用存着的对口令。
                // 只修一次，避免重载循环；修完下次检查应为 MATCH=true。
                dashboardSecretRepairDone = true
                repairDashboardSecret(expected)
            }
        }
    }

    private fun repairDashboardSecret(expected: String) {
        if (webViewDestroyed) return
        val js = "(function(){try{" +
            "var raw=localStorage.getItem('yacd.metacubex.one');" +
            "var s=raw?JSON.parse(raw):{};" +
            "if(!s.clashAPIConfigs||!s.clashAPIConfigs.length){return 'NO-CONFIG-TO-REPAIR';}" +
            "var idx=s.selectedClashAPIConfigIndex||0;" +
            "var cfg=s.clashAPIConfigs[idx];" +
            "if(!cfg) return 'NO-SELECTED-CONFIG';" +
            "cfg.secret='" + expected + "';" +
            "localStorage.setItem('yacd.metacubex.one',JSON.stringify(s));" +
            "return 'REPAIRED';" +
            "}catch(e){return 'REPAIR-ERR '+e.message;}})()"
        mWebView.evaluateJavascript(js) { result ->
            Log.d("RiftDashboard", "secret-repair $result")
            if (result?.contains("REPAIRED") == true) {
                // -122：重载前把检查守卫清掉，让重载后的 onPageFinished 能再排
                // 一次确认检查（否则 load 一次只查一次，重载后就不再确认了）。
                dashboardSecretCheckScheduled = false
                mWebView.reload()
            }
        }
    }

    /** Stops the WebView and releases its native resources (M-7). */
    private fun destroyWebView() {
        if (::mWebView.isInitialized && !webViewDestroyed) {
            webViewDestroyed = true
            mWebView.onPause()
            mWebView.removeAllViews()
            mWebView.destroy()
        }
    }

    override fun onDestroyView() {
        destroyWebView()
        super.onDestroyView()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView(webView: WebView): WebView {
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)
        webView.settings.domStorageEnabled = true
        webView.settings.javaScriptEnabled = true
        // -119 诊断：把 yacd 的 console 输出打进 logcat（导出日志里可见），
        // 才能看到 WebSocket/fetch 流到底报了什么错；定位后可删。
        webView.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                consoleMessage?.let {
                    Log.d(
                        "RiftDashboard",
                        "console ${it.messageLevel()}: ${it.message()} (${it.sourceId()}:${it.lineNumber()})"
                    )
                }
                return super.onConsoleMessage(consoleMessage)
            }
        }
        webView.webViewClient = object : WebViewClient() {
            override fun onReceivedError(
                view: WebView?, request: WebResourceRequest?, error: WebResourceError?
            ) {
                WebViewUtil.onReceivedError(view, request, error)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                // -120：页面起来 5 秒后查一次 yacd 存着的 secret 到底对不对
                // （只记长度与是否匹配，secret 本身不出 WebView）；不对就地
                // 修进 localStorage 再重载一次。见 checkDashboardSecret。
                // -122：① 检查每 load 只排一次（onPageFinished 会触发多次，
                // 不守卫会排几十个检查、打几十行日志）；② 删掉 10 秒 replaceState
                // 抹除——它就是首载要靠 repair 的原因：多次触发排出的抹除里最早
                // 那个能在 yacd 初始化读 query 前把 query 抹掉（-121 日志首查
                // LEN=0 QUERY=false）。query 留着，g3 何时初始化都能读到。
                if (url != null && "secret=" in url && !dashboardSecretCheckScheduled) {
                    dashboardSecretCheckScheduled = true
                    val webView = view
                    webView?.postDelayed({
                        if (webViewDestroyed) return@postDelayed
                        checkDashboardSecret()
                    }, 5000)
                }
            }

            /** -55：仪表板到本地 Clash API 的请求，WebView 自己发会经 mixed 入站走代理
             * 而失败（实时连接页用 Proxy.NO_PROXY 直连才能通，见 ConnectionsFragment
             * 的注释；-54 之前两次只调 query 抹除时机都证伪）。故无 body 的 API 请求
             * （GET/DELETE）在这里用原生 HttpURLConnection（Proxy.NO_PROXY＋Bearer）
             * 代取后返回。POST/PUT/PATCH 带 JSON body、拦截拿不到 body，暂放行；
             * 失败时返回 null，让 WebView 自己再试一次，不比原来更差。
             * -118 例外：流式端点（/traffic、/memory、/connections、/logs）不拦截，
             * 见方法内的注释——拦截会掐断 WebSocket 与 fetch 流，仪表盘概览全 0。 */
            override fun shouldInterceptRequest(
                view: WebView?, request: WebResourceRequest?
            ): WebResourceResponse? {
                val req = request ?: return null
                val uri = req.url ?: return null
                val api = apiOrigin() ?: return null
                val reqPort = when {
                    uri.port != -1 -> uri.port
                    uri.scheme == "https" -> 443
                    else -> 80
                }
                if (uri.host != api.first || reqPort != api.second) return null
                // 只拦截 API 请求（非 /ui 静态资源）；静态文件本来就能加载，不动它。
                val path = uri.path ?: return null
                if (path.startsWith("/ui")) return null
                val method = req.method.uppercase()
                // 流式端点不拦截（-118）：/traffic、/memory、/connections、/logs 是
                // WebSocket（yacd 另有 fetch 流式兜底），拦截会把 WebSocket 握手当成
                // 普通 GET 用 HttpURLConnection 代取，返回的不是 101，握手直接失败；
                // fetch 流式响应又会在 readBytes() 里永远读不到头。结果仪表盘概览
                // 永远全 0（2026-12-05 实机报：后台放 YouTube，上传/下载/总量/
                // 活动连接/内存全 0，就是摆设）。yacd 自己会带认证（WebSocket URL
                // 里 ?token=，fetch 带 Bearer 头；sing-box server.go:193 认
                // ?token=），放行让 WebView 自己连——127.0.0.1:9090 的直连本就
                // 能通（/ui 静态资源就是这么加载的）。Upgrade 头是握手的最直接
                // 信号，路径是兜底（有的 WebView 版本 requestHeaders 里看不到
                // Upgrade）。DELETE /connections 仍走拦截（关连接，带 body 的
                // 判定在下面）。
                val isWebSocket = req.requestHeaders.entries.any {
                    it.key.equals("Upgrade", ignoreCase = true) &&
                        it.value.equals("websocket", ignoreCase = true)
                }
                // -119 诊断：只记流式端点的拦截决策（路径＋方法，不记 query，
                // token 不落日志），看握手/fetch 到底走没走到放行分支。
                val isStreamPath = path == "/traffic" || path == "/memory" ||
                    path == "/connections" || path == "/logs"
                if (isWebSocket || isStreamPath) {
                    Log.d("RiftDashboard", "stream $method $path upgrade=$isWebSocket")
                }
                if (isWebSocket) return null
                if (method == "GET" && isStreamPath) return null
                // 只拦无 body 的方法：拦截拿不到请求体，POST/PUT/PATCH（yacd 均带
                // JSON body，如切节点 PUT /proxies 的 {"name": ...}）必须放行。
                if (method != "GET" && method != "DELETE") return null
                return fetchApiDirect(req)
            }
        }
        return webView
    }

    /** Clash API 的 origin（host, port），取自配置的仪表板地址 yacdURL。 */
    private fun apiOrigin(): Pair<String, Int>? {
        return try {
            val u = android.net.Uri.parse(DataStore.yacdURL)
            val host = u.host ?: return null
            val port = when {
                u.port != -1 -> u.port
                u.scheme == "https" -> 443
                else -> 80
            }
            host to port
        } catch (_: Exception) {
            null
        }
    }

    /** 用原生方式代取一条仪表板 API 请求：Proxy.NO_PROXY 直连本机＋Bearer，
     * 与 ConnectionsFragment 走同一条已验证通的路。读满 body 后才断开连接，
     * API 载荷小，不会占多少内存。任何一步失败返回 null，WebView 自己再试。 */
    private fun fetchApiDirect(request: WebResourceRequest): WebResourceResponse? {
        return try {
            val conn = (URL(request.url.toString()).openConnection(Proxy.NO_PROXY)
                    as HttpURLConnection).apply {
                requestMethod = request.method
                connectTimeout = 10000
                readTimeout = 30000
                val secret = DataStore.clashApiSecret
                if (secret.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer $secret")
                }
                request.requestHeaders["Accept"]?.let { setRequestProperty("Accept", it) }
                connect()
            }
            val code = conn.responseCode
            val mime = (conn.contentType ?: "application/json")
                .substringBefore(";").trim().ifBlank { "application/json" }
            val headers = conn.headerFields
                .filterKeys { it != null }
                .mapValues { (_, v) -> v.joinToString(", ") }
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val bytes = stream?.readBytes() ?: ByteArray(0)
            try {
                stream?.close()
            } catch (_: Exception) {
            }
            conn.disconnect()
            WebResourceResponse(mime, "UTF-8", code, reasonPhrase(code), headers, bytes.inputStream())
        } catch (_: Exception) {
            null
        }
    }

    private fun reasonPhrase(code: Int): String = when (code) {
        200 -> "OK"
        201 -> "Created"
        204 -> "No Content"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        500 -> "Internal Server Error"
        502 -> "Bad Gateway"
        503 -> "Service Unavailable"
        else -> "OK"
    }

    @SuppressLint("CheckResult")
    override fun onMenuItemClick(item: MenuItem): Boolean {
        when (item.itemId) {
            // ⋮ 溢出换 GlassMenu 磨砂（2026-12-21 夜批②）。
            R.id.action_glass_overflow -> toolbar.showGlassOverflowMenu(
                listOf(R.id.action_set_url, R.id.close)
            ) { onMenuItemClick(it) }
            R.id.action_set_url -> showSetUrlDialog()
            R.id.close -> destroyWebView()
        }
        return true
    }

    private fun showSetUrlDialog() {
        val input = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(DataStore.yacdURL)
        }
        RiftAlertDialogBuilder(requireContext()).setTitle(R.string.set_panel_url)
            .setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                DataStore.yacdURL = input.text.toString()
                loadDashboard()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
