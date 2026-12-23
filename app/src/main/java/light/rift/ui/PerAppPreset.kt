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
     *
     * 296 口径统一：补集按列表口径算（[installed] 本就是
     * PackageCache 按 isListable 过滤后的表：INTERNET 权限应用 +
     * 带启动器入口的应用）。此前补集只认 INTERNET 旧口径，入口壳
     * 应用（手机管家/超级小爱等，不声明 INTERNET、本体是另一个包）
     * 在列表里看得见却永远进不了直连名单，绕过模式下未勾看着像
     * 走代理，与「不在代理名单就直连」对不上。守 Gemini 的关键在
     * proxyUids 取全部预设包的 uid、不再只取联网的：Gemini 在预设
     * 名单里但不声明 INTERNET，它的 uid 并入代理侧，不会被划直连。
     */
    fun bypassDirectPackages(
        installed: Map<String, PackageInfo>,
        presetPackages: Collection<String>,
        systemTrafficProtection: Boolean = DataStore.systemTrafficProtection,
    ): Set<String> = bypassDirectPackagesCore(
        installedUids = installed.mapValues { it.value.applicationInfo?.uid },
        presetPackages = presetPackages,
        systemTrafficProtection = systemTrafficProtection,
    )

    /**
     * 补集纯逻辑（296 抽出供单测）：[installedUids] 为列表口径
     * 已装表（包名 → uid，uid 缺失为 null）；预设包的 uid 全部并入
     * 代理侧（含不声明 INTERNET 的启动器预设应用，如 Gemini），
     * 与其共享 uid 的包一并留代理侧；系统流量保护开启时 android
     * 的 uid 并入代理侧。其余包名即直连名单。
     */
    fun bypassDirectPackagesCore(
        installedUids: Map<String, Int?>,
        presetPackages: Collection<String>,
        systemTrafficProtection: Boolean,
    ): Set<String> {
        val preset = presetPackages.toSet()
        val proxyUids = installedUids.entries
            .filter { it.key in preset }
            .mapNotNull { it.value }
            .toMutableSet()
        if (systemTrafficProtection) {
            installedUids["android"]?.let { proxyUids.add(it) }
            // 表不完整、android 缺席时（首启未授权的可见名单）也不能
            // 让 uid1000 同胞包进直连：系统 uid 恒为 1000，直接并入。
            proxyUids.add(1000)
        }
        return installedUids.entries
            .filter { (_, uid) -> uid != null && uid !in proxyUids }
            .map { it.key }
            .toSet()
    }

    /**
     * 297 存量手动名单自愈纯逻辑：只挑 296 口径统一前被补集漏掉
     * 的入口壳应用——在列表口径已装表里、但不声明 INTERNET
     * （[networkPackages] 之外）、不在预设名单、且还没勾进直连
     * 名单的。联网应用缺勾选是手动名单的既有语义（用户可能故意
     * 让它走代理），绝不顺手补；预设壳应用（Gemini）与共享其
     * uid 的包留代理侧；uid1000 系统包自动行为永不划直连（同
     * 托管重算口径，与系统流量保护开关无关）。与联网应用共享
     * uid 的壳也跳过：VPN 按 uid 生效，勾壳进直连会把联网
     * 同胞一并划直连，等于替用户改了联网应用的走向。
     */
    fun missingShellDirectPackagesCore(
        installedUids: Map<String, Int?>,
        networkPackages: Set<String>,
        presetPackages: Collection<String>,
        storedPackages: Collection<String>,
    ): Set<String> {
        val preset = presetPackages.toSet()
        val stored = storedPackages.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val proxyUids = installedUids.entries
            .filter { it.key in preset }
            .mapNotNull { it.value }
            .toMutableSet()
        proxyUids.add(1000)
        // Rift 装在分身时系统 uid 带 userId 段，字面 1000 守不住
        // 同胞壳：表中 android 的实际 uid 一并并入（同补集核心）。
        installedUids["android"]?.let { proxyUids.add(it) }
        // 联网同胞的 uid：壳与之共享 uid 时勾壳会连带联网应用
        // 直连，整 uid 跳过（见函数说明）。
        val networkUids = installedUids.entries
            .filter { it.key in networkPackages }
            .mapNotNull { it.value }
            .toSet()
        return installedUids.entries
            .filter { (pkg, uid) ->
                uid != null && uid !in proxyUids && uid !in networkUids &&
                    pkg !in networkPackages && pkg !in preset && pkg !in stored
            }
            .map { it.key }
            .toSet()
    }
}

