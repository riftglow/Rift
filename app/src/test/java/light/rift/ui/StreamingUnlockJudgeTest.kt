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
    fun catalogNeverGreenOnPlain200() {
        // Netflix/Disney+ 200 无特征：片库测不出来，只能无法判断。
        assertEquals(
            StreamingUnlock.State.UNKNOWN,
            StreamingUnlock.judgeCatalog(200, "<html>watch</html>").first,
        )
        assertEquals(
            StreamingUnlock.State.RESTRICTED,
            StreamingUnlock.judgeCatalog(403, "").first,
        )
        assertEquals(
            StreamingUnlock.State.UNKNOWN,
            StreamingUnlock.judgeCatalog(429, "").first,
        )
        // 500 带特征串也不能判受限，状态码优先。
        assertEquals(
            StreamingUnlock.State.UNAVAILABLE,
            StreamingUnlock.judgeCatalog(
                500, "not available in your country"
            ).first,
        )
        assertEquals(
            StreamingUnlock.State.RESTRICTED,
            StreamingUnlock.judgeCatalog(
                200, "Sorry, this title is not available in your country."
            ).first,
        )
        assertEquals(
            StreamingUnlock.State.UNAVAILABLE,
            StreamingUnlock.judgeCatalog(500, "").first,
        )
    }

    @Test
    fun spotifyAndGeneric() {
        assertEquals(
            StreamingUnlock.State.AVAILABLE,
            StreamingUnlock.judgeSpotify(200, "<html>music</html>").first,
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
}
