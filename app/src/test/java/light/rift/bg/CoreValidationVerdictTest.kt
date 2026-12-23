package light.rift.bg

import light.rift.bg.proto.CoreValidationVerdict
import light.rift.bg.proto.CustomConfigOnceResult
import light.rift.bg.proto.CustomConfigVerdict
import light.rift.bg.proto.coreValidationVerdict
import light.rift.bg.proto.customConfigVerdict
import light.rift.bg.proto.graftFakeTunInbound
import light.rift.bg.proto.isWholeGroupInUseMode
import light.rift.bg.proto.needsGroupTier
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 238 两级核心校验判定：在用口径被拒才停机，整组口径被拒只
 * 提示。回归点是 selector 模式下非选中坏节点误停当前连接。
 */
class CoreValidationVerdictTest {

    @Test
    fun `both tiers accepted`() {
        assertEquals(
            CoreValidationVerdict.ACCEPTED,
            coreValidationVerdict(inUseRejection = null, groupRejection = null)
        )
    }

    @Test
    fun `bad non-selected member only notices, never stops`() {
        // selector：选中链（在用口径）过、整组被拒 = 坏的是非在用成员。
        assertEquals(
            CoreValidationVerdict.GROUP_ONLY_REJECTED,
            coreValidationVerdict(inUseRejection = null, groupRejection = "bad member")
        )
    }

    @Test
    fun `bad selected or chain member stops`() {
        assertEquals(
            CoreValidationVerdict.IN_USE_REJECTED,
            coreValidationVerdict(inUseRejection = "bad selected", groupRejection = null)
        )
        // 两级都拒时停机理由以在用口径为准。
        assertEquals(
            CoreValidationVerdict.IN_USE_REJECTED,
            coreValidationVerdict(inUseRejection = "bad selected", groupRejection = "bad member")
        )
    }

    @Test
    fun `group modes build whole group into in-use tier`() {
        assertTrue(isWholeGroupInUseMode("failover"))
        assertTrue(isWholeGroupInUseMode("urltest"))
        assertTrue(isWholeGroupInUseMode("balancer"))
        assertFalse(isWholeGroupInUseMode("selector"))
        assertFalse(isWholeGroupInUseMode(""))
    }

    @Test
    fun `group tier runs only when it can change the verdict`() {
        // selector 且在用口径已过：整组级决定是否提示。
        assertTrue(needsGroupTier("selector", inUseRejection = null))
        // 在用口径已被拒：短路，不再跑整组级。
        assertFalse(needsGroupTier("selector", inUseRejection = "bad selected"))
        // 组模式在用口径已含整组：整组级是同一份配置，跳过。
        assertFalse(needsGroupTier("failover", inUseRejection = null))
        assertFalse(needsGroupTier("urltest", inUseRejection = null))
        assertFalse(needsGroupTier("balancer", inUseRejection = null))
    }

    @Test
    fun `custom config verdicts`() {
        // 候选过：接受。
        assertEquals(
            CustomConfigVerdict.ACCEPTED,
            customConfigVerdict(null, null).verdict,
        )
        // 候选被拒、基线能过：坏的是这次编辑，拦保存。
        val rejected = customConfigVerdict("bad candidate", null)
        assertEquals(CustomConfigVerdict.REJECTED, rejected.verdict)
        assertEquals("bad candidate", rejected.rejection)
        // 基线也坏：未校验，交界面明示，不静默放行。
        val unverified = customConfigVerdict("bad candidate", "bad baseline")
        assertEquals(CustomConfigVerdict.UNVERIFIED, unverified.verdict)
        assertEquals("bad candidate", unverified.rejection)
    }

    @Test
    fun `custom config unverifiable never accepted`() {
        // 构建失败/无从校验：UNVERIFIED 明示，不冒充已校验。
        val unverifiable = customConfigVerdict(
            CustomConfigOnceResult.Unverifiable("构建失败"), null,
        )
        assertEquals(CustomConfigVerdict.UNVERIFIED, unverifiable.verdict)
        assertEquals("构建失败", unverifiable.rejection)
        // 候选被拒、基线没验成：分不清，同样未校验。
        assertEquals(
            CustomConfigVerdict.UNVERIFIED,
            customConfigVerdict(
                CustomConfigOnceResult.Rejected("bad candidate"),
                CustomConfigOnceResult.Unverifiable("构建失败"),
            ).verdict,
        )
        // 候选被拒、基线能过：拦保存。
        assertEquals(
            CustomConfigVerdict.REJECTED,
            customConfigVerdict(
                CustomConfigOnceResult.Rejected("bad candidate"),
                CustomConfigOnceResult.Accepted,
            ).verdict,
        )
        assertEquals(
            CustomConfigVerdict.ACCEPTED,
            customConfigVerdict(CustomConfigOnceResult.Accepted, null).verdict,
        )
    }

    @Test
    fun `tun patch grafted onto fake tun inbound for validation`() {
        // forTest 构建无入站，+inbounds tun 补丁被合并层丢弃；
        // 嫁接回假 tun-in，核心才验得到补丁里的坏值。
        val config = """{"outbounds":[{"type":"direct","tag":"direct"}]}"""
        val candidate =
            """{"+inbounds":[{"type":"tun","tag":"tun-in","udp_timeout":"300s"}]}"""
        val grafted = JSONObject(graftFakeTunInbound(config, candidate))
        val inbound = grafted.getJSONArray("inbounds").getJSONObject(0)
        assertEquals("tun", inbound.getString("type"))
        assertEquals("tun-in", inbound.getString("tag"))
        assertEquals("300s", inbound.getString("udp_timeout"))
        // 整表 inbounds 已在构建里验得到，不嫁接死补丁。
        val wholeTable = """{"inbounds":[{"type":"mixed","tag":"mixed-in"}]}"""
        assertEquals(config, graftFakeTunInbound(config, wholeTable))
        // 无补丁无引用：原样返回。
        assertEquals(config, graftFakeTunInbound(config, """{"log":{"level":"debug"}}"""))
        // 只引用 tun-in：补假入站免核心误拒未知入站。
        val referencing = """{"route":{"rules":[{"inbound":["tun-in"],"outbound":"direct"}]}}"""
        val withFake = JSONObject(graftFakeTunInbound(config, referencing))
        assertEquals(
            "tun-in",
            withFake.getJSONArray("inbounds").getJSONObject(0).getString("tag"),
        )
        // 构建里已有 tun-in：不动。
        val hasTun = """{"inbounds":[{"type":"tun","tag":"tun-in","mtu":9000}]}"""
        assertEquals(hasTun, graftFakeTunInbound(hasTun, candidate))
    }
}
