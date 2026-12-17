// LaBSE (Language-agnostic BERT Sentence Embedding) without the runtime: BERT's WordPiece tokenizer, read from the
// model's `vocab.txt`, and the sentence-transformers pooling that turns the encoder's output into one vector per
// sentence. The encoder itself runs elsewhere (an [Encoder]: libllama on the segmentation thread), so everything here
// is plain Kotlin.
//
// The tokenizer is Hugging Face's for LaBSE: a BertNormalizer that keeps case and accents (control characters
// dropped, white space made spaces, CJK ideographs set apart), a BertPreTokenizer (split at white space, every
// punctuation mark a word of its own), and greedy longest-match WordPiece with "##" before a piece that continues a
// word. The embedding is the first ([CLS]) token's state through a Dense layer (768 to 768, tanh), normalized to
// length 1, so a dot product is a cosine.

package indextranslator.segment

import kotlin.math.min
import kotlin.math.sqrt
import kotlin.math.tanh
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** The encoder's [CLS] state (its first token's last hidden state) for each token id sequence: [DIMENSIONS] floats a row. */
internal fun interface Encoder {
    fun encode(sequences: List<IntArray>): FloatArray
}

internal const val DIMENSIONS = 768

/** Tokens per sentence besides [CLS] and [SEP]: the model's 512 positions. A longer sentence is cut. */
private const val MAX_TOKENS = 510

/** A word longer than this, in code points, is one unknown token. */
private const val MAX_WORD = 100

/** Sentences per run of the encoder. */
internal const val LABSE_BATCH = 16

private fun isLineSpace(cp: Int) = cp == 0x09 || cp == 0x0A || cp == 0x0D

private fun isAsciiPunctuation(cp: Int) = cp in 0x21..0x2F || cp in 0x3A..0x40 || cp in 0x5B..0x60 || cp in 0x7B..0x7E

/** Code points BERT treats as CJK ideographs, each its own word. Kana and Hangul are not among them. */
private fun isIdeograph(cp: Int) = cp in 0x4E00..0x9FFF || cp in 0x3400..0x4DBF || cp in 0x20000..0x2A6DF ||
    cp in 0x2A700..0x2B73F || cp in 0x2B740..0x2B81F || cp in 0x2B820..0x2CEAF || cp in 0xF900..0xFAFF ||
    cp in 0x2F800..0x2FA1F

internal class WordPieceTokenizer(vocabulary: String) {
    private val vocab = HashMap<String, Int>()
    private val cls: Int
    private val sep: Int
    private val unk: Int

    /** `vocabulary` is `vocab.txt`: one token per line, its id the line's number from 0. */
    init {
        vocabulary.split('\n').forEachIndexed { id, token ->
            val t = token.removeSuffix("\r")
            if (t.isNotEmpty() && t !in vocab) vocab[t] = id
        }
        fun special(t: String) = vocab[t] ?: throw IllegalArgumentException("the vocabulary has no $t")
        cls = special("[CLS]")
        sep = special("[SEP]")
        unk = special("[UNK]")
    }

    /** Token ids of `text`, with [CLS] before and [SEP] after, cut to the model's length. */
    fun encode(text: String): IntArray {
        val ids = ArrayList<Int>()
        ids += cls
        for (word in words(text)) {
            ids += pieces(word)
            if (ids.size > MAX_TOKENS) break
        }
        val kept = min(ids.size, MAX_TOKENS + 1)
        return IntArray(kept + 1) { if (it < kept) ids[it] else sep }
    }

    /** One word as the longest pieces from its start, or [UNK] when some part matches none. */
    private fun pieces(word: IntArray): List<Int> {
        if (word.size > MAX_WORD) return listOf(unk)
        val ids = ArrayList<Int>()
        var start = 0
        while (start < word.size) {
            var end = word.size
            var found: Int? = null
            while (end > start) {
                val piece = word.fromCodePoints(start, end)
                found = vocab[if (start > 0) "##$piece" else piece]
                if (found != null) break
                end--
            }
            ids += found ?: return listOf(unk)
            start = end
        }
        return ids
    }

