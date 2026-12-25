package light.rift.group

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 订阅更新清理判定单测：熔断、熔断确认、引用保护（含传递）。
 * 纯函数，不碰 Room/DataStore。
 */
class SubscriptionPruneTest {

    @Test
    fun shrink_breakerThresholds() {
        // 80→53（存量积压实测）撞熔断，靠确认机制第二轮删。
        assertTrue(SubscriptionPrune.shrunkTooMuch(80, 53, false))
        // 恰好 70% 不熔断，低于才熔断。
        assertFalse(SubscriptionPrune.shrunkTooMuch(100, 70, false))
        assertTrue(SubscriptionPrune.shrunkTooMuch(100, 69, false))
        // 旧列表太小不熔断；正常增减不熔断。
        assertFalse(SubscriptionPrune.shrunkTooMuch(9, 1, false))
        assertFalse(SubscriptionPrune.shrunkTooMuch(53, 53, false))
        assertFalse(SubscriptionPrune.shrunkTooMuch(53, 60, false))
    }

    @Test
    fun shrink_filterActiveBypassesBreaker() {
        // 过滤前 100、过滤后 10：用户主动收缩，放行。
        assertFalse(SubscriptionPrune.shrunkTooMuch(100, 10, true, 100))
        // 过滤前已骤减到 50、只砍掉 1 个：机场抽风，仍熔断。
        assertTrue(SubscriptionPrune.shrunkTooMuch(100, 49, true, 50))
    }

    @Test
    fun shrink_confirmedPerNodeDespiteChurn() {
        // a 已缺满两轮确认删，x 新缺失留一轮，不一票否决。
        assertEquals(
            setOf("a"),
            SubscriptionPrune.confirmedMissing(setOf("a", "x"), setOf("a", "b"))
        )
        assertTrue(
            SubscriptionPrune.confirmedMissing(emptySet(), setOf("a")).isEmpty()
        )
        assertTrue(
            SubscriptionPrune.confirmedMissing(setOf("a"), emptySet()).isEmpty()
        )
    }

    @Test
    fun protect_directSeedsAndSurvivorRefs() {
        // 候选 1,2,3；选中种子保护 1；存活节点 9 的前置指向 2。
        val refs = listOf(
            SubscriptionPrune.Ref(9, frontId = 2, chainIds = emptyList()),
            SubscriptionPrune.Ref(1, frontId = 0, chainIds = emptyList()),
            SubscriptionPrune.Ref(2, frontId = 0, chainIds = emptyList()),
            SubscriptionPrune.Ref(3, frontId = 0, chainIds = emptyList()),
        )
        assertEquals(
            setOf(1L, 2L),
            SubscriptionPrune.protectedIds(setOf(1, 2, 3), refs, setOf(1))
        )
    }

    @Test
    fun protect_transitiveChain() {
        // 存活 9 → A(1) → B(2)：B 只被候选 A 引用，传递保护；
        // C(3) 无人引用可删。
        val refs = listOf(
            SubscriptionPrune.Ref(9, frontId = 1, chainIds = emptyList()),
            SubscriptionPrune.Ref(1, frontId = 2, chainIds = emptyList()),
            SubscriptionPrune.Ref(2, frontId = 0, chainIds = emptyList()),
            SubscriptionPrune.Ref(3, frontId = 0, chainIds = emptyList()),
        )
        assertEquals(
            setOf(1L, 2L),
            SubscriptionPrune.protectedIds(setOf(1, 2, 3), refs, emptySet())
        )
    }

    @Test
    fun protect_chainMembersAndUnreferencedCycleDeletable() {
        // 存活链式节点 9 成员含候选 1；候选 2↔3 互指成环、
        // 无外部引用，整环可删（不保护）。
        val refs = listOf(
            SubscriptionPrune.Ref(9, frontId = 0, chainIds = listOf(1, 8)),
            SubscriptionPrune.Ref(1, frontId = 0, chainIds = emptyList()),
            SubscriptionPrune.Ref(2, frontId = 3, chainIds = emptyList()),
            SubscriptionPrune.Ref(3, frontId = 2, chainIds = emptyList()),
        )
        assertEquals(
            setOf(1L),
            SubscriptionPrune.protectedIds(setOf(1, 2, 3), refs, emptySet())
        )
    }

