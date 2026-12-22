package light.rift.ui

import light.rift.utils.PackageCache
import org.junit.Assert.assertEquals
import org.junit.Test

/** 250：卸载记忆合并与分身枚举去重。 */
class PerAppSelectionTest {

    @Test
    fun merge_keepsUninstalledRemembered() {
        // b 已卸载：refresh 后仍留在存值里，重装自动恢复勾选
        assertEquals(
            listOf("a.app", "b.app"),
            PerAppSelection.mergeForStore(
                stored = listOf("a.app", "b.app"),
                installedSelected = listOf("a.app"),
                installedPackages = setOf("a.app", "c.app"),
            )
        )
    }

    @Test
    fun merge_installedUnselectedDropped() {
        // a 已装但被取消勾选：不进名单，不被记忆复活
        assertEquals(
            listOf<String>(),
            PerAppSelection.mergeForStore(
                stored = listOf("a.app"),
                installedSelected = emptyList(),
                installedPackages = setOf("a.app"),
            )
        )
    }

    @Test
    fun merge_dedupesAndTrims() {
        assertEquals(
            listOf("a.app", "gone.app"),
            PerAppSelection.mergeForStore(
                stored = listOf(" gone.app ", "gone.app", ""),
                installedSelected = listOf("a.app", "a.app"),
                installedPackages = setOf("a.app"),
            )
        )
    }

    @Test
    fun rowRank_actionableFirstProtectedLast() {
        // 297：可操作行 < 分身置灰行 < 系统流量保护置灰行。
        assertEquals(0, PerAppSelection.rowRank(false, false))
        assertEquals(1, PerAppSelection.rowRank(false, true))
        assertEquals(2, PerAppSelection.rowRank(true, false))
        assertEquals(2, PerAppSelection.rowRank(true, true))
    }

    @Test
    fun mergeCloneProfiles_mergesLabels() {
        // L2：去重逻辑统一在 PackageCache，单测测同一份实现。
        val result = PackageCache.mergeCloneProfiles(
            listOf(
                "com.tencent.mm" to "分身",
                "com.tencent.mm" to "私密空间",
                "com.tencent.mm" to "分身",
                "org.telegram" to "分身",
            )
        )
        assertEquals(
            mapOf(
                "com.tencent.mm" to listOf("分身", "私密空间"),
                "org.telegram" to listOf("分身"),
            ),
            result
        )
    }
}
