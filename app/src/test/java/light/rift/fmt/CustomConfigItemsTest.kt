package light.rift.fmt

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 自定义配置常用项模型单测（2026-12-21 夜批①）：子树写入/
 * 删除、未知字段保留、怪形状置灰判定、hosts/TUN 补丁形状。
 */
class CustomConfigItemsTest {

    private fun doc(text: String = ""): CustomConfigDocument =
        CustomConfigItems.parse(text)!!

    private fun <T> CustomConfigItems.ItemState<T>.value(): T =
        (this as CustomConfigItems.ItemState.Value).value

    private fun CustomConfigItems.ItemState<*>.isCustomized(): Boolean =
        this is CustomConfigItems.ItemState.Customized

    @Test
    fun parse_blankIsEmpty_invalidIsNull() {
        assertTrue(doc("").isEmpty())
        assertTrue(doc("  \n ").isEmpty())
        assertNull(CustomConfigItems.parse("{not json"))
        assertNull(CustomConfigItems.parse("[1,2]"))
        assertEquals("", doc("").toJsonText())
    }

    @Test
    fun unknownFields_preservedThroughWritesAndDeletes() {
        val d = doc(
            """{"route":{"final":"direct"},"my_custom":{"a":1},
               "dns":{"strategy":"ipv4_only"}}"""
        )
        d.setDnsCacheMode(CustomConfigItems.DnsCacheMode.OFF)
        d.setLogTimestamp(true)
        d.setStoreFakeIp(false)
        var root = JSONObject(d.toJsonText())
        assertEquals("direct", root.getJSONObject("route").getString("final"))
        assertEquals(1, root.getJSONObject("my_custom").getInt("a"))
        assertEquals("ipv4_only", root.getJSONObject("dns").getString("strategy"))

        d.setDnsCacheMode(CustomConfigItems.DnsCacheMode.DEFAULT)
        d.setLogTimestamp(false)
        d.setStoreFakeIp(true)
        root = JSONObject(d.toJsonText())
        // 自己写的键删干净、空壳剪掉，未知字段原样。
        assertEquals("ipv4_only", root.getJSONObject("dns").getString("strategy"))
        assertTrue(!root.has("log"))
        assertTrue(!root.has("experimental"))
        assertEquals("direct", root.getJSONObject("route").getString("final"))
    }

    @Test
    fun hosts_writeReadDelete() {
        val d = doc("""{"dns":{"+servers":[{"type":"udp","tag":"mine","server":"1.1.1.1"}]}}""")
        d.setHosts(
            listOf(
                CustomConfigItems.HostEntry("nas.lan", listOf("192.168.1.10")),
                CustomConfigItems.HostEntry("example.com", listOf("1.2.3.4", "::1")),
            )
        )
        val entries = d.hosts().value()
        assertEquals(2, entries.size)
        assertEquals("example.com", entries[0].domain)
        assertEquals(listOf("1.2.3.4", "::1"), entries[0].ips)
        // 手写条目保留，hosts 条目在最前（规则先命中）。
        val servers = JSONObject(d.toJsonText()).getJSONObject("dns").getJSONArray("+servers")
        assertEquals(CustomConfigItems.HOSTS_TAG, servers.getJSONObject(0).getString("tag"))
        assertEquals("mine", servers.getJSONObject(1).getString("tag"))

        d.setHosts(emptyList())
        assertEquals(emptyList<CustomConfigItems.HostEntry>(), d.hosts().value())
        val dns = JSONObject(d.toJsonText()).getJSONObject("dns")
        assertTrue(!dns.has("+rules"))
        assertEquals(1, dns.getJSONArray("+servers").length())
    }

    @Test
    fun hosts_weirdShapesCustomized() {
        // 保留 tag 在整表替换 servers 里
        assertTrue(
            doc("""{"dns":{"servers":[{"type":"hosts","tag":"dns-hosts-rift","predefined":{}}]}}""")
                .hosts().isCustomized()
        )
        // 只有服务器没有规则
        assertTrue(
            doc(
                """{"dns":{"+servers":[{"type":"hosts","tag":"dns-hosts-rift",
                   "predefined":{"a.com":["1.1.1.1"]}}]}}"""
            ).hosts().isCustomized()
        )
        // 规则域名与 predefined 对不上
        assertTrue(
            doc(
                """{"dns":{"+servers":[{"type":"hosts","tag":"dns-hosts-rift",
                   "predefined":{"a.com":["1.1.1.1"]}}],
                   "+rules":[{"domain":["b.com"],"server":"dns-hosts-rift"}]}}"""
            ).hosts().isCustomized()
        )
        // predefined 里 IP 不合法
        assertTrue(
            doc(
                """{"dns":{"+servers":[{"type":"hosts","tag":"dns-hosts-rift",
                   "predefined":{"a.com":["999.1.1.1"]}}],
                   "+rules":[{"domain":["a.com"],"server":"dns-hosts-rift"}]}}"""
            ).hosts().isCustomized()
        )
        // dns 本身不是对象
        assertTrue(doc("""{"dns":"x"}""").hosts().isCustomized())
        assertTrue(doc("""{"dns":"x"}""").dnsCacheMode().isCustomized())
    }

