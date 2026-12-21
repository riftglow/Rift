package light.rift.database

import light.rift.fmt.AbstractBean
import light.rift.fmt.http.HttpBean
import light.rift.fmt.shadowsocks.ShadowsocksBean
import light.rift.fmt.socks.SOCKSBean
import light.rift.fmt.v2ray.VMessBean
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 201 第 2 批单测：旁路键容忍解析、镜像文本归一化、候选来源
 * 顺序、不安全口径（与列表徽标同一判定 insecureReason）。
 * DataStore 读写与更新切镜像是 Android 运行时路径，靠预览包
 * 真机验（主链接改坏看是否切镜像、开过滤看计数明示）。
 */
class SubscriptionExtrasTest {

    @Test
    fun mirrorsFrom_toleratesMissingAndBadEntries() {
        assertEquals(emptyList<String>(), SubscriptionExtras.mirrorsFrom(null))
        assertEquals(
            emptyList<String>(),
            SubscriptionExtras.mirrorsFrom(JSONObject())
        )
        assertEquals(
            emptyList<String>(),
            SubscriptionExtras.mirrorsFrom(
                JSONObject().put(SubscriptionExtras.KEY_MIRROR_LINKS, "oops")
            )
        )
        val extras = JSONObject().put(
            SubscriptionExtras.KEY_MIRROR_LINKS,
            JSONArray(listOf(" https://a.example/sub ", "", "https://a.example/sub", 42))
        )
        // 去空白、去空、去重；非字符串条目 optString 转串后保留
        // 由更新侧 candidateLinks 的 http(s) 过滤兜底。
        assertEquals(
            listOf("https://a.example/sub", "42"),
            SubscriptionExtras.mirrorsFrom(extras)
        )
    }

    @Test
    fun mirrorsFrom_capsAtMax() {
        val many = (1..20).map { "https://m$it.example/sub" }
        val extras = JSONObject().put(
            SubscriptionExtras.KEY_MIRROR_LINKS, JSONArray(many)
        )
        assertEquals(
            SubscriptionExtras.MAX_MIRRORS,
            SubscriptionExtras.mirrorsFrom(extras).size
        )
    }

    @Test
    fun filterUnsafeAndLastGood_defaults() {
        assertFalse(SubscriptionExtras.filterUnsafeFrom(null))
        assertEquals(-1, SubscriptionExtras.lastGoodSourceFrom(null))
        val extras = JSONObject()
            .put(SubscriptionExtras.KEY_FILTER_UNSAFE, true)
            .put(SubscriptionExtras.KEY_LAST_GOOD_SOURCE, 2)
        assertTrue(SubscriptionExtras.filterUnsafeFrom(extras))
        assertEquals(2, SubscriptionExtras.lastGoodSourceFrom(extras))
    }

    @Test
    fun parseMirrorText_normalizes() {
        val text = " https://a.example/sub \n\nhttps://b.example/sub\n" +
            "https://a.example/sub\nhttps://main.example/sub\n"
        assertEquals(
            listOf("https://a.example/sub", "https://b.example/sub"),
            SubscriptionExtras.parseMirrorText(text, "https://main.example/sub")
        )
        assertEquals(
            emptyList<String>(),
            SubscriptionExtras.parseMirrorText("  \n\n")
        )
    }

    @Test
    fun candidateLinks_mainFirstDedupHttpOnly() {
        assertEquals(
            listOf(
                "https://main.example/sub",
                "https://a.example/sub",
                "http://b.example/sub"
            ),
            SubscriptionExtras.candidateLinks(
                "https://main.example/sub",
                listOf(
                    "https://a.example/sub",
                    "https://main.example/sub",
                    "content://x/y",
                    "http://b.example/sub"
                )
            )
        )
        // 主链接非 http(s)（本地文件）时镜像也不启用，调用方回退原链接。
        assertEquals(
            emptyList<String>(),
            SubscriptionExtras.candidateLinks("content://x/y", listOf("ftp://z"))
        )
    }

    @Test
    fun candidateLinks_schemeCaseInsensitive() {
        // M7：HTTPS:// 主链接此前被静默跳过、只剩镜像，来源
        // 序号与校验头全错位。
        assertEquals(
            listOf("HTTPS://main.example/sub", "Http://mirror.example/sub"),
            SubscriptionExtras.candidateLinks(
                "HTTPS://main.example/sub",
                listOf("Http://mirror.example/sub")
            )
        )
    }

