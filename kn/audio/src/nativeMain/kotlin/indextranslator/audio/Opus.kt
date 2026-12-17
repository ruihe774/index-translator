// libopus (include/opus.h): the encoder of the speech stream (OpusStream.kt) and the decoder of uploaded Ogg Opus
// recordings (OpusFile.kt). The library is the build of scripts/zigbuild_libopus.ts, linked at build time.

package indextranslator.audio

import indextranslator.audio.opus.OPUS_APPLICATION_RESTRICTED_CELT
import indextranslator.audio.opus.OPUS_GET_LOOKAHEAD_REQUEST
import indextranslator.audio.opus.OPUS_SET_BANDWIDTH_REQUEST
import indextranslator.audio.opus.OPUS_SET_BITRATE_REQUEST
import indextranslator.audio.opus.OPUS_SET_COMPLEXITY_REQUEST
import indextranslator.audio.opus.opus_decode_float
import indextranslator.audio.opus.opus_decoder_create
import indextranslator.audio.opus.opus_decoder_destroy
import indextranslator.audio.opus.opus_encode_float
import indextranslator.audio.opus.opus_encoder_create
import indextranslator.audio.opus.opus_encoder_ctl
import indextranslator.audio.opus.opus_encoder_destroy
import indextranslator.audio.opus.opus_strerror
import cnames.structs.OpusDecoder
import cnames.structs.OpusEncoder
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.get
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.allocArray

/** libopus refused a call. */
class OpusException(message: String) : Exception(message)

private fun check(what: String, status: Int): Int {
    if (status < 0) throw OpusException("$what: ${opus_strerror(status)?.toKString() ?: status}")
    return status
}

/**
 * The largest packet `opus_encode_float` is given room for: libopus's own recommendation (opus.h), far above what one
 * 20 ms frame at the speech stream's bitrate takes.
 */
private const val MAX_PACKET = 4000

/** The longest frame a packet can hold: 120 ms at 48 kHz. */
private const val MAX_FRAME = 5760

/** One libopus encoder (CELT only: no SILK or hybrid frames whatever the bitrate or complexity); [close] frees it. */
class OpusFrameEncoder(
    sampleRate: Int,
    private val channels: Int,
    bitrate: Int,
    complexity: Int,
    /** An `OPUS_BANDWIDTH_*`: the widest band coded. */
    bandwidth: Int,
) : AutoCloseable {
    private var encoder: CPointer<OpusEncoder>?

    /** The samples the encoder delays its output by, which a decoder drops (Ogg's pre-skip). */
    val lookahead: Int

    init {
        encoder = memScoped {
            val error = alloc<IntVar>()
            val created = opus_encoder_create(sampleRate, channels, OPUS_APPLICATION_RESTRICTED_CELT, error.ptr)
            check("opus_encoder_create", error.value)
            created ?: throw OpusException("opus_encoder_create returned no encoder")
        }
        try {
            // opus_encoder_ctl is variadic; its one extra argument here is an int, or a pointer to one for the getters.
            check("opus_encoder_ctl(bitrate)", opus_encoder_ctl(live(), OPUS_SET_BITRATE_REQUEST, bitrate))
            check("opus_encoder_ctl(complexity)", opus_encoder_ctl(live(), OPUS_SET_COMPLEXITY_REQUEST, complexity))
            check("opus_encoder_ctl(bandwidth)", opus_encoder_ctl(live(), OPUS_SET_BANDWIDTH_REQUEST, bandwidth))
            lookahead = memScoped {
                val out = alloc<IntVar>()
                check("OPUS_GET_LOOKAHEAD", opus_encoder_ctl(live(), OPUS_GET_LOOKAHEAD_REQUEST, out.ptr))
                out.value
            }
        } catch (e: Throwable) {
            close()
            throw e
        }
    }

    private fun live(): CPointer<OpusEncoder> = encoder ?: throw OpusException("the Opus encoder was destroyed")

    /** One packet of `frame`: interleaved samples in -1 to 1, a frame size Opus allows (2.5 to 120 ms). */
    fun encode(frame: FloatArray): ByteArray = memScoped {
        val packet = allocArray<UByteVar>(MAX_PACKET)
        val length = frame.usePinned { pinned ->
            check("opus_encode_float", opus_encode_float(live(), pinned.addressOf(0), frame.size / channels, packet, MAX_PACKET))
        }
        ByteArray(length) { packet[it].toByte() }
    }

    override fun close() {
        encoder?.let { opus_encoder_destroy(it) }
        encoder = null
    }
}

/** One libopus decoder; [close] frees it. */
class OpusFrameDecoder(sampleRate: Int, private val channels: Int) : AutoCloseable {
    private var decoder: CPointer<OpusDecoder>?
    private val pcm = FloatArray(MAX_FRAME * channels)

    init {
        decoder = memScoped {
            val error = alloc<IntVar>()
            val created = opus_decoder_create(sampleRate, channels, error.ptr)
            check("opus_decoder_create", error.value)
            created ?: throw OpusException("opus_decoder_create returned no decoder")
        }
    }

    /** The interleaved samples of one packet. */
    fun decode(packet: ByteArray): FloatArray {
        val handle = decoder ?: throw OpusException("the Opus decoder was destroyed")
        val samples = packet.usePinned { input ->
            pcm.usePinned { output ->
                check("opus_decode_float", opus_decode_float(handle, input.addressOf(0).reinterpret(), packet.size, output.addressOf(0), MAX_FRAME, 0))
            }
        }
        return pcm.copyOf(samples * channels)
    }

    override fun close() {
        decoder?.let { opus_decoder_destroy(it) }
        decoder = null
    }
}
