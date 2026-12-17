// SaT (Segment any Text, sat-3l-sm) without the runtime: XLM-RoBERTa's tokenizer, read from the model's
// `tokenizer.json`, and wtpsplit's way of running a text through the model in overlapping windows. The model itself
// runs elsewhere (a [RunModel]: libsat), so everything here is plain Kotlin.
//
// The tokenizer is Hugging Face's for xlm-roberta-base: a Precompiled normalizer (sentencepiece's nmt_nfkc: control
// characters dropped, space-like ones made spaces, NFKC), whitespace splitting with a "U+2581" before every word, and a
// Unigram model. Offsets follow Hugging Face's too, since wtpsplit gives each token's probability to the last
// character of the token's span: a lone "U+2581" spans the first character of its word.

package indextranslator.segment

import indextranslator.api.SegmentedText
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.encoding.CompositeDecoder
import kotlinx.serialization.encoding.decodeStructure

/** Logits of a batch: `ids` and `mask` are `rows x width`, row-major; one logit per token comes back. */
internal fun interface RunModel {
    fun run(ids: LongArray, mask: FloatArray, rows: Int, width: Int): FloatArray
}

/** One `[piece, score]` of the vocabulary. */
@Serializable(with = VocabEntrySerializer::class)
internal data class VocabEntry(val piece: String, val score: Double)

/**
 * Reads the pair as a JSON array, the format's shape for a tuple: element by element, without building a JSON tree for
 * each of the quarter million entries.
 */
internal object VocabEntrySerializer : KSerializer<VocabEntry> {
    override val descriptor: SerialDescriptor = ListSerializer(String.serializer()).descriptor

    override fun deserialize(decoder: Decoder): VocabEntry = decoder.decodeStructure(descriptor) {
        fun next(expected: Int) {
            val index = decodeElementIndex(descriptor)
            if (index != expected) throw SerializationException("a vocabulary entry is [piece, score]")
        }
        next(0)
        val piece = decodeStringElement(descriptor, 0)
        next(1)
        val score = decodeDoubleElement(descriptor, 1)
        next(CompositeDecoder.DECODE_DONE)
        VocabEntry(piece, score)
    }

    override fun serialize(encoder: Encoder, value: VocabEntry) = throw UnsupportedOperationException()
}

/** What the tokenizer reads of Hugging Face's `tokenizer.json`. */
@Serializable
internal class TokenizerJson(
    @kotlinx.serialization.SerialName("added_tokens") val addedTokens: List<AddedToken>,
    val model: UnigramModel,
) {
    @Serializable
    class AddedToken(val id: Int, val content: String)

    @Serializable
    class UnigramModel(
        val type: String? = null,
        @kotlinx.serialization.SerialName("unk_id") val unkId: Int,
        val vocab: List<VocabEntry>,
    )
}

private const val CLS = 0L
private const val SEP = 2L

/** Tokens per window besides the two special ones: the model's 512 positions. */
private const val BLOCK = 510

/**
 * How far each window moves on. wtpsplit's default is 64, which reads every token about eight times in a long text;
 * 256 gave the same sentences on every long block tried (one Arabic boundary apart).
 */
private const val STRIDE = 256

/** Windows per run of the model. */
private const val BATCH = 8

/** sentencepiece's penalty for an unknown piece, below the lowest score. */
private const val UNK_PENALTY = 10.0

private const val SPACE = 0x2581

/** Control characters sentencepiece drops: 1-8, 0B, 0E-1F, 7F, 8F and 9F. */
private fun isControl(cp: Int) =
    cp in 0x01..0x08 || cp == 0x0B || cp in 0x0E..0x1F || cp == 0x7F || cp == 0x8F || cp == 0x9F

/** What sentencepiece makes a space of. */
private fun isSpaceLike(cp: Int) = cp == 0x09 || cp == 0x0A || cp == 0x0C || cp == 0x0D || cp == 0xA0 || cp == 0x1680 ||
    cp in 0x2000..0x200F || cp == 0x2028 || cp == 0x2029 || cp == 0x202F || cp == 0x205F || cp == 0x2581 ||
    cp == 0x3000 || cp == 0xFEFF || cp == 0xFFFD

/** Token ids of a text without special tokens, and where each token's span ends (UTF-16 units). */
internal data class Encoded(val ids: IntArray, val ends: IntArray)

