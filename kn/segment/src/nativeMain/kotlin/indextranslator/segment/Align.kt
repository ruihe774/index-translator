// Sentence alignment of a source and its translation, from their sentence embeddings: the dynamic programming step of
// AIlign as its paper describes it (Kraif, "Adaptative Bilingual Aligning Using Multilingual Sentence Embedding", 2024,
// arXiv:2403.11921, section 3.3), written from the paper. The paper's first step, anchor points found from the density
// of good matches, pays off over whole books; here the texts are one block and its translation, a few sentences each,
// so the search runs over the whole of them.
//
// A path is a sequence of groups: 1-0, 0-1, 1-1, 1-n and n-1 up to [MAX_GROUP], and 2-2. A group's embedding is the sum
// of its sentences' (no sentence is encoded twice). A group pair's distance is
//   d = (1 - w) * (1 - cos + c * neighbours + p * size) + w * (1 - log2(1 + shorter / longer))
// times its size (the number of sentences in it), where `neighbours` is the mean cosine of each group with the
// sentences just before and after the other (a pair that matches its neighbours as well is less sure), and lengths are
// in characters, the source's scaled by the texts' ratio. An empty side costs 1 per sentence. The path with the least
// total distance wins.
//
// The same search matches the paragraphs of a document and its translation, each read by its opening ([openings]) and
// weighed by the length of what it translates ([translatedLengths]: its words, without those the other text has too).
// Length is then what tells a merged paragraph (its opening is the first one's, its length both) from a dropped one; an
// empty side costs less, 0.8, and there is no 2-2 group. The weights are the paper's; the Bun server's measurements
// (src/align.ts) settled the paragraph settings, which are kept as they are.

package indextranslator.segment

import indextranslator.api.AlignUnit
import indextranslator.api.AlignedPair
import kotlin.math.floor
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** The paper's settings. */
private const val MAX_GROUP = 4

/** Weight of the neighbours' similarity (`c`). */
private const val NEIGHBOURS = 0.6

/** Distance added per sentence in a group (`p`): cosine alone favours large groups. */
private const val PER_SENTENCE = 0.06

/** Weight of the length distance (`w`). */
private const val LENGTH = 0.33

/** Distance of an item matched with nothing, by unit. */
private fun unmatched(unit: AlignUnit) = when (unit) {
    AlignUnit.Sentences -> 1.0
    AlignUnit.Paragraphs -> 0.8
}

/** Characters of a source paragraph's opening; the target's is scaled by the texts' length ratio. */
internal const val OPENING = 120

/** Bounds of a target opening: a ratio far from 1 should not leave it a word or the whole paragraph. */
private const val OPENING_MIN = OPENING / 4
private const val OPENING_MAX = OPENING * 4

/**
 * The groups a step may take, [source items, target items], by unit. Paragraphs have no 2-2: a translation rarely moves
 * the boundary between two paragraphs, and two short ones (a heading and its paragraph) were taken for one 2-2 group in
 * clean translations, because each resembles its neighbour as much as itself.
 */
private val SENTENCE_GROUPS: List<Group> =
    listOf(Group(0, 1), Group(1, 0), Group(1, 1)) +
        (2..MAX_GROUP).flatMap { k -> listOf(Group(1, k), Group(k, 1)) } +
        Group(2, 2)

private fun groupsOf(unit: AlignUnit) = when (unit) {
    AlignUnit.Sentences -> SENTENCE_GROUPS
    AlignUnit.Paragraphs -> SENTENCE_GROUPS.filter { it != Group(2, 2) }
}

/** One step of a path: how many source and target items it takes together. */
private data class Group(val source: Int, val target: Int)

internal class Sentences(
    /** Unit vectors, one per sentence. */
    val embeddings: List<FloatArray>,
    /** Length of each sentence in characters. */
    val lengths: List<Int>,
)

/** Length in characters (code points), as the search weighs it. */
internal fun lengthOf(text: String): Int = text.trimJs().codePoints().size

/** JavaScript's Math.round: half up. */
private fun roundHalfUp(x: Double): Double = floor(x + 0.5)

