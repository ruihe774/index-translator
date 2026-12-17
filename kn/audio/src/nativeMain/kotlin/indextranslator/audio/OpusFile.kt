// Uploaded recordings in Ogg Opus (POST /voices, POST /transcriptions), beside WAV: demuxed by OggOpus.kt and decoded by
// libopus at 48 kHz, the rate Opus codes at.

package indextranslator.audio

import kotlin.math.pow

const val WAV_TYPE = "audio/wav"
const val OPUS_TYPE = "audio/ogg"

/** The media types an upload may have. libopus is linked, so Ogg Opus is always among them. */
val UPLOAD_TYPES: List<String> = listOf(WAV_TYPE, OPUS_TYPE)

/** The rate Opus is decoded at. */
const val OPUS_RATE = 48_000

/** Whether the file starts like an Ogg file rather than a WAV one. */
private fun ByteArray.isOgg() = size >= 4 && this[0] == 0x4f.toByte() && this[1] == 0x67.toByte() &&
    this[2] == 0x67.toByte() && this[3] == 0x53.toByte()

/** The format and length of an Ogg Opus file, from its pages, without decoding. Throws [UnusableAudio]. */
fun readOggOpusInfo(bytes: ByteArray): WavInfo {
    val ogg = demuxOggOpus(bytes)
    return WavInfo(OPUS_RATE, ogg.head.channels, ogg.frames)
}

/**
 * Decodes an Ogg Opus file at 48 kHz: the pre-skip is dropped, the end cut at the last granule position and the
 * header's output gain applied. Throws [UnusableAudio] saying what is wrong with the file.
 */
fun readOggOpus(bytes: ByteArray): Pcm {
    val ogg = demuxOggOpus(bytes)
    val channels = ogg.head.channels
    val samples = FloatArray(ogg.frames * channels)
    OpusFrameDecoder(OPUS_RATE, channels).use { decoder ->
        var skip = ogg.head.preSkip * channels
        var at = 0
        for (packet in ogg.packets) {
            if (at >= samples.size) break
            // A packet whose table of contents was fine can still be one libopus refuses
            val count = try {
                decoder.decode(packet)
            } catch (e: OpusException) {
                throw UnusableAudio("the Opus audio is damaged (${e.message})", e)
            }
            var from = 0
            if (skip > 0) {
                val dropped = minOf(skip, count)
                from = dropped
                skip -= dropped
            }
            val kept = minOf(count - from, samples.size - at)
            // Straight from the decoder's buffer: no array per packet, of which a long recording has tens of thousands
            decoder.output.copyInto(samples, at, from, from + kept)
            at += kept
        }
    }
    if (ogg.head.outputGain != 0) {
        val gain = 10.0.pow(ogg.head.outputGain / (20.0 * 256)).toFloat()
        for (i in samples.indices) samples[i] *= gain
    }
    return Pcm(samples, OPUS_RATE, channels)
}

/** The header of an uploaded recording of media type `type` (one of [UPLOAD_TYPES]). Throws [UnusableAudio]. */
fun readRecordingInfo(bytes: ByteArray, type: String): WavInfo =
    if (type == OPUS_TYPE) readOggOpusInfo(bytes) else readWavInfo(bytes)

/** Decodes an uploaded recording that [readRecordingInfo] accepted, WAV or Ogg Opus told apart by its first bytes. */
fun readRecording(bytes: ByteArray): Pcm = if (bytes.isOgg()) readOggOpus(bytes) else readWav(bytes)