    @Test
    fun dnsCacheMode_roundTripAndWeird() {
        val d = doc()
        assertEquals(CustomConfigItems.DnsCacheMode.DEFAULT, d.dnsCacheMode().value())
        d.setDnsCacheMode(CustomConfigItems.DnsCacheMode.OFF)
        assertEquals(CustomConfigItems.DnsCacheMode.OFF, d.dnsCacheMode().value())
        var dns = JSONObject(d.toJsonText()).getJSONObject("dns")
        assertEquals(true, dns.getBoolean("disable_cache"))
        assertEquals(false, dns.getBoolean("independent_cache"))
        d.setDnsCacheMode(CustomConfigItems.DnsCacheMode.INDEPENDENT)
        assertEquals(CustomConfigItems.DnsCacheMode.INDEPENDENT, d.dnsCacheMode().value())
        dns = JSONObject(d.toJsonText()).getJSONObject("dns")
        assertTrue(!dns.has("disable_cache"))
        d.setDnsCacheMode(CustomConfigItems.DnsCacheMode.DEFAULT)
        assertTrue(d.isEmpty())
        // 两键同 true 是矛盾形状；非 bool 也是怪形状。
        assertTrue(
            doc("""{"dns":{"disable_cache":true,"independent_cache":true}}""")
                .dnsCacheMode().isCustomized()
        )
        assertTrue(doc("""{"dns":{"disable_cache":"yes"}}""").dnsCacheMode().isCustomized())
    }

    @Test
    fun dnsCapacityAndSubnet_roundTripAndWeird() {
        val d = doc()
        assertNull(d.dnsCacheCapacity().value())
        assertNull(d.dnsClientSubnet().value())
        d.setDnsCacheCapacity(4096)
        d.setDnsClientSubnet("203.0.113.0/24")
        assertEquals(4096, d.dnsCacheCapacity().value())
        assertEquals("203.0.113.0/24", d.dnsClientSubnet().value())
        d.setDnsCacheCapacity(null)
        d.setDnsClientSubnet(null)
        assertTrue(d.isEmpty())
        assertTrue(doc("""{"dns":{"cache_capacity":"big"}}""").dnsCacheCapacity().isCustomized())
        assertTrue(doc("""{"dns":{"cache_capacity":-1}}""").dnsCacheCapacity().isCustomized())
        assertTrue(doc("""{"dns":{"client_subnet":"not-an-ip"}}""").dnsClientSubnet().isCustomized())
    }

    @Test
    fun tunPatch_writeReadDeleteAndPrune() {
        val d = doc("""{"+inbounds":[{"type":"socks","tag":"extra-in","listen_port":1080}]}""")
        d.setTunExcludeAddress(listOf("192.168.0.0/16", "fd00::/8"))
        d.setTunUdpTimeoutSeconds(300)
        d.setTunStrictRoute(true)
        assertEquals(listOf("192.168.0.0/16", "fd00::/8"), d.tunExcludeAddress().value())
        assertEquals(300, d.tunUdpTimeoutSeconds().value())
        assertEquals(true, d.tunStrictRoute().value())
        // 手写条目保留，补丁条目在前。
        val inbounds = JSONObject(d.toJsonText()).getJSONArray("+inbounds")
        assertEquals("tun-in", inbounds.getJSONObject(0).getString("tag"))
        assertEquals("extra-in", inbounds.getJSONObject(1).getString("tag"))

        d.setTunExcludeAddress(emptyList())
        d.setTunUdpTimeoutSeconds(null)
        d.setTunStrictRoute(false)
        // 补丁条目只剩 type/tag 时整条摘掉，手写条目不动。
        val after = JSONObject(d.toJsonText()).getJSONArray("+inbounds")
        assertEquals(1, after.length())
        assertEquals("extra-in", after.getJSONObject(0).getString("tag"))

        // 主机位写入时规范化到网络地址。
        d.setTunExcludeAddress(listOf("192.168.1.77/24"))
        assertEquals(listOf("192.168.1.0/24"), d.tunExcludeAddress().value())
    }