/**
 * The first `n` characters of `text`, cut back to white space when that falls inside a word and there is white space
 * in the second half (so text without spaces, such as Chinese, is cut where it is).
 */
private fun opening(text: String, n: Int): String {
    val chars = text.trimJs().codePoints()
    if (chars.size <= n) return chars.fromCodePoints()
    if (chars[n] in Unicode.space) return chars.fromCodePoints(0, n)
    val space = (n - 1 downTo 0).firstOrNull { chars[it] in Unicode.space } ?: -1
    return chars.fromCodePoints(0, if (space > n / 2.0) space else n)
}

/** The words of a text: runs of Latin letters and digits, or of letters of other scripts (so "在Linux上" holds "Linux"). */
private fun words(text: String): List<String> {
    val cps = text.codePoints()
    val out = ArrayList<String>()
    val latinOrNumber = { cp: Int -> cp in Unicode.latin || cp in Unicode.number }
    val otherLetter = { cp: Int -> cp in Unicode.letter && cp !in Unicode.latin }
    var i = 0
    while (i < cps.size) {
        val kind = when {
            latinOrNumber(cps[i]) -> latinOrNumber

            otherLetter(cps[i]) -> otherLetter

            else -> {
                i++
                continue
            }
        }
        var j = i
        while (j < cps.size && kind(cps[j])) j++
        out += cps.fromCodePoints(i, j)
        i = j
    }
    return out
}

internal class Lengths(val source: List<Int>, val target: List<Int>)

/**
 * Each paragraph's length as the search weighs it: the characters of its words, without those the other text has as
 * well. What a translation copies (names, numbers, code, most of a table) is then left out of both sides, so it does not
 * make the length ratio of prose wrong for the paragraphs that hold it.
 */
internal fun translatedLengths(source: List<String>, target: List<String>): Lengths {
    val s = source.map(::words)
    val t = target.map(::words)
    val inSource = s.flatten().toHashSet()
    val inTarget = t.flatten().toHashSet()
    fun length(list: List<String>, other: Set<String>) = list.filter { it !in other }.sumOf { it.codePoints().size }
    return Lengths(s.map { length(it, inTarget) }, t.map { length(it, inSource) })
}

internal class Openings(val source: List<String>, val target: List<String>)

/** What is embedded of each paragraph: the source's first [OPENING] characters, the target's as many as say as much. */
internal fun openings(source: List<String>, target: List<String>): Openings {
    fun total(texts: List<String>) = texts.sumOf(::lengthOf)
    val sourceTotal = total(source)
    val ratio =
        (total(target).toDouble() / (if (sourceTotal == 0) 1 else sourceTotal)).takeIf { it != 0.0 && !it.isNaN() }
            ?: 1.0
    val n = roundHalfUp((OPENING * ratio).coerceIn(OPENING_MIN.toDouble(), OPENING_MAX.toDouble())).toInt()
    return Openings(source.map { opening(it, OPENING) }, target.map { opening(it, n) })
}

/** The sum of `count` vectors from `from`, normalized to length 1. */
private fun groupVector(vectors: List<FloatArray>, from: Int, count: Int): FloatArray {
    val out = FloatArray(vectors[from].size)
    for (k in from until from + count) {
        val v = vectors[k]
        for (d in out.indices) out[d] += v[d]
    }
    var norm = 0.0
    for (x in out) norm += x.toDouble() * x
    norm = sqrt(norm)
    if (norm == 0.0) norm = 1.0
    for (d in out.indices) out[d] = (out[d] / norm).toFloat()
    return out
}

private fun dot(a: FloatArray, b: FloatArray): Double {
    var sum = 0.0
    for (d in a.indices) sum += a[d].toDouble() * b[d]
    return sum
}

/** `1 - log2(1 + shorter / longer)`: 0 for equal lengths, 1 when one is empty. */
private fun lengthDistance(a: Double, b: Double): Double {
    val longer = max(a, b)
    return if (longer == 0.0) 0.0 else 1 - log2(1 + min(a, b) / longer)
}

private const val NOT_COMPUTED = Float.NaN

