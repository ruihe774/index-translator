// Sample-rate conversion with libsoxr: the library scripts/zigbuild_soxr.ts builds, the one audio.cpp resamples with, so
// a speech stream that is re-encoded has gone through the same resampler as the voice.

package indextranslator.audio

import indextranslator.audio.soxr.soxr_oneshot
import indextranslator.audio.soxr.soxr_quality_spec_t
import kotlinx.cinterop.ULongVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlin.math.ceil

/**
 * libsoxr's quality spec: precision (bits), linear phase (50), passband end and stopband begin (fractions of the lower
 * Nyquist rate). A NULL spec is not libsoxr's "HQ" recipe: it rolls off from about 0.8 of Nyquist (-3.5 dB at 9 kHz,
 * -22 dB at 10 kHz for 22.05 kHz audio), which cut the top of the engine's speech before the Opus encoder; this one is
 * flat to 0.95 (10.4 kHz at 22.05 kHz).
 */
private const val PRECISION = 20.0
private const val PHASE_RESPONSE = 50.0
private const val PASSBAND_END = 0.95
private const val STOPBAND_BEGIN = 1.0

/**
 * `samples` (interleaved, `channels` of them) at `from` Hz as samples at `to` Hz. The output is `frames * to / from`
 * long, give or take the filter's edge. Safe to call from any thread.
 */
fun resample(samples: FloatArray, channels: Int, from: Int, to: Int): FloatArray {
    if (from == to) return samples
    val frames = samples.size / channels
    if (frames == 0) return FloatArray(0)
    val capacity = ceil(frames.toDouble() * to / from).toInt() + 64
    val out = FloatArray(capacity * channels)
    var produced = 0L
    memScoped {
        val spec = alloc<soxr_quality_spec_t>()
        spec.precision = PRECISION
        spec.phase_response = PHASE_RESPONSE
        spec.passband_end = PASSBAND_END
        spec.stopband_begin = STOPBAND_BEGIN
        spec.e = null
        spec.flags = 0u
        val done = alloc<ULongVar>()
        val made = alloc<ULongVar>()
        val error = samples.usePinned { input ->
            out.usePinned { output ->
                // soxr_error_t is a string, null when it worked; the io and runtime specs are left to their defaults
                // (32-bit float samples, interleaved).
                soxr_oneshot(
                    from.toDouble(), to.toDouble(), channels.convert(),
                    input.addressOf(0), frames.convert(), done.ptr,
                    output.addressOf(0), capacity.convert(), made.ptr,
                    null, spec.ptr, null,
                )
            }
        }
        if (error != null) throw IllegalStateException("libsoxr: ${error.toKString()}")
        produced = made.value.toLong()
    }
    return out.copyOf((produced * channels).toInt())
}
