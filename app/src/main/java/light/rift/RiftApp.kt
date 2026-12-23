package light.rift

import android.annotation.SuppressLint
import android.app.*
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.PowerManager
import android.os.StrictMode
import android.os.UserManager
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import go.Seq
import light.rift.bg.RiftConnection
import light.rift.database.DataStore
import light.rift.database.ProfileManager
import light.rift.ktx.Logs
import light.rift.ktx.isOss
import light.rift.ktx.isPreview
import light.rift.ktx.runOnDefaultDispatcher
import light.rift.ui.MainActivity
import light.rift.utils.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.DEBUG_PROPERTY_NAME
import kotlinx.coroutines.DEBUG_PROPERTY_VALUE_ON
import libcore.Libcore
import light.rift.core.NativeInterface
import light.rift.core.ServiceMap
import light.rift.core.net.LocalResolverImpl
import light.rift.core.utils.JavaUtil
import light.rift.core.utils.cleanWebview
import java.io.File
import androidx.work.Configuration as WorkConfiguration

class RiftApp : Application(),
    WorkConfiguration.Provider {

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)

        application = this
    }

    private val nativeInterface = NativeInterface()

    val externalAssets: File by lazy { getExternalFilesDir(null) ?: filesDir }
    val process: String = JavaUtil.getProcessName()
    private val isMainProcess = process == BuildConfig.APPLICATION_ID
    val isBgProcess = process.endsWith(":bg")

    /** 主进程和后台进程都要做的核心初始化：建目录、接 Go 侧、清 WebView 残留。 */
    private fun initLibcore() {
        externalAssets.mkdirs()
        Seq.setContext(this)
        Libcore.initCore(
            process,
            cacheDir.absolutePath + "/",
            filesDir.absolutePath + "/",
            externalAssets.absolutePath + "/",
            DataStore.logBufSize,
            DataStore.logLevel > 0,
            nativeInterface, nativeInterface, LocalResolverImpl
        )

        // fix multi process issue in Android 9+
        JavaUtil.handleWebviewDir(this)

        runOnDefaultDispatcher {
            PackageCache.register()
            cleanWebview()
        }
    }

    /** 只有主进程做的事：套主题、监听默认网络、建通知渠道。 */
    private fun setupMainProcess() {
        Theme.apply(this)
        Theme.applyNightTheme()
        // 服务分流预取（三个时机之一：App 启动；启动时 VPN 往往还没起来，
        // 失败静默记日志，连上后还会再跑一次）。
        ServiceMap.prefetch()
        runOnDefaultDispatcher {
            DefaultNetworkListener.start(this) {
                underlyingNetwork = it
            }

            updateNotificationChannels()

            // 187：种子规则启动期先种（仅主进程，bg 不重复种），不等
            // 打开分流页才有默认规则。ensureSeedRules 内部有锁，与
            // 分流页 getRules 并发也不会种两套；失败只记日志不崩启动，
            // 之后打开分流页 getRules 还会再补种。放在网络监听与通知
            // 渠道之后，不拖慢它们。
            try {
                ProfileManager.ensureSeedRules()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logs.w(e)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()

        Thread.setDefaultUncaughtExceptionHandler(CrashHandler)

        if (isMainProcess || isBgProcess) {
            // 审核 #29：MTU 1500→1400 一次性迁移，赶在任何读
            // DataStore.mtu（建配置/VPN）之前；失败只记日志、
            // 不盖标记，下次启动重试，不拖崩启动。
            try {
                DataStore.migrateMtu1500To1400()
            } catch (e: Exception) {
                Logs.w(e)
            }
            initLibcore()
        }

        if (isMainProcess) {
            setupMainProcess()
        }

        if (BuildConfig.DEBUG) {
            System.setProperty(DEBUG_PROPERTY_NAME, DEBUG_PROPERTY_VALUE_ON)
            StrictMode.setVmPolicy(
                StrictMode.VmPolicy.Builder()
                    .detectLeakedSqlLiteObjects()
                    .detectLeakedClosableObjects()
                    .detectLeakedRegistrationObjects()
                    .penaltyLog()
                    .build()
            )
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateNotificationChannels()
    }

    override fun getWorkManagerConfiguration(): WorkConfiguration {
        return WorkConfiguration.Builder()
            .setDefaultProcessName("${BuildConfig.APPLICATION_ID}:bg")
            .build()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)

        Libcore.forceGc()
    }

    @SuppressLint("InlinedApi")
    companion object {

        lateinit var application: RiftApp

        val isTv by lazy {
            uiMode.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
        }

        val configureIntent: (Context) -> PendingIntent by lazy {
            {
                PendingIntent.getActivity(
                    it,
                    0,
                    Intent(
                        application, MainActivity::class.java
                    ).setFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
                )
            }
        }
        val activity by lazy { application.getSystemService<ActivityManager>()!! }
        val clipboard by lazy { application.getSystemService<ClipboardManager>()!! }
        val connectivity by lazy { application.getSystemService<ConnectivityManager>()!! }
        val notification by lazy { application.getSystemService<NotificationManager>()!! }
        val user by lazy { application.getSystemService<UserManager>()!! }
        val uiMode by lazy { application.getSystemService<UiModeManager>()!! }
        val power by lazy { application.getSystemService<PowerManager>()!! }

        fun getClipboardText(): String {
            return clipboard.primaryClip?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.text?.toString() ?: ""
        }

        fun trySetPrimaryClip(clip: String) = try {
            clipboard.setPrimaryClip(ClipData.newPlainText(null, clip))
            true
        } catch (e: RuntimeException) {
            Logs.w(e)
            false
        }

        fun updateNotificationChannels() {
            if (Build.VERSION.SDK_INT >= 26) @RequiresApi(26) {
                notification.createNotificationChannels(
                    listOf(
                        NotificationChannel(
                            "service-vpn",
                            application.getText(R.string.service_vpn),
                            if (Build.VERSION.SDK_INT >= 28) NotificationManager.IMPORTANCE_MIN
                            else NotificationManager.IMPORTANCE_LOW
                        ),   // #1355
                        NotificationChannel(
                            "service-proxy",
                            application.getText(R.string.service_proxy),
                            NotificationManager.IMPORTANCE_LOW
                        ), NotificationChannel(
                            "service-subscription",
                            application.getText(R.string.service_subscription),
                            NotificationManager.IMPORTANCE_DEFAULT
                        ), NotificationChannel(
                            "connection-test",
                            application.getText(R.string.connection_test),
                            NotificationManager.IMPORTANCE_DEFAULT
                        )
                    )
                )
            }
        }

        fun startService() = ContextCompat.startForegroundService(
            application, Intent(application, RiftConnection.serviceClass)
        )

        fun reloadService(force: Boolean = false) =
            application.sendBroadcast(
                Intent(Action.RELOAD).setPackage(application.packageName)
                    .putExtra(Action.EXTRA_FORCE_RELOAD, force)
            )

        fun stopService() =
            application.sendBroadcast(Intent(Action.CLOSE).setPackage(application.packageName))

        var underlyingNetwork: Network? = null

        var appVersionNameForDisplay = {
            var n = BuildConfig.VERSION_NAME
            if (isPreview) {
                n += " " + BuildConfig.PRE_VERSION_NAME
            } else if (!isOss) {
                n += " ${BuildConfig.FLAVOR}"
            }
            if (BuildConfig.DEBUG) {
                n += " DEBUG"
            }
            n
        }()
    }

}
