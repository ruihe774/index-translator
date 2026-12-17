package indextranslator.audio

import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

class WavTest {
    private fun tone(amp: Float, silence: Int = 0): Pcm {
        val samples = FloatArray(8000 + silence)
        for (i in 0 until 8000) samples[i] = amp * sin(i * 0.1).toFloat()
        return Pcm(samples, 8000, 1)
    }

    private fun rms(samples: FloatArray) = sqrt(samples.sumOf { it.toDouble() * it } / samples.size)

    @Test
    fun brings_quiet_and_loud_voices_to_the_same_level() {
        assertEquals(0.1, rms(normalizeLoudness(tone(0.05f)).samples), 0.05)
        assertEquals(0.1, rms(normalizeLoudness(tone(0.14f)).samples), 0.05)
    }

    @Test
    fun pauses_do_not_count_and_the_peak_stays_below_full_scale() {
        val out = normalizeLoudness(tone(0.05f, 8000))
        assertTrue(out.samples.maxOf { abs(it) } <= 0.98f + 1e-6f)
        assertEquals(0.1, rms(out.samples.copyOf(8000)), 0.05)
    }

    @Test
    fun silence_and_a_recording_under_the_gate_are_left_alone_unless_the_gate_is_relative() {
        val silent = Pcm(FloatArray(100), 8000, 1)
        assertSame(silent, normalizeLoudness(silent))
        val quiet = tone(0.005f)
        assertSame(quiet, normalizeLoudness(quiet))
        assertEquals(0.1, rms(normalizeLoudness(quiet, relative = true).samples), 0.05)
        val out = normalizeLoudness(tone(0.005f, 8000), relative = true)
        assertEquals(0.1, rms(out.samples.copyOf(8000)), 0.05)
    }

    private fun le(vararg bytes: Int) = ByteArray(bytes.size) { bytes[it].toByte() }

    private fun ints16(vararg v: Int) = ByteArray(v.size * 2).also { b ->
        v.forEachIndexed { i, x ->
            b[i * 2] = x.toByte()
            b[i * 2 + 1] = (x shr 8).toByte()
        }
    }

    private fun floats(vararg v: Float) = ByteArray(v.size * 4).also { b ->
        v.forEachIndexed { i, x ->
            val bits = x.toRawBits()
            repeat(4) { k -> b[i * 4 + k] = (bits shr (8 * k)).toByte() }
        }
    }

    private fun doubles(vararg v: Double) = ByteArray(v.size * 8).also { b ->
        v.forEachIndexed { i, x ->
            val bits = x.toRawBits()
            repeat(8) { k -> b[i * 8 + k] = (bits shr (8 * k)).toByte() }
        }
    }

    /** A WAV file around `data`, the bytes of the samples. */
    private fun wav(
        data: ByteArray,
        format: Int,
        bits: Int,
        channels: Int = 1,
        rate: Int = 16_000,
        extra: ByteArray = ByteArray(0),
        extensible: Boolean = false,
        declaredSize: Long? = null,
    ): ByteArray {
        val fmtSize = if (extensible) 40 else 16
        val out = ByteArray(12 + 8 + fmtSize + extra.size + 8 + data.size)
        fun p16(at: Int, v: Int) {
            out[at] = v.toByte()
            out[at + 1] = (v shr 8).toByte()
        }
        fun p32(at: Int, v: Long) {
            p16(at, v.toInt())
            p16(at + 2, (v shr 16).toInt())
        }
        fun ascii(at: Int, s: String) = s.forEachIndexed { i, c -> out[at + i] = c.code.toByte() }
        ascii(0, "RIFF")
        p32(4, (out.size - 8).toLong())
        ascii(8, "WAVEfmt ")
        p32(16, fmtSize.toLong())
        p16(20, if (extensible) 0xfffe else format)
        p16(22, channels)
        p32(24, rate.toLong())
        p32(28, (rate * channels * bits / 8).toLong())
        p16(32, channels * bits / 8)
        p16(34, bits)
        if (extensible) {
            p16(36, 22)
            p16(44, format)
        }
        var at = 20 + fmtSize
        extra.copyInto(out, at)
        at += extra.size
        ascii(at, "data")
        p32(at + 4, declaredSize ?: data.size.toLong())
        data.copyInto(out, at + 8)
        return out
    }

