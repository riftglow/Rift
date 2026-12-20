package light.rift.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 服务诊断真判定（239）：判不了报 UNKNOWN，绝不宽松报绿。 */
class StreamingUnlockJudgeTest {

    @Test
    fun traceLocAvailableAndBlocked() {
        val ok = StreamingUnlock.judgeTrace(200, "fl=1\nloc=US\ntls=TLSv1.3\n")
        assertEquals(StreamingUnlock.State.AVAILABLE, ok.first)
        assertEquals("US", ok.second)
        val blocked = StreamingUnlock.judgeTrace(200, "loc=HK\n")
        assertEquals(StreamingUnlock.State.RESTRICTED, blocked.first)
        assertEquals("HK", blocked.second)
    }

    @Test
    fun traceWithoutLocIsUnknownNotGreen() {
        assertEquals(
            StreamingUnlock.State.UNKNOWN,
            StreamingUnlock.judgeTrace(200, "fl=1\n").first,
        )
        // 403 可能是人机校验，不是地区结论。
        assertEquals(
            StreamingUnlock.State.UNKNOWN,
            StreamingUnlock.judgeTrace(403, "").first,
        )
        assertEquals(
            StreamingUnlock.State.UNAVAILABLE,
            StreamingUnlock.judgeTrace(503, "").first,
        )
    }

    @Test
    fun geminiMarkerRequired() {
        val ok = StreamingUnlock.judgeGemini(200, """x,2,1,200,"USA",y""")
        assertEquals(StreamingUnlock.State.AVAILABLE, ok.first)
        assertEquals("USA", ok.second)
        assertEquals(
            StreamingUnlock.State.RESTRICTED,
            StreamingUnlock.judgeGemini(200, """x,2,1,200,"CHN",y""").first,
        )
        // 扫不到标记默认可用是 OwnBox 的误报源，这里必须无法判断。
        assertEquals(
            StreamingUnlock.State.UNKNOWN,
            StreamingUnlock.judgeGemini(200, "<html></html>").first,
        )
    }

    @Test
    fun youTubeCountryCode() {
        val ok = StreamingUnlock.judgeYouTube(200, """{"countryCode":"JP"}""")
        assertEquals(StreamingUnlock.State.AVAILABLE, ok.first)
        assertEquals("JP", ok.second)
        assertEquals(
            StreamingUnlock.State.RESTRICTED,
            StreamingUnlock.judgeYouTube(
                200, "Premium is not available in your country/region"
            ).first,
        )
        assertEquals(
            StreamingUnlock.State.UNKNOWN,
            StreamingUnlock.judgeYouTube(200, "<html></html>").first,
        )
    }

    @Test
    fun netflixTitleProbes() {
        // 主探片名页 200 无受限特征：片库可达。
        assertEquals(
            StreamingUnlock.State.AVAILABLE,
            StreamingUnlock.judgeNetflix(200, "<html>netflix title</html>", null, null).first,
        )
        // 主探 404、复核 200：仍可达（片子地区库差异）。
        assertEquals(
            StreamingUnlock.State.AVAILABLE,
            StreamingUnlock.judgeNetflix(404, "", 200, "<html>netflix title</html>").first,
        )
        // 两片都 404：片库受限。
        assertEquals(
            StreamingUnlock.State.RESTRICTED,
            StreamingUnlock.judgeNetflix(404, "", 404, "").first,
        )
        // 403 是 IP 被判代理/地区不支持，OwnBox 有响应就报绿是误报。
        assertEquals(
            StreamingUnlock.State.RESTRICTED,
            StreamingUnlock.judgeNetflix(403, "<html>blocked</html>", 403, "").first,
        )
        // 200 带受限文案不是片库。
        assertEquals(
            StreamingUnlock.State.RESTRICTED,
            StreamingUnlock.judgeNetflix(
                200, "Sorry, this title is not available in your country.", null, null
            ).first,
        )
        assertEquals(
            StreamingUnlock.State.UNKNOWN,
            StreamingUnlock.judgeNetflix(429, "", null, null).first,
        )
        // 一片 404 一片 500：证据不足。
        assertEquals(
            StreamingUnlock.State.UNKNOWN,
            StreamingUnlock.judgeNetflix(404, "", 500, "").first,
        )
        assertEquals(
            StreamingUnlock.State.UNAVAILABLE,
            StreamingUnlock.judgeNetflix(500, "", 503, "").first,
        )
        // 地区取第三片重定向后缀。
        assertEquals(
            "US",
            StreamingUnlock.parseNetflixRegion(
                "https://www.netflix.com/title/80018499-us"
            ),
        )
        assertNull(StreamingUnlock.parseNetflixRegion(null))
        assertNull(
            StreamingUnlock.parseNetflixRegion("https://www.netflix.com/title/80018499")
        )
        // 302 跳登录页不是片库可达；跳片名页地区变体才是。
        assertEquals(
            StreamingUnlock.State.UNKNOWN,
            StreamingUnlock.judgeNetflix(
                302, "", null, null, "https://www.netflix.com/login", null
            ).first,
        )
        assertEquals(
            StreamingUnlock.State.AVAILABLE,
            StreamingUnlock.judgeNetflix(
                301, "", null, null,
                "https://www.netflix.com/title/81280792-us", null
            ).first,
        )
    }

