package indextranslator.audio

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private fun tone(seconds: Double, rate: Int, channels: Int = 1): Pcm {
    val n = (seconds * rate).toInt()
    val samples = FloatArray(n * channels)
    for (i in 0 until n) {
        val t = i.toDouble() / rate
        for (c in 0 until channels) {
            samples[i * channels + c] = (0.4 * sin(2 * PI * (200 + 50 * t) * t) * (if (c == 0) 1.0 else 0.5)).toFloat()
        }
    }
    return Pcm(samples, rate, channels)
}

private fun rms(a: FloatArray) = sqrt(a.sumOf { it.toDouble() * it } / a.size)

class OpusCodecTest {
    @Test
    fun resampling_changes_the_length_by_the_ratio_and_keeps_the_tone() {
        val pcm = tone(1.0, 22_050)
        val up = resample(pcm.samples, 1, 22_050, 48_000)
        assertTrue(abs(up.size - 48_000) <= 8, "length ${up.size}")
        assertEquals(rms(pcm.samples), rms(up), 0.01)
        val stereo = tone(0.5, 44_100, 2)
        val down = resample(stereo.samples, 2, 44_100, 16_000)
        assertTrue(abs(down.size / 2 - 8000) <= 8)
        assertEquals(down.size % 2, 0)
        assertContentEquals(pcm.samples, resample(pcm.samples, 1, 22_050, 22_050))
    }

    @Test
    fun an_opus_stream_is_chunked_ogg_that_decodes_back_in_time() = runTest {
        val pcm = tone(2.5, 48_000)
        val chunks = OpusStream(pcm).use { it.pages().toList() }
        assertTrue(chunks.size > 2)
        val bytes = chunks.reduce { a, b -> a + b }
        // About 64 kbit/s: less than a tenth of 16-bit PCM at 48 kHz.
        assertTrue(bytes.size < pcm.samples.size * 2 * 0.15, "size ${bytes.size}")
        val ogg = demuxOggOpus(bytes)
        assertEquals(1, ogg.head.channels)
        assertTrue(ogg.head.preSkip > 0 && ogg.head.preSkip % 3 == 0)
        assertEquals(2.5 * 48_000, ogg.frames.toDouble())
        // Every packet is a 20 ms super-wideband CELT frame: TOC config 27, code 0.
        for (p in ogg.packets) {
            assertEquals(27, p.u8(0) shr 3)
            assertEquals(0, p.u8(0) and 3)
        }
        val back = readOggOpus(bytes)
        assertEquals(48_000, back.sampleRate)
        assertEquals(ogg.frames, back.frames)
        // The same tone: compare the level, and that the decoded signal follows the original in time (the cross
        // correlation at no lag beats the ones a few milliseconds off).
        assertEquals(rms(pcm.samples), rms(back.samples), 0.02)
        fun corr(lag: Int): Double {
            var s = 0.0
            for (i in 4800 until 40_000) s += pcm.samples[i].toDouble() * back.samples[i + lag]
            return s
        }
        assertTrue(corr(0) > corr(24) && corr(0) > corr(-24), "in time")
    }

    @Test
    fun a_stream_of_22_khz_stereo_speech_audio_keeps_its_duration() = runTest {
        val pcm = tone(1.0, 22_050, 2)
        val back = OpusStream(pcm).use { readOggOpus(it.pages().toList().reduce { a, b -> a + b }) }
        assertEquals(48_000, back.frames, "frames ${back.frames}")
    }

    @Test
    fun recordings_are_told_apart_by_their_first_bytes() {
        val ogg = OpusStream(tone(0.5, 24_000)).use { stream ->
            kotlinx.coroutines.runBlocking { stream.pages().toList() }.reduce { a, b ->
                a +
                    b
            }
        }
        val info = readRecordingInfo(ogg, OPUS_TYPE)
        assertEquals(WavInfo(48_000, 1, 24_000), info)
        assertEquals(24_000, readRecording(ogg).frames)
        val wav = writeWav(tone(0.25, 16_000))
        assertEquals(WavInfo(16_000, 1, 4_000), readRecordingInfo(wav, WAV_TYPE))
        assertEquals(4_000, readRecording(wav).frames)
        assertFailsWith<UnusableAudio> { readRecordingInfo(wav, OPUS_TYPE) }
    }

    @Test
    fun anonymous_files_are_read_back_by_descriptor_and_closed_once() {
        val before = openAnonymousFiles()
        val bytes = ByteArray(200_000) { (it % 251).toByte() }
        val file = AnonymousFile.create(bytes)
        assertEquals(before + 1, openAnonymousFiles())
        assertContentEquals(bytes, file.readAll())
        // From the start again, whatever was read before.
        assertContentEquals(bytes, file.readAll())
        file.close()
        file.close()
        assertEquals(before, openAnonymousFiles())
        assertFailsWith<IllegalStateException> { file.readAll() }
    }
}
