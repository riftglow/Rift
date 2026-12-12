package light.rift.bg

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import light.rift.Action
import light.rift.Key
import light.rift.R
import light.rift.RiftApp
import light.rift.database.DataStore
import light.rift.fmt.TAG_BYPASS
import light.rift.fmt.TAG_DIRECT
import light.rift.ktx.Logs
import light.rift.ui.LeakChecks
import light.rift.ui.MainActivity
import org.json.JSONObject
import libcore.Libcore
import java.util.concurrent.atomic.AtomicInteger

/**
 * 连后 DNS 快速自检（184）：连接成功后异步跑一次，只查「DNS 是否经
 * 隧道解析」这一项。探针与判定直接复用泄露检测页的 LeakChecks
 * （checkDns 系统解析 + Fake-IP 判定、dnsItem 状态），不另造一套，
 * 两边结论不可能对不上。
 *
 * 姿态：通过完全沉默；只有明确异常（dnsItem 判 FAIL：已连接、
 * FakeDNS 开、解析成功却拿到真实 IP 而非 Fake-IP）才发一条静默
 * 通知，点开直达泄露检测页。其余一律沉默——FakeDNS 关（WARN，
 * 本就判不了）、解析失败/超时（UNKNOWN，网络未就绪不算异常）、
 * 检测途中已断开，都不提示，避免误报噪音。探针域名被规则判直连
 * （服务地图/用户规则把 Google 判直连）时报警前 routeMatch 核出
 * 直连出口也沉默——那是合法配置，探针拿真实 IP 是预期结果。出口 IP 不查：主页
 * 连上时已查一次供状态卡用，这里再查只是多耗配额；出口国家与
 * 节点标注不一致更是常态，绝不做告警。
 *
 * 仅代理模式直接跳过：没有 TUN 接管系统流量，系统 DNS 本来就
 * 直连，探针必然拿到真实 IP，拿这个结果吓用户是误报；mixed
 * 路径的 DNS 由核心内部解析，不归这个探针管。
 *
 * 挂载点：BaseService 连上（changeState(Connected)）后与
 * RuleAutoUpdater 同处触发，跑在 :bg 进程——磁贴/通知栏后台
 * 连接、MainActivity 没打开时也能检；不阻塞连接流程。
 */
object DnsSelfCheck {

    // 通知 ID：1 服务、2 订阅更新、3 规则更新、1001 连接测试、
    // 10000+ 订阅提醒，4 空着。
    private const val NOTIFICATION_ID = 4

    // 连上后等 TUN/系统 DNS 切换落定再探；刚连上那一瞬解析可能
    // 还走旧路径，立刻探容易误报。
    private const val INITIAL_DELAY_MS = 3_000L

    // 首次判 FAIL 不马上提示：等一会儿复探一次，两次都 FAIL 才
    // 提示，滤掉切换瞬间的残留结果。
    private const val RECHECK_DELAY_MS = 10_000L

    // 单次探针上限：系统解析阻塞调用，超时只放弃等待（线程等
    // 解析器自己返回），按 UNKNOWN 沉默处理。
    private const val PROBE_TIMEOUT_MS = 8_000L

    // routeMatch 内部解析最多 8 秒，12 秒兜底（与泄露页同值）。
    private const val ROUTE_MATCH_TIMEOUT_MS = 12_000L

    // 节流：同一连接会话只检一次（Connected 只触发一次）；短时间
    // 反复断开重连/切节点全量重建时，60 秒内只检一轮；异常通知
    // 30 分钟内最多一条，不刷屏。进程内计时即可——:bg 进程重启
    // 已是新会话，重新提示一次可接受。
    private const val CHECK_DEBOUNCE_MS = 60_000L
    private const val ALERT_THROTTLE_MS = 30 * 60_000L

    @Volatile
    private var lastCheckAt = 0L

    @Volatile
    private var lastCheckNode = 0L

    @Volatile
    private var lastAlertAt = 0L

    // 会话代次：新一轮自检开始即递增，旧一轮在每个检查点发现
    // 代次变了就放弃，不拿旧会话的结果提示新会话。
    private val generation = AtomicInteger(0)

