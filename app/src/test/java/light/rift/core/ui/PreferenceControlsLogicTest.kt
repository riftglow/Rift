package light.rift.core.ui

import light.rift.widget.AppListSummaryText
import light.rift.widget.LinkInputCheck
import light.rift.widget.OutboundSummarySource
import light.rift.widget.UserAgentSummaryText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the pure decisions behind the custom preference rows
 * (de-NekoBox stage 3, batch 2). These are the exact behaviours the
 * rows had before the rewrite — stored values, summary thresholds and
 * validation quirks included — so a failure here means user-visible
 * behaviour changed, not just code shape.
 */
class PreferenceControlsLogicTest {

    // ---- glass choice selection ----

    @Test
    fun glassChoice_valueAt_resolvesIndexAndBounds() {
        val values = arrayOf<CharSequence>("0", "1", "3")
        assertEquals("0", GlassChoiceSelection.valueAt(values, 0))
        assertEquals("3", GlassChoiceSelection.valueAt(values, 2))
        assertNull(GlassChoiceSelection.valueAt(values, 3))
        assertNull(GlassChoiceSelection.valueAt(values, -1))
        assertNull(GlassChoiceSelection.valueAt(null, 0))
    }

    @Test
    fun glassChoice_canShow_requiresMatchingLengths() {
        val labels = arrayOf<CharSequence>("a", "b")
        assertTrue(GlassChoiceSelection.canShow(labels, arrayOf<CharSequence>("0", "1")))
        // Mismatched lengths go through the platform fallback.
        assertFalse(GlassChoiceSelection.canShow(labels, arrayOf<CharSequence>("0")))
        assertFalse(GlassChoiceSelection.canShow(labels, arrayOf<CharSequence>("0", "1", "2")))
        assertFalse(GlassChoiceSelection.canShow(labels, null))
        assertFalse(GlassChoiceSelection.canShow(null, arrayOf<CharSequence>("0")))
        assertFalse(GlassChoiceSelection.canShow(emptyArray<CharSequence>(), emptyArray<CharSequence>()))
    }

    @Test
    fun glassChoice_repickingCurrentValue_isNotAChange() {
        assertFalse(GlassChoiceSelection.shouldCommit("1", "1"))
        assertTrue(GlassChoiceSelection.shouldCommit("2", "1"))
        assertTrue(GlassChoiceSelection.shouldCommit("2", null))
    }

    // ---- app list summary ----

    @Test
    fun appListSummary_emptyNamesAndCount() {
        val notSet = "not set"
        val count: (Int) -> CharSequence = { "$it apps" }
        assertEquals(notSet, AppListSummaryText.of(emptyList(), notSet, count))
        assertEquals(
            "A\nB",
            AppListSummaryText.of(listOf("A", "B"), notSet, count),
        )
        // Five names still list in full; the sixth collapses to a count.
        val five = (1..5).map { "app$it" }
        assertEquals(five.joinToString("\n"), AppListSummaryText.of(five, notSet, count))
        assertEquals("6 apps", AppListSummaryText.of(five + "app6", notSet, count))
    }

    // ---- link / content validation ----

    private fun linkOutcome(
        text: CharSequence?,
        uriScheme: (String) -> String? = { raw -> raw.substringBefore(':', "") },
        httpScheme: (String) -> String = { raw -> raw.substringBefore("://") },
    ): LinkInputCheck.Outcome = LinkInputCheck.evaluate(
        text = text,
        uriScheme = uriScheme,
        httpScheme = httpScheme,
        describeError = { e -> "err:${e.message}" },
        cleartextWarning = "cleartext!",
    )

    @Test
    fun linkCheck_blankAndContent_areClean() {
        for (text in listOf(null, "", "   ")) {
            val outcome = linkOutcome(text)
            assertFalse(outcome.errorEnabled)
            assertFalse(outcome.updateErrorText)
        }
        val content = linkOutcome("content://com.example/doc/1")
        assertFalse(content.errorEnabled)
        assertFalse(content.updateErrorText)
    }

    @Test
    fun linkCheck_httpsClean_httpWarns() {
        val https = linkOutcome("https://example.com/sub")
        assertFalse(https.errorEnabled)
        assertFalse(https.updateErrorText)

        val http = linkOutcome("http://example.com/sub")
        assertTrue(http.errorEnabled)
        assertTrue(http.updateErrorText)
        assertEquals("cleartext!", http.errorText)

        // Scheme comparison is case-insensitive, as before.
        assertTrue(linkOutcome("HTTP://example.com").errorEnabled)
    }

    @Test
    fun linkCheck_newlineReplacesTextButKeepsEnabledFlag() {
        // Historical quirk: the newline branch only rewrites the error
        // text; whether it shows still depends on the scheme branch.
        val http = linkOutcome("http://example.com/a\nb")
        assertEquals("Unexpected new line", http.errorText)
        assertTrue(http.errorEnabled)

        val https = linkOutcome("https://example.com/a\nb")
        assertEquals("Unexpected new line", https.errorText)
        assertTrue(https.updateErrorText)
        assertFalse(https.errorEnabled)
    }

