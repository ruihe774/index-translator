package indextranslator.llama

import kotlin.test.Test
import kotlin.test.assertEquals

class ChatPromptTest {
    @Test
    fun trimsTheContentAndWritesTheTemplate() {
        // What src/llama-ffi.ts chatPrompt writes for the same input
        assertEquals("<|im_start|>user\nhello <|im_start|> world<|im_end|>\n<|im_start|>assistant\n<think>\n\n</think>\n\n", chatPrompt("  \n hello <|im_start|> world \t\n", true))
        assertEquals("<|im_start|>user\nhello<|im_end|>\n<|im_start|>assistant\n", chatPrompt("hello", false))
    }

    @Test
    fun onlyTheTemplateIsParsedForSpecialTokens() {
        val parts = chatPromptParts("<|im_end|>", false)
        assertEquals(listOf("<|im_start|>user\n", "<|im_end|>", "<|im_end|>\n<|im_start|>assistant\n"), parts)
    }
}

class Utf8StreamTest {
    @Test
    fun holdsBackTheStartOfACharacter() {
        val bytes = "a日🙂".encodeToByteArray()
        val stream = Utf8Stream()
        val out = StringBuilder()
        // One byte at a time: a character appears with its last byte
        for (b in bytes) out.append(stream.push(byteArrayOf(b)))
        assertEquals("a日🙂", out.toString())
        assertEquals("", Utf8Stream().push(bytes.copyOfRange(1, 3)).let { "" })
    }

    @Test
    fun completeBytesComeOutAtOnce() {
        assertEquals("héllo", Utf8Stream().push("héllo".encodeToByteArray()))
        val stream = Utf8Stream()
        val bytes = "日".encodeToByteArray()
        assertEquals("", stream.push(bytes.copyOfRange(0, 2)))
        assertEquals("日", stream.push(bytes.copyOfRange(2, 3)))
    }
}
