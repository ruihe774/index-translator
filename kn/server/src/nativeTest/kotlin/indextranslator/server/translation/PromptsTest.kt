package indextranslator.server.translation

import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readString
import kotlin.test.Test
import kotlin.test.assertEquals

/** Expected values are what the Bun server's src/prompt.ts and src/llama-ffi.ts write for the same inputs. */
class PromptsTest {

    @Test
    fun prompt0() {
        val input = PromptInput(
            text = "  Hello world.  ",
            targetLang = "zh",
            sourceLang = null,
            glossary = null,
            hardConstraints = null,
            softConstraints = null,
            genre = null,
        )
        assertEquals("请将以下文本翻译为中文，直接输出翻译结果，不要进行任何解释。\n\nHello world.", buildPrompt(input))
    }

    @Test
    fun prompt1() {
        val input = PromptInput(
            text = "Hola",
            targetLang = "fr",
            sourceLang = "es",
            glossary = null,
            hardConstraints = null,
            softConstraints = null,
            genre = null,
        )
        assertEquals("请将以下西班牙语文本翻译为法语，直接输出翻译结果，不要进行任何解释。\n\nHola", buildPrompt(input))
    }

    @Test
    fun prompt2() {
        val input = PromptInput(
            text = "Hola",
            targetLang = "Swahili",
            sourceLang = "auto",
            glossary = null,
            hardConstraints = null,
            softConstraints = null,
            genre = null,
        )
        assertEquals("请将以下文本翻译为Swahili，直接输出翻译结果，不要进行任何解释。\n\nHola", buildPrompt(input))
    }

    @Test
    fun prompt3() {
        val input = PromptInput(
            text = "Dr. Smith moved.",
            targetLang = "zh",
            sourceLang = "en",
            glossary = linkedMapOf("2" to "two", "10" to "ten", "Springfield" to "春田市", " Nexus " to " 星联 "),
            hardConstraints = listOf(
                "1. Use formal register",
                "2) Keep numbers",
                "3、Third\n 4.  Fourth\n\n- dash",
                "【硬性要求】already tagged",
            ),
            softConstraints = listOf("Prefer short sentences\nAvoid idioms", "【注意】tag", "【软性要求】x", "12 twelve"),
            genre = " 新闻 ",
        )
        assertEquals(
            "请将以下英语新闻翻译成中文，并且严格遵循所有约束要求。\n\n【源文】\nDr. Smith moved.\n\n【约束要求】\n1. 【硬性要求】Use formal register\n2. 【硬性要求】Keep numbers\n3. 【硬性要求】Third\n4. 【硬性要求】Fourth\n5. 【硬性要求】- dash\n6. 【硬性要求】already tagged\n7. 【硬性要求】专名/术语对照: 2→two、10→ten、Springfield→春田市、Nexus→星联\n8. 【注意】Prefer short sentences\n9. 【注意】Avoid idioms\n10. 【注意】tag\n11. 【软性要求】x\n12. 【注意】twelve\n\n只输出译文，不要有任何额外说明。",
            buildPrompt(input),
        )
    }

    @Test
    fun prompt4() {
        val input = PromptInput(
            text = "{\"a\":\"b\"}",
            targetLang = "ja",
            sourceLang = null,
            glossary = null,
            hardConstraints = listOf("Output JSON"),
            softConstraints = null,
            genre = null,
        )
        assertEquals(
            "请将以下文本翻译成日语，并且严格遵循所有约束要求。\n\n【源文】\n{\"a\":\"b\"}\n\n【约束要求】\n1. 【硬性要求】Output JSON\n\n请以相同的 JSON 格式输出翻译结果，key 保持不变，value 为对应译文。只输出 JSON，不要有任何额外说明。",
            buildPrompt(input),
        )
    }

    @Test
    fun prompt5() {
        val input = PromptInput(
            text = "{\"a\":\"b\"}",
            targetLang = "ja",
            sourceLang = null,
            glossary = null,
            hardConstraints = null,
            softConstraints = listOf("be nice"),
            genre = "",
        )
        assertEquals(
            "请将以下文本翻译成日语，并且严格遵循所有约束要求。\n\n【源文】\n{\"a\":\"b\"}\n\n【约束要求】\n1. 【注意】be nice\n\n只输出译文，不要有任何额外说明。",
            buildPrompt(input),
        )
    }

    @Test
    fun prompt6() {
        val input = PromptInput(
            text = "[1]",
            targetLang = "ja",
            sourceLang = null,
            glossary = null,
            hardConstraints = listOf("json please"),
            softConstraints = null,
            genre = null,
        )
        assertEquals(
            "请将以下文本翻译成日语，并且严格遵循所有约束要求。\n\n【源文】\n[1]\n\n【约束要求】\n1. 【硬性要求】json please\n\n只输出译文，不要有任何额外说明。",
            buildPrompt(input),
        )
    }