    @Test
    fun userSettings_anyHandSetCounts() {
        // 无手设（含纯空白）不保护，照常可删。
        assertFalse(SubscriptionPrune.hasUserSettings(0, "", "", ""))
        assertFalse(SubscriptionPrune.hasUserSettings(0, "  ", " ", "\n"))
        // 前置/按节点 DNS/两种自定义覆写任一非空即手设。
        assertTrue(SubscriptionPrune.hasUserSettings(5, "", "", ""))
        assertTrue(SubscriptionPrune.hasUserSettings(0, "1.1.1.1", "", ""))
        assertTrue(SubscriptionPrune.hasUserSettings(0, "", "{}", ""))
        assertTrue(SubscriptionPrune.hasUserSettings(0, "", "", "{}"))
    }

    @Test
    fun protect_userSettingsSeedKeepsCandidateAndItsFront() {
        // 候选 1 带手设作直接种子保留；它引用的前置 2 传递保护；
        // 无手设无人引用的 3 可删。
        val refs = listOf(
            SubscriptionPrune.Ref(1, frontId = 2, chainIds = emptyList()),
            SubscriptionPrune.Ref(2, frontId = 0, chainIds = emptyList()),
            SubscriptionPrune.Ref(3, frontId = 0, chainIds = emptyList()),
        )
        val seeds = if (SubscriptionPrune.hasUserSettings(2, "", "", "")) {
            setOf(1L)
        } else {
            emptySet()
        }
        assertEquals(
            setOf(1L, 2L),
            SubscriptionPrune.protectedIds(setOf(1, 2, 3), refs, seeds)
        )
    }

    @Test
    fun protect_emptyCandidates() {
        assertTrue(
            SubscriptionPrune.protectedIds(emptySet(), emptyList(), setOf(1))
                .isEmpty()
        )
    }

    @Test
    fun successor_uniqueSameNameSameType() {
        assertEquals(
            1,
            SubscriptionPrune.successorIndex(
                "HK 01", "VLESS",
                listOf("JP 01", "HK 01", "HK 02"),
                listOf("VLESS", "VLESS", "Trojan")
            )
        )
    }

    @Test
    fun successor_noneOrAmbiguousOrTypeChanged() {
        // 无同名：不接。
        assertEquals(
            -1,
            SubscriptionPrune.successorIndex(
                "HK 01", "VLESS", listOf("JP 01"), listOf("VLESS")
            )
        )
        // 同名同类型两份：分不清，不接，绝不连错出口。
        assertEquals(
            -1,
            SubscriptionPrune.successorIndex(
                "HK 01", "VLESS",
                listOf("HK 01", "HK 01"), listOf("VLESS", "VLESS")
            )
        )
        // 同名换协议：另一台机器，不接。
        assertEquals(
            -1,
            SubscriptionPrune.successorIndex(
                "HK 01", "VLESS", listOf("HK 01"), listOf("Trojan")
            )
        )
        // 名字差后缀不算同名，不模糊匹配。
        assertEquals(
            -1,
            SubscriptionPrune.successorIndex(
                "HK 01", "VLESS", listOf("HK 01 (2)"), listOf("VLESS")
            )
        )
    }

    private fun settings(
        front: Long = 0,
        dns: String = "",
        outbound: String = "",
        config: String = "",
    ) = SubscriptionPrune.UserSettings(front, dns, outbound, config)

    @Test
    fun successorSettings_noneAndMigrate() {
        // 旧无手设：不迁移。
        assertEquals(
            SubscriptionPrune.SuccessorSettingsPlan.NONE,
            SubscriptionPrune.successorSettingsPlan(
                1, 2, settings(), settings(front = 9), false
            )
        )
        // 继任者对应项全空：整套迁移。
        assertEquals(
            SubscriptionPrune.SuccessorSettingsPlan.MIGRATE,
            SubscriptionPrune.successorSettingsPlan(
                1, 2,
                settings(front = 9, dns = "1.1.1.1", outbound = "{}"),
                settings(), false
            )
        )
        // 继任者已有相同值：不算冲突，照常迁移补齐其余项。
        assertEquals(
            SubscriptionPrune.SuccessorSettingsPlan.MIGRATE,
            SubscriptionPrune.successorSettingsPlan(
                1, 2,
                settings(front = 9, dns = "1.1.1.1"),
                settings(front = 9, dns = " 1.1.1.1 "), false
            )
        )
    }