    /**
     * Connected trigger (BaseService, after changeState(Connected)).
     * Called on a background dispatcher; never blocks connecting.
     */
    suspend fun checkOnConnected() {
        if (!DataStore.dnsSelfCheck) return
        if (DataStore.serviceMode != Key.MODE_VPN) return
        val now = SystemClock.elapsedRealtime()
        // 188：60 秒节流只限同节点重连；切节点是 DNS 路径变化时刻，
        // 不许被节流吞掉。
        if (lastCheckAt != 0L && now - lastCheckAt < CHECK_DEBOUNCE_MS &&
            DataStore.selectedProxy == lastCheckNode
        ) return
        lastCheckAt = now
        lastCheckNode = DataStore.selectedProxy
        val gen = generation.incrementAndGet()

        delay(INITIAL_DELAY_MS)
        if (!stillCurrent(gen)) return
        if (probeStatus() != LeakChecks.Status.FAIL) return

        delay(RECHECK_DELAY_MS)
        if (!stillCurrent(gen)) return
        if (probeStatus() != LeakChecks.Status.FAIL) {
            Logs.i("DnsSelfCheck: first probe suspected leak, recheck clean, stay silent")
            return
        }
        if (!stillCurrent(gen)) return
        // 191 审计 A⑤：探针域名写死 www.google.com，服务地图/用户规则
        // 把 Google 判直连是合法配置——直连规则的 DNS 镜像走 dns-direct，
        // 探针必然拿到真实 IP、必然 FAIL。报警前先核路由出口，判直连
        // 就沉默，不拿合法配置吓用户。核不出来（超时/核心未跑）按原
        // 行为报警，不因核查失败吞掉真异常。
        if (probeHostRoutedDirect()) {
            Logs.i("DnsSelfCheck: probe host routed direct by rule, stay silent")
            return
        }
        if (!stillCurrent(gen)) return

        val alertNow = SystemClock.elapsedRealtime()
        if (lastAlertAt != 0L && alertNow - lastAlertAt < ALERT_THROTTLE_MS) {
            Logs.i("DnsSelfCheck: DNS suspected bypassing tunnel, alert throttled")
            return
        }
        lastAlertAt = alertNow
        Logs.w("DnsSelfCheck: DNS suspected bypassing tunnel (real IP, FakeDNS on)")
        notifySuspectedLeak()
    }

    /** 本轮是否仍是当前会话：代次没被新一轮顶掉、还连着、且开关/
     * 模式没在检测途中被关掉或切走（188：通知前复查，关了就不发）。 */
    private fun stillCurrent(gen: Int): Boolean =
        generation.get() == gen && DataStore.serviceState.connected &&
            DataStore.dnsSelfCheck && DataStore.serviceMode == Key.MODE_VPN

    /**
     * 跑一次泄露页同款 DNS 探针并按 dnsItem 判状态。超时/异常
     * 一律 UNKNOWN（沉默），不把探针自身失败当异常。
     */
    private suspend fun probeStatus(): LeakChecks.Status {
        val outcome = withTimeoutOrNull(PROBE_TIMEOUT_MS) {
            withContext(Dispatchers.IO) {
                runCatching { LeakChecks.checkDns() }.getOrNull()
            }
        } ?: return LeakChecks.Status.UNKNOWN
        val status = LeakChecks.dnsItem(outcome).status
        Logs.i(
            "DnsSelfCheck: status=$status resolved=${outcome.resolvedIp} " +
                "fakeDnsOn=${outcome.fakeDnsOn}"
        )
        return status
    }

    /**
     * routeMatch 离线复算探针域名实际走哪个出口（与泄露页 fetchStunOutbound
     * 同一条路；这里在 :bg 进程，box 传 null 由 Go 侧取 mainInstance，
     * launch 时 setAsMain 已登记）。出口是 direct/bypass 才算判直连；
     * 超时/异常/解析不出 tag 一律 false，报警路径照旧。
     */
    private suspend fun probeHostRoutedDirect(): Boolean {
        val jsonStr = withTimeoutOrNull(ROUTE_MATCH_TIMEOUT_MS) {
            withContext(Dispatchers.IO) {
                runCatching {
                    Libcore.routeMatch(null, LeakChecks.DNS_HOST, 443)
                }.getOrNull()
            }
        } ?: return false
        val tag = runCatching {
            JSONObject(jsonStr).optString("outbound")
        }.getOrNull()
        return tag == TAG_DIRECT || tag == TAG_BYPASS
    }

    // 静默通知（不响铃，照 RuleAutoUpdater 的做法）：异常可能发生
    // 在后台连接时，Toast/Snackbar 那时没人看得见、也带不了下一步
    // 动作；通知能留着、点开直达泄露检测页复核。通过时不发任何
    // 东西，所以这条出现本身就是信号。
    private fun notifySuspectedLeak() {
        val context = RiftApp.application
        val intent = Intent(context, MainActivity::class.java)
            .setFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            )
            .putExtra(Action.OPEN_LEAK_CHECK, true)
        val pendingIntent = PendingIntent.getActivity(
            context, NOTIFICATION_ID, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    PendingIntent.FLAG_IMMUTABLE
                } else 0)
        )
        val notification = NotificationCompat.Builder(context, "connection-test")
            .setSmallIcon(R.drawable.ic_service_active)
            .setContentTitle(context.getString(R.string.dns_self_check_title))
            .setContentText(context.getString(R.string.dns_self_check_message))
            .setAutoCancel(true)
            .setSilent(true)
            .setContentIntent(pendingIntent)
            .build()
        NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
    }
}
