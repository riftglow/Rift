package light.rift.utils

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Build
import android.util.Log
import com.jakewharton.processphoenix.ProcessPhoenix
import light.rift.BuildConfig
import light.rift.Key
import light.rift.RiftApp
import light.rift.database.preference.PublicDatabase
import light.rift.ktx.Logs
import light.rift.ktx.app
import light.rift.ui.BlankActivity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Properties
import java.util.TimeZone

/**
 * Crash capture + the diagnostic report header shared by crash and
 * exported logs. Rift's own implementation (de-NekoBox stage 3):
 * formatting, redaction and getprop parsing are pure functions in
 * [CrashReport] pinned by unit tests; this object only gathers the
 * Android values and hands them over. Report layout is unchanged —
 * log readers and past reports stay comparable.
 */
object CrashHandler : Thread.UncaughtExceptionHandler {

    override fun uncaughtException(thread: Thread, throwable: Throwable) {
        // Native / Go panics land in the Android log, not here.
        runCatching { Log.e(thread.toString(), throwable.stackTraceToString()) }
        runCatching {
            Logs.e(thread.toString())
            Logs.e(throwable.stackTraceToString())
        }
        ProcessPhoenix.triggerRebirth(app, Intent(app, BlankActivity::class.java).apply {
            putExtra("sendLog", "Rift Crash")
        })
    }

    fun formatThrowable(throwable: Throwable): String = CrashReport.formatThrowable(throwable)

    fun buildReportHeader(): String {
        val settings = runCatching {
            // Sensitive rows are never decoded, only counted by header().
            // Per-row runCatching: one corrupt row (decode throws in
            // toString) must not lose the whole settings section; it
            // leaves an "<unreadable>" trace under its key instead.
            PublicDatabase.kvPairDao.all().map { row ->
                runCatching {
                    row.key to
                        if (CrashReport.isSensitiveSettingKey(row.key)) "" else row.toString()
                }.getOrElse { e ->
                    runCatching { row.key }.getOrDefault("<unknown>") to
                        "<unreadable: ${e.javaClass.simpleName}>"
                }
            }
        }
        return CrashReport.header(
            versionName = RiftApp.appVersionNameForDisplay,
            versionCode = BuildConfig.VERSION_CODE,
            timestampUtc = utcTimestamp(),
            osVersion = systemProperty("os.version"),
            sdkInt = Build.VERSION.SDK_INT,
            codename = Build.VERSION.CODENAME,
            release = Build.VERSION.RELEASE,
            buildId = Build.ID,
            display = Build.DISPLAY,
            incremental = Build.VERSION.INCREMENTAL,
            systemProperties = readSystemProperties(),
            type = Build.TYPE,
            tags = Build.TAGS,
            manufacturer = Build.MANUFACTURER,
            brand = Build.BRAND,
            model = Build.MODEL,
            product = Build.PRODUCT,
            board = Build.BOARD,
            hardware = Build.HARDWARE,
            device = Build.DEVICE,
            supportedAbis = Build.SUPPORTED_ABIS.toList(),
            settings = settings,
        )
    }

    private fun readSystemProperties(): Properties {
        val properties = Properties()
        try {
            val process = ProcessBuilder("/system/bin/getprop")
                .redirectErrorStream(true)
                .start()
            process.inputStream.bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    CrashReport.parseGetpropLine(line)?.let { (key, value) ->
                        properties[key] = value
                    }
                }
            }
            process.destroy()
        } catch (e: Exception) {
            Logs.e("Failed to run \"/system/bin/getprop\" to get system properties.", e)
        }
        return properties
    }

    private fun systemProperty(name: String): String? = try {
        System.getProperty(name)
    } catch (e: Exception) {
        Logs.e("Failed to get system property \"$name\":" + e.message)
        null
    }

    @SuppressLint("SimpleDateFormat")
    private fun utcTimestamp(): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS z").apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date())
}

/** Pure report assembly: no Android reads, everything passed in. */
object CrashReport {

    /**
     * Settings keys that must never appear in a report header, named
     * explicitly because substring matching misses them
     * (mixedInboundPass contains "pass", not "password"). Route-query
     * history is usage traces, not diagnostics.
     */
    private val namedSensitiveKeys = setOf(
        // 373：用户名开放自设后与密码同口径不进报告头
        // （此前固定 "rift" 无所谓）。
        Key.MIXED_INBOUND_USER, Key.MIXED_INBOUND_PASS,
        Key.CLASH_API_SECRET, Key.GLOBAL_CUSTOM_CONFIG,
        "routeQueryHistoryJson",
        // profileTagMapJson 的值是 selector 命名 tag 表，tag 里
        // 带节点名（机场/地区信息），键名不含敏感子串，须点名。
        "profileTagMapJson"
    )

