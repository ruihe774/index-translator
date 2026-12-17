// WAV files in and out of the speech engine, which takes and returns float samples: voice recordings are decoded here,
// and what it synthesizes is written as 16-bit PCM.

package indextranslator.audio

import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** A recording that cannot be used; the message says what is wrong with it and is shown to the client. */
class UnusableAudio(message: String) : Exception(message)

/** Interleaved float samples in -1 to 1. */
class Pcm(val samples: FloatArray, val sampleRate: Int, val channels: Int) {
    val frames: Int get() = samples.size / channels
    val seconds: Double get() = frames.toDouble() / sampleRate

    fun withSamples(samples: FloatArray) = Pcm(samples, sampleRate, channels)

    /** One channel: the mean of all of them. */
    fun mono(): FloatArray {
        if (channels == 1) return samples
        val out = FloatArray(frames)
        for (i in out.indices) {
            var sum = 0f
            for (c in 0 until channels) sum += samples[i * channels + c]
            out[i] = sum / channels
        }
        return out
    }
}

/** What a recording holds, from its header: `frames` samples per channel. */
data class WavInfo(val sampleRate: Int, val channels: Int, val frames: Int)

private const val FORMAT_PCM = 1
private const val FORMAT_FLOAT = 3
private const val FORMAT_EXTENSIBLE = 0xfffe

internal fun ByteArray.u8(at: Int): Int = this[at].toInt() and 0xff
internal fun ByteArray.u16le(at: Int): Int = u8(at) or (u8(at + 1) shl 8)
internal fun ByteArray.i16le(at: Int): Int = (u16le(at) shl 16) shr 16
internal fun ByteArray.i32le(at: Int): Int = u16le(at) or (u16le(at + 2) shl 16)
internal fun ByteArray.u32le(at: Int): Long = i32le(at).toLong() and 0xffffffffL

internal fun ByteArray.ascii(from: Int, to: Int): String = CharArray(to - from) { Char(u8(from + it)) }.concatToString()

private fun ByteArray.tag(at: Int): String = ascii(at, at + 4)

internal fun ByteArray.put16(at: Int, v: Int) {
    this[at] = v.toByte()
    this[at + 1] = (v shr 8).toByte()
}

internal fun ByteArray.put32(at: Int, v: Int) {
    put16(at, v)
    put16(at + 2, v ushr 16)
}

internal fun ByteArray.putAscii(at: Int, s: String) = s.forEachIndexed { i, c -> this[at + i] = c.code.toByte() }

/** How the samples of a WAV file are laid out. */
private class WavLayout(val info: WavInfo, val format: Int, val bits: Int, val body: Int) {
    val width get() = bits / 8
}

private fun supported(format: Int, bits: Int): Boolean = when (format) {
    FORMAT_FLOAT -> bits == 32 || bits == 64
    FORMAT_PCM -> bits == 8 || bits == 16 || bits == 24 || bits == 32
    else -> false
}

/** The header of a WAV file. Throws [UnusableAudio] saying what is wrong with the file. */
private fun parseWav(bytes: ByteArray): WavLayout {
    if (bytes.size < 12 || bytes.tag(0) != "RIFF" || bytes.tag(8) != "WAVE") throw UnusableAudio("not a WAV file")
    var format = 0
    var bits = 0
    var encoding = ""
    var channels = 0
    var sampleRate = 0L
    var at = 12L
    while (at + 8 <= bytes.size) {
        val start = at.toInt()
        val size = bytes.u32le(start + 4)
        val body = start + 8
        when {
            bytes.tag(start) == "fmt " && body + 16 <= bytes.size -> {
                format = bytes.u16le(body)
                channels = bytes.u16le(body + 2)
                sampleRate = bytes.u32le(body + 4)
                bits = bytes.u16le(body + 14)
                // The real format is the first field of the sub-format GUID.
                if (format == FORMAT_EXTENSIBLE && size >= 26 && body + 26 <= bytes.size) format = bytes.u16le(body + 24)
                encoding = "format $format, $bits bits"
            }
            bytes.tag(start) == "data" -> {
                if (encoding.isEmpty()) throw UnusableAudio("the WAV file has no format before its audio")
                if (!supported(format, bits)) throw UnusableAudio("the WAV encoding is not supported ($encoding)")
                if (channels < 1 || sampleRate < 1) throw UnusableAudio("the WAV file has no channels or no sample rate")
                // A recorder that could not seek back leaves the size at zero or all ones: take what is there.
                val end = min(body + size, bytes.size.toLong()).toInt()
                val frames = (end - body) / (bits / 8) / channels
                if (frames < 1) throw UnusableAudio("the WAV file has no audio")
                return WavLayout(WavInfo(sampleRate.toInt(), channels, frames), format, bits, body)
            }
        }
        at = body + size + (size and 1)
    }
    throw UnusableAudio("the WAV file has no audio")
}

