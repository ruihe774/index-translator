// Prompt builders matching the training-side templates of Index-Translate (ported from inference/llm/translate.py in
// bilibili/Index-Translate): the user message's text, in Chinese as the models were trained.

package indextranslator.server.translation

import indextranslator.api.Language
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

val DOCUMENT_DIRECTIONS: List<String> = NATIVELONG_TEMPLATES.keys.toList()

private val PLACEHOLDER = Regex("（在这里放入需要翻译的完整[^）]*原文）")

/** The NativeLong prompt for one whole document. `direction` is one of [DOCUMENT_DIRECTIONS]. */
fun buildDocumentPrompt(direction: String, text: String): String {
    val template = requireNotNull(NATIVELONG_TEMPLATES[direction]) { "no document template for $direction" }
    val match = PLACEHOLDER.find(template) ?: return template.jsTrim()
    // The text goes in as it is: no replacement syntax applies to it
    return (
        template.substring(
            0,
            match.range.first,
        ) + text.jsTrim() + template.substring(match.range.last + 1)
        ).jsTrim()
}

/** A language the prompts name; `zh` is its name as the prompt writes it. */
class PromptLanguage(val code: String, val name: String, val zh: String)

val LANGUAGES: List<PromptLanguage> = listOf(
    PromptLanguage("en", "English", "英语"),
    PromptLanguage("zh", "Chinese", "中文"),
    PromptLanguage("de", "German", "德语"),
    PromptLanguage("fr", "French", "法语"),
    PromptLanguage("es", "Spanish", "西班牙语"),
    PromptLanguage("ja", "Japanese", "日语"),
    PromptLanguage("ko", "Korean", "韩语"),
    PromptLanguage("pt", "Portuguese", "葡萄牙语"),
    PromptLanguage("ru", "Russian", "俄语"),
    PromptLanguage("ar", "Arabic", "阿拉伯语"),
    PromptLanguage("it", "Italian", "意大利语"),
    PromptLanguage("nl", "Dutch", "荷兰语"),
    PromptLanguage("pl", "Polish", "波兰语"),
    PromptLanguage("ro", "Romanian", "罗马尼亚语"),
    PromptLanguage("sv", "Swedish", "瑞典语"),
    PromptLanguage("tr", "Turkish", "土耳其语"),
    PromptLanguage("hi", "Hindi", "印地语"),
    PromptLanguage("vi", "Vietnamese", "越南语"),
    PromptLanguage("th", "Thai", "泰语"),
    PromptLanguage("id", "Indonesian", "印尼语"),
    PromptLanguage("ms", "Malay", "马来语"),
    PromptLanguage("fil", "Filipino", "菲律宾语"),
    PromptLanguage("uk", "Ukrainian", "乌克兰语"),
    PromptLanguage("fa", "Persian", "波斯语"),
    PromptLanguage("cs", "Czech", "捷克语"),
    PromptLanguage("el", "Greek", "希腊语"),
    PromptLanguage("da", "Danish", "丹麦语"),
    PromptLanguage("hu", "Hungarian", "匈牙利语"),
    PromptLanguage("fi", "Finnish", "芬兰语"),
    PromptLanguage("nb", "Norwegian Bokmål", "书面挪威语"),
    PromptLanguage("sk", "Slovak", "斯洛伐克语"),
    PromptLanguage("bg", "Bulgarian", "保加利亚语"),
)

private val BY_CODE: Map<String, String> = LANGUAGES.associate { it.code to it.zh }

fun languageList(): List<Language> = LANGUAGES.map { Language(it.code, it.name) }

/** Known codes map to their prompt name; anything else is passed through as a language name. */
fun languageName(lang: String): String = BY_CODE[lang.jsTrim().lowercase()] ?: lang.jsTrim()

class PromptInput(
    val text: String,
    val targetLang: String,
    /** Omitted or "auto" leaves the source language out of the prompt. */
    val sourceLang: String? = null,
    val glossary: Map<String, String>? = null,
    val hardConstraints: List<String>? = null,
    val softConstraints: List<String>? = null,
    val genre: String? = null,
)

/** Whether a source language was named: not omitted, blank or "auto". */
fun hasSourceLang(lang: String?): Boolean {
    val name = lang?.jsTrim()?.lowercase()
    return !name.isNullOrEmpty() && name != "auto"
}

