// What runs on the thread that owns libaudiocpp. FFI calls block, so they run there and the request coroutines stay
// free to answer. Every call is handled to its end before the next one (the thread is a single-thread dispatcher):
// loads, unloads and utterances run in arrival order. While this thread is inside the library it reads no messages, so
// an utterance is stopped through memory it shares with the request, an [AbortFlag].

package indextranslator.audio

import indextranslator.api.TranscriptionStage
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import kotlin.math.min
import kotlin.math.roundToInt

/** What a transcription posts while it runs. */
sealed interface TranscribeProgress {
    /** What it is doing now; `separating` only when it separates. */
    data class Stage(val stage: TranscriptionStage) : TranscribeProgress

    data class Found(val segment: Segment) : TranscribeProgress
}

/** How a transcription ended. */
data class Transcribed(
    /** Seconds of the uploaded recording. */
    val duration: Double,
    /** Some of it, or all, was separated. */
    val separated: Boolean,
    /** The silence was cut out before MOSS heard it ([TRIM_SILENCE_SHARE]). */
    val trimmed: Boolean,
    /** MOSS was stopped before it finished: its token budget ran out, or it only repeated itself. */
    val truncated: Boolean,
)

/** The models of one transcription; the files were found by the caller. */
internal class TranscribeModels(
    /** MOSS-Transcribe-Diarize, on the speech backend. */
    val transcriber: ModelOptions,
    /** Silero VAD's weights, run on the CPU. */
    val voiceActivity: ModelOptions,
    /** The separation model, when the recording may be separated first. */
    val separator: ModelOptions?,
    /**
     * CED, run on the CPU: with it only the stretches of the recording that have music are separated ([musicRegions]);
     * without it, the whole recording, whenever there is a `separator`.
     */
    val musicDetector: ModelOptions?,
)

/** Where an utterance's reference recording is. */
internal sealed interface VoiceSource {
    /** A recording of `VOICES_DIR`. */
    data class Installed(val path: Path) : VoiceSource

    /** An upload, in an anonymous file. */
    data class Upload(val file: AnonymousFile) : VoiceSource
}

/** Sampling is seeded so the same sentence sounds the same when it is played again. */
private const val SEED = 42

/** The sample rate the separation model takes. */
private const val SEPARATION_RATE = 44_100

/** Seconds of the recording around a stretch the separation model hears too, and whose output is dropped. */
private const val SEPARATION_CONTEXT_SECONDS = 2

/**
 * RoFormer's chunks of a recording to transcribe do not overlap (the model's default is 2): twice as fast, about 30
 * times real time on an RX 9070, and the vocals are the default's at an SNR of 32 dB (25 dB at the chunks' edges).
 * Voice samples keep the default.
 */
private const val TRANSCRIBE_SEPARATION_OVERLAP = 1

/** The model's duration control: 2 doubles the duration, so it is the inverse of the speed. */
private fun durationFactor(speed: Double): String {
    val factor = 1 / speed
    return if (factor == kotlin.math.floor(factor)) factor.toLong().toString() else factor.toString()
}

/** Confined to the speech thread: the loaded speech model is a plain field because only that thread touches it. */
internal class SpeechWorker {
    private var model: SpeechModel? = null

    fun load(options: ModelOptions) {
        unload()
        model = SpeechModel(options)
    }

    fun unload() {
        model?.close()
        model = null
    }

    /** The utterance, or null when it was given up (its flag was raised). */
    fun synthesize(text: String, lang: String, voice: VoiceSource, speed: Double, abort: AbortFlag): Pcm? {
        val loaded = model ?: throw SpeechException("the speech model is not loaded")
        // Given up while it waited behind another call.
        if (abort.raised) return null
        val bytes = when (voice) {
            is VoiceSource.Installed -> SystemFileSystem.source(voice.path).buffered().use { it.readByteArray() }
            is VoiceSource.Upload -> voice.file.readAll()
        }
        return try {
            loaded.synthesize(
                text,
                lang,
                readWav(bytes),
                mapOf("duration_factor" to durationFactor(speed), "seed" to SEED.toString()),
                abort,
            )
        } catch (_: AbortedException) {
            null
        }
    }

    /** The vocals of a recording: the speech model is freed for it and not loaded afterwards. */
    fun separate(options: ModelOptions, mixture: Pcm): Pcm {
        // Only one of the two models is on the GPU at a time.
        unload()
        // The separation model takes 44.1 kHz, mono or stereo, and nothing else: [validateSample] has checked both,
        // so the upload goes in as it is.
        VoiceSeparator(options).use { separator ->
            return normalizeLoudness(separator.vocals(mixture))
        }
    }

