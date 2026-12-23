package light.rift.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 296：绕过补集统一列表口径。输入即列表口径已装表（包名 → uid），
 * 不声明 INTERNET 的入口壳应用也在表里；预设包 uid 全部并入代理侧，
 * Gemini 类启动器预设应用不被划直连。
 */
class PerAppPresetTest {

    @Test
    fun shellAppsNotInPresetGoDirect() {
        // 手机管家/超级小爱类入口壳：不在预设名单 → 直连；
        // 预设内的联网应用留代理侧。
        assertEquals(
            setOf("com.miui.securitymanager", "com.miui.voiceassistProxy"),
            PerAppPreset.bypassDirectPackagesCore(
                installedUids = mapOf(
                    "com.miui.securitymanager" to 10271,
                    "com.miui.voiceassistProxy" to 10363,
                    "com.google.android.apps.photos" to 10326,
                ),
                presetPackages = listOf("com.google.android.apps.photos"),
                systemTrafficProtection = true,
            )
        )
    }

    @Test
    fun presetLauncherAppStaysOnProxy() {
        // Gemini 在预设名单、不声明 INTERNET：uid 并入代理侧，
        // 不进直连；与它共享 uid 的包一并留代理侧。
        assertEquals(
            setOf("com.example.domestic"),
            PerAppPreset.bypassDirectPackagesCore(
                installedUids = mapOf(
                    "com.google.android.apps.bard" to 10127,
                    "com.google.android.gms" to 10127,
                    "com.example.domestic" to 10400,
                ),
                presetPackages = listOf("com.google.android.apps.bard"),
                systemTrafficProtection = true,
            )
        )
    }

    @Test
    fun systemTrafficProtectionKeepsUid1000OnProxy() {
        val installed = mapOf(
            "android" to 1000,
            "com.example.system" to 1000,
            "com.example.domestic" to 10400,
        )
        assertEquals(
            setOf("com.example.domestic"),
            PerAppPreset.bypassDirectPackagesCore(
                installedUids = installed,
                presetPackages = emptyList(),
                systemTrafficProtection = true,
            )
        )
        // 保护关闭：android 与同 uid 系统包按普通补集进直连。
        assertEquals(
            setOf("android", "com.example.system", "com.example.domestic"),
            PerAppPreset.bypassDirectPackagesCore(
                installedUids = installed,
                presetPackages = emptyList(),
                systemTrafficProtection = false,
            )
        )
    }

    @Test
    fun subsetPresetComplementIsRelativeToSubset() {
        // 分类 chip/分组多选子集套用：补集相对子集算，子集外的
        // 预设应用（含 Gemini）一并进直连——既有 -91 语义，钉住。
        assertEquals(
            setOf("com.google.android.apps.bard", "com.example.domestic"),
            PerAppPreset.bypassDirectPackagesCore(
                installedUids = mapOf(
                    "com.google.android.apps.bard" to 10300,
                    "com.example.social" to 10301,
                    "com.example.domestic" to 10400,
                ),
                presetPackages = listOf("com.example.social"),
                systemTrafficProtection = true,
            )
        )
    }

    @Test
    fun systemTrafficProtectionWithoutAndroidRowStillGuardsUid1000() {
        // 表不完整、android 缺席时 uid1000 同胞包也不进直连。
        assertEquals(
            setOf("com.example.domestic"),
            PerAppPreset.bypassDirectPackagesCore(
                installedUids = mapOf(
                    "com.example.system" to 1000,
                    "com.example.domestic" to 10400,
                ),
                presetPackages = emptyList(),
                systemTrafficProtection = true,
            )
        )
    }

    @Test
    fun healAddsOnlyMissingShellApps() {
        // 297：只补缺勾选的入口壳；联网国内应用缺勾选是手动
        // 语义不补，已勾壳不重复，预设壳（Gemini）不补。
        assertEquals(
            setOf("com.miui.securitymanager", "com.miui.themestore"),
            PerAppPreset.missingShellDirectPackagesCore(
                installedUids = mapOf(
                    "com.miui.securitymanager" to 10271,
                    "com.miui.themestore" to 10272,
                    "com.miui.miservice" to 10273,
                    "com.example.domestic" to 10400,
                    "com.google.android.apps.bard" to 10329,
                ),
                networkPackages = setOf("com.example.domestic"),
                presetPackages = listOf("com.google.android.apps.bard"),
                storedPackages = listOf("com.miui.miservice"),
            )
        )
    }

    @Test
    fun healKeepsSharedUidAndSystemUidOnProxy() {
        // 与预设共享 uid 的壳、uid1000 系统壳都不补直连。
        assertEquals(
            setOf("com.example.shell"),
            PerAppPreset.missingShellDirectPackagesCore(
                installedUids = mapOf(
                    "com.google.android.apps.bard" to 10127,
                    "com.example.gmsShell" to 10127,
                    "com.example.systemShell" to 1000,
                    "com.example.shell" to 10401,
                    "com.example.nouidShell" to null,
                ),
                networkPackages = emptySet(),
                presetPackages = listOf("com.google.android.apps.bard"),
                storedPackages = emptyList(),
            )
        )
    }

    @Test
    fun healSkipsShellSharingUidWithNetworkApp() {
        // 壳与联网应用共享 uid：勾壳直连会连带联网同胞，
        // 整 uid 跳过；独立 uid 的壳照常补。
        assertEquals(
            setOf("com.example.shell"),
            PerAppPreset.missingShellDirectPackagesCore(
                installedUids = mapOf(
                    "com.example.sharedShell" to 10400,
                    "com.example.network" to 10400,
                    "com.example.shell" to 10401,
                ),
                networkPackages = setOf("com.example.network"),
                presetPackages = emptyList(),
                storedPackages = emptyList(),
            )
        )
        // 联网同胞已勾直连也跳过：自愈不借壳扩大直连面，
        // 联网应用的勾选以用户手动为准。
        assertEquals(
            emptySet<String>(),
            PerAppPreset.missingShellDirectPackagesCore(
                installedUids = mapOf(
                    "com.example.sharedShell" to 10400,
                    "com.example.network" to 10400,
                ),
                networkPackages = setOf("com.example.network"),
                presetPackages = emptyList(),
                storedPackages = listOf("com.example.network"),
            )
        )
    }

    @Test
    fun missingUidExcludedAndUninstalledPresetIgnored() {
        assertEquals(
            setOf("com.example.domestic"),
            PerAppPreset.bypassDirectPackagesCore(
                installedUids = mapOf(
                    "com.example.nouid" to null,
                    "com.example.domestic" to 10400,
                ),
                presetPackages = listOf("com.example.notinstalled"),
                systemTrafficProtection = true,
            )
        )
    }
}
