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
            listOf(
                GlassPickerProfile(12L, "甲一"),
                GlassPickerProfile(13L, "甲二"),
            ),
            result[0].profiles
        )
        assertEquals(listOf(GlassPickerProfile(11L, "乙一")), result[1].profiles)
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
        assertEquals(listOf(GlassPickerProfile(11L, "孤儿")), result[1].profiles)
    }

    @Test
    fun duplicateNamesGetSubtitleUniqueNamesDoNot() {
        // 组内同名挂协议·地址副标题分得清，唯一名不挂；
        // 跨组同名不在同一列表，不挂。
        val result = groupProfilesForPicker(
            groups = listOf(1L to "甲组", 2L to "乙组"),
            profiles = listOf(
                Triple(11L, 1L, "日本"),
                Triple(12L, 1L, "日本"),
                Triple(13L, 1L, "美国"),
                Triple(14L, 2L, "日本"),
            ),
            orphanName = "未分组",
            subtitles = mapOf(
                11L to "VLESS · a.example.com:443",
                12L to "Trojan · b.example.com:443",
                13L to "VLESS · c.example.com:443",
                14L to "VLESS · d.example.com:443",
            ),
        )
        assertEquals("VLESS · a.example.com:443", result[0].profiles[0].subtitle)
        assertEquals("Trojan · b.example.com:443", result[0].profiles[1].subtitle)
        assertEquals(null, result[0].profiles[2].subtitle)
        assertEquals(null, result[1].profiles[0].subtitle)
    }

    @Test
    fun generationGuardOnlyLatestIsCurrent() {
        val guard = GenerationGuard()
        val first = guard.next()
        val second = guard.next()
        assertTrue(!guard.isCurrent(first))
        assertTrue(guard.isCurrent(second))
        guard.invalidate()
        assertTrue(!guard.isCurrent(second))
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