    @Test
    fun tunPatch_weirdShapesCustomized() {
        // inbounds 整表替换在场
        val replaced = doc("""{"inbounds":[{"type":"tun","tag":"tun-in"}]}""")
        assertTrue(replaced.tunExcludeAddress().isCustomized())
        assertTrue(replaced.tunStrictRoute().isCustomized())
        // 但平台层生效值能从整表里读到排除网段。
        val replacedExclude = doc(
            """{"inbounds":[{"type":"tun","tag":"tun-in",
               "route_exclude_address":["10.0.0.0/8"]}]}"""
        )
        assertEquals(listOf("10.0.0.0/8"), replacedExclude.effectiveTunExcludeAddress())
        // +inbounds 非列表 / 条目非对象 / tun-in 重复 / type 不对
        assertTrue(doc("""{"+inbounds":{}}""").tunExcludeAddress().isCustomized())
        assertTrue(doc("""{"+inbounds":["x"]}""").tunExcludeAddress().isCustomized())
        assertTrue(
            doc("""{"+inbounds":[{"tag":"tun-in"},{"tag":"tun-in"}]}""")
                .tunExcludeAddress().isCustomized()
        )
        assertTrue(
            doc("""{"+inbounds":[{"type":"mixed","tag":"tun-in"}]}""")
                .tunExcludeAddress().isCustomized()
        )
        // 排除网段里混了非法 CIDR
        assertTrue(
            doc("""{"+inbounds":[{"type":"tun","tag":"tun-in",
                   "route_exclude_address":["10.0.0.0/33"]}]}""")
                .tunExcludeAddress().isCustomized()
        )
        // udp_timeout 认不出
        assertTrue(
            doc("""{"+inbounds":[{"type":"tun","tag":"tun-in","udp_timeout":"soon"}]}""")
                .tunUdpTimeoutSeconds().isCustomized()
        )
        // duration 复合写法可读
        assertEquals(
            90,
            doc("""{"+inbounds":[{"type":"tun","tag":"tun-in","udp_timeout":"1m30s"}]}""")
                .tunUdpTimeoutSeconds().value(),
        )
    }

    @Test
    fun storeToggles_defaultOnAndWeird() {
        val d = doc()
        assertEquals(true, d.storeFakeIp().value())
        assertEquals(true, d.storeDns().value())
        d.setStoreFakeIp(false)
        d.setStoreDns(false)
        assertEquals(false, d.storeFakeIp().value())
        assertEquals(false, d.storeDns().value())
        val cacheFile = JSONObject(d.toJsonText())
            .getJSONObject("experimental").getJSONObject("cache_file")
        assertEquals(false, cacheFile.getBoolean("store_fakeip"))
        assertEquals(false, cacheFile.getBoolean("store_dns"))
        d.setStoreFakeIp(true)
        d.setStoreDns(true)
        assertTrue(d.isEmpty())
        // 手写旧字段 store_rdrc：保存 DNS 一项置灰，不打架。
        assertTrue(
            doc("""{"experimental":{"cache_file":{"store_rdrc":true}}}""")
                .storeDns().isCustomized()
        )
        // cache_file 被关掉：两项都置灰。
        val disabled = doc("""{"experimental":{"cache_file":{"enabled":false}}}""")
        assertTrue(disabled.storeFakeIp().isCustomized())
        assertTrue(disabled.storeDns().isCustomized())
    }

    @Test
    fun ntp_roundTripAndWeird() {
        val d = doc()
        assertNull(d.ntp().value())
        d.setNtp(CustomConfigItems.NtpConfig("time.apple.com", null, 30, true))
        assertEquals(
            CustomConfigItems.NtpConfig("time.apple.com", null, 30, true),
            d.ntp().value(),
        )
        d.setNtp(CustomConfigItems.NtpConfig("pool.ntp.org", 8123, null, false))
        assertEquals(
            CustomConfigItems.NtpConfig("pool.ntp.org", 8123, null, false),
            d.ntp().value(),
        )
        d.setNtp(null)
        assertTrue(d.isEmpty())
        assertTrue(doc("""{"ntp":{"enabled":true}}""").ntp().isCustomized())
        assertTrue(doc("""{"ntp":"x"}""").ntp().isCustomized())
        assertTrue(
            doc("""{"ntp":{"server":"a.com","server_port":99999}}""").ntp().isCustomized()
        )
    }

    @Test
    fun logTimestamp_roundTripAndWeird() {
        val d = doc("""{"log":{"level":"debug"}}""")
        assertEquals(false, d.logTimestamp().value())
        d.setLogTimestamp(true)
        assertEquals(true, d.logTimestamp().value())
        d.setLogTimestamp(false)
        // 手写的 level 保留。
        assertEquals(
            "debug",
            JSONObject(d.toJsonText()).getJSONObject("log").getString("level"),
        )
        assertTrue(doc("""{"log":{"timestamp":1}}""").logTimestamp().isCustomized())
    }