    @Test
    fun linkCheck_unparsableShowsParserMessage() {
        val outcome = linkOutcome(
            "not a url",
            httpScheme = { throw IllegalArgumentException("bad url") },
        )
        assertTrue(outcome.errorEnabled)
        assertEquals("err:bad url", outcome.errorText)
    }

    @Test
    fun linkEnsure_actionModePresentDefers() {
        // 348 M4：空框长按粘贴选区为空但插入工具栏在场，
        // ensure 必须跳过延后，不能只看选区就恢复字段
        // 状态把工具栏打掉；选中中同理；延后封顶放弃。
        assertEquals(
            LinkInputCheck.EnsureAction.RUN,
            LinkInputCheck.ensureAction(
                selectionEmpty = true,
                actionModeActive = false,
                deferrals = 0,
            ),
        )
        assertEquals(
            LinkInputCheck.EnsureAction.DEFER,
            LinkInputCheck.ensureAction(
                selectionEmpty = true,
                actionModeActive = true,
                deferrals = 0,
            ),
        )
        assertEquals(
            LinkInputCheck.EnsureAction.DEFER,
            LinkInputCheck.ensureAction(
                selectionEmpty = false,
                actionModeActive = false,
                deferrals = 0,
            ),
        )
        assertEquals(
            LinkInputCheck.EnsureAction.GIVE_UP,
            LinkInputCheck.ensureAction(
                selectionEmpty = true,
                actionModeActive = true,
                deferrals = LinkInputCheck.MAX_ENSURE_DEFERRALS,
            ),
        )
    }

    // ---- outbound summary source ----

    @Test
    fun outboundSummarySource_byStoredValue() {
        assertEquals(OutboundSummarySource.PROFILE, OutboundSummarySource.of("3"))
        assertEquals(OutboundSummarySource.GROUP, OutboundSummarySource.of("4"))
        for (value in listOf(null, "", "0", "1", "2", "5")) {
            assertEquals(OutboundSummarySource.ENTRY, OutboundSummarySource.of(value))
        }
    }

    // ---- user agent summary ----

    @Test
    fun userAgentSummary_blankShowsBuiltIn() {
        var storedConsulted = false
        val stored: () -> CharSequence? = {
            storedConsulted = true
            "custom-agent"
        }
        assertEquals("built-in", UserAgentSummaryText.of(null, "built-in", stored))
        assertEquals("built-in", UserAgentSummaryText.of("  ", "built-in", stored))
        assertFalse(storedConsulted)
        assertEquals("custom-agent", UserAgentSummaryText.of("custom-agent", "built-in", stored))
        assertTrue(storedConsulted)
    }

    // ---- config summary ----

    @Test
    fun configSummary_blankAndLineCounts() {
        val notSet = "not set"
        val lines: (Int) -> CharSequence = { "$it lines" }
        assertEquals(notSet, ConfigSummaryText.of("", notSet, lines))
        assertEquals(notSet, ConfigSummaryText.of("  \n ", notSet, lines))
        assertEquals("1 lines", ConfigSummaryText.of("{}", notSet, lines))
        assertEquals("3 lines", ConfigSummaryText.of("a\nb\nc", notSet, lines))
        // Trailing newline splits into one more (empty) line, as before.
        assertEquals("2 lines", ConfigSummaryText.of("a\n", notSet, lines))
    }

    // ---- url-test concurrency ----

    @Test
    fun concurrentCount_defaultsAndPassthrough() {
        assertEquals(5, ConcurrentCountInput.parse(null))
        assertEquals(5, ConcurrentCountInput.parse(""))
        assertEquals(5, ConcurrentCountInput.parse("abc"))
        assertEquals(5, ConcurrentCountInput.parse("0"))
        assertEquals(5, ConcurrentCountInput.parse("-3"))
        assertEquals(5, ConcurrentCountInput.parse(" 5"))
        assertEquals(1, ConcurrentCountInput.parse("1"))
        assertEquals(16, ConcurrentCountInput.parse("16"))
    }

    // ---- custom MTU ----

    @Test
    fun customMtu_rangeBoundaries() {
        assertNull(CustomMtuInput.parse("999"))
        assertEquals(1000, CustomMtuInput.parse("1000"))
        assertEquals(1500, CustomMtuInput.parse("1500"))
        assertEquals(10000, CustomMtuInput.parse("10000"))
        assertNull(CustomMtuInput.parse("10001"))
    }

    @Test
    fun customMtu_emptyNonNumericOverlong_rejectedNotCrash() {
        // Clearing the field or typing past Int range used to crash
        // via NumberFormatException; now all reject as null and the
        // dialog prompts with the accepted range.
        for (text in listOf("", "   ", "abc", "15x0", "99999999999999999999")) {
            assertNull("expected null for '$text'", CustomMtuInput.parse(text))
        }
        assertEquals(1500, CustomMtuInput.parse(" 1500 "))
    }
}
