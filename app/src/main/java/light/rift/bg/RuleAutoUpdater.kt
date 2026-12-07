package light.rift.bg

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkerParameters
import androidx.work.multiprocess.RemoteWorkManager
import light.rift.PROXY_APPS_FILE
import light.rift.R
import light.rift.RiftApp
import light.rift.core.RuleSetAssets
import light.rift.core.ServiceMap
import light.rift.database.DataStore
import light.rift.ktx.Logs
import light.rift.ktx.app
import light.rift.ui.AssetsActivity
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Rule auto-update (2026-12-07): the routing rule-sets are checked once
 * a day and re-downloaded only when the rift-rules branch SHA changed.
 * Manual updates are untouched; this only adds the automatic path.
 *
 * Two triggers share runAutoUpdateCheck(): the daily WorkManager worker
 * and the VPN Connected hook (only when the last check is over 24h ago).
 * Each file is SHA-compared first (updateSrsFile / updateProxyAppsFile
 * do that); a download failure or a failed verification never touches
 * the current file, and the next cycle retries. A <name>.tmp on disk
 * means the main process may be manually updating that file right now,
 * so the worker skips it this cycle instead of racing on the shared
 * tmp file. Members imported one by one (version "Custom") are never
 * silently overwritten (G23).
 */
object RuleAutoUpdater {

    private const val WORK_NAME = "RuleAutoUpdater"
    private const val NOTIFICATION_ID = 3
    private const val CHECK_INTERVAL_HOURS = 24L

    /** (Re)schedule the daily worker from the switch state; idempotent. */
    fun reconfigure() {
        if (!DataStore.ruleAutoUpdate) {
            RemoteWorkManager.getInstance(app).cancelUniqueWork(WORK_NAME)
            return
        }
        val request = PeriodicWorkRequest.Builder(
            UpdateWorker::class.java, CHECK_INTERVAL_HOURS, TimeUnit.HOURS
        )
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .build()
        RemoteWorkManager.getInstance(app).enqueueUniquePeriodicWork(
            WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request
        )
    }

    /**
     * Connected trigger (BaseService, after changeState(Connected)): run
     * one check when the last check is over 24h ago (or never ran).
     * Called on a background dispatcher; never blocks connecting.
     */
    suspend fun checkOnConnected() {
        if (!DataStore.ruleAutoUpdate) return
        val last = DataStore.ruleAutoUpdateLastCheck
        if (last != 0L &&
            System.currentTimeMillis() - last < TimeUnit.HOURS.toMillis(CHECK_INTERVAL_HOURS)
        ) return
        runAutoUpdateCheck()
    }

    /**
     * One full check over the fixed scope: the three bundled rule-sets,
     * proxy-apps.txt and the 21 service-map members. The branch HEAD SHA
     * is fetched once and shared (G9). Always stamps lastCheck when the
     * check completes, whether or not anything was updated. Never throws.
     */
    suspend fun runAutoUpdateCheck() {
        if (!DataStore.ruleAutoUpdate) return
        try {
            val dir = RiftApp.application.externalAssets
            val branchSha = RuleSetAssets.branchHeadSha(
                RuleSetAssets.RIFT_RULES_REPO, RuleSetAssets.RIFT_RULES_BRANCH
            )
            if (branchSha == "unknown") {
                // No SHA to compare against: skip this cycle rather than
                // re-downloading everything blind; the next cycle retries.
                Logs.w("rule auto-update: branch HEAD unknown, skip this cycle")
                return
            }
            var updated = 0
            for (target in updateTargets(dir)) {
                val versionFile = File(dir, "${target.nameWithoutExtension}.version.txt")
                if (File(dir, "${target.name}.tmp").isFile) {
                    Logs.d("rule auto-update: skip ${target.name}, tmp exists")
                    continue
                }
                if (target.name != PROXY_APPS_FILE) {
                    val currentVersion = try {
                        if (versionFile.isFile) versionFile.readText().trim() else ""
                    } catch (_: Throwable) {
                        ""
                    }
                    if (currentVersion == "Custom") continue
                }
                try {
                    val newVersion = if (target.name == PROXY_APPS_FILE) {
                        RuleSetAssets.updateProxyAppsFile(target, versionFile, branchSha)
                    } else {
                        RuleSetAssets.updateSrsFile(target, versionFile, branchSha)
                    }
                    if (newVersion != null) updated++
                } catch (e: Throwable) {
                    Logs.e(e)
                }
            }
            if (updated > 0) notifyUpdated()
        } catch (e: Throwable) {
            Logs.e(e)
        } finally {
            DataStore.ruleAutoUpdateLastCheck = System.currentTimeMillis()
        }
    }

    private fun updateTargets(dir: File): List<File> {
        val targets = ArrayList<File>()
        targets.add(File(dir, "geoip-cn.srs"))
        targets.add(File(dir, "geosite-cn.srs"))
        targets.add(File(dir, "geosite-category-ads-all.srs"))
        targets.add(File(dir, PROXY_APPS_FILE))
        ServiceMap.CATEGORIES.forEach { cat ->
            targets.add(File(dir, "geosite-${cat.id}.srs"))
        }
        return targets
    }

    // Only when at least one file actually updated: a quiet notification
    // (no sound), tapping it opens the routing-assets page.
    private fun notifyUpdated() {
        val context = RiftApp.application
        val intent = Intent(context, AssetsActivity::class.java)
            .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val pendingIntent = PendingIntent.getActivity(
            context, 1, intent,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        )
        val notification = NotificationCompat.Builder(context, "service-subscription")
            .setSmallIcon(R.drawable.ic_service_active)
            .setContentTitle(context.getString(R.string.rule_auto_update_title))
            .setContentText(context.getString(R.string.rule_auto_update_message))
            .setAutoCancel(true)
            .setSilent(true)
            .setContentIntent(pendingIntent)
            .build()
        NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
    }

    class UpdateWorker(
        appContext: Context, params: WorkerParameters
    ) : CoroutineWorker(appContext, params) {

        override suspend fun doWork(): Result {
            if (!DataStore.ruleAutoUpdate) return Result.success()
            runAutoUpdateCheck()
            // Always success: no WorkManager retry. A failed cycle
            // retries at the next 24h run; a retry loop would keep
            // hammering a dead network or a rate-limited API.
            return Result.success()
        }
    }
}
