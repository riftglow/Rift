package light.rift.ui

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import light.rift.database.DataStore
import light.rift.ktx.Logs
import light.rift.ktx.app
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Auto backup (2026-11-10): 5 minutes after a config change, upload the
 * full backup to the configured Nutstore WebDAV. Manual upload/download
 * still exists alongside it.
 *
 * Design, from the FLClash/OwnBox audit:
 * - Debounce: every config change re-enqueues the same unique work with
 *   REPLACE, so the 5-minute clock restarts on each change and a burst
 *   of edits uploads once, not once per edit. Total wait is capped at
 *   30 minutes (审核 #25) so continuous edits cannot starve it forever.
 *   Settings changes schedule too, via the DataStore listener (审核 #21).
 * - Upload-only, the configured file name (default rift_backup.json),
 *   same content as a manual full backup (profiles + groups + rules
 *   + settings).
 * - History: every auto upload also writes a timestamped copy and
 *   keeps the latest 5 on the server. Auto upload's biggest risks are
 *   overwriting a good backup and losing the old record on failure,
 *   so the history copy goes up FIRST and the main file second.
 * - Failure: no popup, but recorded (last time/result on the backup
 *   page) and retried up to 3 times with exponential backoff
 *   (审核 #25). A failed run never clobbers the main file:
 *   the main PUT throws before any record of success.
 * - Only runs when WebDAV is configured; a missing account/password
 *   records skipped_no_webdav so the backup page says so instead of
 *   silently pretending (审核 #25).
 */
object AutoBackup {

    const val WORK_NAME = "rift_auto_backup"

    // 191: force 刷新用独立唯一工作名。共用 WORK_NAME 时，关自动
    // 备份的 cancel() 会把已排队的强制刷新一起杀掉，云端主文件
    // 继续留着旧明文/旧密码。独立名后 cancel() 只取消普通自动
    // 备份；普通 schedule 的 REPLACE 也顶不掉待跑的 force。代价：
    // 自动备份开着时设密码，force 与普通两份都可能各传一次，
    // 内容同为完整档、历史同走轮转，无害。
    const val WORK_NAME_FORCE = "rift_auto_backup_force"
    const val KEY_FORCE = "force"
    const val HISTORY_KEEP = 5

    // 审核 #25：防抖 5 分钟、总等待封顶 30 分钟；失败最多重试
    // 3 次（WorkManager 指数退避，起步 10 分钟）。
    const val DEBOUNCE_MINUTES = 5L
    const val MAX_WAIT_MINUTES = 30L
    const val MAX_ATTEMPTS = 3

    // 结果记账值（备份页据此显示）：success / failed /
    // skipped_no_webdav（开了自动备份但没配 WebDAV，以前静默
    // success，用户以为在备、其实从没传过）。
    const val RESULT_SUCCESS = "success"
    const val RESULT_FAILED = "failed"
    const val RESULT_SKIPPED_NO_WEBDAV = "skipped_no_webdav"

    fun schedule(force: Boolean = false) {
        // force: passphrase set/cleared must refresh the cloud main file
        // even for manual-backup users (188), else old plaintext stays.
        // 191: force 必须经 inputData 传进 worker——只在入队侧放行
        // 没用，worker 入口还会再查开关直接 success，等于静默 no-op。
        if (!force && !DataStore.autoBackupEnabled) return
        // 审核 #25 防抖饿死：REPLACE 每次改动都把 5 分钟时钟清零，
        // 持续编辑（或设置监听高频触发）时备份永远跑不了。记下本轮
        // 第一次排队时间，延迟取 min(5 分钟, 封顶剩余)，总等待
        // 不超过 30 分钟。force 是设/清密码的一次性刷新，不参与
        // 防抖记账，仍固定 5 分钟。
        val delayMinutes = if (force) {
            DEBOUNCE_MINUTES
        } else {
            val now = System.currentTimeMillis()
            var first = DataStore.autoBackupFirstPendingTime
            if (first <= 0L || first > now) {
                first = now
                DataStore.autoBackupFirstPendingTime = now
            }
            val waitedMinutes = (now - first) / 60_000L
            minOf(DEBOUNCE_MINUTES, (MAX_WAIT_MINUTES - waitedMinutes).coerceAtLeast(0L))
        }
        val request = OneTimeWorkRequestBuilder<AutoBackupWorker>()
            .setInitialDelay(delayMinutes, TimeUnit.MINUTES)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.MINUTES)
            .setInputData(workDataOf(KEY_FORCE to force))
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .build()
        WorkManager.getInstance(app).enqueueUniqueWork(
            if (force) WORK_NAME_FORCE else WORK_NAME,
            ExistingWorkPolicy.REPLACE, request
        )
    }

    fun cancel() {
        // 只取消普通自动备份；已排队的 force 刷新（设/清密码后
        // 换云端主文件）不随关开关取消，见 WORK_NAME_FORCE。
        WorkManager.getInstance(app).cancelUniqueWork(WORK_NAME)
        DataStore.autoBackupFirstPendingTime = 0L
    }
}

class AutoBackupWorker(
    appContext: Context, params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        // 审核 #25：本轮已开跑，防抖首排记账清零，下一轮改动重新
        // 计时。重试（Result.retry）不经 schedule，不受影响。
        DataStore.autoBackupFirstPendingTime = 0L
        try {
            // 191: force（设/清备份密码后的云端刷新）跳过开关门，
            // 关自动备份的用户也要把云端主文件换成新状态。
            val force = inputData.getBoolean(AutoBackup.KEY_FORCE, false)
            if (!force && !DataStore.autoBackupEnabled) {
                // 开关已关：不是失败也不重试，但留一行日志可查，
                // 不再完全静默（审核 #25）。
                Logs.w("Auto backup skipped: disabled before worker ran")
                return Result.success()
            }
            val server = DataStore.webdavServer
            val username = DataStore.webdavUsername
            val password =
                WebDavBackup.decryptPassword(DataStore.webdavPasswordEncrypted)
            if (username.isBlank() || password.isNullOrBlank()) {
                // 审核 #25：开了自动备份却没配 WebDAV（或密码解不
                // 出）以前静默 success，备份页还显示上次成功。现在
                // 记 skipped_no_webdav 留痕，备份页明示未备份；
                // 不重试，配好账号后的下一次改动会重新排队。
                Logs.w("Auto backup skipped: WebDAV not configured")
                DataStore.autoBackupLastTime = System.currentTimeMillis()
                DataStore.autoBackupLastResult = AutoBackup.RESULT_SKIPPED_NO_WEBDAV
                return Result.success()
            }
            // 181：设了备份密码就传加密版，没设传明文，与手动备份
            // 同一条路（BackupCrypto.encryptIfNeeded）。密码设了却
            // 读不出来时它会抛错，本轮记 failed 且不上传，绝不
            // 静默降级成明文上云。
            val content = BackupCrypto.encryptIfNeeded(
                BackupContent.build(true, true, true)
            )
            // History copy first, then the main file. 审核 #6：历史
            // 副本上传失败不再吞掉——抛错记 failed 且不覆盖主文件，
            // 否则主文件被新内容顶掉、历史又没留，旧备份无处可退，
            // 还记 success 骗人。清理旧历史仍是 best effort。
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            WebDavBackup.uploadTo(
                server, username, password,
                WebDavBackup.historyFileName(stamp), content
            )
            WebDavBackup.upload(server, username, password, content)
            // Prune history to the latest 5, best effort only.
            runCatching {
                val files = WebDavBackup.listHistoryFiles(server, username, password).sorted()
                files.dropLast(AutoBackup.HISTORY_KEEP).forEach { name ->
                    runCatching {
                        WebDavBackup.deleteFile(server, username, password, name)
                    }
                }
            }
            DataStore.autoBackupLastTime = System.currentTimeMillis()
            DataStore.autoBackupLastResult = AutoBackup.RESULT_SUCCESS
            return Result.success()
        } catch (e: kotlinx.coroutines.CancellationException) {
            // 188：取消不是失败，不记 failed、不吞取消信号。
            throw e
        } catch (e: Exception) {
            Logs.w(e)
            DataStore.autoBackupLastTime = System.currentTimeMillis()
            DataStore.autoBackupLastResult = AutoBackup.RESULT_FAILED
            // 审核 #25：失败有限重试（退避见 schedule），不再等下
            // 一次改动才补传——网络抖动一次就过期到下次改配置。
            // runAttemptCount 从 0 起，< MAX_ATTEMPTS 时重试；
            // 每次重试重传历史副本（新时间戳），历史保留 5 份
            // 轮转，不会堆积。账号本身坏了重试 3 次后停，不无限打。
            if (runAttemptCount < AutoBackup.MAX_ATTEMPTS) {
                Logs.w(
                    "Auto backup failed, retry ${runAttemptCount + 1}" +
                        "/${AutoBackup.MAX_ATTEMPTS}"
                )
                return Result.retry()
            }
            return Result.failure()
        }
    }
}
