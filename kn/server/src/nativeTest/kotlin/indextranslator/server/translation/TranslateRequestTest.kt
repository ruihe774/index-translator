package indextranslator.server.translation

import indextranslator.api.ErrorCode
import indextranslator.api.ModelKind
import indextranslator.core.ApiException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class TranslateRequestTest {
    private fun parse(json: String) =
        parseTranslateRequest(Json.parseToJsonElement(json) as JsonObject, "index-translate-9b")

    private fun failure(json: String): ApiException = assertFailsWith<ApiException> { parse(json) }

    private fun assertInvalid(json: String, field: String, message: String) {
        val e = failure(json)
        assertEquals(400, e.status)
        assertEquals(ErrorCode.InvalidRequest, e.code)
        assertEquals(field, e.details?.field)
        assertEquals(message, e.message)
    }

    @Test
    fun aPlainRequest() {
        val r = parse("""{"text":"Hello","target_lang":"zh"}""")
        assertEquals("index-translate-9b", r.model.id)
        assertFalse(r.stream)
        assertFalse(r.resumable)
        assertFalse(r.hasImage)
        assertEquals(null, r.maxOutputTokens)
        assertEquals("请将以下文本翻译为中文，直接输出翻译结果，不要进行任何解释。\n\nHello", r.promptText)
    }

    @Test
    fun nullCountsAsNotSent() {
        val r =
            parse(
                """{"text":"Hello","target_lang":"zh","model":null,"stream":null,"glossary":null,"max_output_tokens":null}""",
            )
        assertEquals("index-translate-9b", r.model.id)
        assertFalse(r.stream)
    }

    @Test
    fun badFields() {
        assertInvalid("""{"target_lang":"zh"}""", "text", "text must be a non-empty string")
        assertInvalid("""{"text":" ","target_lang":"zh"}""", "text", "text must be a non-empty string")
        assertInvalid("""{"text":"a"}""", "target_lang", "target_lang must be a non-empty string")
        assertInvalid("""{"text":"a","target_lang":" "}""", "target_lang", "target_lang must be a non-empty string")
        assertInvalid(
            """{"text":"a","target_lang":"zh","model":"x"}""",
            "model",
            "unknown model \"x\"; see GET /api/v1/models",
        )
        assertInvalid(
            """{"text":"a","target_lang":"zh","glossary":["x"]}""",
            "glossary",
            "glossary must be an object mapping source terms to target terms",
        )
        assertInvalid(
            """{"text":"a","target_lang":"zh","glossary":{"a":1}}""",
            "glossary",
            "glossary values must be strings",
        )
        for (value in listOf("0", "1.5", "\"3\"", "-2", "true")) {
            assertInvalid(
                """{"text":"a","target_lang":"zh","max_output_tokens":$value}""",
                "max_output_tokens",
                "max_output_tokens must be a positive integer",
            )
        }
        assertInvalid("""{"text":"a","target_lang":"zh","stream":"x"}""", "stream", "stream must be a boolean")
        assertInvalid(
            """{"text":"a","target_lang":"zh","resumable":true}""",
            "resumable",
            "resumable requires stream: true",
        )
        assertInvalid(
            """{"text":"a","target_lang":"zh","hard_constraints":[1]}""",
            "hard_constraints",
            "hard_constraints must be an array of strings",
        )
        assertInvalid(
            """{"text":"a","target_lang":"${"x".repeat(65)}"}""",
            "target_lang",
            "target_lang must be at most 64 characters",
        )
    }

    @Test
    fun integerValuedNumbersAreIntegers() {
        assertEquals(
            5_000_000_000,
            parse("""{"text":"a","target_lang":"zh","max_output_tokens":5000000000}""").maxOutputTokens,
        )
        assertEquals(7, parse("""{"text":"a","target_lang":"zh","max_output_tokens":7.0}""").maxOutputTokens)
    }

    @Test
    fun theDocumentModelTakesFourDirectionsAndNothingElse() {
        val ok = parse("""{"model":"index-nailong-9b","text":" 你好 ","source_lang":" ZH ","target_lang":"en"}""")
        assertEquals(ModelKind.Document, ok.model.kind)
        assertTrue(ok.promptText.endsWith("【源文】\n\n你好"))
        assertInvalid(
            """{"model":"index-nailong-9b","text":"a","target_lang":"en"}""",
            "source_lang",
            "source_lang is required by index-nailong-9b",
        )
        assertInvalid(
            """{"model":"index-nailong-9b","text":"a","source_lang":"auto","target_lang":"en"}""",
            "source_lang",
            "source_lang is required by index-nailong-9b",
        )
        val pair = failure("""{"model":"index-nailong-9b","text":"a","source_lang":"en","target_lang":"fr"}""")
        assertEquals(ErrorCode.UnsupportedLanguagePair, pair.code)
        assertEquals("index-nailong-9b does not translate en to fr", pair.message)
        assertEquals(listOf("zh-en", "en-zh", "zh-ja", "ja-zh"), pair.details?.supported)
        val base = """"model":"index-nailong-9b","text":"a","source_lang":"zh","target_lang":"en""""
        assertInvalid("{$base,\"glossary\":{\"a\":\"b\"}}", "glossary", "glossary is not supported by index-nailong-9b")
        assertInvalid(
            "{$base,\"hard_constraints\":[\"x\"]}",
            "hard_constraints",
            "hard_constraints is not supported by index-nailong-9b",
        )
        assertInvalid(
            "{$base,\"soft_constraints\":[\"x\"]}",
            "soft_constraints",
            "soft_constraints is not supported by index-nailong-9b",
        )
        assertInvalid("{$base,\"genre\":\"\"}", "genre", "genre is not supported by index-nailong-9b")
        // an empty glossary or list is nothing
        assertNotNull(parse("{$base,\"glossary\":{},\"hard_constraints\":[]}"))
    }

    @Test
    fun imagesAreCheckedForShapeAndThenKept() {
        val r = parse("""{"target_lang":"zh","image":"aGVsbG8="}""")
        assertTrue(r.hasImage)
        assertTrue(parse("""{"target_lang":"zh","image":"data:image/png;base64,aGVsbG8="}""").hasImage)
        assertInvalid("""{"target_lang":"zh","image":"!!!"}""", "image", "image must be a base64 string or a data: URL")
        assertInvalid("""{"target_lang":"zh","image":""}""", "image", "image must be a base64 string or a data: URL")
        assertInvalid("""{"target_lang":"zh","image":5}""", "image", "image must be a base64 string or a data: URL")
        assertInvalid("""{"text":5,"target_lang":"zh","image":"aGVsbG8="}""", "text", "text must be a string")
        assertInvalid(
            """{"model":"index-nailong-9b","text":"a","target_lang":"en","image":"aGVsbG8="}""",
            "image",
            "image is not supported by index-nailong-9b",
        )
        assertInvalid(
            """{"target_lang":"zh","image":"aGVsbG8=","genre":"x"}""",
            "genre",
            "genre is not supported with an image",
        )
        val tooLarge = failure("""{"target_lang":"zh","image":"${"A".repeat(MAX_IMAGE_CHARS.toInt() + 1)}"}""")
        assertEquals(413, tooLarge.status)
        assertEquals(ErrorCode.ImageTooLarge, tooLarge.code)
        assertEquals(MAX_IMAGE_BYTES, tooLarge.details?.maxImageBytes)
    }
}
