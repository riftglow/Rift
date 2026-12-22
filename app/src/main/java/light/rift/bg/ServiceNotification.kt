package light.rift.bg

import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED
import android.os.Build
import android.text.format.Formatter
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import light.rift.Action
import light.rift.R
import light.rift.RiftApp
import light.rift.aidl.SpeedDisplayData
import light.rift.database.DataStore
import light.rift.database.ProxyEntity
import light.rift.database.RiftDatabase
import light.rift.database.TrafficStatsStore
import light.rift.ktx.app
import light.rift.ktx.getColorAttr
import light.rift.ktx.runOnMainDispatcher
import light.rift.ui.SwitchActivity
import light.rift.utils.Theme
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Pure decisions behind the foreground-service notification, pinned by unit tests. */
object NotificationLogic {

    /** "[group] name" when a group name is shown, bare name otherwise. */
    fun composeTitle(groupName: String?, profileName: String): String =
        if (groupName == null) profileName else "[$groupName] $profileName"

    /** Route-mode cycle order: rule(0) -> global(1) -> direct(2) -> rule. */
    fun nextRouteMode(current: Int): Int = when (current) {
        1 -> 2
        2 -> 0
        else -> 1
    }

    /** Speed posts only while the screen is on, and only once connected. */
    fun listenForSpeed(connected: Boolean, screenOn: Boolean, previous: Boolean): Boolean =
        if (connected) screenOn else previous

    enum class ActionKind { Stop, Switch, ResetConnections, CycleRoute }

    /**
     * Notification actions in display order. [requestCode] and
     * [packageScoped] are part of the PendingIntent identity and must
     * not change casually: cycle-route uses code 1 so it never
     * collides with the code-0 broadcasts.
     */
    data class ActionSpec(val kind: ActionKind, val requestCode: Int, val packageScoped: Boolean)

    val actionSpecs: List<ActionSpec> = listOf(
        ActionSpec(ActionKind.Stop, requestCode = 0, packageScoped = true),
        ActionSpec(ActionKind.Switch, requestCode = 0, packageScoped = false),
        ActionSpec(ActionKind.ResetConnections, requestCode = 0, packageScoped = false),
        ActionSpec(ActionKind.CycleRoute, requestCode = 1, packageScoped = true),
    )
}

/**
 * The running service's foreground notification: current node title,
 * live speed (proxy line folded, direct line + session/today usage
 * expanded), and stop / switch / reset / route-cycle actions.
 * Rift's own implementation (de-NekoBox stage 3); builder mutations
 * are serialised through one mutex because speed posts, title
 * changes and action refreshes arrive from different coroutines.
 */