/** The format and length of a WAV file without decoding its audio. */
fun readWavInfo(bytes: ByteArray): WavInfo = parseWav(bytes).info

/**
 * Decodes a RIFF/WAVE file with integer PCM (8, 16, 24 or 32 bits) or float (32 or 64 bits) samples.
 * Throws [UnusableAudio] saying what is wrong with the file.
 */
fun readWav(bytes: ByteArray): Pcm {
    val layout = parseWav(bytes)
    val (sampleRate, channels, frames) = layout.info
    val out = FloatArray(frames * channels)
    val width = layout.width
    val body = layout.body
    when (layout.format to layout.bits) {
        FORMAT_PCM to 8 -> for (i in out.indices) out[i] = (bytes.u8(body + i) - 128) / 128f
        FORMAT_PCM to 16 -> for (i in out.indices) out[i] = bytes.i16le(body + i * 2) / 32768f
        FORMAT_PCM to 24 -> for (i in out.indices) {
            val at = body + i * 3
            out[i] = (((bytes[at + 2].toInt() shl 16) or bytes.u16le(at)) / 8388608.0).toFloat()
        }
        FORMAT_PCM to 32 -> for (i in out.indices) out[i] = (bytes.i32le(body + i * 4) / 2147483648.0).toFloat()
        FORMAT_FLOAT to 32 -> for (i in out.indices) out[i] = Float.fromBits(bytes.i32le(body + i * 4))
        else -> for (i in out.indices) {
            val at = body + i * width
            out[i] = Double.fromBits(bytes.u32le(at) or (bytes.u32le(at + 4) shl 32)).toFloat()
        }
    }
    return Pcm(out, sampleRate, channels)
}

/** RMS the voice is brought to, over its non-silent samples (-20 dBFS). */
private const val TARGET_RMS = 0.1

/** Samples below this (-40 dBFS) are pauses and noise floor, not counted in the loudness. */
private const val SILENCE_GATE = 0.01f
private const val PEAK_LIMIT = 0.98

/** With `relative`, the gate is this far under the recording's peak instead (-40 dB). */
private const val RELATIVE_GATE = 0.01f

/**
 * Simple loudness normalization: scales the samples so that the RMS of those above the silence gate is [TARGET_RMS],
 * but never so far that the peak passes [PEAK_LIMIT]. Not a standard (no K-weighting, no integration windows); a
 * recording with no sound above the gate is unchanged. With `relative` the gate is 40 dB under the recording's peak,
 * so one recorded far under -40 dBFS is brought up too (for speech recognition; a voice sample that quiet is noise).
 */
fun normalizeLoudness(pcm: Pcm, relative: Boolean = false): Pcm {
    var peak = 0f
    for (x in pcm.samples) peak = maxOf(peak, abs(x))
    val gate = if (relative) peak * RELATIVE_GATE else SILENCE_GATE
    var sum = 0.0
    var count = 0
    for (x in pcm.samples) {
        if (abs(x) > gate) {
            sum += x.toDouble() * x
            count++
        }
    }
    if (count == 0) return pcm
    val gain = min(TARGET_RMS / sqrt(sum / count), PEAK_LIMIT / peak)
    return pcm.withSamples(FloatArray(pcm.samples.size) { (pcm.samples[it] * gain).toFloat() })
}

/** A float sample (clamped to -1 to 1) as a 16-bit one, rounded. */
fun floatToInt16(s: Float): Int = if (s.isNaN()) 0 else (s.coerceIn(-1f, 1f) * 32767.0).roundToInt()

/** A WAV file with 16-bit PCM samples. */
fun writeWav(pcm: Pcm): ByteArray {
    val bytes = pcm.samples.size * 2
    val out = ByteArray(44 + bytes)
    out.putAscii(0, "RIFF")
    out.put32(4, 36 + bytes)
    out.putAscii(8, "WAVEfmt ")
    out.put32(16, 16)
    out.put16(20, FORMAT_PCM)
    out.put16(22, pcm.channels)
    out.put32(24, pcm.sampleRate)
    out.put32(28, pcm.sampleRate * pcm.channels * 2)
    out.put16(32, pcm.channels * 2)
    out.put16(34, 16)
    out.putAscii(36, "data")
    out.put32(40, bytes)
    for (i in pcm.samples.indices) out.put16(44 + i * 2, floatToInt16(pcm.samples[i]))
    return out
}