    @Test
    fun reads_16_bit_pcm() {
        val pcm = readWav(wav(ints16(0, 16384, -32768, 32767), 1, 16))
        assertEquals(16_000, pcm.sampleRate)
        assertEquals(1, pcm.channels)
        assertContentEquals(floatArrayOf(0f, 0.5f, -1f, 32767f / 32768f), pcm.samples)
    }

    @Test
    fun reads_8_24_and_32_bit_pcm() {
        assertContentEquals(floatArrayOf(0f, -1f, 0.5f), readWav(wav(le(128, 0, 192), 1, 8)).samples)
        val s24 = le(0x00, 0x00, 0x40, 0x00, 0x00, 0x80, 0xff, 0xff, 0xff)
        assertContentEquals(floatArrayOf(0.5f, -1f, -1f / 0x800000), readWav(wav(s24, 1, 24)).samples)
        val s32 = le(0, 0, 0, 0x40, 0, 0, 0, 0x80)
        assertContentEquals(floatArrayOf(0.5f, -1f), readWav(wav(s32, 1, 32)).samples)
    }

    @Test
    fun reads_32_and_64_bit_float() {
        val f32 = readWav(wav(floats(0.25f, -0.75f), 3, 32, rate = 48_000))
        assertEquals(48_000, f32.sampleRate)
        assertContentEquals(floatArrayOf(0.25f, -0.75f), f32.samples)
        assertContentEquals(floatArrayOf(0.25f, -0.75f), readWav(wav(doubles(0.25, -0.75), 3, 64)).samples)
    }

    @Test
    fun keeps_stereo_interleaved_and_drops_an_incomplete_last_frame() {
        val pcm = readWav(wav(ints16(16384, -16384, 8192, -8192, 4096), 1, 16, channels = 2))
        assertEquals(2, pcm.channels)
        assertContentEquals(floatArrayOf(0.5f, -0.5f, 0.25f, -0.25f), pcm.samples)
    }

    @Test
    fun reads_the_extensible_format_and_skips_chunks_before_the_audio() {
        // An odd-sized chunk is followed by a padding byte.
        val list = le(0x4c, 0x49, 0x53, 0x54, 3, 0, 0, 0, 1, 2, 3, 0)
        val pcm = readWav(wav(ints16(16384), 1, 16, extensible = true, extra = list))
        assertContentEquals(floatArrayOf(0.5f), pcm.samples)
    }

    @Test
    fun a_data_size_the_recorder_never_filled_in_means_the_rest_of_the_file() {
        val data = ints16(16384, -16384)
        for (declared in listOf(0xffffffffL, data.size + 100L)) {
            assertContentEquals(floatArrayOf(0.5f, -0.5f), readWav(wav(data, 1, 16, declaredSize = declared)).samples)
        }
    }

    private fun assertMessage(part: String, block: () -> Unit) {
        val e = assertFailsWith<UnusableAudio> { block() }
        assertTrue(part in e.message!!, "\"${e.message}\" should contain \"$part\"")
    }

    @Test
    fun says_what_is_wrong_with_a_file_it_cannot_use() {
        assertMessage("not a WAV file") { readWav(ByteArray(64)) }
        assertMessage("not a WAV file") { readWav("RIFF".encodeToByteArray()) }
        assertMessage("not supported (format 6, 8 bits)") { readWav(wav(ByteArray(8), 6, 8)) }
        assertMessage("no audio") { readWav(wav(ByteArray(0), 1, 16)) }
        assertMessage("no channels") { readWav(wav(ByteArray(4), 1, 16, channels = 0)) }
        assertMessage("no audio") { readWav(wav(ByteArray(4), 1, 16).copyOf(36)) }
    }

    @Test
    fun writes_16_bit_pcm_that_reads_back_clipped_to_the_range() {
        val file = writeWav(Pcm(floatArrayOf(0f, 0.5f, -0.5f, 2f, -2f), 22_050, 1))
        assertEquals(44 + 10, file.size)
        assertEquals((file.size - 8).toLong(), file.u32le(4))
        assertEquals(1, file.u16le(20))
        assertEquals(22_050L, file.u32le(24))
        assertEquals(44_100L, file.u32le(28))
        assertEquals(16, file.u16le(34))
        val back = readWav(file)
        assertEquals(22_050, back.sampleRate)
        assertContentEquals(listOf(0f, 0.5f, -0.5f, 1f, -1f), back.samples.map { kotlin.math.round(it * 1000) / 1000 })
    }
}