class ServiceNotification(
    private val service: BaseService.Interface,
    title: String,
    channel: String,
    visible: Boolean = false,
) : BroadcastReceiver() {

    companion object {
        const val notificationId = 1

        val flags: Int =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0

        fun genTitle(ent: ProxyEntity): String {
            val groupName = if (DataStore.showGroupInNotification) {
                RiftDatabase.groupDao.getById(ent.groupId)?.displayName()
            } else null
            return NotificationLogic.composeTitle(groupName, ent.displayName())
        }
    }

    private val context: Context get() = service as Context

    var listenPostSpeed = true

    // Current node title: seeded at start, updated on selector
    // switches, and re-asserted on every speed post so no builder
    // mutation can leave a stale or empty title behind.
    private var currentTitle = title

    private val builder = NotificationCompat.Builder(context, channel)
        .setWhen(0)
        .setTicker(context.getString(R.string.forward_success))
        .setContentTitle(title)
        .setOnlyAlertOnce(true)
        .setContentIntent(RiftApp.configureIntent(service))
        .setSmallIcon(R.drawable.ic_service_active)
        .setCategory(NotificationCompat.CATEGORY_SERVICE)
        .setPriority(if (visible) NotificationCompat.PRIORITY_LOW else NotificationCompat.PRIORITY_MIN)

    private val buildLock = Mutex()

    private suspend fun useBuilder(block: (NotificationCompat.Builder) -> Unit) {
        buildLock.withLock { block(builder) }
    }

    init {
        Theme.apply(app)
        Theme.apply(context)
        builder.color = context.getColorAttr(R.attr.colorPrimary)
        context.registerReceiver(this, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        })
        runOnMainDispatcher {
            updateActions()
            show()
        }
    }

    suspend fun postNotificationSpeedUpdate(stats: SpeedDisplayData) {
        val (todayTx, todayRx) = TrafficStatsStore.getToday()
        val totalsLine = context.getString(
            R.string.usage_session_today,
            Formatter.formatFileSize(context, stats.txTotal),
            Formatter.formatFileSize(context, stats.rxTotal),
            Formatter.formatFileSize(context, todayTx),
            Formatter.formatFileSize(context, todayRx)
        )
        fun speed(rate: Long) =
            context.getString(R.string.speed, Formatter.formatFileSize(context, rate))
        useBuilder { b ->
            b.setContentTitle(currentTitle)
            // Folded: proxy speed only. Expanded: proxy + direct
            // lines and the session/today usage line.
            b.setContentText(
                context.getString(R.string.traffic, speed(stats.txRateProxy), speed(stats.rxRateProxy))
            )
            if (DataStore.showDirectSpeed) {
                val detail = context.getString(
                    R.string.speed_detail,
                    speed(stats.txRateProxy), speed(stats.rxRateProxy),
                    speed(stats.txRateDirect), speed(stats.rxRateDirect)
                )
                b.setStyle(NotificationCompat.BigTextStyle().bigText("$detail\n$totalsLine"))
            } else {
                b.setStyle(null)
            }
            b.setSubText(
                context.getString(
                    R.string.traffic,
                    Formatter.formatFileSize(context, stats.txTotal),
                    Formatter.formatFileSize(context, stats.rxTotal)
                )
            )
        }
        update()
    }

    suspend fun postNotificationTitle(newTitle: String) {
        currentTitle = newTitle
        useBuilder { it.setContentTitle(newTitle) }
        update()
    }

    suspend fun postNotificationWakeLockStatus(acquired: Boolean) {
        updateActions()
        useBuilder {
            it.priority =
                if (acquired) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_LOW
        }
        update()
    }

    /** Refresh action labels (route-cycle target) and repost. */
    suspend fun refreshActions() {
        updateActions()
        update()
    }

    private suspend fun updateActions() {
        useBuilder { b ->
            b.clearActions()
            NotificationLogic.actionSpecs.forEach { spec -> b.addAction(buildAction(spec)) }
        }
    }

    private fun buildAction(spec: NotificationLogic.ActionSpec): NotificationCompat.Action {
        val (label, pendingIntent) = when (spec.kind) {
            NotificationLogic.ActionKind.Stop ->
                context.getText(R.string.stop) to broadcast(Action.CLOSE, spec)
            NotificationLogic.ActionKind.Switch ->
                context.getString(R.string.action_switch) to PendingIntent.getActivity(
                    context, spec.requestCode, Intent(context, SwitchActivity::class.java), flags
                )
            NotificationLogic.ActionKind.ResetConnections ->
                context.getString(R.string.reset_connections) to
                    broadcast(Action.RESET_UPSTREAM_CONNECTIONS, spec)
            NotificationLogic.ActionKind.CycleRoute -> {
                val nextMode = NotificationLogic.nextRouteMode(DataStore.routeMode)
                val nextName = context.getString(
                    when (nextMode) {
                        1 -> R.string.route_mode_global
                        2 -> R.string.route_mode_direct
                        else -> R.string.route_mode_rule
                    }
                )
                context.getString(R.string.route_mode_next, nextName) to
                    broadcast(Action.CYCLE_ROUTE_MODE, spec)
            }
        }
        return NotificationCompat.Action.Builder(0, label, pendingIntent)
            .setShowsUserInterface(false)
            .build()
    }

    private fun broadcast(action: String, spec: NotificationLogic.ActionSpec): PendingIntent {
        val intent = Intent(action)
        if (spec.packageScoped) intent.setPackage(context.packageName)
        return PendingIntent.getBroadcast(context, spec.requestCode, intent, flags)
    }

    override fun onReceive(context: Context, intent: Intent) {
        listenPostSpeed = NotificationLogic.listenForSpeed(
            connected = service.data.state == BaseService.State.Connected,
            screenOn = intent.action == Intent.ACTION_SCREEN_ON,
            previous = listenPostSpeed
        )
    }

    private suspend fun show() = useBuilder { b ->
        try {
            val host = service as Service
            if (Build.VERSION.SDK_INT >= 34) {
                host.startForeground(
                    notificationId, b.build(), FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED
                )
            } else {
                host.startForeground(notificationId, b.build())
            }
        } catch (e: Exception) {
            Toast.makeText(RiftApp.application, "startForeground: $e", Toast.LENGTH_LONG).show()
        }
    }

    private suspend fun update() = useBuilder { b ->
        NotificationManagerCompat.from(service as Service).notify(notificationId, b.build())
    }

    fun destroy() {
        listenPostSpeed = false
        val host = service as Service
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            host.stopForeground(Service.STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            host.stopForeground(true)
        }
        context.unregisterReceiver(this)
    }
}