    @Test
    fun successorSettings_conflictsAbandonWholeSet() {
        // 任一项已有不同值：整套放弃，不半套迁移。
        assertEquals(
            SubscriptionPrune.SuccessorSettingsPlan.CONFLICT,
            SubscriptionPrune.successorSettingsPlan(
                1, 2, settings(dns = "1.1.1.1"),
                settings(dns = "8.8.8.8"), false
            )
        )
        assertEquals(
            SubscriptionPrune.SuccessorSettingsPlan.CONFLICT,
            SubscriptionPrune.successorSettingsPlan(
                1, 2, settings(front = 9), settings(front = 10), false
            )
        )
        assertEquals(
            SubscriptionPrune.SuccessorSettingsPlan.CONFLICT,
            SubscriptionPrune.successorSettingsPlan(
                1, 2, settings(config = "{}"),
                settings(config = "{\"a\":1}"), false
            )
        )
        // 订阅给继任者指定了前置：迁移会被覆盖，放弃。
        assertEquals(
            SubscriptionPrune.SuccessorSettingsPlan.CONFLICT,
            SubscriptionPrune.successorSettingsPlan(
                1, 2, settings(front = 9), settings(), true
            )
        )
        // 旧前置指向自己/继任者：迁过去成自指，放弃。
        assertEquals(
            SubscriptionPrune.SuccessorSettingsPlan.CONFLICT,
            SubscriptionPrune.successorSettingsPlan(
                1, 2, settings(front = 1), settings(), false
            )
        )
        assertEquals(
            SubscriptionPrune.SuccessorSettingsPlan.CONFLICT,
            SubscriptionPrune.successorSettingsPlan(
                1, 2, settings(front = 2), settings(), false
            )
        )
        // 无前置手设时订阅前置不挡 DNS/覆写迁移。
        assertEquals(
            SubscriptionPrune.SuccessorSettingsPlan.MIGRATE,
            SubscriptionPrune.successorSettingsPlan(
                1, 2, settings(dns = "1.1.1.1"), settings(), true
            )
        )
    }

    @Test
    fun successorNotice_runningBeatsSelectedOnly() {
        assertEquals(
            SubscriptionPrune.SuccessorNoticeKind.RUNNING,
            SubscriptionPrune.successorNoticeKind(
                wasSelected = true, wasRunning = true
            )
        )
        assertEquals(
            SubscriptionPrune.SuccessorNoticeKind.RUNNING,
            SubscriptionPrune.successorNoticeKind(
                wasSelected = false, wasRunning = true
            )
        )
        assertEquals(
            SubscriptionPrune.SuccessorNoticeKind.SELECTED_ONLY,
            SubscriptionPrune.successorNoticeKind(
                wasSelected = true, wasRunning = false
            )
        )
    }

    @Test
    fun recordedMissing_excludesSuccessorAndLiveNames() {
        // 接续旧副本（1）与名字仍在新列表的保留副本（2，
        // 同名换协议）都不记缺失；真正缺失的 3 记。
        assertEquals(
            setOf("JP 01"),
            SubscriptionPrune.recordedMissingNames(
                retained = listOf(
                    1L to "HK 01", 2L to "HK 02", 3L to "JP 01"
                ),
                successorOldIds = setOf(1L),
                liveNames = setOf("HK 01", "HK 02"),
            )
        )
        assertTrue(
            SubscriptionPrune.recordedMissingNames(
                emptyList(), emptySet(), emptySet()
            ).isEmpty()
        )
    }

    @Test
    fun partitionManual_manualNodesLeaveSubscriptionPool() {
        // 325：手动导入进订阅组的节点（2、4）分出订阅池，
        // 更新认领/覆盖/清理与熔断分母都只看订阅自己的节点；
        // 两池各保持原顺序。无手动节点时订阅池原样。
        val (manual, managed) = SubscriptionPrune.partitionManual(
            listOf(1L, 2L, 3L, 4L)
        ) { it == 2L || it == 4L }
        assertEquals(listOf(2L, 4L), manual)
        assertEquals(listOf(1L, 3L), managed)
        val (none, all) = SubscriptionPrune.partitionManual(
            listOf(1L, 2L)
        ) { false }
        assertTrue(none.isEmpty())
        assertEquals(listOf(1L, 2L), all)
    }
}
