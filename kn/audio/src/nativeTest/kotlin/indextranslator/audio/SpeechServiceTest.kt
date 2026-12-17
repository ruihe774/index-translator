// The speech service against the real libraries and models (../models, ../vendor); skipped without the models. Each test
// loads the speech model once, so they are short.

package indextranslator.audio

import indextranslator.api.FeatureStatus
import indextranslator.api.TranscriptionStage
import indextranslator.core.Config
import indextranslator.core.exists
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.TimeSource

private fun repository(): Path? = listOf(".", "..", "../..").map(::Path).firstOrNull {
    Path(it, "models", "IndexTTS2.5-GGUF").exists()
}

class SpeechServiceTest {
    private fun withService(block: suspend CoroutineScope.(SpeechService, Config) -> Unit) {
        val root = repository() ?: return println("skipped: no models directory")
        val config = Config.load(emptyMap(), root = root)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val service = SpeechService(config, scope)
        try {
            runBlocking { withTimeout(120_000) { block(this, service, config) } }
        } finally {
            runBlocking { service.stop() }
        }
    }

    private suspend fun speak(
        service: SpeechService,
        text: String,
        voice: String = "voice_01",
        lang: String = "en",
    ): Pcm = service.synthesize(SpeechRequest(text, lang, voice, 1.0)) {}

    @Test
    fun synthesizes_wav_in_the_voice_of_an_installed_recording() = withService { service, _ ->
        assertEquals(FeatureStatus.Stopped, service.state)
        assertTrue(service.voices().any { it.id == "voice_01" })
        val pcm = speak(service, "Hello, this is a test.")
        assertEquals(FeatureStatus.Ready, service.state)
        assertEquals(22_050, pcm.sampleRate)
        assertEquals(1, pcm.channels)
        assertTrue(pcm.seconds in 1.0..6.0, "seconds ${pcm.seconds}")
        assertTrue(pcm.samples.any { kotlin.math.abs(it) > 0.05f })
    }

    @Test
    fun an_uploaded_voice_is_listed_used_and_forgotten() = withService { service, _ ->
        val sample = speak(service, "This is the sample of another voice, spoken for the test.")
        val wav = writeWav(Pcm(resample(sample.samples, 1, sample.sampleRate, SAMPLE_RATE), SAMPLE_RATE, 1))
        val voice = service.addVoice("Test voice", wav)
        assertTrue(voice.id.startsWith(UPLOAD_PREFIX))
        assertTrue(service.voices().any { it == voice })
        assertTrue(speak(service, "And now with the upload.", voice.id).seconds > 0.5)
        assertTrue(service.removeVoice(voice.id))
        assertTrue(!service.removeVoice(voice.id))
        assertFailsWith<SpeechException> { speak(service, "Gone.", voice.id) }
        assertFailsWith<UnusableAudio> { service.addVoice("short", writeWav(Pcm(FloatArray(100), SAMPLE_RATE, 1))) }
    }

    @Test
    fun a_cancelled_utterance_is_stopped_by_the_engine_before_done_is_called() = withService { service, _ ->
        speak(service, "Warm up, so the model is loaded.")
        val done = kotlinx.atomicfu.atomic(false)
        val text = "今天天气很好，我们一起去公园散步吧。".repeat(15)
        val started = TimeSource.Monotonic.markNow()
        val job = async { service.synthesize(SpeechRequest(text, "zh", "voice_01", 1.0)) { done.value = true } }
        delay(2_000)
        job.cancelAndJoin()
        // The caller is free at once; the slot is released when the engine has stopped, within a step or two.
        var waited = 0
        while (!done.value && waited++ < 200) delay(50)
        assertTrue(done.value, "done was never called")
        assertTrue(started.elapsedNow().inWholeMilliseconds < 9_000, "the engine ran the utterance to its end")
    }

    @Test
    fun transcribes_what_it_reads_aloud_with_times() = withService { service, _ ->
        val first = speak(service, "Hello, this is a short test of reading aloud.")
        val silence = FloatArray(first.sampleRate * 3)
        val recording = writeWav(Pcm(silence + first.samples, first.sampleRate, 1))
        val file = AnonymousFile.create(recording)
        try {
            val seen = mutableListOf<TranscribeProgress>()
            val done = service.transcribe(TranscribeRequest(file, SeparateMode.Off)) { synchronizedAdd(seen, it) }
            assertTrue(
                seen.first() is TranscribeProgress.Stage &&
                    (seen.first() as TranscribeProgress.Stage).stage == TranscriptionStage.Transcribing,
            )
            val segments = seen.filterIsInstance<TranscribeProgress.Found>().map { it.segment }
            assertTrue(segments.isNotEmpty(), "no segments")
            assertTrue("hello" in segments.joinToString(" ") { it.text }.lowercase())
            // The times are on the recording, which starts with 3 s of silence that the cut removed.
            assertTrue(segments.first().start in 2.5..4.0, "start ${segments.first().start}")
            assertEquals(false, done.truncated)
            assertEquals(false, done.separated)
            assertTrue(done.trimmed)
            assertEquals(
                recording.size.let {
                    readWavInfo(recording).frames.toDouble() / first.sampleRate
                },
                done.duration,
                1e-6,
            )
            val closed = AnonymousFile.create(ByteArray(10))
            closed.close()
            assertFailsWith<SpeechException> { service.transcribe(TranscribeRequest(closed, SeparateMode.Off)) {} }
        } finally {
            file.close()
        }
        assertNotNull(service.voices())
    }

    private val lock = kotlinx.atomicfu.locks.SynchronizedObject()
    private fun synchronizedAdd(list: MutableList<TranscribeProgress>, item: TranscribeProgress) =
        kotlinx.atomicfu.locks.synchronized(lock) { list += item }
}
