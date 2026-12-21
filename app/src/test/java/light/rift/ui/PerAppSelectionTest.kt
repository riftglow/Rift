package light.rift.ui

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
    fun dedupeCloneProfiles_mergesLabels() {
        val result = PerAppSelection.dedupeCloneProfiles(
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
