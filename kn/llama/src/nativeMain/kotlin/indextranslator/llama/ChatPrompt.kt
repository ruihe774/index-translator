// The prompt of one user message, written here and not by the model's Jinja template: ChatML, token-identical to the
// template rendered with enable_thinking=false.

package indextranslator.llama

private const val HEAD = "<|im_start|>user\n"

/** What the template writes after the content; a template that knows about thinking gets an empty think block. */
private fun tail(emptyThink: Boolean) =
    "<|im_end|>\n<|im_start|>assistant\n" + if (emptyThink) "<think>\n\n</think>\n\n" else ""

/** The whitespace the template trims: space, tab and the line breaks only (JavaScript's `[ \t\n\r]`). */
private fun Char.isTemplateSpace() = this == ' ' || this == '\t' || this == '\n' || this == '\r'

/**
 * The prompt in three pieces: what the template writes before the content, the trimmed content, and what it writes
 * after. Only the first and the last are tokenized with special tokens parsed; the content is the user's text, in
 * which `<|im_start|>` and the like are just text.
 */
fun chatPromptParts(content: String, emptyThink: Boolean): List<String> =
    listOf(HEAD, content.trim { it.isTemplateSpace() }, tail(emptyThink))

fun chatPrompt(content: String, emptyThink: Boolean): String = chatPromptParts(content, emptyThink).joinToString("")