    /** The stretches of a 16 kHz mono recording where CED hears music ([musicRegions]); on the CPU, about 8 s for 30 minutes. */
    private fun musicIn(samples: FloatArray, options: ModelOptions): List<IntRange> =
        MusicDetector(options).use { detector ->
            val windows = musicWindows(samples.size, TRANSCRIBE_RATE)
            val scores = windows.map {
                Pcm(samples.copyOfRange(it.first, it.last + 1), TRANSCRIBE_RATE, 1).let(detector::music)
            }
            musicRegions(windows, scores, samples.size, TRANSCRIBE_RATE)
        }

    /**
     * Transcribes a recording, posting each segment as soon as MOSS has written it: separation (when asked), loudness,
     * Silero VAD on the CPU (which cuts out long silence), MOSS. Every model is freed again afterwards. Raising
     * `abort` stops it between two segments; null when it did.
     */
    fun transcribe(
        models: TranscribeModels,
        file: AnonymousFile,
        abort: AbortFlag,
        post: (TranscribeProgress) -> Unit,
    ): Transcribed? {
        unload()
        if (abort.raised) return null
        val pcm = readRecording(file.readAll())
        val duration = pcm.seconds
        val at16k = { p: Pcm -> resample(p.mono(), 1, p.sampleRate, TRANSCRIBE_RATE) }
        var heard = at16k(pcm)

        val separator = models.separator
        val detector = models.musicDetector
        val regions = when {
            separator == null -> emptyList()
            detector != null -> musicIn(heard, detector)
            else -> listOf(0 until heard.size)
        }
        if (separator != null && regions.isNotEmpty()) {
            post(TranscribeProgress.Stage(TranscriptionStage.Separating))
            // The separated stretches are written over `heard`, which must not be the samples they are cut from.
            if (heard === pcm.samples) heard = heard.copyOf()
            val context = SEPARATION_CONTEXT_SECONDS * TRANSCRIBE_RATE
            val ratio = pcm.sampleRate.toDouble() / TRANSCRIBE_RATE
            VoiceSeparator(separator, TRANSCRIBE_SEPARATION_OVERLAP).use { separation ->
                for (region in regions) {
                    val from = region.first
                    val to = region.last + 1
                    val start = maxOf(0, from - context)
                    val end = min(heard.size, to + context)
                    val part = pcm.samples.copyOfRange(
                        min(pcm.samples.size, (start * ratio).roundToInt() * pcm.channels),
                        min(pcm.samples.size, (end * ratio).roundToInt() * pcm.channels),
                    )
                    val mixture = resample(part, pcm.channels, pcm.sampleRate, SEPARATION_RATE)
                    val vocals = at16k(separation.vocals(Pcm(mixture, SEPARATION_RATE, pcm.channels)))
                    val slice = vocals.copyOfRange(minOf(from - start, vocals.size), minOf(to - start, vocals.size))
                    splice(heard, from, slice, 0, TRANSCRIBE_RATE)
                    // A stretch cannot be stopped inside; an abort during one is seen here.
                    if (abort.raised) return null
                }
            }
        }
        post(TranscribeProgress.Stage(TranscriptionStage.Transcribing))
        val speech = normalizeLoudness(Pcm(heard, TRANSCRIBE_RATE, 1), relative = true)

        // Silero is small enough for the CPU (8 s for 30 minutes), where it was 4 times as fast as on Vulkan.
        val spans = VoiceActivity(models.voiceActivity).use { it.speech(speech) }
        val plan = cutPlan(spans, speech.samples.size, TRANSCRIBE_RATE)
        val said = if (plan != null) cutAudio(speech.samples, plan) else speech.samples
        val saidSeconds = said.size.toDouble() / TRANSCRIBE_RATE
        val original = { t: Double -> if (plan != null) toOriginal(t, plan, TRANSCRIBE_RATE) else t }

        val reader = SegmentReader()
        val guard = LoopGuard(saidSeconds)
        var looped = false

        /** Posts `segments`; false once MOSS is caught in a loop, and from then on nothing more is posted. */
        fun send(segments: List<Segment>): Boolean {
            for (s in segments) {
                if (looped || guard.looping(s)) {
                    looped = true
                    return false
                }
                val start = min(original(s.start), duration)
                val end = min(maxOf(original(s.end), start), duration)
                post(TranscribeProgress.Found(s.copy(start = start, end = end)))
            }
            return true
        }

        val end = try {
            Transcriber(models.transcriber).use { transcriber ->
                transcriber.transcribe(
                    Pcm(said, TRANSCRIBE_RATE, 1),
                    mapOf("max_tokens" to maxTokens(saidSeconds).toString()),
                    abort,
                ) { piece ->
                    if (!send(reader.push(piece))) {
                        false
                    } else {
                        looped = reader.runaway
                        !looped
                    }
                }
            }
        } catch (_: AbortedException) {
            return null
        }
        // The last segment is complete once MOSS has stopped, unless it was stopped for a loop.
        if (end != TranscriptEnd.Stopped) send(reader.end())
        return Transcribed(
            duration = duration,
            separated = regions.isNotEmpty(),
            trimmed = plan != null,
            truncated = end != TranscriptEnd.Finished || looped,
        )
    }
}
