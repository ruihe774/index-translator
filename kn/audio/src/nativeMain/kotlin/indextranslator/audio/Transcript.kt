// The parts of a transcription that need no engine, so tests can reach them: cutting the silence out of a recording
// (from Silero VAD's spans) and mapping times on the cut back, reading MOSS-Transcribe-Diarize's text while it is
// written, and noticing when it only repeats itself.

package indextranslator.audio

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** The rate the recording is brought to for Silero VAD and MOSS, which both work at 16 kHz. */
const val TRANSCRIBE_RATE = 16_000

/** One stretch of the transcript. Times in seconds on the uploaded recording. */
data class Segment(
    val start: Double,
    val end: Double,
    /** MOSS's label, `S01`, `S02`, ...: the same speaker within one transcription, nothing more. */
    val speaker: String,
    val text: String,
)

/**
 * The recording is cut to its speech only when more than this share of it is silence. MOSS alone dropped an utterance
 * after a long silence and drifted at segment edges in noise, which the cut fixed; on a meeting with little silence
 * the cut made diarization worse (DER 28.8% to 34.6%).
 */
const val TRIM_SILENCE_SHARE = 0.3

/** CED-tiny, which `fetch_models.ts` puts beside MOSS: what `separate: auto` asks where there is music. */
const val MUSIC_MODEL_FILE = "ced-tiny-f32.gguf"

/** CED hears music in a window at this probability; speech alone scored at most 0.16, music under talk 0.6 to 0.8. */
private const val MUSIC_SCORE = 0.3

/** CED was trained on 10 s clips; one every 5 s covers the whole recording (30 minutes take about 8 s on the CPU). */
private const val MUSIC_WINDOW_SECONDS = 10
private const val MUSIC_HOP_SECONDS = 5

/** Separated beyond a window that has music (its music may start or end anywhere inside the window next to it). */
private const val MUSIC_PAD_SECONDS = 2

/**
 * Two stretches of music this close are separated as one: RoFormer works in 8 s chunks, and every stretch costs at
 * least one and its context on both sides.
 */
private const val MUSIC_JOIN_SECONDS = 8

/**
 * The [start, end) sample ranges CED hears of a recording of `total` samples: 10 s every 5 s, the last one ending with
 * the recording, so every sample is heard.
 */
fun musicWindows(total: Int, rate: Int): List<IntRange> {
    // Under a second there is too little for CED (and for music to matter).
    if (total < rate) return emptyList()
    val size = min(total, MUSIC_WINDOW_SECONDS * rate)
    val hop = MUSIC_HOP_SECONDS * rate
    val out = mutableListOf<IntRange>()
    var at = 0
    while (at + size < total) {
        out += at until at + size
        at += hop
    }
    out += total - size until total
    return out
}

/**
 * The [start, end) sample ranges of a recording of `total` samples to separate, given CED's Music scores of its
 * `windows` ([musicWindows]): those that have music, padded and joined, in order.
 */
fun musicRegions(windows: List<IntRange>, scores: List<Double>, total: Int, rate: Int): List<IntRange> {
    val pad = MUSIC_PAD_SECONDS * rate
    val join = MUSIC_JOIN_SECONDS * rate
    val out = mutableListOf<IntArray>()
    windows.forEachIndexed { i, window ->
        if (scores[i] < MUSIC_SCORE) return@forEachIndexed
        val from = max(0, window.first - pad)
        val to = min(total, window.last + 1 + pad)
        val last = out.lastOrNull()
        if (last != null && from - last[1] < join) last[1] = max(last[1], to) else out += intArrayOf(from, to)
    }
    // A short gap at either end is separated too, for the same reason.
    out.firstOrNull()?.let { if (it[0] < join) it[0] = 0 }
    out.lastOrNull()?.let { if (total - it[1] < join) it[1] = total }
    return out.map { it[0] until it[1] }
}

/** Separated audio is faded in over this at a stretch's edges, so the music does not stop with a click. */
private const val SPLICE_SECONDS = 0.5

/**
 * Writes `vocals`, the separated samples from `from` on, over mono `samples`, fading from one to the other over
 * [SPLICE_SECONDS] inside each edge that is not one of the recording's.
 */
fun splice(samples: FloatArray, from: Int, vocals: FloatArray, vocalsFrom: Int, rate: Int) {
    val length = min(vocals.size - vocalsFrom, samples.size - from)
    val fade = min((SPLICE_SECONDS * rate).roundToInt(), length / 2)
    val fadeIn = if (from > 0) fade else 0
    val fadeOut = if (from + length < samples.size) fade else 0
    for (i in 0 until length) {
        var w = 1.0
        if (i < fadeIn) w = (i + 0.5) / fadeIn
        if (length - i <= fadeOut) w = min(w, (length - i - 0.5) / fadeOut)
        samples[from + i] = (w * vocals[vocalsFrom + i] + (1 - w) * samples[from + i]).toFloat()
    }
}

/** Kept on each side of a stretch of speech (Silero ends it tight). */
private const val PAD_SECONDS = 0.2

/** Silence put between two kept stretches, so MOSS still hears a pause. */
private const val JOIN_SECONDS = 0.5

/** A kept stretch: samples [from, to) of the recording, placed at sample `at` of the cut one. */
data class Piece(val from: Int, val to: Int, val at: Int) {
    val length: Int get() = to - from
}

/**
 * What to keep of a recording of `total` samples at `rate` given its stretches of speech, or null when it is to be
 * transcribed whole: at most [TRIM_SILENCE_SHARE] of it is silence, or Silero found no speech (singing it may miss;
 * MOSS then decides).
 */
