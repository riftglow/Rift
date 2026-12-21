package light.rift.ui.profile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 链设置图形化：两段映射、多跳不截断、环/同节点校验、默认名、
 * 互换、旧链只改名放行、转两段非法态即时问题。 */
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

    @Test
    fun select_tappingOtherSegmentSelectedSwaps() {
        val two = ChainSelection.Mode.TwoSegment(11L, 22L)
        // 点前置区已选的落地 22：交换成 22 前置、11 落地。
        assertEquals(
            ChainSelection.Mode.TwoSegment(22L, 11L),
            ChainSelection.select(two, front = true, id = 22L),
        )
        // 点落地区已选的前置 11：同样交换。
        assertEquals(
            ChainSelection.Mode.TwoSegment(22L, 11L),
            ChainSelection.select(two, front = false, id = 11L),
        )
        // 另一段为空时点它已选节点：挪到本区、另一区变未选。
        assertEquals(
            ChainSelection.Mode.TwoSegment(11L, null),
            ChainSelection.select(
                ChainSelection.Mode.TwoSegment(null, 11L), front = true, id = 11L
            ),
        )
        // 正常点新节点只改本区。
        assertEquals(
            ChainSelection.Mode.TwoSegment(33L, 22L),
            ChainSelection.select(two, front = true, id = 33L),
        )
    }

    @Test
    fun select_tappingOwnSelectedIsNoChange() {
        val two = ChainSelection.Mode.TwoSegment(11L, 22L)
        // 同区重复点已选返回 null，调用方不置 dirty。
        assertNull(ChainSelection.select(two, front = true, id = 11L))
        assertNull(ChainSelection.select(two, front = false, id = 22L))
    }

    @Test
    fun validateForSave_legacyOneHopAndEmptyRenameOnlyAllowed() {
        val never = { _: Long -> false }
        // 旧 1 跳未改成员只改名：放行，不强制补落地。
        assertEquals(
            ChainSelection.Validation.OK,
            ChainSelection.validateForSave(
                ChainSelection.Mode.TwoSegment(11L, null), listOf(11L),
                isExisting = true, never,
            ),
        )
        // 旧空链未改成员只改名：放行。
        assertEquals(
            ChainSelection.Validation.OK,
            ChainSelection.validateForSave(
                ChainSelection.Mode.TwoSegment(null, null), emptyList(),
                isExisting = true, never,
            ),
        )
        // 新建链空选不放行。
        assertEquals(
            ChainSelection.Validation.MISSING_BOTH,
            ChainSelection.validateForSave(
                ChainSelection.Mode.TwoSegment(null, null), emptyList(),
                isExisting = false, never,
            ),
        )
    }

    @Test
    fun validateForSave_changedMembersStillValidated() {
        val never = { _: Long -> false }
        // 1 跳换了前置仍缺落地：拦。
        assertEquals(
            ChainSelection.Validation.MISSING_LANDING,
            ChainSelection.validateForSave(
                ChainSelection.Mode.TwoSegment(22L, null), listOf(11L),
                isExisting = true, never,
            ),
        )
        // 1 跳补的落地与前置同节点：拦。
        assertEquals(
            ChainSelection.Validation.SAME_NODE,
            ChainSelection.validateForSave(
                ChainSelection.Mode.TwoSegment(11L, 11L), listOf(11L),
                isExisting = true, never,
            ),
        )
        // 空链只选一段：拦缺另一段。
        assertEquals(
            ChainSelection.Validation.MISSING_FRONT,
            ChainSelection.validateForSave(
                ChainSelection.Mode.TwoSegment(null, 22L), emptyList(),
                isExisting = true, never,
            ),
        )
        // 成员已删被置空后与原链不一致：不走改名放行，拦缺段。
        assertEquals(
            ChainSelection.Validation.MISSING_LANDING,
            ChainSelection.validateForSave(
                ChainSelection.Mode.TwoSegment(11L, null), listOf(11L, 22L),
                isExisting = true, never,
            ),
        )
    }

    @Test
    fun convertIssues_illegalStatesNamedPerSegment() {
        val exists = { id: Long -> id in setOf(1L, 2L, 3L) }
        val never = { _: Long -> false }
        // 首=末。
        assertEquals(
            listOf(ChainSelection.SelectionIssue.SAME_NODE),
            ChainSelection.convertIssues(listOf(1L, 2L, 1L), exists, never),
        )
        // 首已删、末已删分别点名（转后该段变未选）。
        assertEquals(
            listOf(ChainSelection.SelectionIssue.FRONT_DELETED),
            ChainSelection.convertIssues(listOf(9L, 2L, 3L), exists, never),
        )
        assertEquals(
            listOf(ChainSelection.SelectionIssue.LANDING_DELETED),
            ChainSelection.convertIssues(listOf(1L, 2L, 9L), exists, never),
        )
        // 首/末含环分别点名。
        assertEquals(
            listOf(
                ChainSelection.SelectionIssue.FRONT_CIRCULAR,
                ChainSelection.SelectionIssue.LANDING_CIRCULAR,
            ),
            ChainSelection.convertIssues(listOf(1L, 2L, 3L), exists) { true },
        )
        // 干净转换无问题；已删段不重复报含环。
        assertEquals(
            emptyList<ChainSelection.SelectionIssue>(),
            ChainSelection.convertIssues(listOf(1L, 2L, 3L), exists, never),
        )
        assertEquals(
            listOf(ChainSelection.SelectionIssue.FRONT_DELETED),
            ChainSelection.convertIssues(listOf(9L, 2L, 3L), exists) { it == 9L },
        )
    }

    @Test
    fun shouldPersistMode_notBeforeFirstLoadCompletes() {
        // 加载完成前旋转：mode 还是默认空两段，不保存，重建后按
        // initialProxies 映射，两段/多跳选中不丢。
        assertFalse(
            ChainSelection.shouldPersistMode(dataLoaded = false, modeRestored = false)
        )
        // 加载完成后照存（含用户改动）。
        assertTrue(
            ChainSelection.shouldPersistMode(dataLoaded = true, modeRestored = false)
        )
        // 旋转恢复后重载途中再旋转：恢复态可信，照存不回退原链。
        assertTrue(
            ChainSelection.shouldPersistMode(dataLoaded = false, modeRestored = true)
        )
        assertTrue(
            ChainSelection.shouldPersistMode(dataLoaded = true, modeRestored = true)
        )
    }

    @Test
    fun selectionIssues_legacyTwoSegmentDeletedAndCircular() {
        val exists = { id: Long -> id in setOf(1L, 2L) }
        // 前置已删 + 落地含环，两段问题一次列全。
        assertEquals(
            listOf(
                ChainSelection.SelectionIssue.FRONT_DELETED,
                ChainSelection.SelectionIssue.LANDING_CIRCULAR,
            ),
            ChainSelection.selectionIssues(9L, 2L, exists) { it == 2L },
        )
        // 1 跳旧链落地未选不是问题。
        assertEquals(
            emptyList<ChainSelection.SelectionIssue>(),
            ChainSelection.selectionIssues(1L, null, exists) { false },
        )
    }
}