    @Test
    fun disneyLandingGate() {
        // 不支持地区重定向到 unavailable。
        assertEquals(
            StreamingUnlock.State.RESTRICTED,
            StreamingUnlock.judgeDisney(
                302, "", "https://www.disneyplus.com/welcome/unavailable"
            ).first,
        )
        // 重定向到语言区：可用 + 地区。
        val locale = StreamingUnlock.judgeDisney(
            302, "", "https://www.disneyplus.com/ja-jp/home"
        )
        assertEquals(StreamingUnlock.State.AVAILABLE, locale.first)
        assertEquals("JP", locale.second)
        // 无语言区信息的重定向不下结论。
        assertEquals(
            StreamingUnlock.State.UNKNOWN,
            StreamingUnlock.judgeDisney(
                302, "", "https://www.disneyplus.com/home"
            ).first,
        )
        // 落地 200：地区门已过。
        assertEquals(
            StreamingUnlock.State.AVAILABLE,
            StreamingUnlock.judgeDisney(200, "<html>disneyplus</html>", null).first,
        )
        // 200 带不支持标记判受限。
        assertEquals(
            StreamingUnlock.State.RESTRICTED,
            StreamingUnlock.judgeDisney(
                200, """{"inSupportedLocation":false}""", null
            ).first,
        )
        assertEquals(
            StreamingUnlock.State.RESTRICTED,
            StreamingUnlock.judgeDisney(403, "", null).first,
        )
        assertEquals(
            StreamingUnlock.State.UNKNOWN,
            StreamingUnlock.judgeDisney(429, "", null).first,
        )
        assertEquals(
            StreamingUnlock.State.UNAVAILABLE,
            StreamingUnlock.judgeDisney(500, "", null).first,
        )
        // plain 200 无正面标记（挑战插页也常是 200）：无法判断。
        assertEquals(
            StreamingUnlock.State.UNKNOWN,
            StreamingUnlock.judgeDisney(200, "<html>please wait</html>", null).first,
        )
    }

    @Test
    fun spotifyAndGeneric() {
        assertEquals(
            StreamingUnlock.State.AVAILABLE,
            StreamingUnlock.judgeSpotify(200, "<html>spotify music</html>").first,
        )
        assertEquals(
            StreamingUnlock.State.RESTRICTED,
            StreamingUnlock.judgeSpotify(
                200, "Spotify is not available in your country"
            ).first,
        )
        // isServiceRestricted:false 不是受限。
        assertEquals(
            StreamingUnlock.State.AVAILABLE,
            StreamingUnlock.judgeSpotify(
                200, """{"isServiceRestricted":false}"""
            ).first,
        )
        assertEquals(
            StreamingUnlock.State.RESTRICTED,
            StreamingUnlock.judgeSpotify(
                200, """{"isServiceRestricted":true}"""
            ).first,
        )
        assertEquals(
            StreamingUnlock.State.AVAILABLE,
            StreamingUnlock.judgeGeneric(204).first,
        )
        assertEquals(
            StreamingUnlock.State.RESTRICTED,
            StreamingUnlock.judgeGeneric(451).first,
        )
        assertEquals(
            StreamingUnlock.State.UNAVAILABLE,
            StreamingUnlock.judgeGeneric(502).first,
        )
    }

    @Test
    fun redirectResolution() {
        // YouTube /premium 的 302：绝对与相对 Location 都要能跟。
        assertEquals(
            "https://www.youtube.com/premium?hl=en&x=1",
            StreamingUnlock.resolveRedirect(
                "https://www.youtube.com/premium?hl=en",
                "https://www.youtube.com/premium?hl=en&x=1",
            ),
        )
        assertEquals(
            "https://gemini.google.com/app",
            StreamingUnlock.resolveRedirect("https://gemini.google.com/", "/app"),
        )
        // 只跟 https；无 Location 不跟。
        assertNull(
            StreamingUnlock.resolveRedirect(
                "https://www.youtube.com/premium", "http://www.youtube.com/premium"
            )
        )
        assertNull(StreamingUnlock.resolveRedirect("https://x.com/", null))
        assertNull(StreamingUnlock.resolveRedirect("https://x.com/", "  "))
    }

    @Test
    fun geminiMarkerWhitespaceVariant() {
        val ok = StreamingUnlock.judgeGemini(200, """x, 2, 1, 200, "JPN",y""")
        assertEquals(StreamingUnlock.State.AVAILABLE, ok.first)
        assertEquals("JPN", ok.second)
    }

    @Test
    fun emptyOrTruncatedBodyNotGreen() {
        // 空 200 无正面标记：Netflix/Spotify 都不报绿（247 H5）。
        assertEquals(
            StreamingUnlock.State.UNKNOWN,
            StreamingUnlock.judgeNetflix(200, "", null, null).first,
        )
        assertEquals(
            StreamingUnlock.State.UNKNOWN,
            StreamingUnlock.judgeSpotify(200, "").first,
        )
        assertEquals(
            StreamingUnlock.State.UNKNOWN,
            StreamingUnlock.judgeSpotify(200, "<html>please wait</html>").first,
        )
        // 截断 body：Netflix 即使带标记也不报可用。
        assertEquals(
            StreamingUnlock.State.UNKNOWN,
            StreamingUnlock.judgeNetflix(
                200, "<html>netflix", null, null, null, null,
                firstComplete = false,
            ).first,
        )
        // 截断但受限实锤已在手：保留受限结论。
        assertEquals(
            StreamingUnlock.State.RESTRICTED,
            StreamingUnlock.judgeNetflix(
                200, "not available in your country", null, null,
                null, null, firstComplete = false,
            ).first,
        )
        // judge 入口截断：靠无文案报可用的降 UNKNOWN，
        // 带地区正面标记的保留。
        assertEquals(
            StreamingUnlock.State.UNKNOWN,
            StreamingUnlock.judge(
                StreamingUnlock.Kind.SPOTIFY, 200, "<html>spotify</html>",
                null, complete = false,
            ).first,
        )
        assertEquals(
            StreamingUnlock.State.AVAILABLE,
            StreamingUnlock.judge(
                StreamingUnlock.Kind.TRACE, 200, "loc=US\n",
                null, complete = false,
            ).first,
        )
    }
}