/**
 * 首启地区预设（185，186 修应用失效）：只在全新安装第一次启动出现
 * 一次，可跳过，绝不覆盖已有设置，老用户升级永不触发。
 *
 * 触发判定三重条件，缺一不可：
 * 1. 首启标记未落盘且不在待补全状态；
 * 2. 库里无节点、无非种子分组（只有“未分组”种子组算全新）；
 * 3. 预设要写的六个键（proxyApps/bypassMode/individual/blockStun/
 *    bypassLan/bypassLanInCore）一个都没存过——存过任何一个都说明
 *    用户已手动设置过。
 * 标记缺失但已有数据（老用户升级）时静默盖章、不弹、不写任何设置。
 *
 * 186 根因：185 在全新安装未授「获取应用列表」权限时读到空的应用
 * 表，applyRecommended 写库前直接 return false，调用方又丢弃返回值
 * 静默失败；之后用户摸分应用页/导节点触发老用户判定静默盖章，
 * 永久失去重试。修法：应用前强制 reload 应用表并验完整性；表不
 * 完整时先落五开关+可见名单（未见应用不在直连名单、默认走代理，
 * 安全侧）并置 pending、handled 保持 false，引导授权后补算全名单
 * 才盖章；失败一律留痕且不盖章，下次启动可重试。
 *
 * 187：预设六键新增 bypassLan/bypassLanInCore（只在应用预设时写
 * true，不改两键的默认值/XML）；完整与待补全都置 managed=true
 * 标记托管中，跳过/放弃/手动接管清 managed。补全时五个开关若
 * 已存则保留现值（用户 pending 期间手动关掉的不拨回），缺键才
 * 补 true（186 旧 pending 升级时 LAN 两键与 managed 由此补齐）。
 *
 * 189 名单托管静默重算：预设仍托管中（managed=true 且已盖章、
 * 非 pending）时，每次冷启动按当前已装应用静默重算直连名单，
 * 新装的国内应用自动进直连、卸载的自动移出，不弹窗、不打扰。
 * 用户一旦手动接管（改名单/模式/相关开关，清 managed），永不
 * 再重算；应用表不完整时保留旧名单快照、绝不写空/残名单；
 * 连接中跳过、下次冷启动再试；重算只写 individual 一个键，
 * 不动 proxyApps/bypassMode/blockStun/LAN 两键及任何标记。
 * 191 接管分级：名单/模式接管取消 pending，开关接管只清
 * managed、pending 照常补全并保留开关现值；托管重算恒排除
 * uid1000，关系统流量保护不静默划直连、只解锁手动勾选。
 */
object FirstLaunchPreset {

    // 188: serializes pending completion against manual takeover so a
    // silent completion cannot overwrite a list the user just edited.
    private val takeoverLock = Any()

    enum class ApplyResult {
        /** 六键（五开关+全名单）已落盘，handled 已盖章。 */
        APPLIED,

        /** 五开关+可见名单已落盘，名单待授权后补全，handled 未盖章。 */
        NEEDS_APP_LIST_PERMISSION,

        /** 未写任何键、未盖章，可重试。 */
        FAILED,
    }

    // 应用表完整性下限：正常手机可联网应用远多于此；未授应用列表
    // 权限时 HyperOS 返回空表或仅少量系统包，低于下限按不完整处理。
    private const val MIN_INSTALLED_FOR_COMPLETE = 20

    /**
     * 应用表完整性判定（186 起，189 托管重算复用同一标准，避免
     * 两处漂移）：含 android 系统包且可联网应用数达下限才算完整；
     * [installed] 应已剔除 Rift 自身包名。
     */
    private fun isInstalledComplete(installed: Map<String, PackageInfo>): Boolean =
        // 完整性仍按联网口径数可联网应用（296 补集改列表口径，
        // 此处不动）：扩围的启动器应用不充数，否则未授权时少量
        // 启动器应用也能凑过下限。
        "android" in installed &&
            installed.values.count { PackageCache.isNetworkApp(it) } >=
            MIN_INSTALLED_FOR_COMPLETE

