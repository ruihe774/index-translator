// The Unicode the tokenizers need and Kotlin's standard library does not have for whole code points: property sets
// (general categories, white space, scripts) and NFKC normalization, from the tables of UnicodeData.kt.

package indextranslator.segment

/** A set of code points, as sorted inclusive ranges, read from the generator's `a-b,c` hex lists. */
internal class CodePointSet(spec: String) {
    private val bounds: IntArray = spec.split(',').filter(String::isNotEmpty).let { ranges ->
        IntArray(2 * ranges.size).also { bounds ->
            ranges.forEachIndexed { i, range ->
                bounds[2 * i] = range.substringBefore('-').toInt(16)
                bounds[2 * i + 1] = range.substringAfter('-', range).toInt(16)
            }
        }
    }

    operator fun contains(cp: Int): Boolean {
        var low = 0
        var high = bounds.size / 2 - 1
        while (low <= high) {
            val mid = (low + high) ushr 1
            when {
                cp < bounds[2 * mid] -> high = mid - 1
                cp > bounds[2 * mid + 1] -> low = mid + 1
                else -> return true
            }
        }
        return false
    }
}

/** Each set is parsed the first time it is asked for: SaT's tokenizer, LaBSE's and the aligner each read only some. */
internal object Unicode {
    /** \p{M} */
    val mark by lazy { CodePointSet(MARK_RANGES) }

    /** \p{P} */
    val punctuation by lazy { CodePointSet(PUNCTUATION_RANGES) }

    /** \p{Cc}, \p{Cf}, \p{Co}, \p{Cn} and \p{Cs}: every \p{C} */
    val other by lazy { CodePointSet(OTHER_RANGES) }

    /** \p{White_Space} */
    val whiteSpace by lazy { CodePointSet(WHITE_SPACE_RANGES) }

    /** What JavaScript's `\s` (and `trim`) takes for white space. */
    val space by lazy { CodePointSet(JS_SPACE_RANGES) }

    /** \p{Script=Latin} */
    val latin by lazy { CodePointSet(LATIN_RANGES) }

    /** \p{N} */
    val number by lazy { CodePointSet(NUMBER_RANGES) }

    /** \p{L} */
    val letter by lazy { CodePointSet(LETTER_RANGES) }
}

/** Appends one code point to a string builder. */
internal fun StringBuilder.appendCodePointOf(cp: Int): StringBuilder = apply {
    if (cp < 0x10000) {
        append(cp.toChar())
    } else {
        val v = cp - 0x10000
        append((0xD800 + (v shr 10)).toChar())
        append((0xDC00 + (v and 0x3FF)).toChar())
    }
}

internal fun codePointString(cp: Int): String = StringBuilder(2).appendCodePointOf(cp).toString()

/** The code points of a string; a surrogate that is not half of a pair is a code point of its own. */
internal fun String.codePoints(): IntArray {
    val out = IntArray(length)
    var n = 0
    var i = 0
    while (i < length) {
        val c = this[i]
        if (c.isHighSurrogate() && i + 1 < length && this[i + 1].isLowSurrogate()) {
            out[n++] = 0x10000 + ((c.code - 0xD800) shl 10) + (this[i + 1].code - 0xDC00)
            i += 2
        } else {
            out[n++] = c.code
            i++
        }
    }
    return out.copyOf(n)
}

/** UTF-16 units one code point takes. */
internal fun units(cp: Int): Int = if (cp >= 0x10000) 2 else 1

/** The code points of `codePoints()` joined back. */
internal fun IntArray.fromCodePoints(from: Int = 0, to: Int = size): String =
    StringBuilder().also { sb -> for (i in from until to) sb.appendCodePointOf(this[i]) }.toString()

/** JavaScript's `String.prototype.trim`. */
internal fun String.trimJs(): String {
    var start = 0
    var end = length
    while (start < end && this[start].code in Unicode.space) start++
    while (end > start && this[end - 1].code in Unicode.space) end--
    return substring(start, end)
}

