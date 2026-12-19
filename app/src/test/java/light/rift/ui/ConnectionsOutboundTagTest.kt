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
