package indextranslator.segment

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

private val json = Json { ignoreUnknownKeys = true }

class TokenizerTest {
    private val xlmr: XlmrTokenizer? by lazy {
        readModelText("sat-3l-sm", "tokenizer.json")?.let {
            XlmrTokenizer(json.decodeFromString(TokenizerJson.serializer(), it))
        }
    }

    private val wordPiece: WordPieceTokenizer? by lazy {
        readModelText("labse", "vocab.txt")?.let(::WordPieceTokenizer)
    }

    @Test
    fun xlmrTokensAndOffsetsMatchHuggingFace() {
        val tokenizer = xlmr ?: return
        for (case in TOKEN_CASES) {
            val encoded = tokenizer.encode(case.text)
            assertContentEquals(case.ids, encoded.ids, "ids of ${case.text}")
            assertContentEquals(case.ends, encoded.ends, "ends of ${case.text}")
        }
    }

    @Test
    fun wordPieceMatchesHuggingFace() {
        val tokenizer = wordPiece ?: return
        for (case in TOKEN_CASES) {
            assertContentEquals(
                case.wordPiece,
                tokenizer.encode(case.text),
                "ids of ${case.text}",
            )
        }
    }

    @Test
    fun wordsAreSplitAtPunctuationAndIdeographs() {
        val words = WordPieceTokenizer.words("Hi, \u4e16\u754c! it's\u00a0ok\u0001x").map { it.fromCodePoints() }
        assertEquals(listOf("Hi", ",", "\u4e16", "\u754c", "!", "it", "'", "s", "okx"), words)
    }

    @Test
    fun probabilitiesHaveThreeSignificantDigits() {
        assertEquals(0.123, toPrecision3(0.12345))
        assertEquals(0.00123, toPrecision3(0.001234))
        assertEquals(1.0, toPrecision3(0.9996))
        assertEquals(0.999, toPrecision3(0.99949))
        assertEquals(1.0, toPrecision3(1.0))
    }
}