    @Test
    fun prompt7() {
        val input = PromptInput(
            text = "x",
            targetLang = "zh",
            sourceLang = null,
            glossary = null,
            hardConstraints = listOf(".  . 7. spaced", "\u3000 3.\u3000ideographic"),
            softConstraints = null,
            genre = null,
        )
        assertEquals(
            "请将以下文本翻译成中文，并且严格遵循所有约束要求。\n\n【源文】\nx\n\n【约束要求】\n1. 【硬性要求】spaced\n2. 【硬性要求】ideographic\n\n只输出译文，不要有任何额外说明。",
            buildPrompt(input),
        )
    }

    @Test
    fun document_zh_en() {
        assertEquals(
            "请将以下中文小说翻译成英语，并且严格遵循所有约束要求。\n\n这是一段长篇连续文本，请完整处理全部内容，并在全文范围内保持译名和表达一致。\n\n【约束要求】\n\n1. 完整翻译所有内容，不要遗漏、概括、合并或添加内容。\n2. 保持人名、地名、称谓和术语在全文中一致。\n3. 保持原文的章节、段落和内容顺序。\n\n只输出译文，不要有任何额外说明。\n\n【源文】\n\n第一段 \$& \$1 \n\n第二段",
            buildDocumentPrompt("zh-en", "  第一段 \$& \$1 \n\n第二段  "),
        )
    }

    @Test
    fun document_en_zh() {
        assertEquals(
            "请将以下英文小说翻译成中文，并且严格遵循所有约束要求。\n\n这是一段长篇连续文本，请完整处理全部内容，并在全文范围内保持译名和表达一致。\n\n【约束要求】\n\n1. 完整翻译所有内容，不要遗漏、概括、合并或添加内容。\n2. 保持人名、地名、称谓和术语在全文中一致。\n3. 保持原文的章节、段落和内容顺序。\n\n只输出译文，不要有任何额外说明。\n\n【源文】\n\n第一段 \$& \$1 \n\n第二段",
            buildDocumentPrompt("en-zh", "  第一段 \$& \$1 \n\n第二段  "),
        )
    }

    @Test
    fun document_zh_ja() {
        assertEquals(
            "请将以下中文小说翻译成日语，并且严格遵循所有约束要求。\n\n这是一段长篇连续文本，请完整处理全部内容，并在全文范围内保持译名和表达一致。\n\n【约束要求】\n\n1. 完整翻译所有内容，不要遗漏、概括、合并或添加内容。\n2. 保持人名、地名、称谓和术语在全文中一致。\n3. 保持原文的章节、段落和内容顺序。\n\n只输出译文，不要有任何额外说明。\n\n【源文】\n\n第一段 \$& \$1 \n\n第二段",
            buildDocumentPrompt("zh-ja", "  第一段 \$& \$1 \n\n第二段  "),
        )
    }

    @Test
    fun document_ja_zh() {
        assertEquals(
            "请将以下日文小说翻译成中文，并且严格遵循所有约束要求。\n\n这是一段长篇连续文本，请完整处理全部内容，并在全文范围内保持译名和表达一致。\n\n【约束要求】\n\n1. 完整翻译所有内容，不要遗漏、概括、合并或添加内容。\n2. 保持人名、地名、称谓和术语在全文中一致。\n3. 保持原文的章节、段落和内容顺序。\n\n只输出译文，不要有任何额外说明。\n\n【源文】\n\n第一段 \$& \$1 \n\n第二段",
            buildDocumentPrompt("ja-zh", "  第一段 \$& \$1 \n\n第二段  "),
        )
    }

    @Test
    fun templatesAreTheBunServersFiles() {
        for (direction in DOCUMENT_DIRECTIONS) {
            val file =
                listOf("../../prompts", "../prompts", "prompts").map {
                    "$it/nailong_$direction.txt"
                }.firstOrNull { SystemFileSystem.exists(Path(it)) }
                    ?: return // the repository's prompts directory is not reachable from this working directory
            val text = SystemFileSystem.source(Path(file)).buffered().use { it.readString() }
            assertEquals(text, NATIVELONG_TEMPLATES.getValue(direction))
        }
    }

    @Test
    fun languageNames() {
        assertEquals("中文", languageName(" ZH "))
        assertEquals("斯瓦希里语", languageName(" 斯瓦希里语 "))
        assertEquals(true, hasSourceLang("en"))
        assertEquals(false, hasSourceLang(" Auto "))
        assertEquals(false, hasSourceLang(null))
    }
}