internal class XlmrTokenizer(json: TokenizerJson) {
    private val ids = HashMap<String, Int>()
    private val scores: DoubleArray = DoubleArray(json.model.vocab.size)

    /** Longest piece, in code points. */
    private val longest: Int
    private val unkId: Int = json.model.unkId
    private val unkScore: Double

    init {
        // xlm-roberta-base's file names no model type; a Unigram model is the one with scores and unk_id.
        require((json.model.type ?: "Unigram") == "Unigram") { "expected a Unigram tokenizer, got ${json.model.type}" }
        val special = json.addedTokens.mapTo(HashSet()) { it.content }
        var longest = 1
        var lowest = 0.0
        json.model.vocab.forEachIndexed { id, (piece, score) ->
            lowest = min(lowest, score)
            // Special tokens are never matched in text.
            if (piece !in special) {
                ids[piece] = id
                scores[id] = score
                longest = max(longest, piece.codePoints().size)
            }
        }
        this.longest = longest
        unkScore = lowest - UNK_PENALTY
    }

    fun encode(text: String): Encoded {
        // Normalized code points, each with the end of the original text it came from.
        val chars = IntBuilder()
        val from = IntBuilder()
        val all = text.codePoints()
        var at = 0
        var i = 0
        while (i < all.size) {
            val first = all[i]
            // A code point and the combining marks after it, normalized together so NFKC can compose them
            var end = i + 1
            while (end < all.size && all[end] in Unicode.mark) end++
            if (end == i + 1 && first < 0x80) {
                // NFKC of ASCII is ASCII, so a lone ASCII character needs no normalizing
                at++
                if (!isControl(first)) {
                    chars.add(if (isSpaceLike(first)) ' '.code else first)
                    from.add(at)
                }
                i = end
                continue
            }
            val kept = IntArray(end - i)
            val keptEnds = IntArray(end - i)
            var count = 0
            for (k in i until end) {
                at += units(all[k])
                if (!isControl(all[k])) {
                    kept[count] = if (isSpaceLike(all[k])) ' '.code else all[k]
                    keptEnds[count++] = at
                }
            }
            val cluster = kept.copyOf(count)
            val normalized = if (0xFF5E in cluster) cluster else Nfkc.normalize(cluster)
            if (normalized.contentEquals(cluster)) {
                // Each character keeps its own end: a token may end between a letter and its mark (Arabic vowels).
                for (k in 0 until count) {
                    chars.add(kept[k])
                    from.add(keptEnds[k])
                }
            } else {
                for (c in normalized) {
                    chars.add(c)
                    from.add(at)
                }
            }
            i = end
        }
        val outIds = IntBuilder()
        val outEnds = IntBuilder()
        var k = 0
        while (k < chars.size) {
            if (chars[k] in Unicode.space) {
                k++
                continue
            }
            var j = k
            while (j < chars.size && chars[j] !in Unicode.space) j++
            // The word with its U+2581, which takes the place (and offset) of the word's first character.
            val word = IntArray(j - k + 1) { if (it == 0) SPACE else chars[k + it - 1] }
            val wordEnds = IntArray(j - k + 1) { if (it == 0) from[k] else from[k + it - 1] }
            for (piece in viterbi(word)) {
                outIds.add(piece.id)
                outEnds.add(wordEnds[piece.end - 1])
            }
            k = j
        }
        return Encoded(outIds.toIntArray(), outEnds.toIntArray())
    }

    private data class Piece(val start: Int, val end: Int, val id: Int)

