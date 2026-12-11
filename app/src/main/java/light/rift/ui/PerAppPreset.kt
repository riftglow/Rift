package light.rift.ui

import android.content.pm.PackageInfo
import light.rift.BuildConfig
import light.rift.Key
import light.rift.PROXY_APPS_FILE
import light.rift.ProxyAppPresets
import light.rift.core.utils.NGUtil
import light.rift.database.DataStore
import light.rift.database.RiftDatabase
import light.rift.database.preference.KeyValuePair
import light.rift.ktx.Logs
import light.rift.ktx.app
import light.rift.parseProxyAppsFile
import light.rift.utils.PackageCache
import java.io.File

/**
 * 分应用“全部常用”预设的共用逻辑（185）：手动套用（AppManagerActivity）
 * 与首启推荐预设读同一份 proxy-apps.txt、按同一套绕过补集语义算直连
 * 名单，避免两处算法漂移。
 */
object PerAppPreset {

    /**
     * 预设文件：优先读路由资源下载版，缺失/校验失败回退 APK 内置版。
     * 与手动套用原 loadPresetFile() 完全一致。
     */
    fun load(): ProxyAppPresets {
        try {
            val dir = app.getExternalFilesDir(null) ?: app.filesDir
            val file = File(dir, PROXY_APPS_FILE)
            if (file.isFile && file.length() != 0L && file.length() <= 1024 * 1024) {
                parseProxyAppsFile(file.readText())?.let { return it }
            }
        } catch (e: Exception) {
            Logs.e(e)
        }
        return try {
            parseProxyAppsFile(NGUtil.readTextFromAssets(app, PROXY_APPS_FILE))
                ?: ProxyAppPresets(emptyList(), emptySet())
        } catch (_: Exception) {
            ProxyAppPresets(emptyList(), emptySet())
        }
    }

    /**
     * 绕过模式补集：直连名单 = 全部已装应用 − 预设包名。
     * 按 uid 判断：与预设应用共享 uid 的包一并留在代理侧（安全方向）；
     * 系统流量保护开启时 android 的 uid 也并入代理侧，android 永不进
     * 直连名单（180）。[installed] 应已剔除 Rift 自身包名，与手动
     * 套用的 installedAppMap 一致。
     */
    fun bypassDirectPackages(
        installed: Map<String, PackageInfo>,
        presetPackages: Collection<String>,
        systemTrafficProtection: Boolean = DataStore.systemTrafficProtection,
    ): Set<String> {
        val preset = presetPackages.toSet()
        val proxyUids = installed.values
            .filter { it.packageName in preset }
            .mapNotNull { it.applicationInfo?.uid }
            .toMutableSet()
        if (systemTrafficProtection) {
            installed["android"]?.applicationInfo?.uid?.let { proxyUids.add(it) }
        }
        return installed.values
            .filter { info ->
                val uid = info.applicationInfo?.uid ?: return@filter false
                uid !in proxyUids
            }
            .map { it.packageName }
            .toSet()
    }
}

/**
 * 首启地区预设（185）：只在全新安装第一次启动出现一次，可跳过，
 * 绝不覆盖已有设置，老用户升级永不触发。
 *
 * 触发判定三重条件，缺一不可：
 * 1. 首启标记未落盘（选择应用/跳过后立即落盘，之后永不再弹；
 *    选择前杀进程标记仍缺失，下次启动再弹）；
 * 2. 库里无节点、无非种子分组（只有“未分组”种子组算全新）；
 * 3. 预设要写的四个键（proxyApps/bypassMode/individual/blockStun）
 *    一个都没存过——存过任何一个都说明用户已手动设置过。
 * 标记缺失但已有数据（老用户升级）时静默盖章、不弹、不写任何设置。
 */
object FirstLaunchPreset {

    fun shouldShow(): Boolean {
        if (DataStore.firstLaunchPresetHandled) return false
        return try {
            val hasProfiles = RiftDatabase.proxyDao.countAll() > 0
            val hasRealGroup = RiftDatabase.groupDao.allGroups().any { !it.ungrouped }
            val store = DataStore.configurationStore
            val hasPresetSettings =
                store.getBoolean(Key.PROXY_APPS) != null ||
                    store.getBoolean(Key.BYPASS_MODE) != null ||
                    store.getString(Key.INDIVIDUAL) != null ||
                    store.getBoolean(Key.BLOCK_STUN) != null
            if (hasProfiles || hasRealGroup || hasPresetSettings) {
                // 老用户升级：静默盖章，永不触发，也不碰任何现有设置。
                DataStore.firstLaunchPresetHandled = true
                false
            } else {
                true
            }
        } catch (e: Exception) {
            // 判定失败宁可不弹，也不能误弹到老用户头上；不盖章，
            // 下次启动再判。
            Logs.e(e)
            false
        }
    }

    /** 跳过“自己设置”：只落标记，四个预设键一个都不写，全走现默认。 */
    fun skip() {
        DataStore.firstLaunchPresetHandled = true
    }

    /**
     * 应用推荐预设。只写与现默认不同的四项 + 首启标记：
     * proxyApps=true、bypassMode=true（绕过模式，与手动套用同语义）、
     * individual=全部常用补集直连名单、blockStun=true。
     * 其余（规则模式、FakeDNS、DNS 分流、系统流量保护、DoT 强制
     * 代理、连后自检、规则自动更新）本就是默认开/默认态，不写。
     * 名单先算完再写；四键与标记同一事务原子落盘，应用中途被杀
     * 要么全未写（下次再弹）要么全写完（永不再弹），不留半套预设。
     * 返回 false 表示预设文件/已装列表不可用，未写任何键、未盖章。
     */
    fun applyRecommended(): Boolean = try {
        applyRecommendedInternal()
    } catch (e: Exception) {
        Logs.e(e)
        false
    }

    private fun applyRecommendedInternal(): Boolean {
        PackageCache.awaitLoadSync()
        val presets = PerAppPreset.load()
        if (presets.master.isEmpty()) return false
        val installed = PackageCache.installedPackages.toMutableMap().apply {
            remove(BuildConfig.APPLICATION_ID)
        }
        if (installed.isEmpty()) return false
        val direct = PerAppPreset.bypassDirectPackages(installed, presets.master)
        // 与手动套用 refreshIndividual 的写入顺序对齐：按应用名排序。
        val individual = direct
            .sortedWith(compareBy({ PackageCache.loadLabel(it) }, { it }))
            .joinToString("\n")
        DataStore.configurationStore.putAll(
            listOf(
                KeyValuePair(Key.PROXY_APPS).put(true),
                KeyValuePair(Key.BYPASS_MODE).put(true),
                KeyValuePair(Key.INDIVIDUAL).put(individual),
                KeyValuePair(Key.BLOCK_STUN).put(true),
                KeyValuePair(Key.FIRST_LAUNCH_PRESET_HANDLED).put(true),
            )
        )
        return true
    }
}
