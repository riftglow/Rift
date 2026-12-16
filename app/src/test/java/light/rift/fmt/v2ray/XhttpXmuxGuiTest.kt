package light.rift.fmt.v2ray

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * xmux 图形化填空（201 第 3 批）：两个填空写回 xhttpExtra 的合并规则。
 * 核心默认值只在整个 xmux 为空时给，填任一项须补轮换默认值，
 * 只填保活另补 max_concurrency "1"；已有字段原样保留只改两键。
 */
class XhttpXmuxGuiTest {

    private fun xmuxOf(extra: String?): JSONObject =
        JSONObject(extra!!).getJSONObject("xmux")

    @Test
    fun onlyKeepAlive_supplementsConcurrencyAndRotationDefaults() {
        val xmux = xmuxOf(XhttpExtraConverter.applyXmuxGui("", "", "30"))
        assertEquals("1", xmux.getString("max_concurrency"))
        assertEquals(30, xmux.getInt("h_keep_alive_period"))
        assertEquals("600-900", xmux.getString("h_max_request_times"))
        assertEquals("1800-3000", xmux.getString("h_max_reusable_secs"))
    }

    @Test
    fun onlyConcurrency_supplementsRotationDefaults() {
        val xmux = xmuxOf(XhttpExtraConverter.applyXmuxGui("", "16-32", ""))
        assertEquals("16-32", xmux.getString("max_concurrency"))
        assertFalse(xmux.has("h_keep_alive_period"))
        assertEquals("600-900", xmux.getString("h_max_request_times"))
        assertEquals("1800-3000", xmux.getString("h_max_reusable_secs"))
    }

    @Test
    fun bothFilled_noExtraConcurrencyDefault() {
        val xmux = xmuxOf(XhttpExtraConverter.applyXmuxGui("", "8", "0"))
        assertEquals("8", xmux.getString("max_concurrency"))
        assertEquals(0, xmux.getInt("h_keep_alive_period"))
        assertEquals("600-900", xmux.getString("h_max_request_times"))
    }

    @Test
    fun existingXmuxFields_preservedAndDefaultsNotOverwritten() {
        val extra = """{"x_padding_bytes":"100-1000","xmux":{"c_max_reuse_times":"10-20","h_max_request_times":"100-200","h_keep_alive_period":15}}"""
        val root = JSONObject(XhttpExtraConverter.applyXmuxGui(extra, "4-8", "45")!!)
        assertEquals("100-1000", root.getString("x_padding_bytes"))
        val xmux = root.getJSONObject("xmux")
        assertEquals("10-20", xmux.getString("c_max_reuse_times"))
        // 已有轮换值不被默认值盖掉，缺的那项才补。
        assertEquals("100-200", xmux.getString("h_max_request_times"))
        assertEquals("1800-3000", xmux.getString("h_max_reusable_secs"))
        assertEquals("4-8", xmux.getString("max_concurrency"))
        assertEquals(45, xmux.getInt("h_keep_alive_period"))
    }

    @Test
    fun clearingBoth_removesXmuxAndRestoresEmptyExtra() {
        val extra = """{"xmux":{"max_concurrency":"16-32","h_keep_alive_period":30,"h_max_request_times":"600-900"}}"""
        // 轮换项还在，xmux 不删；只删两键。
        val xmux = xmuxOf(XhttpExtraConverter.applyXmuxGui(extra, "", ""))
        assertFalse(xmux.has("max_concurrency"))
        assertFalse(xmux.has("h_keep_alive_period"))
        assertEquals("600-900", xmux.getString("h_max_request_times"))

        val only = """{"xmux":{"max_concurrency":"16-32","h_keep_alive_period":30}}"""
        assertEquals("", XhttpExtraConverter.applyXmuxGui(only, "", ""))
    }

    @Test
    fun clearingConcurrency_keepAliveRemains_doesNotReAddDefault() {
        // 留空=不写该项：用户明确清空已有并发，不许补回 "1"。
        val extra = """{"xmux":{"max_concurrency":"16-32","h_keep_alive_period":30}}"""
        val xmux = xmuxOf(XhttpExtraConverter.applyXmuxGui(extra, "", "30"))
        assertFalse(xmux.has("max_concurrency"))
        assertEquals(30, xmux.getInt("h_keep_alive_period"))
    }

