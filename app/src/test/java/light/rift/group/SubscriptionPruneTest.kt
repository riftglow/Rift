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
        assertFalse(SubscriptionPrune.shrunkTooMuch(100, 10, true))
    }

    @Test
    fun shrink_confirmedOnlyWhenSameMissingPersists() {
        assertTrue(
            SubscriptionPrune.shrinkConfirmed(
                setOf("a", "b"), setOf("a", "b", "c")
            )
        )
        // 有新增缺失：不确认，重新记一轮。
        assertFalse(
            SubscriptionPrune.shrinkConfirmed(setOf("a", "x"), setOf("a", "b"))
        )
        assertFalse(SubscriptionPrune.shrinkConfirmed(emptySet(), setOf("a")))
        assertFalse(SubscriptionPrune.shrinkConfirmed(setOf("a"), emptySet()))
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
    fun protect_emptyCandidates() {
        assertTrue(
            SubscriptionPrune.protectedIds(emptySet(), emptyList(), setOf(1))
                .isEmpty()
        )
    }
}