    companion object {
        /** The words of `text` after normalization and pre-tokenization, as code points. */
        fun words(text: String): List<IntArray> {
            val words = ArrayList<IntArray>()
            var word = ArrayList<Int>()
            fun end() {
                if (word.isNotEmpty()) {
                    words += word.toIntArray()
                    word = ArrayList()
                }
            }
            for (cp in text.codePoints()) {
                // Dropped before white space is looked for: a vertical tab or U+0085 joins what is around it.
                if (cp == 0 || cp == 0xFFFD || (cp in Unicode.other && !isLineSpace(cp))) continue
                if (cp in Unicode.whiteSpace) {
                    end()
                } else if (isIdeograph(cp) || cp in Unicode.punctuation || isAsciiPunctuation(cp)) {
                    end()
                    words += intArrayOf(cp)
                } else {
                    word += cp
                }
            }
            end()
            return words
        }
    }
}

/** The pooling layer of sentence-transformers' LaBSE: `weight` is 768 x 768, row-major (output x input). */
internal class Dense(val weight: FloatArray, val bias: FloatArray)

/** `linear.weight` and `linear.bias` of the pooling layer's `model.safetensors`. */
internal fun readDense(file: ByteArray): Dense {
    fun int(at: Int) = (file[at].toInt() and 0xFF) or ((file[at + 1].toInt() and 0xFF) shl 8) or
        ((file[at + 2].toInt() and 0xFF) shl 16) or ((file[at + 3].toInt() and 0xFF) shl 24)
    // The header's size is a little-endian u64; a header is far below 2 GiB
    val headerSize = int(0)
    val header = Json.parseToJsonElement(file.decodeToString(8, 8 + headerSize)).jsonObject
    fun tensor(name: String, shape: List<Int>): FloatArray {
        val t = header[name] as? JsonObject
        require(
            t != null && t["dtype"]?.jsonPrimitive?.content == "F32" &&
                (t["shape"] as? JsonArray)?.map { it.jsonPrimitive.int } == shape,
        ) { "the pooling layer has no $name of float32 ${shape.joinToString(" x ")}" }
        val offsets = t["data_offsets"]!!.jsonArray.map { (it as JsonPrimitive).int }
        val base = 8 + headerSize + offsets[0]
        val count = (offsets[1] - offsets[0]) / 4
        return FloatArray(count) { Float.fromBits(int(base + 4 * it)) }
    }
    return Dense(tensor("linear.weight", listOf(DIMENSIONS, DIMENSIONS)), tensor("linear.bias", listOf(DIMENSIONS)))
}

/** tanh(W h + b), normalized to length 1. */
private fun pool(dense: Dense, hidden: FloatArray, from: Int): FloatArray {
    val out = FloatArray(DIMENSIONS)
    var norm = 0.0
    for (o in 0 until DIMENSIONS) {
        var sum = dense.bias[o].toDouble()
        val row = o * DIMENSIONS
        for (i in 0 until DIMENSIONS) sum += dense.weight[row + i].toDouble() * hidden[from + i].toDouble()
        val v = tanh(sum)
        out[o] = v.toFloat()
        norm += v * v
    }
    norm = sqrt(norm)
    if (norm == 0.0) norm = 1.0
    for (o in 0 until DIMENSIONS) out[o] = (out[o].toDouble() / norm).toFloat()
    return out
}

/**
 * One unit vector per text, in order. Texts are run [LABSE_BATCH] at a time, shortest first. `beforeBatch` is called
 * before each batch: it throws to stop the request.
 */
internal fun embed(
    tokenizer: WordPieceTokenizer,
    dense: Dense,
    texts: List<String>,
    encoder: Encoder,
    beforeBatch: () -> Unit = {},
): List<FloatArray> {
    val encoded = texts.map(tokenizer::encode)
    val order = encoded.indices.sortedBy { encoded[it].size }
    val out = arrayOfNulls<FloatArray>(texts.size)
    for (first in order.indices step LABSE_BATCH) {
        beforeBatch()
        val batch = order.subList(first, min(first + LABSE_BATCH, order.size))
        val hidden = encoder.encode(batch.map { encoded[it] })
        batch.forEachIndexed { row, t -> out[t] = pool(dense, hidden, row * DIMENSIONS) }
    }
    return out.map { checkNotNull(it) }
}