fun cutPlan(spans: List<LongRange>, total: Int, rate: Int): List<Piece>? {
    val speech = spans.sumOf { max(0L, min(it.last + 1, total.toLong()) - max(it.first, 0L)) }
    if (speech == 0L || speech >= (1 - TRIM_SILENCE_SHARE) * total) return null
    val pad = (PAD_SECONDS * rate).roundToInt()
    val join = (JOIN_SECONDS * rate).roundToInt()
    // Padded and merged: a gap no longer than the joining silence is kept as it is.
    val kept = mutableListOf<IntArray>()
    for (span in spans.sortedBy { it.first }) {
        val from = max(0L, span.first - pad).toInt()
        val to = min(total.toLong(), span.last + 1 + pad).toInt()
        val last = kept.lastOrNull()
        if (last != null && from - last[1] <= join) {
            last[1] = max(last[1], to)
        } else if (to > from) {
            kept += intArrayOf(from, to)
        }
    }
    var at = 0
    return kept.map { (from, to) ->
        Piece(from, to, at).also { at += to - from + join }
    }
}

/** The cut recording: the pieces of mono `samples` in order, with [JOIN_SECONDS] of silence between them. */
fun cutAudio(samples: FloatArray, pieces: List<Piece>): FloatArray {
    val last = pieces.lastOrNull()
    val out = FloatArray(if (last != null) last.at + last.length else 0)
    for (p in pieces) samples.copyInto(out, p.at, p.from, p.to)
    return out
}

/** A time in seconds on the cut recording as one on the original; a time in a joining silence goes to the nearer edge. */
fun toOriginal(seconds: Double, pieces: List<Piece>, rate: Int): Double {
    val at = seconds * rate
    val last = pieces.lastOrNull() ?: return seconds
    for (i in pieces.indices) {
        val p = pieces[i]
        val prev = pieces.getOrNull(i - 1)
        if (at < p.at) {
            // In the silence before p (never before the first piece, which starts the cut recording).
            val prevEnd = if (prev != null) prev.at + prev.length else 0
            return (if (prev != null && at - prevEnd < p.at - at) prev.to else p.from).toDouble() / rate
        }
        if (at <= p.at + p.length) return (p.from + at - p.at) / rate
    }
    return last.to.toDouble() / rate
}

/**
 * Token budget of MOSS for `seconds` of audio. audio.cpp reserves the model's cache for the prompt (12.5 audio tokens
 * a second) plus this budget, so it is VRAM: 30 minutes with 20,000 tokens took 15.9 of 16 GiB beside the translation
 * model. Speech measured at about 7 tokens a second (an English meeting, Japanese dialogue); the rest is room for fast
 * talkers.
 */
fun maxTokens(seconds: Double): Int = 512 + ceil(11 * seconds).toInt()

/**
 * A segment still open after this many characters is MOSS drawing out one sound forever (a long drawn-out vowel went
 * on until the token budget ran out); the longest real ones were under 60 characters of Japanese.
 */
private const val MAX_UNFINISHED = 1000

// MOSS writes `[start][Sxx]text[end]` segments one after another, times in seconds; the pattern is audio.cpp's.
private const val NUMBER = "([0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)"
private val SEGMENT = Regex("\\[$NUMBER]\\s*\\[(S[0-9]+)]([\\s\\S]*?)\\[$NUMBER](?=\\s*(?:\\[|\\z))")

/**
 * Reads MOSS's output while it is written: [push] takes each new piece of text and answers the segments it
 * completed. A segment counts as complete once the next one begins, since until then its text could go on; [end]
 * answers the rest. Times are on the recording MOSS heard.
 */
class SegmentReader {
    private val text = StringBuilder()

    fun push(piece: String): List<Segment> {
        text.append(piece)
        return take(final = false)
    }

    fun end(): List<Segment> = take(final = true)

    /** Whether the segment being written never ends (MOSS caught in a loop inside one), so it should be stopped. */
    val runaway: Boolean get() = text.length > MAX_UNFINISHED

    private fun take(final: Boolean): List<Segment> {
        val out = mutableListOf<Segment>()
        // [text] holds only what is not answered yet: the consumed prefix is dropped below, so each piece costs its own
        // length (plus the open segment's), not the transcript's.
        var from = 0
        while (true) {
            val m = SEGMENT.find(text, from) ?: break
            val after = m.range.last + 1
            if (!final && !opensSegment(text, after)) break
            from = after
            val start = m.groupValues[1].toDouble()
            val end = m.groupValues[4].toDouble()
            val body = m.groupValues[3].trim()
            if (end >= start && body.isNotEmpty()) out += Segment(start, end, m.groupValues[2], body)
        }
        text.deleteRange(0, from)
        return out
    }

    /** Whether the text from `at` is whitespace and then `[`. */
    private fun opensSegment(s: CharSequence, at: Int): Boolean {
        var i = at
        while (i < s.length && s[i].isWhitespace()) i++
        return i < s.length && s[i] == '['
    }
}

/** The same text this many times in a row is MOSS caught in a loop (it does so on music), not speech. */
private const val MAX_REPEATS = 6

/** Seconds past the end of the recording a segment may start at before MOSS is taken to be making it up. */
private const val PAST_END_SECONDS = 2

/** Watches the segments of one transcription and says when MOSS has stopped transcribing and only repeats itself. */
class LoopGuard(private val seconds: Double) {
    private var last = ""
    private var repeats = 0

    /** True when the transcription should be stopped at `s`, which is then dropped. */
    fun looping(s: Segment): Boolean {
        if (s.start > seconds + PAST_END_SECONDS) return true
        repeats = if (s.text == last) repeats + 1 else 1
        last = s.text
        return repeats >= MAX_REPEATS
    }
}
