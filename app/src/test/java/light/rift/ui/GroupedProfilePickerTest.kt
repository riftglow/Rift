package light.rift.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 295 分组节点选择归拢逻辑：顺序、空组、孤儿节点。 */
class GroupedProfilePickerTest {

    @Test
    fun groupsKeepOrderEmptySkippedMembersKeepOrder() {
        val result = groupProfilesForPicker(
            groups = listOf(1L to "甲组", 2L to "空组", 3L to "乙组"),
            profiles = listOf(
                Triple(11L, 3L, "乙一"),
                Triple(12L, 1L, "甲一"),
                Triple(13L, 1L, "甲二"),
            ),
            orphanName = "未分组",
        )
        assertEquals(listOf("甲组", "乙组"), result.map { it.name })
        assertEquals(
            listOf(12L to "甲一", 13L to "甲二"), result[0].profiles
        )
        assertEquals(listOf(11L to "乙一"), result[1].profiles)
    }

    @Test
    fun orphansCollectedAtEnd() {
        val result = groupProfilesForPicker(
            groups = listOf(1L to "甲组"),
            profiles = listOf(
                Triple(11L, 99L, "孤儿"),
                Triple(12L, 1L, "甲一"),
            ),
            orphanName = "未分组",
        )
        assertEquals(listOf("甲组", "未分组"), result.map { it.name })
        assertEquals(listOf(11L to "孤儿"), result[1].profiles)
    }

    @Test
    fun noProfilesNoGroups() {
        assertTrue(
            groupProfilesForPicker(
                listOf(1L to "甲组"), emptyList(), "未分组"
            ).isEmpty()
        )
    }
}
