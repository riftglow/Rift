package light.rift.ui.profile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 链设置图形化：两段映射、多跳不截断、环/同节点校验、默认名。 */
class ChainSelectionTest {

    @Test
    fun fromProxies_twoHopsMapsFrontAndLanding() {
        assertEquals(
            ChainSelection.Mode.TwoSegment(11L, 22L),
            ChainSelection.fromProxies(listOf(11L, 22L)),
        )
        assertEquals(
            listOf(11L, 22L),
            ChainSelection.serializeProxies(ChainSelection.fromProxies(listOf(11L, 22L))),
        )
    }

    @Test
    fun fromProxies_oneHopPrefillsFrontEmptyLanding待选() {
        assertEquals(
            ChainSelection.Mode.TwoSegment(11L, null),
            ChainSelection.fromProxies(listOf(11L)),
        )
        assertEquals(
            ChainSelection.Mode.TwoSegment(null, null),
            ChainSelection.fromProxies(emptyList()),
        )
    }

    @Test
    fun fromProxies_multiHopReadOnlyNotTruncated() {
        val proxies = listOf(1L, 2L, 3L, 4L)
        val mode = ChainSelection.fromProxies(proxies)
        assertEquals(ChainSelection.Mode.MultiHop(proxies), mode)
        // 保存原样保留，一个成员都不丢。
        assertEquals(proxies, ChainSelection.serializeProxies(mode))
    }

    @Test
    fun convertMultiHop_keepsFirstAndLastOnly() {
        assertEquals(
            ChainSelection.Mode.TwoSegment(1L, 4L),
            ChainSelection.convertMultiHop(listOf(1L, 2L, 3L, 4L)),
        )
    }

    @Test
    fun validate_missingSegmentsNamed() {
        val never = { _: Long -> false }
        assertEquals(
            ChainSelection.Validation.MISSING_BOTH,
            ChainSelection.validate(null, null, never),
        )
        assertEquals(
            ChainSelection.Validation.MISSING_FRONT,
            ChainSelection.validate(null, 2L, never),
        )
        assertEquals(
            ChainSelection.Validation.MISSING_LANDING,
            ChainSelection.validate(1L, null, never),
        )
        assertEquals(
            ChainSelection.Validation.OK,
            ChainSelection.validate(1L, 2L, never),
        )
    }

    @Test
    fun validate_sameNodeRejected() {
        assertEquals(
            ChainSelection.Validation.SAME_NODE,
            ChainSelection.validate(7L, 7L) { false },
        )
    }

    @Test
    fun validate_circularCandidateRejected() {
        // 候选链 9 包含当前链 5（直接与嵌套两层都算环）。
        val members = mapOf(
            9L to listOf(1L, 8L),
            8L to listOf(5L, 2L),
            3L to listOf(1L, 2L),
        )
        val isCircular = { candidate: Long ->
            ChainSelection.chainContains(candidate, 5L) { members[it] }
        }
        assertEquals(
            ChainSelection.Validation.CIRCULAR,
            ChainSelection.validate(9L, 3L, isCircular),
        )
        assertEquals(
            ChainSelection.Validation.CIRCULAR,
            ChainSelection.validate(3L, 9L, isCircular),
        )
        assertEquals(
            ChainSelection.Validation.OK,
            ChainSelection.validate(3L, 1L, isCircular),
        )
        // 选自己也是环；新建链（target=0）无环可成。
        assertTrue(ChainSelection.chainContains(5L, 5L) { members[it] })
        assertFalse(ChainSelection.chainContains(9L, 0L) { members[it] })
        // 已有环数据不死循环。
        val cyclic = mapOf(1L to listOf(2L), 2L to listOf(1L))
        assertFalse(ChainSelection.chainContains(1L, 99L) { cyclic[it] })
    }

    @Test
    fun shouldAutoName_onlyUntilUserEdits() {
        assertTrue(ChainSelection.shouldAutoName(null, false, null))
        assertTrue(ChainSelection.shouldAutoName("", false, null))
        assertTrue(ChainSelection.shouldAutoName("链 · A", false, "链 · A"))
        assertFalse(ChainSelection.shouldAutoName("我的链", false, "链 · A"))
        assertFalse(ChainSelection.shouldAutoName("", true, null))
        assertFalse(ChainSelection.shouldAutoName("链 · A", true, "链 · A"))
    }
}