    @Test
    fun hosts_wholeTableServersOrRulesCustomized() {
        // 整表 servers/rules 在场：hosts 补丁可能被整表盖掉，
        // 整项置灰，不显示假设置；写路径也不往里写。
        assertTrue(
            doc("""{"dns":{"servers":[{"type":"udp","tag":"mine","server":"1.1.1.1"}]}}""")
                .hosts().isCustomized()
        )
        assertTrue(
            doc("""{"dns":{"rules":[{"domain":["a.com"],"server":"dns-remote"}]}}""")
                .hosts().isCustomized()
        )
        val d = doc("""{"dns":{"servers":[{"type":"udp","tag":"mine","server":"1.1.1.1"}]}}""")
        d.setHosts(listOf(CustomConfigItems.HostEntry("nas.lan", listOf("192.168.1.10"))))
        assertTrue(!JSONObject(d.toJsonText()).getJSONObject("dns").has("+servers"))
    }

    @Test
    fun ntp_clearKeepsUnknownFields() {
        // 清空只删已知四键，手写未知字段保留；剩未知字段时
        // ntp() 置灰明示，不假装已清空。
        val d = doc(
            """{"ntp":{"enabled":true,"server":"time.example.com",
               "server_port":123,"interval":"30m","detour":"proxy"}}"""
        )
        d.setNtp(null)
        val ntp = JSONObject(d.toJsonText()).getJSONObject("ntp")
        assertEquals("proxy", ntp.getString("detour"))
        assertTrue(!ntp.has("server"))
        assertTrue(d.ntp().isCustomized())
        // 没有未知字段时清空整段剪掉。
        val plain = doc("""{"ntp":{"enabled":true,"server":"time.example.com"}}""")
        plain.setNtp(null)
        assertTrue(plain.isEmpty())
    }

    @Test
    fun strictJson_duplicateKeysAndTrailingGarbageRejected() {
        assertNull(CustomConfigItems.strictJsonError("""{"a":1,"b":[true,null,"x"]}"""))
        assertNull(CustomConfigItems.strictJsonError("""{"a":{"b":1},"c":[{"b":2}]}"""))
        // 重复键（含嵌套、\u 转义同键）拦截。
        assertTrue(CustomConfigItems.strictJsonError("""{"a":1,"a":2}""") != null)
        assertTrue(CustomConfigItems.strictJsonError("""{"a":{"b":1,"b":2}}""") != null)
        assertTrue(CustomConfigItems.strictJsonError("{\"a\":1,\"\\u0061\":2}") != null)
        // 尾随垃圾拦截，尾随空白放行。
        assertTrue(CustomConfigItems.strictJsonError("""{"a":1} garbage""") != null)
        assertTrue(CustomConfigItems.strictJsonError("""{"a":1}{"b":2}""") != null)
        assertNull(CustomConfigItems.strictJsonError("{\"a\":1}  \n"))
        // 字符串里的重复样文本不误判；非法数字/转义拦截。
        assertNull(CustomConfigItems.strictJsonError("""{"a":"\"a\":1,\"a\":2"}"""))
        assertTrue(CustomConfigItems.strictJsonError("""{"a":01}""") != null)
        assertTrue(CustomConfigItems.strictJsonError("""{"a":"\x"}""") != null)
        // parse 同口径：重复键文档不进常用项。
        assertNull(CustomConfigItems.parse("""{"a":1,"a":2}"""))
        assertNull(CustomConfigItems.parse("""{"a":1} tail"""))
    }

    @Test
    fun validators() {
        assertTrue(CustomConfigItems.isValidIp("192.168.1.1"))
        assertTrue(CustomConfigItems.isValidIp("::1"))
        assertTrue(CustomConfigItems.isValidIp("fd00::1"))
        assertTrue(!CustomConfigItems.isValidIp("256.1.1.1"))
        assertTrue(!CustomConfigItems.isValidIp("01.2.3.4"))
        assertTrue(!CustomConfigItems.isValidIp("example.com"))
        assertTrue(CustomConfigItems.isValidCidr("10.0.0.0/8"))
        assertTrue(CustomConfigItems.isValidCidr("::/0"))
        assertTrue(!CustomConfigItems.isValidCidr("10.0.0.0/33"))
        assertTrue(!CustomConfigItems.isValidCidr("10.0.0.1"))
        assertTrue(CustomConfigItems.isValidCidr("10.0.0.1", allowBareIp = true))
        assertTrue(CustomConfigItems.isValidDomain("nas.lan"))
        assertTrue(CustomConfigItems.isValidDomain("_dmarc.example.com"))
        assertTrue(!CustomConfigItems.isValidDomain("-bad.com"))
        assertTrue(!CustomConfigItems.isValidDomain("1.2.3.4"))
        assertTrue(!CustomConfigItems.isValidDomain(""))
    }
}