    /** The best split of one word into pieces, over its code points; unknown runs fused. */
    private fun viterbi(word: IntArray): List<Piece> {
        val n = word.size
        val best = DoubleArray(n + 1) { Double.NEGATIVE_INFINITY }
        val back = IntArray(n + 1)
        val pieceAt = IntArray(n + 1)
        best[0] = 0.0
        for (start in 0 until n) {
            if (best[start] == Double.NEGATIVE_INFINITY) continue
            var single = false
            val piece = StringBuilder()
            for (end in start + 1..min(n, start + longest)) {
                piece.appendCodePointOf(word[end - 1])
                val id = ids[piece.toString()] ?: continue
                single = single || end == start + 1
                val score = best[start] + scores[id]
                if (score > best[end]) {
                    best[end] = score
                    back[end] = start
                    pieceAt[end] = id
                }
            }
            // A character no piece starts with is an unknown token of its own.
            if (!single && best[start] + unkScore > best[start + 1]) {
                best[start + 1] = best[start] + unkScore
                back[start + 1] = start
                pieceAt[start + 1] = unkId
            }
        }
        val out = ArrayDeque<Piece>()
        var end = n
        while (end > 0) {
            val start = back[end]
            val id = pieceAt[end]
            val next = out.firstOrNull()
            if (id == unkId && next != null && next.id == unkId) {
                out[0] = next.copy(start = start)
            } else {
                out.addFirst(Piece(start, end, id))
            }
            end = start
        }
        return out
    }
}

/** A growing list of ints, unboxed. */
private class IntBuilder {
    private var data = IntArray(64)
    var size = 0
        private set

    fun add(value: Int) {
        if (size == data.size) data = data.copyOf(size * 2)
        data[size++] = value
    }

    operator fun get(index: Int): Int = data[index]

    fun toIntArray(): IntArray = data.copyOf(size)
}

private class Window(val text: Int, val start: Int, val end: Int)

/**
 * Where a sentence may end in each text, as wtpsplit's SaT finds it: every text is tokenized, read in windows of 510
 * tokens (overlapping by 254, the logits of a token averaged over the windows that hold it), and each token's
 * probability is given to the last character of its span. Windows are run [BATCH] at a time, shortest first, each
 * batch padded to its longest window. `beforeBatch` is called before each batch: it throws to stop the request.
 */
internal fun findBoundaries(
    tokenizer: XlmrTokenizer,
    texts: List<String>,
    run: RunModel,
    minProbability: Double,
    beforeBatch: () -> Unit = {},
): List<SegmentedText> {
    val encoded = texts.map(tokenizer::encode)
    val windows = ArrayList<Window>()
    encoded.forEachIndexed { text, (ids) ->
        var start = 0
        while (start < ids.size) {
            val end = min(start + BLOCK, ids.size)
            windows += Window(text, max(0, end - BLOCK), end)
            if (end == ids.size) break
            start += STRIDE
        }
    }
    // Shortest first; the sort is stable
    windows.sortBy { it.end - it.start }
    val sums = encoded.map { DoubleArray(it.ids.size) }
    val counts = encoded.map { IntArray(it.ids.size) }
    for (first in windows.indices step BATCH) {
        beforeBatch()
        val batch = windows.subList(first, min(first + BATCH, windows.size))
        val width = batch.maxOf { it.end - it.start } + 2
        val ids = LongArray(batch.size * width)
        val mask = FloatArray(batch.size * width)
        batch.forEachIndexed { row, window ->
            val at = row * width
            val length = window.end - window.start
            ids[at] = CLS
            for (k in 0 until length) ids[at + 1 + k] = encoded[window.text].ids[window.start + k].toLong()
            ids[at + 1 + length] = SEP
            mask.fill(1f, at, at + length + 2)
        }
        val logits = run.run(ids, mask, batch.size, width)
        batch.forEachIndexed { row, window ->
            for (t in window.start until window.end) {
                sums[window.text][t] += logits[row * width + 1 + t - window.start].toDouble()
                counts[window.text][t]++
            }
        }
    }
    return encoded.mapIndexed { text, (_, ends) ->
        val best = HashMap<Int, Double>()
        ends.forEachIndexed { t, end ->
            val p = 1 / (1 + exp(-sums[text][t] / counts[text][t]))
            if (p >= minProbability && p > (best[end] ?: 0.0)) best[end] = p
        }
        val offsets = best.keys.sorted()
        SegmentedText(offsets, offsets.map { toPrecision3(best.getValue(it)) })
    }
}

/** Number(x.toPrecision(3)) for a probability: 0 < x <= 1. */
internal fun toPrecision3(x: Double): Double {
    if (x <= 0.0 || !x.isFinite()) return x
    // The power of ten that brings x into [100, 1000)
    var power = 1.0
    while (x * power < 100) power *= 10
    while (x * power >= 1000) power /= 10
    // Half up on the exact scaled value, as toPrecision rounds
    return floor(x * power + 0.5) / power
}