/** Unicode normalization form KC, as String.prototype.normalize("NFKC") gives it. */
internal object Nfkc {
    private const val S_BASE = 0xAC00
    private const val L_BASE = 0x1100
    private const val V_BASE = 0x1161
    private const val T_BASE = 0x11A7
    private const val L_COUNT = 19
    private const val V_COUNT = 21
    private const val T_COUNT = 28
    private const val N_COUNT = V_COUNT * T_COUNT
    private const val S_COUNT = L_COUNT * N_COUNT

    private val decompositions: Map<Int, IntArray> by lazy {
        DECOMPOSITIONS.split(';').filter(String::isNotEmpty).associate { entry ->
            entry.substringBefore(':').toInt(16) to
                entry.substringAfter(':').split(' ').map { it.toInt(16) }.toIntArray()
        }
    }

    /** Class ranges: from, to, class. */
    private val classes: Array<IntArray> by lazy {
        COMBINING_CLASSES.split(';').filter(String::isNotEmpty).map { entry ->
            val range = entry.substringBefore(':')
            intArrayOf(
                range.substringBefore('-').toInt(16),
                range.substringAfter('-').toInt(16),
                entry.substringAfter(':').toInt(),
            )
        }.toTypedArray()
    }

    private val compositions: Map<Long, Int> by lazy {
        COMPOSITIONS.split(';').filter(String::isNotEmpty).associate { entry ->
            val (a, b) = entry.substringBefore(':').split(' ').map { it.toInt(16) }
            pair(a, b) to entry.substringAfter(':').toInt(16)
        }
    }

    private fun pair(a: Int, b: Int): Long = (a.toLong() shl 32) or b.toLong()

    private fun combiningClass(cp: Int): Int {
        if (cp < 0x300) return 0
        var low = 0
        var high = classes.size - 1
        while (low <= high) {
            val mid = (low + high) ushr 1
            val r = classes[mid]
            when {
                cp < r[0] -> high = mid - 1
                cp > r[1] -> low = mid + 1
                else -> return r[2]
            }
        }
        return 0
    }

    private fun decompose(cp: Int, out: MutableList<Int>) {
        val s = cp - S_BASE
        when {
            s in 0 until S_COUNT -> {
                out += L_BASE + s / N_COUNT
                out += V_BASE + s % N_COUNT / T_COUNT
                if (s % T_COUNT != 0) out += T_BASE + s % T_COUNT
            }

            else -> decompositions[cp]?.forEach(out::add) ?: out.add(cp)
        }
    }

    private fun compose(first: Int, second: Int): Int? {
        val l = first - L_BASE
        val v = second - V_BASE
        if (l in 0 until L_COUNT && v in 0 until V_COUNT) return S_BASE + (l * V_COUNT + v) * T_COUNT
        val s = first - S_BASE
        val t = second - T_BASE
        if (s in 0 until S_COUNT && s % T_COUNT == 0 && t in 1 until T_COUNT) return first + t
        return compositions[pair(first, second)]
    }

    fun normalize(cps: IntArray): IntArray {
        // Pure ASCII is already normalized
        if (cps.all { it < 0x80 }) return cps
        val decomposed = ArrayList<Int>(cps.size + 8)
        cps.forEach { decompose(it, decomposed) }
        // Canonical ordering: marks sort by class, stably, between the starters
        var i = 0
        while (i < decomposed.size) {
            if (combiningClass(decomposed[i]) == 0) {
                i++
                continue
            }
            var j = i
            while (j < decomposed.size && combiningClass(decomposed[j]) != 0) j++
            val run = decomposed.subList(i, j)
            run.sortBy(::combiningClass)
            i = j
        }
        val out = ArrayList<Int>(decomposed.size)
        var starter = -1
        for (cp in decomposed) {
            val cc = combiningClass(cp)
            if (starter >= 0) {
                // The class of the last mark after the starter; -1 when the two are adjacent
                val previous = if (out.size - 1 == starter) -1 else combiningClass(out.last())
                if (previous == -1 || previous < cc) {
                    val composite = compose(out[starter], cp)
                    if (composite != null) {
                        out[starter] = composite
                        continue
                    }
                }
            }
            if (cc == 0) starter = out.size
            out.add(cp)
        }
        return out.toIntArray()
    }
}