    fun shouldShow(): Boolean {
        if (DataStore.firstLaunchPresetHandled) return false
        // 待补全状态由 MainActivity 走补全流程，不再弹首次选择，
        // 也不能被下面的老用户判定静默盖章（186 误杀重试的根源）。
        if (DataStore.firstLaunchPresetPending) return false
        return try {
            val hasProfiles = RiftDatabase.proxyDao.countAll() > 0
            val hasRealGroup = RiftDatabase.groupDao.allGroups().any { !it.ungrouped }
            val store = DataStore.configurationStore
            val hasPresetSettings =
                store.getBoolean(Key.PROXY_APPS) != null ||
                    store.getBoolean(Key.BYPASS_MODE) != null ||
                    store.getString(Key.INDIVIDUAL) != null ||
                    store.getBoolean(Key.BLOCK_STUN) != null ||
                    store.getBoolean(Key.BYPASS_LAN) != null ||
                    store.getBoolean(Key.BYPASS_LAN_IN_CORE) != null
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

    /** 是否处于待补全（已选预设、名单待授权补算）。 */
    fun isPending(): Boolean =
        !DataStore.firstLaunchPresetHandled && DataStore.firstLaunchPresetPending

    /**
     * 跳过“自己设置”：只落标记（pending=false、handled=true、
     * managed=false），六个预设键一个都不写，全走现默认。
     */
    fun skip(stampShellHeal: Boolean = true) {
        DataStore.configurationStore.putAll(
            listOfNotNull(
                KeyValuePair(Key.FIRST_LAUNCH_PRESET_PENDING).put(false),
                KeyValuePair(Key.FIRST_LAUNCH_PRESET_HANDLED).put(true),
                KeyValuePair(Key.FIRST_LAUNCH_PRESET_MANAGED).put(false),
                // 297：首启明确自己设置的名单生来归用户管，壳
                // 应用补齐迁移直接盖章，不在日后反手覆盖手动
                // 选择。但 pending 放弃/接管时名单是未授权的
                // 残名单、壳大概率不在内，盖章会永久漏补——
                // 那两路传 stampShellHeal=false，留给自愈补齐。
                if (stampShellHeal) {
                    KeyValuePair(Key.PER_APP_SHELL_HEAL_VERSION).put(1)
                } else {
                    null
                },
            )
        )
    }

    /**
     * 用户手动接管分应用名单（AppManager 改名单/模式）时调用：
     * 待补全时作废补全并盖章、清 managed，之后补全流程绝不覆盖
     * 手动选择；非待补全但仍托管中（完整预设已应用）时只清
     * managed，不动 handled/pending 等状态；两者皆否（老用户、
     * 已跳过等）直接 no-op，绝不误改其状态。
     */
    fun onManualTakeover() {
        synchronized(takeoverLock) { onManualTakeoverLocked() }
    }

    /**
     * 191 接管分级：用户手动拨预设相关开关（STUN/LAN 两键）时调用。
     * 与名单/模式接管不同，开关接管只清 managed、绝不取消 pending
     * ——187 定补全保留手动开关现值，pending 期间拨开关是明确的手动
     * 决定，补全照常补算名单且不拨回开关；但名单从此不再托管重算
     * （补全写 managed 时保留已清的 false，见 writePresetKeys）。
     * 非托管（老用户、已跳过等）直接 no-op，不误写标记。
     */
    fun onPresetSwitchTakeover() {
        synchronized(takeoverLock) {
            if (DataStore.firstLaunchPresetManaged) {
                Logs.i("FirstLaunchPreset: preset switch takeover, preset no longer managed")
                DataStore.firstLaunchPresetManaged = false
            }
        }
    }

    private fun onManualTakeoverLocked() {
        if (isPending()) {
            Logs.i("FirstLaunchPreset: manual takeover, pending preset cancelled")
            // 297：残名单不盖壳补齐章，留给自愈（见 skip）。
            skip(stampShellHeal = false)
        } else if (DataStore.firstLaunchPresetManaged) {
            Logs.i("FirstLaunchPreset: manual takeover, preset no longer managed")
            DataStore.firstLaunchPresetManaged = false
        }
    }

    /** 放弃补全名单：保留已落的五开关+可见名单，盖章并清 managed，永不再提示。 */
    fun abandonPending() {
        Logs.i("FirstLaunchPreset: pending completion abandoned by user")
        // 297：残名单不盖壳补齐章，留给自愈（见 skip）。
        skip(stampShellHeal = false)
    }

    /**
     * 应用推荐预设。初始应用六键全写：
     * proxyApps=true、bypassMode=true（绕过模式，与手动套用同语义）、
     * individual=全部常用补集直连名单、blockStun=true、
     * bypassLan=true、bypassLanInCore=true。
     * 应用表完整时六键+handled+managed 同一事务原子落盘；不完整
     * （未授应用列表权限）时五开关+可见名单+pending+managed 同一
     * 事务落盘、handled 不盖章，返回 NEEDS_APP_LIST_PERMISSION
     * 由调用方引导授权补全。
     */
    fun applyRecommended(): ApplyResult = try {
        applyInternal(completing = false)
    } catch (e: Exception) {
        Logs.e("FirstLaunchPreset apply failed", e)
        ApplyResult.FAILED
    }

    /**
     * 待补全状态下补算全名单：表完整才覆盖 individual 并盖章；
     * 五个开关已存的保留现值（pending 期间手动关掉的不拨回）、
     * 缺键才补 true，managed 同理（186 旧 pending 升级补标记）；
     * 仍不完整则什么都不写（保留可见名单），返回 NEEDS_...；
     * 已不在待补全状态时视为已完成。
     */
    fun completePending(): ApplyResult {
        if (!isPending()) return ApplyResult.APPLIED
        // 188 竞态防护：记下开始时的名单快照，写入前复查——补算期间
        // 用户进分应用页手动接管（清 pending/改名单）或恢复备份改了
        // 名单，补全必须放弃，绝不覆盖手动选择。
        val individualSnapshot = DataStore.individual
        return try {
            applyInternal(completing = true, individualSnapshot = individualSnapshot)
        } catch (e: Exception) {
            Logs.e("FirstLaunchPreset completePending failed", e)
            ApplyResult.FAILED
        }
    }

    /**
     * 189 名单托管静默重算：冷启动时（MainActivity else 分支异步
     * 触发）按当前已装应用重算托管中的直连名单，新装国内应用
     * 自动进直连、卸载的自动移出。语义红线：
     * - 只在托管中（managed=true、handled=true、非 pending）跑；
     *   手动接管清 managed 后永不重算，pending 走补全流程不走这里。
     * - 连接中（serviceState.canStop）跳过，下次冷启动再试，绝不
     *   在运行中改名单。
     * - 应用表不完整（未授应用列表权限等）保留旧名单快照，不弹窗、
     *   不写残名单；重算结果为空绝不写入。
     * - 只写 individual 一个键，不动 proxyApps/bypassMode/
     *   blockStun/LAN 两键及任何标记；失败保留旧名单。
     * - 写入与手动接管同锁串行，锁内复查（同 completePending 的
     *   快照模式）：重算期间用户接管/改名单/连上，接管胜出放弃。
     */
    fun refreshManagedList() {
        try {
            if (!DataStore.firstLaunchPresetManaged ||
                !DataStore.firstLaunchPresetHandled ||
                DataStore.firstLaunchPresetPending
            ) return
            if (DataStore.serviceState.canStop) {
                Logs.i("FirstLaunchPreset: managed refresh skipped while connected")
                return
            }
            val individualSnapshot = DataStore.individual
            // 与 applyInternal 一致：重查应用表，不读授权前灌的旧缓存。
            PackageCache.reload()
            val presets = PerAppPreset.load()
            if (presets.master.isEmpty()) {
                Logs.e("FirstLaunchPreset: managed refresh preset master empty, old list kept")
                return
            }
            val installed = PackageCache.installedPackages.toMutableMap().apply {
                remove(BuildConfig.APPLICATION_ID)
            }
            if (!isInstalledComplete(installed)) {
                Logs.w(
                    "FirstLaunchPreset: managed refresh app list incomplete " +
                        "(installed=${installed.size}), old list kept"
                )
                return
            }
            // 191：托管重算是静默自动行为，恒按系统流量保护开启算，
            // uid1000 永不被自动划直连——用户关保护只同意了「可手动
            // 勾」（危险警告原文），没同意冷启动静默把系统包划直连。
            // 手动勾选走 refreshIndividual 接管清 managed，不受此限。
            // 不变量落在重算处，关保护经任何路径（开关/恢复/未来新增
            // 入口）都绕不过；也不因拨保护开关就杀托管。
            val direct = PerAppPreset.bypassDirectPackages(
                installed, presets.master, systemTrafficProtection = true
            )
            if (direct.isEmpty()) {
                Logs.w("FirstLaunchPreset: managed refresh direct list empty, old list kept")
                return
            }
            // 与 applyInternal 一致：按应用名排序后 joinToString("\n")。
            val individual = direct
                .sortedWith(compareBy({ PackageCache.loadLabel(it) }, { it }))
                .joinToString("\n")
            val oldPackages = individualSnapshot.lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toSet()
            if (individual == individualSnapshot) {
                // 297：托管名单已验为列表口径全集，壳补齐迁移
                // 顺手盖章——日后转手动接管取消壳，不被自愈补回。
                if (DataStore.perAppShellHealVersion < 1) {
                    DataStore.perAppShellHealVersion = 1
                }
                Logs.i(
                    "FirstLaunchPreset: managed refresh unchanged " +
                        "(direct=${direct.size})"
                )
                return
            }
            synchronized(takeoverLock) {
                if (!DataStore.firstLaunchPresetManaged ||
                    DataStore.firstLaunchPresetPending ||
                    DataStore.individual != individualSnapshot ||
                    DataStore.serviceState.canStop
                ) {
                    Logs.i(
                        "FirstLaunchPreset: managed refresh superseded " +
                            "by manual takeover or connection, skipped"
                    )
                    return
                }
                // 只写 individual 一个键，其余预设键一概不动；
                // 297 例外：名单已按列表口径重算，壳补齐迁移
                // 同事务盖章（见 unchanged 路径同理）。
                DataStore.configurationStore.putAll(
                    listOf(
                        KeyValuePair(Key.INDIVIDUAL).put(individual),
                        KeyValuePair(Key.PER_APP_SHELL_HEAL_VERSION).put(1),
                    )
                )
            }
            Logs.i(
                "FirstLaunchPreset: managed refresh applied " +
                    "(old=${oldPackages.size}, new=${direct.size}, " +
                    "added=${(direct - oldPackages).size}, " +
                    "removed=${(oldPackages - direct).size})"
            )
        } catch (e: Exception) {
            Logs.e("FirstLaunchPreset managed refresh failed, old list kept", e)
        }
    }

    /**
     * 297 存量手动名单一次性自愈：296 前手动接管的绕过名单是
     * 旧补集口径快照，入口壳应用（手机管家/超级小爱等）不在
     * 代理名单却没勾直连。冷启动静默补齐这批壳应用，只补一次
     * （版本标记盖章后永不重跑，之后手动取消永不覆盖）。
     * 红线：
     * - 只补壳应用（见 missingShellDirectPackagesCore），联网
     *   应用的缺勾选是手动语义，一概不碰；代理模式/分应用关
     *   不动且不盖章，日后切绕过模式的冷启动再补。
     * - 托管中不跑（托管重算整表按新口径算，不重复）；pending
     *   不跑（补全流程算全名单）；未 handled（全新安装未选择）
     *   不跑，首启处理时直接盖章。
     * - 连接中、应用表不完整、预设名单为空时跳过且不盖章，
     *   下次冷启动重试；绝不拿残表盖章把壳应用永久漏掉。
     * - 写入与手动接管同锁串行，锁内复查全部条件与名单快照，
     *   接管/改名单/连上任一发生都放弃本次（不盖章下次再判，
     *   若已手动改过名单则以新名单为准重新算缺口）。
     * - 只追加缺失壳应用到 individual 并盖版本标记，不动任何
     *   开关与托管状态；分应用改动下次连接生效（连接中已跳过）。
     */
    /** 手动写名单与自愈/补全同锁串行（297 M1 竞态修复）。 */
    fun <T> withTakeoverLock(block: () -> T): T = synchronized(takeoverLock, block)

    /**
     * 显式整表操作（清空/反选/剪贴板导入）后盖壳补齐章：
     * 操作发生在自愈盖章之前时（连接中/代理模式等自愈跳过
     * 未盖章），日后自愈会把壳勾回直连，覆盖用户刚表达的
     * 整表意图。只在绕过模式盖——名单此时才是直连名单；
     * 代理模式的整表操作不表达直连意图，日后切绕过仍自愈。
     * 调用方须持 takeoverLock 且与写名单同临界区，免得自愈
     * 插在写名单与盖章之间按新名单补壳。
     */
    fun stampShellHealForExplicitList() {
        if (DataStore.bypass && DataStore.perAppShellHealVersion < 1) {
            DataStore.perAppShellHealVersion = 1
        }
    }

    fun healManualBypassShellsOnce(
        preloadedInstalled: Map<String, PackageInfo>? = null,
    ) {
        try {
            if (DataStore.perAppShellHealVersion >= 1) return
            if (!DataStore.firstLaunchPresetHandled ||
                DataStore.firstLaunchPresetPending ||
                DataStore.firstLaunchPresetManaged
            ) return
            if (!DataStore.proxyApps || !DataStore.bypass) return
            if (DataStore.serviceState.canStop) {
                Logs.i("PerAppShellHeal: skipped while connected")
                return
            }
            val individualSnapshot = DataStore.individual
            // 进分应用页时表刚重查过，传入复用免二次全量查询；
            // 冷启动路自己 reload。两路完整性判定同一标准。
            if (preloadedInstalled == null) PackageCache.reload()
            val presets = PerAppPreset.load()
            if (presets.master.isEmpty()) {
                Logs.e("PerAppShellHeal: preset master empty, retry next launch")
                return
            }
            val installed = (preloadedInstalled
                ?: PackageCache.installedPackages).toMutableMap().apply {
                remove(BuildConfig.APPLICATION_ID)
            }
            if (!isInstalledComplete(installed)) {
                Logs.w(
                    "PerAppShellHeal: app list incomplete " +
                        "(installed=${installed.size}), retry next launch"
                )
                return
            }
            // 启动器入口查询静默失败时表里一个壳都没有，missing
            // 算出空集照样盖章会永久漏补。正常手机必有不声明
            // INTERNET 的启动器应用；一个都没有按表不可信处理，
            // 不盖章下次重试。
            if (installed.values.none { !PackageCache.isNetworkApp(it) }) {
                Logs.w("PerAppShellHeal: no launcher shell in table, retry next launch")
                return
            }
            val missing = PerAppPreset.missingShellDirectPackagesCore(
                installedUids = installed.mapValues { it.value.applicationInfo?.uid },
                networkPackages = installed.values
                    .filter { PackageCache.isNetworkApp(it) }
                    .map { it.packageName }
                    .toSet(),
                presetPackages = presets.master,
                storedPackages = individualSnapshot.lineSequence().toList(),
            )
            synchronized(takeoverLock) {
                if (DataStore.perAppShellHealVersion >= 1 ||
                    DataStore.firstLaunchPresetPending ||
                    DataStore.firstLaunchPresetManaged ||
                    !DataStore.proxyApps || !DataStore.bypass ||
                    DataStore.individual != individualSnapshot ||
                    DataStore.serviceState.canStop
                ) {
                    Logs.i("PerAppShellHeal: superseded, retry next launch")
                    return
                }
                val healed = if (missing.isEmpty()) {
                    individualSnapshot
                } else {
                    val added = missing
                        .sortedWith(compareBy({ PackageCache.loadLabel(it) }, { it }))
                    (individualSnapshot.lineSequence()
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .toList() + added)
                        .distinct()
                        .joinToString("\n")
                }
                DataStore.configurationStore.putAll(
                    listOf(
                        KeyValuePair(Key.INDIVIDUAL).put(healed),
                        KeyValuePair(Key.PER_APP_SHELL_HEAL_VERSION).put(1),
                    )
                )
            }
            Logs.i("PerAppShellHeal: applied (added=${missing.size})")
        } catch (e: Exception) {
            Logs.e("PerAppShellHeal failed, retry next launch", e)
        }
    }

    private fun applyInternal(
        completing: Boolean,
        individualSnapshot: String? = null,
    ): ApplyResult {
        // 186：不能只 awaitLoadSync 读授权前灌的旧缓存，必须重查；
        // 用户刚在系统设置授完权限回来时，靠这次 reload 拿到全表。
        PackageCache.reload()
        val presets = PerAppPreset.load()
        if (presets.master.isEmpty()) {
            Logs.e("FirstLaunchPreset: preset master list empty, nothing written")
            return ApplyResult.FAILED
        }
        val installed = PackageCache.installedPackages.toMutableMap().apply {
            remove(BuildConfig.APPLICATION_ID)
        }
        val complete = isInstalledComplete(installed)
        if (completing && !complete) {
            Logs.w(
                "FirstLaunchPreset: app list still incomplete " +
                    "(installed=${installed.size}), pending kept"
            )
            return ApplyResult.NEEDS_APP_LIST_PERMISSION
        }
        // 191 A④ 一致性：自动算名单（首启套用/pending 补全/托管重算）
        // 恒排除 uid1000，系统包进直连只能手动勾——关保护的危险警告
        // 同意的是「可手动勾」，不是自动划。手动勾选走 refreshIndividual
        // 接管，不受此影响。
        val direct = PerAppPreset.bypassDirectPackages(
            installed, presets.master, systemTrafficProtection = true
        )
        // 与手动套用 refreshIndividual 的写入顺序对齐：按应用名排序。
        val individual = direct
            .sortedWith(compareBy({ PackageCache.loadLabel(it) }, { it }))
            .joinToString("\n")
        // 187：补全（completing）时五个开关与 managed 若键已存在，
        // 原值回写、绝不拨回——用户 pending 期间手动关掉的 LAN/
        // STUN 等保持关闭；键不存在才补 true（186 旧 pending 升级
        // 时 LAN 两键与 managed 尚未落盘，由此补齐）。初始应用
        // （completing=false）六键全写 true。individual 始终写本次
        // 补算名单，pending/handled 按应用表完整性落盘。
        // 188：补全写入与手动接管同锁串行，锁内复查（见 completePending）。
        if (completing) {
            synchronized(takeoverLock) {
                if (!isPending() || DataStore.individual != individualSnapshot) {
                    Logs.i("FirstLaunchPreset: completion superseded by manual takeover, skipped")
                    return ApplyResult.APPLIED
                }
                writePresetKeys(completing, individual, complete)
            }
        } else {
            writePresetKeys(completing, individual, complete)
        }
        Logs.i(
            "FirstLaunchPreset: applied (installed=${installed.size}, " +
                "direct=${direct.size}, complete=$complete)"
        )
        return if (complete) ApplyResult.APPLIED
        else ApplyResult.NEEDS_APP_LIST_PERMISSION
    }

    private fun writePresetKeys(completing: Boolean, individual: String, complete: Boolean) {
        val store = DataStore.configurationStore
        fun presetSwitch(key: String): KeyValuePair = KeyValuePair(key).put(
            if (completing) store.getBoolean(key) ?: true else true
        )
        store.putAll(
            listOfNotNull(
                presetSwitch(Key.PROXY_APPS),
                presetSwitch(Key.BYPASS_MODE),
                KeyValuePair(Key.INDIVIDUAL).put(individual),
                presetSwitch(Key.BLOCK_STUN),
                presetSwitch(Key.BYPASS_LAN),
                presetSwitch(Key.BYPASS_LAN_IN_CORE),
                KeyValuePair(Key.FIRST_LAUNCH_PRESET_PENDING).put(!complete),
                KeyValuePair(Key.FIRST_LAUNCH_PRESET_HANDLED).put(complete),
                presetSwitch(Key.FIRST_LAUNCH_PRESET_MANAGED),
                // 297：完整预设名单按列表口径算（含入口壳），壳
                // 补齐迁移无需再跑，盖章；表不完整落 pending 的
                // 残名单不盖——放弃/接管后还要靠自愈补壳。
                if (complete) {
                    KeyValuePair(Key.PER_APP_SHELL_HEAL_VERSION).put(1)
                } else {
                    null
                },
            )
        )
    }
}
