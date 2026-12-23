package light.rift.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 实时连接出口 tag -> 节点 id 解析单测（ConfigBuilder.buildChain 的 tag 规则）。
 */
class ConnectionsOutboundTagTest {

    @Test
    fun globalTag() {
        assertEquals(1L, outboundTagProfileId("g-1"))
        assertEquals(243L, outboundTagProfileId("g-243"))
    }

    @Test
    fun chainTag() {
        // c-<链id>-<出口成员id>，取成员 id 不是链 id。
        assertEquals(7L, outboundTagProfileId("c-12-7"))
        // 撞名位置后缀。
        assertEquals(7L, outboundTagProfileId("c-12-7-2"))
    }

    @Test
    fun groupMemberTag() {
        // 272：组员身份解析与出口解析语义相反——链式成员
        // c-<链id>-<落地id> 取链 id，不是落地 id。取错时
        // failover 高亮/状态卡跟到落地行，链卡没选中竖条。
        assertEquals(12L, groupMemberTagProfileId("c-12-7"))
        assertEquals(12L, groupMemberTagProfileId("c-12-7-2"))
        assertEquals(7L, groupMemberTagProfileId("g-7"))
        assertEquals(7L, groupMemberTagProfileId("g-7-1"))
        assertNull(groupMemberTagProfileId("proxy"))
        assertNull(groupMemberTagProfileId("日本直连-1"))
        assertNull(groupMemberTagProfileId("group-花海云"))
        assertNull(groupMemberTagProfileId(""))
    }

    @Test
    fun selectorNameTagResolvedViaTagMapFirst() {
        // selector 命名 tag（显示名/重名 -1 后缀）正则解析
        // 不出，tagMap 反查实体 id；g-/c- 仍走正则兜底。
        val tagMap = mapOf(12L to "日本链", 13L to "日本链-1", 7L to "g-7")
        assertEquals(12L, groupMemberTagProfileId("日本链", tagMap))
        assertEquals(13L, groupMemberTagProfileId("日本链-1", tagMap))
        assertEquals(7L, groupMemberTagProfileId("g-7", tagMap))
        assertEquals(12L, groupMemberTagProfileId("c-12-7", tagMap))
        assertNull(groupMemberTagProfileId("不存在", tagMap))
        // 显示名：selector 名反查到链名，c- tag 仍显落地名。
        val names = mapOf(12L to "日本链", 7L to "落地节点")
        fun resolve(leaf: String) = resolveOutboundName(
            leaf, { "直连" }, { "拦截" }, currentProfileId = { 9L },
            profileName = { names[it] }, tagMap = tagMap,
        )
        assertEquals("日本链", resolve("日本链"))
        assertEquals("落地节点", resolve("c-12-7"))
    }

    @Test
    fun ruleLabel() {
        // 只留规则名：去 " => route(...)" 后半截与 rule_set= 前缀。
        assertEquals("final", connRuleLabel("final => route(bypass)"))
        assertEquals("geosite-cn", connRuleLabel("rule_set=geosite-cn => route(proxy)"))
        assertEquals("geosite-cn", connRuleLabel("rule_set=geosite-cn"))
        // 前导空格不能挡住 rule_set= 前缀去除。
        assertEquals("geosite-cn", connRuleLabel(" rule_set=geosite-cn => route(proxy)"))
        assertEquals("", connRuleLabel(""))
    }

    @Test
    fun outboundDisplayName() {
        // 236：实时连接与路由查询共用的出口名映射。
        val names = mapOf(7L to "日本节点", 9L to "当前节点")
        fun resolve(leaf: String) = resolveOutboundName(
            leaf, { "直连" }, { "拦截" }, currentProfileId = { 9L },
        ) { names[it] }
        assertEquals("直连", resolve("bypass"))
        assertEquals("直连", resolve("direct"))
        assertEquals("拦截", resolve("block"))
        assertEquals("当前节点", resolve("proxy"))
        assertEquals("日本节点", resolve("g-7"))
        assertEquals("日本节点", resolve("c-12-7"))
        // 节点已删查不到名字：原样显 tag，不假装成别的出口。
        assertEquals("g-404", resolve("g-404"))
        // selector 成员 tag 本身就是节点名、分组 tag 原样显示。
        assertEquals("日本直连-1", resolve("日本直连-1"))
        assertEquals("group-花海云", resolve("group-花海云"))
        assertEquals("", resolve(""))
    }

    @Test
    fun labelsAndCurrentProfileAreLazy() {
        // 236 复核 L1：文案/当前节点 supplier 只在对应分支求值，
        // 逐行调用时不白读 getString/DataStore。
        var directReads = 0
        var blockReads = 0
        var currentReads = 0
        fun resolve(leaf: String) = resolveOutboundName(
            leaf,
            { directReads++; "直连" },
            { blockReads++; "拦截" },
            { currentReads++; 9L },
        ) { mapOf(7L to "日本节点", 9L to "当前节点")[it] }
        assertEquals("日本节点", resolve("g-7"))
        assertEquals("", resolve(""))
        assertEquals(0, directReads)
        assertEquals(0, blockReads)
        assertEquals(0, currentReads)
        assertEquals("直连", resolve("bypass"))
        assertEquals(1, directReads)
        assertEquals(0, blockReads)
        assertEquals(0, currentReads)
        assertEquals("当前节点", resolve("proxy"))
        assertEquals(1, currentReads)
        assertEquals(0, blockReads)
    }

    @Test
    fun nonIdTags() {
        assertNull(outboundTagProfileId("proxy"))
        assertNull(outboundTagProfileId("bypass"))
        assertNull(outboundTagProfileId("block"))
        assertNull(outboundTagProfileId("group-花海云"))
        // selector 模式成员 tag 就是节点名，可能带 -1 去重后缀，不能误认成 id。
        assertNull(outboundTagProfileId("日本直连-1"))
        assertNull(outboundTagProfileId(""))
    }
}
