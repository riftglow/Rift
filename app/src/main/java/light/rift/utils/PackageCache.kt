package light.rift.utils

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.LauncherApps
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Process
import light.rift.ktx.app
import light.rift.ktx.listenForPackageChanges
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean

object PackageCache {

    lateinit var installedPackages: Map<String, PackageInfo>
    lateinit var installedApps: Map<String, ApplicationInfo>
    lateinit var packageMap: Map<String, Int>

    /** 250 分身/私密空间枚举：包名 → profile 标签列表。
     *  LauncherApps 公开 API 能枚举到的才有；枚举不到为空表，
     *  不假装全覆盖。各 ROM 实现不一，真机待验。 */
    @Volatile
    var cloneProfiles: Map<String, List<String>> = emptyMap()
        private set

    /** 只装在分身/私密空间、主用户没有的应用（包名 → ApplicationInfo）。 */
    @Volatile
    var cloneOnlyApps: Map<String, ApplicationInfo> = emptyMap()
        private set
    val uidMap = HashMap<Int, HashSet<String>>()
    val loaded = Mutex(true)
    var registerd = AtomicBoolean(false)

    // called from init (suspend)
    fun register() {
        if (registerd.getAndSet(true)) return
        try {
            reload()
            app.listenForPackageChanges(false) {
                reload()
                labelMap.clear()
            }
        } finally {
            // 186：reload 抛错也必须解锁，否则 awaitLoadSync 永久挂死、
            // 首启预设后台应用永不返回。失败时表可能未初始化，
            // 调用方 reload 重查会再次抛错并走失败路径，不静默。
            loaded.unlock()
        }
    }

    /** 查出装机应用全表：权限、Provider、meta-data 都要，后面几处都要用。 */
    @SuppressLint("InlinedApi")
    private fun queryInstalledPackages(): List<PackageInfo> {
        return app.packageManager.getInstalledPackages(
            PackageManager.MATCH_UNINSTALLED_PACKAGES
                    or PackageManager.GET_PERMISSIONS
                    or PackageManager.GET_PROVIDERS
                    or PackageManager.GET_META_DATA
        )
    }

    /**
     * 代理分流只关心能联网的应用；系统 android 包本身没有联网
     * 权限声明，要特判留下。250：带启动器入口的应用也纳入——
     * Gemini 类应用不声明 INTERNET（流量走 GMS），此前在分
     * 应用列表里找不到、选不了，等于漏在隧道外。
     */
    private fun isListable(info: PackageInfo, launcherPackages: Set<String>): Boolean {
        return when (info.packageName) {
            "android" -> true
            else -> info.requestedPermissions?.contains(Manifest.permission.INTERNET) == true ||
                info.packageName in launcherPackages
        }
    }

    private fun launcherPackages(): Set<String> {
        return runCatching {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            @Suppress("DEPRECATION")
            app.packageManager.queryIntentActivities(intent, 0)
                .map { it.activityInfo.packageName }.toSet()
        }.getOrDefault(emptySet())
    }

    /**
     * 枚举分身/克隆 profile/私密空间里的启动器应用。
     * LauncherApps.getProfiles 含主用户与各 profile；逐 profile
     * getActivityList 拿应用。失败（ROM 限制/权限）返回空表，
     * 调用方按无分身处理，不崩不假装。
     */
    private fun enumerateClones(mainPackages: Set<String>) {
        val result = runCatching {
            val launcherApps =
                app.getSystemService(Context.LAUNCHER_APPS_SERVICE) as? LauncherApps
                    ?: return@runCatching null
            val myUser = Process.myUserHandle()
            val entries = mutableListOf<Pair<String, String>>()
            val cloneOnly = LinkedHashMap<String, ApplicationInfo>()
            for (profile in launcherApps.profiles) {
                if (profile == myUser) continue
                val activities = runCatching {
                    launcherApps.getActivityList(null, profile)
                }.getOrDefault(emptyList())
                for (activity in activities) {
                    val pkg = activity.applicationInfo.packageName
                    entries.add(pkg to cloneLabel(profile.toString()))
                    if (pkg !in mainPackages && pkg !in cloneOnly) {
                        cloneOnly[pkg] = activity.applicationInfo
                    }
                }
            }
            entries to cloneOnly
        }.getOrNull()
        if (result == null) {
            cloneProfiles = emptyMap()
            cloneOnlyApps = emptyMap()
            return
        }
        val (entries, cloneOnly) = result
        // 去重合并 profile 标签（与单测同一纯逻辑的内联版，
        // 避免 utils 反向依赖 ui 包）。
        val merged = LinkedHashMap<String, MutableList<String>>()
        for ((pkg, label) in entries) {
            val labels = merged.getOrPut(pkg) { mutableListOf() }
            if (label !in labels) labels.add(label)
        }
        cloneProfiles = merged
        cloneOnlyApps = cloneOnly
    }

    /** UserHandle 字符串形如 UserHandle{10}；只给通用标签，
     *  不猜 ROM 的分身/私密空间叫法。 */
    private fun cloneLabel(profile: String): String {
        val id = profile.substringAfter('{').substringBefore('}')
        return if (id.isBlank() || id == "0") "分身" else "分身 $id"
    }

    /** 按 uid 建包名索引：分流按 uid 查应用时用。 */
    private fun rebuildUidMap(installed: List<ApplicationInfo>) {
        packageMap = installed.associate { it.packageName to it.uid }
        uidMap.clear()
        for (info in installed) {
            uidMap.getOrPut(info.uid) { HashSet() }.add(info.packageName)
        }
    }

    @SuppressLint("InlinedApi")
    @Synchronized
    fun reload() {
        val rawPackageInfo = queryInstalledPackages()
        val launcher = launcherPackages()

        installedPackages = rawPackageInfo.filter { isListable(it, launcher) }
            .associateBy { it.packageName }
        enumerateClones(installedPackages.keys)

        val installed = app.packageManager.getInstalledApplications(PackageManager.GET_META_DATA)
        installedApps = installed.associateBy { it.packageName }
        rebuildUidMap(installed)
    }

    operator fun get(uid: Int) = uidMap[uid]
    operator fun get(packageName: String) = packageMap[packageName]

    fun awaitLoadSync() {
        if (::packageMap.isInitialized) {
            return
        }
        if (!registerd.get()) {
            register()
            return
        }
        runBlocking {
            loaded.withLock {
                // just await
            }
        }
    }

    private val labelMap = mutableMapOf<String, String>()
    fun loadLabel(packageName: String): String {
        var label = labelMap[packageName]
        if (label != null) return label
        val info = installedApps[packageName] ?: return packageName
        label = info.loadLabel(app.packageManager).toString()
        labelMap[packageName] = label
        return label
    }

}
