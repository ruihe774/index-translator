// The speech stream's compressed format: Ogg Opus, which every current browser decodes itself. A client names it with
// `Accept: audio/ogg`; the WAV the engine wrote is what a client that does not ask for it gets.
//
// The encoder is libopus (Opus.kt). It is given 48 kHz mono, so the engine's 22.05 kHz audio is resampled with libsoxr
// first (Soxr.kt). The engine returns the whole utterance at once, so what is streamed is the encoded file: pages of
// about a second, encoded as the client reads.

package indextranslator.audio

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn

/** Samples per frame: 20 ms at 48 kHz. */
private const val FRAME = 960
private const val RATE = 48_000

private const val BITRATE = 64_000

/**
 * 7 and up add libopus's tonality analysis, which steers CELT's bit allocation for music; on the example voices it
 * changed neither the size nor the segmental SNR (+0.2 dB) to speak of, and encoding took a third longer.
 */
private const val COMPLEXITY = 6

/** OPUS_BANDWIDTH_SUPERWIDEBAND (12 kHz): the engine's audio is 22.05 kHz, so nothing above 11 kHz is coded. */
private const val BANDWIDTH = 1104

/** Mono 48 kHz samples in -1 to 1 from the engine's audio: channels averaged, then resampled. */
private fun toEncoderRate(pcm: Pcm): FloatArray {
    val out = resample(pcm.mono(), 1, pcm.sampleRate, RATE)
    // The resampler overshoots a little at a full-scale edge; the encoder wants -1 to 1.
    for (i in out.indices) out[i] = out[i].coerceIn(-1f, 1f)
    return out
}

/**
 * The audio as an Ogg Opus stream, encoded a page at a time as [pages] is collected. The audio is resampled and the
 * encoder created here, so a failure is thrown by the constructor and the caller can fall back to WAV; [close] (also
 * called when [pages] ends, fails or is cancelled) frees the encoder.
 */
class OpusStream(pcm: Pcm) : AutoCloseable {
    private val samples = toEncoderRate(pcm)
    private val encoder = OpusFrameEncoder(RATE, 1, BITRATE, COMPLEXITY, BANDWIDTH)

    // The decoder drops the encoder's delay from the start; the audio is padded with silence until what it delays is
    // out as well, and the last packet is cut back to where the audio ends.
    private val target = samples.size + encoder.lookahead
    private val frames = (target + FRAME - 1) / FRAME
    private val mux = OggOpusMuxer(
        channels = 1,
        sampleRate = pcm.sampleRate,
        preSkip = encoder.lookahead,
        vendor = "index-translator, libopus",
    )
    private var collected = false

    /** The file in chunks: the first holds the headers and the first page. Collected once. */
    fun pages(): Flow<ByteArray> = flow {
        check(!collected) { "an Opus stream can be collected once" }
        collected = true
        try {
            var head: ByteArray? = mux.header()
            val input = FloatArray(FRAME)
            for (frame in 1..frames) {
                val from = (frame - 1) * FRAME
                input.fill(0f)
                if (from < samples.size) samples.copyInto(input, 0, from, minOf(from + FRAME, samples.size))
                val padding = if (frame == frames) frames * FRAME - target else 0
                val page = mux.addPacket(OpusPacket(encoder.encode(input), FRAME, FRAME - padding))
                if (page.isNotEmpty()) {
                    emit((head ?: ByteArray(0)) + page)
                    head = null
                }
            }
            emit((head ?: ByteArray(0)) + mux.finish())
        } finally {
            close()
        }
    }.flowOn(Dispatchers.Default)

    override fun close() = encoder.close()
}
