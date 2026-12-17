package indextranslator.audio

import indextranslator.api.FeatureStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.flow.toList
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private fun tone(seconds: Double, rate: Int, channels: Int = 1): Pcm {
    val n = (seconds * rate).toInt()
    return Pcm(FloatArray(n * channels) { (0.3 * sin(2 * PI * 220 * (it / channels).toDouble() / rate)).toFloat() }, rate, channels)
}

private fun assertRefused(part: String, block: () -> Unit) {
    val e = assertFailsWith<UnusableAudio> { block() }
    assertTrue(part in e.message!!, "\"${e.message}\" should contain \"$part\"")
}

class SpeechSamplesTest {
    @Test
    fun a_sample_of_the_right_rate_and_length_is_taken() {
        val pcm = validateSample(writeWav(tone(3.0, 44_100)))
        assertEquals(44_100, pcm.sampleRate)
        validateSample(writeWav(tone(2.0, 44_100, 2)))
    }

    @Test
    fun a_sample_with_the_wrong_rate_channels_or_length_is_refused_with_the_reason() {
        assertRefused("the sample cannot be used: not a WAV file") { validateSample(ByteArray(10)) }
        assertRefused("the sample rate of 22050 Hz is not supported (it must be 44100 Hz)") { validateSample(writeWav(tone(3.0, 22_050))) }
        assertRefused("has 3 channels (at most 2)") { validateSample(writeWav(tone(2.0, 44_100, 3))) }
        assertRefused("the sample is too short (0.50 s; at least 1 s)") { validateSample(writeWav(tone(0.5, 44_100))) }
        assertRefused("the sample is too long (15.5 s; at most 15 s)") { validateSample(writeWav(tone(15.5, 44_100))) }
    }

    @Test
    fun an_ogg_opus_sample_is_decoded_and_resampled_to_the_samples_rate() = kotlinx.coroutines.test.runTest {
        val ogg = OpusStream(tone(3.0, 22_050)).use { it.pages().toList().reduce { a, b -> a + b } }
        val wav = opusSampleToWav(ogg)
        val pcm = validateSample(wav)
        assertEquals(1, pcm.channels)
        assertEquals(3.0, pcm.seconds, 0.01)
        // One longer than a sample may be is refused from its header.
        val long = OpusStream(tone(16.0, 24_000)).use { it.pages().toList().reduce { a, b -> a + b } }
        assertRefused("the sample is too long (16.0 s; at most 15 s)") { opusSampleToWav(long) }
        assertRefused("the sample cannot be used: not an Ogg file") { opusSampleToWav(wav) }
    }

    @Test
    fun a_recording_to_transcribe_is_checked_from_its_header() {
        assertEquals(2.0, validateRecording(writeWav(tone(2.0, 16_000)), WAV_TYPE), 1e-9)
        assertRefused("the sample rate of 8000 Hz is not supported (16000 to 48000 Hz)") { validateRecording(writeWav(tone(1.0, 8_000)), WAV_TYPE) }
        assertRefused("the recording has 3 channels (at most 2)") { validateRecording(writeWav(tone(1.0, 16_000, 3)), WAV_TYPE) }
        assertRefused("the recording cannot be used: not an Ogg file") { validateRecording(writeWav(tone(1.0, 16_000)), OPUS_TYPE) }
        assertRefused("the recording cannot be used: not a WAV file") { validateRecording(ByteArray(10), WAV_TYPE) }
    }

    @Test
    fun fixed_writes_decimals_as_javascript_does() {
        assertEquals("0.50", fixed(0.5, 2))
        assertEquals("15.5", fixed(15.5, 1))
        assertEquals("3", fixed(2.6, 0))
        assertEquals("0.05", fixed(0.05, 2))
    }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class LazyModelTest {
    @Test
    fun loads_once_for_concurrent_requests_and_frees_when_idle() = runTest {
        var loads = 0
        var unloads = 0
        val gate = CompletableDeferred<Unit>()
        val model = LazyModel(
            parentScope = backgroundScope, tag = "test", model = "model", idleUnload = 60, missing = { null },
            load = { gate.await(); loads++ }, unload = { unloads++ },
        )
        assertEquals(FeatureStatus.Stopped, model.state)
        val a = launch { model.ready() }
        val b = launch { model.ready() }
        advanceTimeBy(1)
        assertEquals(FeatureStatus.Starting, model.state)
        gate.complete(Unit)
        a.join()
        b.join()
        assertEquals(1, loads)
        assertEquals(FeatureStatus.Ready, model.state)
        val release = model.hold()
        advanceTimeBy(120_000)
        assertTrue(model.loaded, "held, so not freed")
        release()
        advanceTimeBy(59_000)
        assertTrue(model.loaded)
        advanceTimeBy(2_000)
        delay(1)
        assertFalse(model.loaded)
        assertEquals(1, unloads)
        model.ready()
        assertEquals(2, loads)
    }

    @Test
    fun a_model_loaded_after_its_request_left_is_freed_when_idle() = runTest {
        var unloads = 0
        val gate = CompletableDeferred<Unit>()
        val model = LazyModel(
            parentScope = backgroundScope, tag = "test", model = "model", idleUnload = 60, missing = { null },
            load = { gate.await() }, unload = { unloads++ },
        )
        val release = model.hold()
        val request = launch {
            try {
                model.ready()
            } finally {
                release()
            }
        }
        advanceTimeBy(1)
        // The client leaves during the load, which goes on without it
        request.cancel()
        request.join()
        gate.complete(Unit)
        advanceTimeBy(1)
        assertTrue(model.loaded)
        advanceTimeBy(61_000)
        delay(1)
        assertFalse(model.loaded)
        assertEquals(1, unloads)
    }

    @Test
    fun a_failed_load_is_recorded_and_tried_again_by_the_next_request() = runTest {
        var attempts = 0
        val model = LazyModel(
            parentScope = backgroundScope, tag = "test", model = "model", idleUnload = 0, missing = { null },
            load = { if (++attempts == 1) throw IllegalStateException("no memory") }, unload = {},
        )
        val e = assertFailsWith<SpeechException> { model.ready() }
        assertEquals("the model could not be loaded: no memory", e.message)
        assertEquals(FeatureStatus.Error, model.state)
        assertEquals("the model could not be loaded: no memory", model.error)
        model.ready()
        assertEquals(FeatureStatus.Ready, model.state)
        assertEquals(null, model.error)
    }

    @Test
    fun a_missing_model_is_unavailable_whatever_else_is_true() = runTest {
        val model = LazyModel(backgroundScope, "test", "model", 0, { "not installed" }, {}, {})
        assertEquals(FeatureStatus.Unavailable, model.state)
        assertEquals("not installed", model.error)
    }
}
