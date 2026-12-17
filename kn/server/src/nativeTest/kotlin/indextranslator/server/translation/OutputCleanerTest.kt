package indextranslator.server.translation

import kotlin.test.Test
import kotlin.test.assertEquals

class OutputCleanerTest {
    private fun clean(vararg pieces: String): String {
        val cleaner = OutputCleaner()
        return pieces.joinToString("") { cleaner.push(it) } + cleaner.flush()
    }

    @Test
    fun dropsLeadingWhitespaceAndTrailingWhitespace() {
        assertEquals("你好", clean("\n\n", " 你", "好", " \n"))
    }

    @Test
    fun keepsInnerWhitespaceThatIsFollowedByText() {
        assertEquals("a b\n\nc", clean("a", " ", "b", "\n\n", "c", "\n"))
    }

    @Test
    fun dropsAnEmptyThinkingBlock() {
        assertEquals("Hello", clean("<think>", "\n\n", "</think>", "\n\n", "Hello"))
        assertEquals("Hello", clean("<think>\n\n</think>\n\nHello"))
    }

    @Test
    fun aPrefixOfTheTagIsHeldUntilItIsDecided() {
        val cleaner = OutputCleaner()
        assertEquals("", cleaner.push("<thi"))
        assertEquals("", cleaner.push("n"))
        assertEquals("<thinx", cleaner.push("x"))
        assertEquals("<th", clean("<th"))
    }

    @Test
    fun anUnclosedThinkingBlockIsNeverShown() {
        assertEquals("", clean("<think>", "still thinking"))
    }

    @Test
    fun javaScriptWhiteSpaceIsTrimmed() {
        assertEquals("x", clean("\uFEFF\u3000x\u00A0"))
    }
}
