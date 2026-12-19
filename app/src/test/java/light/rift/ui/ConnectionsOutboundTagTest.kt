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
            leaf, "直连", "拦截", currentProfileId = 9L,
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