    @Test
    fun unsafe口径_matchesBadge判定() {
        // SOCKS 全算无加密
        assertEquals(
            AbstractBean.REASON_UNENCRYPTED, SOCKSBean().insecureReason()
        )
        // SS 明文 method
        assertEquals(
            AbstractBean.REASON_UNENCRYPTED,
            ShadowsocksBean().apply { method = "none" }.insecureReason()
        )
        assertNull(
            ShadowsocksBean().apply { method = "aes-256-gcm" }.insecureReason()
        )
        // VLESS 无 TLS 明文、带 TLS 安全；VMess 本身有加密不标
        assertEquals(
            AbstractBean.REASON_PLAINTEXT,
            VMessBean().apply { alterId = -1; security = "" }.insecureReason()
        )
        assertNull(
            VMessBean().apply { alterId = -1; security = "tls" }.insecureReason()
        )
        assertNull(VMessBean().apply { alterId = 0; security = "" }.insecureReason())
        // HTTP 明文、HTTPS 安全
        assertEquals(
            AbstractBean.REASON_PLAINTEXT,
            HttpBean().apply { security = "" }.insecureReason()
        )
        assertNull(HttpBean().apply { security = "tls" }.insecureReason())
    }

    // 250：服务商入口头解析与 scheme 校验
    @Test
    fun providerInfoFromHeaders_parsesValid() {
        val info = SubscriptionExtras.providerInfoFromHeaders(
            " https://panel.example.com/user ",
            "https://t.me/example_support",
            " Pro 月付 "
        )
        assertEquals("https://panel.example.com/user", info.webPageUrl)
        assertEquals("https://t.me/example_support", info.supportUrl)
        assertEquals("Pro 月付", info.planName)
        assertFalse(info.isEmpty)
    }

    @Test
    fun sanitizeProviderUrl_rejectsDangerousSchemes() {
        assertNull(SubscriptionExtras.sanitizeProviderUrl("intent://x#Intent;end"))
        assertNull(SubscriptionExtras.sanitizeProviderUrl("file:///etc/passwd"))
        assertNull(SubscriptionExtras.sanitizeProviderUrl("javascript:alert(1)"))
        assertNull(SubscriptionExtras.sanitizeProviderUrl("data:text/html,hi"))
        assertNull(SubscriptionExtras.sanitizeProviderUrl("//example.com/path"))
        assertNull(SubscriptionExtras.sanitizeProviderUrl("https://"))
        assertNull(SubscriptionExtras.sanitizeProviderUrl("https://exa mple.com"))
        assertNull(SubscriptionExtras.sanitizeProviderUrl(""))
        assertNull(SubscriptionExtras.sanitizeProviderUrl(null))
        assertEquals(
            "HTTP://example.com/a?b=c",
            SubscriptionExtras.sanitizeProviderUrl("HTTP://example.com/a?b=c")
        )
    }

    // M2：服务商头部分缺失时按字段合并，缺失保留旧值
    @Test
    fun providerUpdate_partialHeadersKeepOldValues() {
        val extras = JSONObject()
            .put(SubscriptionExtras.KEY_PROFILE_WEB_PAGE_URL, "https://old.example.com")
            .put(SubscriptionExtras.KEY_SUPPORT_URL, "https://t.me/old_support")
            .put(SubscriptionExtras.KEY_PLAN_NAME, "旧套餐")
        // 本次只带官网头：客服与套餐名保留
        SubscriptionExtras.applyProviderUpdate(
            extras,
            SubscriptionExtras.providerUpdateFromHeaders(
                "https://new.example.com", "", null
            )
        )
        val info = SubscriptionExtras.providerInfoFrom(extras)
        assertEquals("https://new.example.com", info.webPageUrl)
        assertEquals("https://t.me/old_support", info.supportUrl)
        assertEquals("旧套餐", info.planName)
    }

    @Test
    fun providerUpdate_invalidFieldRemovedOthersKept() {
        val extras = JSONObject()
            .put(SubscriptionExtras.KEY_PROFILE_WEB_PAGE_URL, "https://old.example.com")
            .put(SubscriptionExtras.KEY_SUPPORT_URL, "https://t.me/old_support")
            .put(SubscriptionExtras.KEY_PLAN_NAME, "旧套餐")
        // 客服头给了但不合法：只删客服，官网/套餐保留
        SubscriptionExtras.applyProviderUpdate(
            extras,
            SubscriptionExtras.providerUpdateFromHeaders(
                null, "intent://evil", "  "
            )
        )
        val info = SubscriptionExtras.providerInfoFrom(extras)
        assertEquals("https://old.example.com", info.webPageUrl)
        assertNull(info.supportUrl)
        assertEquals("旧套餐", info.planName)
    }

    @Test
    fun providerUpdate_allAbsentIsEmpty() {
        assertTrue(
            SubscriptionExtras.providerUpdateFromHeaders("", null, "  ").isEmpty
        )
    }

    @Test
    fun providerInfoFrom_toleratesBadExtras() {
        assertTrue(SubscriptionExtras.providerInfoFrom(null).isEmpty)
        val extras = JSONObject()
            .put(SubscriptionExtras.KEY_PROFILE_WEB_PAGE_URL, "intent://evil")
            .put(SubscriptionExtras.KEY_PLAN_NAME, "  ")
        assertTrue(SubscriptionExtras.providerInfoFrom(extras).isEmpty)
    }
}