    @Test
    fun maxConnectionsPresent_keepAliveDoesNotSupplementConcurrency() {
        // 补 max_concurrency 会与 max_connections 互斥、核心报错，不补。
        val extra = """{"xmux":{"max_connections":"4-8"}}"""
        val xmux = xmuxOf(XhttpExtraConverter.applyXmuxGui(extra, "", "30"))
        assertEquals("4-8", xmux.getString("max_connections"))
        assertFalse(xmux.has("max_concurrency"))
        assertEquals(30, xmux.getInt("h_keep_alive_period"))
        assertEquals("600-900", xmux.getString("h_max_request_times"))
    }

    @Test
    fun camelCaseXmux_writesBackCamelCase() {
        val extra = """{"xmux":{"cMaxReuseTimes":"10-20"}}"""
        val xmux = xmuxOf(XhttpExtraConverter.applyXmuxGui(extra, "", "30"))
        assertEquals("10-20", xmux.getString("cMaxReuseTimes"))
        assertEquals("1", xmux.getString("maxConcurrency"))
        assertEquals(30, xmux.getInt("hKeepAlivePeriod"))
        assertEquals("600-900", xmux.getString("hMaxRequestTimes"))
        assertFalse(xmux.has("max_concurrency"))
    }

    @Test
    fun invalidInputOrExtra_returnsNull() {
        assertNull(XhttpExtraConverter.applyXmuxGui("", "0", ""))
        assertNull(XhttpExtraConverter.applyXmuxGui("", "32-16", ""))
        assertNull(XhttpExtraConverter.applyXmuxGui("", "abc", ""))
        assertNull(XhttpExtraConverter.applyXmuxGui("", "", "-1"))
        assertNull(XhttpExtraConverter.applyXmuxGui("", "", "1.5"))
        assertNull(XhttpExtraConverter.applyXmuxGui("not json", "8", ""))
        assertNull(XhttpExtraConverter.applyXmuxGui("""{"xmux":5}""", "8", ""))
    }

    @Test
    fun validation_acceptsSingleRangeAndBlank() {
        assertTrue(XhttpExtraConverter.isValidXmuxMaxConcurrency(""))
        assertTrue(XhttpExtraConverter.isValidXmuxMaxConcurrency("1"))
        assertTrue(XhttpExtraConverter.isValidXmuxMaxConcurrency("16-32"))
        assertTrue(XhttpExtraConverter.isValidXmuxMaxConcurrency("16 - 32"))
        assertFalse(XhttpExtraConverter.isValidXmuxMaxConcurrency("0"))
        assertFalse(XhttpExtraConverter.isValidXmuxMaxConcurrency("16-"))
        assertFalse(XhttpExtraConverter.isValidXmuxMaxConcurrency("-16"))
        assertFalse(XhttpExtraConverter.isValidXmuxMaxConcurrency("1-2-3"))
        assertFalse(XhttpExtraConverter.isValidXmuxMaxConcurrency("9999999999"))

        assertTrue(XhttpExtraConverter.isValidXmuxKeepAlivePeriod(""))
        assertTrue(XhttpExtraConverter.isValidXmuxKeepAlivePeriod("0"))
        assertTrue(XhttpExtraConverter.isValidXmuxKeepAlivePeriod("30"))
        assertFalse(XhttpExtraConverter.isValidXmuxKeepAlivePeriod("-1"))
        assertFalse(XhttpExtraConverter.isValidXmuxKeepAlivePeriod("30s"))
    }

    @Test
    fun readXmuxGui_readsValuesAndConflict() {
        val values = XhttpExtraConverter.readXmuxGui(
            """{"xmux":{"max_concurrency":"16-32","h_keep_alive_period":30,"max_connections":"4"}}"""
        )!!
        assertEquals("16-32", values.maxConcurrency)
        assertEquals("30", values.keepAlivePeriod)
        assertTrue(values.hasMaxConnections)

        // 数字写法与区间对象写法也读得出。
        val numeric = XhttpExtraConverter.readXmuxGui(
            """{"xmux":{"max_concurrency":{"from":2,"to":4}}}"""
        )!!
        assertEquals("2-4", numeric.maxConcurrency)
        assertFalse(numeric.hasMaxConnections)

        assertEquals("", XhttpExtraConverter.readXmuxGui("")!!.maxConcurrency)
        assertNull(XhttpExtraConverter.readXmuxGui("not json"))
        assertNull(XhttpExtraConverter.readXmuxGui("""{"xmux":5}"""))
    }

    @Test
    fun writtenExtra_roundTripsThroughRead() {
        val extra = XhttpExtraConverter.applyXmuxGui("", "16 - 32", "030")!!
        val values = XhttpExtraConverter.readXmuxGui(extra)!!
        assertEquals("16-32", values.maxConcurrency)
        assertEquals("30", values.keepAlivePeriod)
    }
}