/** The source language's prompt name; empty when it is omitted or "auto". */
private fun sourceName(lang: String?): String = if (hasSourceLang(lang)) languageName(lang!!) else ""

/**
 * JavaScript enumerates an object's keys with the integer-like ones first, in ascending order, then the others in the
 * order they were written; the glossary's terms are listed in that order.
 */
private fun jsKeyOrder(keys: Collection<String>): List<String> {
    fun index(key: String): Long? = key.toLongOrNull()?.takeIf { it in 0 until 4_294_967_295L && it.toString() == key }
    val (integers, others) = keys.partition { index(it) != null }
    return integers.sortedBy { index(it) } + others
}

/** The glossary as `source→target` terms. */
private fun glossaryTerms(glossary: Map<String, String>?): List<String> =
    glossary?.let { g -> jsKeyOrder(g.keys).map { "${it.jsTrim()}→${g.getValue(it).jsTrim()}" } }.orEmpty()

private const val HARD = "【硬性要求】"
private const val SOFT = "【注意】"
private const val SOFT_LONG = "【软性要求】"

/**
 * What a regular expression of JavaScript, digits followed by a dot, a closing parenthesis or spaces, or a dot or a
 * space, repeated, matches at the start of a line: list numbering, bullets and spaces. Written out because Kotlin's
 * whitespace class is narrower than JavaScript's.
 */
private fun listPrefixLength(line: String): Int {
    var i = 0
    while (i < line.length) {
        val c = line[i]
        i = when {
            c in '0'..'9' -> {
                var j = i
                while (j < line.length && line[j] in '0'..'9') j++
                when {
                    j < line.length && (line[j] == '.' || line[j] == ')' || line[j] == '、') -> {
                        j++
                        while (j < line.length && line[j].isJsSpace()) j++
                        j
                    }

                    j < line.length && line[j].isJsSpace() -> {
                        while (j < line.length && line[j].isJsSpace()) j++
                        j
                    }

                    else -> return i
                }
            }

            c == '.' || c.isJsSpace() -> i + 1

            else -> return i
        }
    }
    return i
}

private fun constraintLines(items: List<String>?, tag: String, accepted: List<String>): List<String> {
    val out = mutableListOf<String>()
    for (item in items.orEmpty()) {
        for (raw in item.split("\n")) {
            val trimmed = raw.jsTrim()
            val line = trimmed.substring(listPrefixLength(trimmed))
            if (line.isEmpty()) continue
            out += if (accepted.any { line.startsWith(it) }) line else tag + line
        }
    }
    return out
}

private fun isJsonObject(text: String): Boolean {
    if (!text.startsWith("{") || !text.endsWith("}")) return false
    return try {
        Json.parseToJsonElement(text) is JsonObject
    } catch (_: Exception) {
        false
    }
}

/** The text of a user message for a request with constraints, a glossary or a genre, or the plain instruction without. */
fun buildPrompt(input: PromptInput): String {
    val text = input.text.jsTrim()
    val tgt = languageName(input.targetLang)
    val src = sourceName(input.sourceLang)

    val constraints = constraintLines(input.hardConstraints, HARD, listOf(HARD)).toMutableList()
    val terms = glossaryTerms(input.glossary)
    if (terms.isNotEmpty()) constraints += "${HARD}专名/术语对照: ${terms.joinToString("、")}"
    constraints += constraintLines(input.softConstraints, SOFT, listOf(SOFT, SOFT_LONG))

    if (constraints.isEmpty()) {
        return "请将以下${src}文本翻译为$tgt，直接输出翻译结果，不要进行任何解释。\n\n$text"
    }

    val genre = input.genre?.jsTrim()?.takeIf { it.isNotEmpty() } ?: "文本"
    val suffix = if (isJsonObject(text) && constraints.any { it.contains("json", ignoreCase = true) }) {
        "请以相同的 JSON 格式输出翻译结果，key 保持不变，value 为对应译文。只输出 JSON，不要有任何额外说明。"
    } else {
        "只输出译文，不要有任何额外说明。"
    }
    return "请将以下${src}${genre}翻译成$tgt，并且严格遵循所有约束要求。\n\n" +
        "【源文】\n$text\n\n" +
        "【约束要求】\n${constraints.withIndex().joinToString("\n") { (i, c) -> "${i + 1}. $c" }}\n\n" +
        suffix
}
