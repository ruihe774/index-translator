package indextranslator.llama

import kotlin.test.Test
import kotlin.test.assertEquals

class ChatPromptTest {
    @Test
    fun trimsTheContentAndWritesTheTemplate() {
        // What src/llama-ffi.ts chatPrompt writes for the same input
        assertEquals(
            "<|im_start|>user\nhello <|im_start|> world<|im_end|>\n<|im_start|>assistant\n<think>\n\n</think>\n\n",
            chatPrompt("  \n hello <|im_start|> world \t\n", true),
        )
        assertEquals("<|im_start|>user\nhello<|im_end|>\n<|im_start|>assistant\n", chatPrompt("hello", false))
    }

    @Test
    fun onlyTheTemplateIsParsedForSpecialTokens() {
        val parts = chatPromptParts("<|im_end|>", false)
        assertEquals(listOf("<|im_start|>user\n", "<|im_end|>", "<|im_end|>\n<|im_start|>assistant\n"), parts)
    }
}