/** The best path through both texts, in order; every item of each is in exactly one pair. */
// The DP step and its backtrace, kept together as the paper writes them
@Suppress("CyclomaticComplexMethod")
internal fun alignSentences(
    source: Sentences,
    target: Sentences,
    unit: AlignUnit = AlignUnit.Sentences,
): List<AlignedPair> {
    val unmatched = unmatched(unit)
    val groups = groupsOf(unit)
    val n = source.embeddings.size
    val m = target.embeddings.size
    val sourceChars = source.lengths.sum()
    val targetChars = target.lengths.sum()
    val ratio = if (sourceChars > 0 && targetChars > 0) targetChars.toDouble() / sourceChars else 1.0

    // Group vectors by size and first sentence, and the cosines of every pair of them a step can ask for: the groups
    // themselves, and a group with a single sentence beside the other.
    fun vectors(side: Sentences, count: Int) =
        (0 until max(0, side.embeddings.size - count + 1)).map { groupVector(side.embeddings, it, count) }
    val sourceGroups = (0..MAX_GROUP).map { a -> if (a == 0) emptyList() else vectors(source, a) }
    val targetGroups = (0..MAX_GROUP).map { b -> if (b == 0) emptyList() else vectors(target, b) }
    val cosines = HashMap<Int, FloatArray>()

    /** cos(source group of `a` from `i`, target group of `b` from `j`), kept as a float as the table holds it. */
    fun cos(a: Int, i: Int, b: Int, j: Int): Double {
        val table = cosines.getOrPut(a * 8 + b) { FloatArray(n * m) { NOT_COMPUTED } }
        val at = i * m + j
        if (table[at].isNaN()) table[at] = dot(sourceGroups[a][i], targetGroups[b][j]).toFloat()
        return table[at].toDouble()
    }

    fun sumLengths(lengths: List<Int>, from: Int, count: Int) = (from until from + count).sumOf { lengths[it] }

    /** Distance of source sentences [i, i + a) with target sentences [j, j + b). */
    fun distance(i: Int, a: Int, j: Int, b: Int): Double {
        if (a == 0 || b == 0) return unmatched * (a + b)
        val similarity = cos(a, i, b, j)
        // The mean similarity of the neighbours there are, without a list: this runs for every cell and group
        var around = 0.0
        var count = 0
        if (i > 0) {
            around += cos(1, i - 1, b, j)
            count++
        }
        if (i + a < n) {
            around += cos(1, i + a, b, j)
            count++
        }
        if (j > 0) {
            around += cos(a, i, 1, j - 1)
            count++
        }
        if (j + b < m) {
            around += cos(a, i, 1, j + b)
            count++
        }
        val neighbours = if (count > 0) around / count else 0.0
        val embedding = 1 - similarity + NEIGHBOURS * neighbours + PER_SENTENCE * (a + b)
        val length =
            lengthDistance(sumLengths(source.lengths, i, a) * ratio, sumLengths(target.lengths, j, b).toDouble())
        return ((1 - LENGTH) * embedding + LENGTH * length) * (a + b)
    }

    // cost[i][j]: the least distance of a path through the first i source and j target sentences.
    val width = m + 1
    val cost = DoubleArray((n + 1) * width) { Double.POSITIVE_INFINITY }
    val step = IntArray((n + 1) * width) { -1 }
    cost[0] = 0.0
    for (i in 0..n) {
        for (j in 0..m) {
            if (i == 0 && j == 0) continue
            groups.forEachIndexed { g, (a, b) ->
                if (a > i || b > j) return@forEachIndexed
                val total = cost[(i - a) * width + j - b] + distance(i - a, a, j - b, b)
                if (total < cost[i * width + j]) {
                    cost[i * width + j] = total
                    step[i * width + j] = g
                }
            }
        }
    }

    val pairs = ArrayList<AlignedPair>()
    var i = n
    var j = m
    while (i > 0 || j > 0) {
        val (a, b) = groups[step[i * width + j]]
        i -= a
        j -= b
        pairs += AlignedPair(
            source = (i until i + a).toList(),
            target = (j until j + b).toList(),
            similarity = if (a > 0 && b > 0) roundHalfUp(cos(a, i, b, j) * 1000) / 1000 else 0.0,
        )
    }
    pairs.reverse()
    return pairs
}
