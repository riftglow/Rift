package light.rift.fmt

import org.junit.Assert.assertEquals
import org.junit.Test

class JsonPasteCheckTest {

    @Test
    fun typingIsNotPaste() {
        assertEquals(
            JsonPasteCheck.Verdict.NOT_PASTE,
            JsonPasteCheck.check("{", "{"),
        )
        assertEquals(
            JsonPasteCheck.Verdict.NOT_PASTE,
            JsonPasteCheck.check("\n", "{\n}"),
        )
    }

    @Test
    fun validFragmentPaste() {
        val fragment = "{\n  \"log\": { \"level\": \"warn\" }\n}"
        assertEquals(
            JsonPasteCheck.Verdict.VALID,
            JsonPasteCheck.check(fragment, fragment),
        )
    }

    @Test
    fun unclosedQuoteInvalid() {
        val broken = "{\n  \"log\": { \"level\": \"warn }\n}"
        assertEquals(
            JsonPasteCheck.Verdict.INVALID,
            JsonPasteCheck.check(broken, broken),
        )
    }

    @Test
    fun fullWidthQuotesFlagged() {
        val pasted = "{\n  “log”: { “level”: “warn” }\n}"
        assertEquals(
            JsonPasteCheck.Verdict.FULL_WIDTH,
            JsonPasteCheck.check(pasted, pasted),
        )
    }

    @Test
    fun fullWidthInsideStringIsValid() {
        val pasted = "{\"remark\": \"说明，备注\" }"
        assertEquals(
            JsonPasteCheck.Verdict.VALID,
            JsonPasteCheck.check(pasted, pasted),
        )
    }

    @Test
    fun errorPositionTranslatedToOneBased() {
        assertEquals(
            1,
            JsonPasteCheck.errorPosition(
                "Expected literal value at character 0 of ,:_\"\""
            ),
        )
        assertEquals(
            13,
            JsonPasteCheck.errorPosition("Unterminated object at character 12"),
        )
        assertEquals(null, JsonPasteCheck.errorPosition("no position here"))
        assertEquals(null, JsonPasteCheck.errorPosition(null))
    }

    @Test
    fun mismatchedBracketsInvalid() {
        assertEquals(false, JsonPasteCheck.isJsonObject("{\"a\": [1, 2}"))
        assertEquals(true, JsonPasteCheck.isJsonObject("{\"a\": \"} not bracket\"}"))
        assertEquals(true, JsonPasteCheck.isJsonObject(""))
        assertEquals(false, JsonPasteCheck.isJsonObject("[1, 2, 3]"))
    }
}