    // "passphrase" covers backupPassphraseEncrypted, "hwid" covers
    // subscriptionHwidUuid (and the harmless hwid enabled flag).
    private val sensitiveSubstrings = listOf(
        "webdav", "password", "passphrase", "token", "secret",
        "customconfig", "hwid"
    )

    fun isSensitiveSettingKey(key: String): Boolean {
        if (key in namedSensitiveKeys) return true
        val lower = key.lowercase()
        // subExtras_<groupId>（DataStore.SUB_EXTRAS_PREFIX）是订阅
        // 旁路 JSON，含镜像/来源订阅链接（链接里带 token），键名
        // 本身不含敏感子串，必须按前缀整行省略：header() 只计
        // 数不打印键与值，buildReportHeader 也不解码其值。
        if (lower.startsWith("subextras_")) return true
        return sensitiveSubstrings.any { it in lower }
    }

    fun formatThrowable(throwable: Throwable): String = buildString {
        append(throwable.javaClass.name)
        throwable.message?.takeIf { it.isNotBlank() }?.let { append(": ").append(it) }
        append('\n')
        throwable.stackTrace.joinTo(this, "\n") { frame ->
            val where = if (frame.isNativeMethod) "native" else frame.lineNumber.toString()
            "    at ${frame.className}.${frame.methodName}(${frame.fileName}:$where)"
        }
        throwable.cause?.let { append("\n\nCaused by: ").append(formatThrowable(it)) }
    }

    /** One `getprop` output line `[key]: [value]`; anything else is ignored. */
    fun parseGetpropLine(line: String): Pair<String, String>? {
        if (!line.startsWith('[') || !line.endsWith(']')) return null
        val separator = line.indexOf("]: [")
        if (separator <= 1) return null
        val key = line.substring(1, separator)
        val value = line.substring(separator + 4, line.length - 1)
        if (key.isEmpty() || value.isEmpty() || ']' in key) return null
        return key to value
    }

    fun header(
        versionName: String,
        versionCode: Int,
        timestampUtc: String,
        osVersion: String?,
        sdkInt: Int,
        codename: String,
        release: String,
        buildId: String,
        display: String,
        incremental: String,
        systemProperties: Properties,
        type: String,
        tags: String,
        manufacturer: String,
        brand: String,
        model: String,
        product: String,
        board: String,
        hardware: String,
        device: String,
        supportedAbis: List<String>,
        settings: Result<List<Pair<String, String>>>,
    ): String = buildString {
        appendLine("Rift for Android $versionName ($versionCode)")
        appendLine("Date: $timestampUtc")
        appendLine()
        appendLine("OS_VERSION: $osVersion")
        appendLine("SDK_INT: $sdkInt")
        appendLine(if (codename == "REL") "RELEASE: $release" else "CODENAME: $codename")
        appendLine("ID: $buildId")
        appendLine("DISPLAY: $display")
        appendLine("INCREMENTAL: $incremental")
        appendLine("SECURITY_PATCH: ${systemProperties.getProperty("ro.build.version.security_patch")}")
        appendLine("IS_DEBUGGABLE: ${systemProperties.getProperty("ro.debuggable")}")
        appendLine("IS_EMULATOR: ${systemProperties.getProperty("ro.boot.qemu")}")
        appendLine("IS_TREBLE_ENABLED: ${systemProperties.getProperty("ro.treble.enabled")}")
        appendLine("TYPE: $type")
        appendLine("TAGS: $tags")
        appendLine()
        appendLine("MANUFACTURER: $manufacturer")
        appendLine("BRAND: $brand")
        appendLine("MODEL: $model")
        appendLine("PRODUCT: $product")
        appendLine("BOARD: $board")
        appendLine("HARDWARE: $hardware")
        appendLine("DEVICE: $device")
        appendLine("SUPPORTED_ABIS: ${supportedAbis.filter { it.isNotBlank() }.joinToString(", ")}")
        appendLine()
        append("Settings: \n")
        settings.fold(
            onSuccess = { pairs ->
                var redacted = 0
                for ((key, value) in pairs) {
                    if (isSensitiveSettingKey(key)) {
                        redacted++
                    } else {
                        append("\n").append(key).append(": ").append(value)
                    }
                }
                if (redacted > 0) append("\n[$redacted sensitive setting(s) omitted]")
            },
            onFailure = { append("Export settings failed: ").append(formatThrowable(it)) }
        )
        append("\n\n")
    }
}
