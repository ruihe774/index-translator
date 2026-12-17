// Reading aloud with IndexTTS-2.5, in-process through audio.cpp's C API (libaudiocpp). The library runs on a thread of
// its own ([SpeechWorker]); this is the request side. The model is loaded by the first speech request and freed again
// after `SPEECH_IDLE_UNLOAD` seconds without one, so the translation model has the GPU to itself until somebody
// listens.
//
// IndexTTS has no built-in voices: every request names a reference recording from `VOICES_DIR`, whose voice the model
// imitates. A recording that is uploaded first goes through Mel-Band RoFormer (when its model is installed), which
// takes the voice out of music and background noise; the speech model is unloaded while that runs, so the two never
// share the GPU.
//
// The same thread transcribes recordings (a preview): MOSS-Transcribe-Diarize, after the separation model when asked
// and Silero VAD. That too frees the speech model and has the GPU to itself.

package indextranslator.audio

import indextranslator.api.FeatureStatus
import indextranslator.api.Voice
import indextranslator.core.Cancelled
import indextranslator.core.Config
import indextranslator.core.EngineThread
import indextranslator.core.LazyModel
import indextranslator.core.SpeechBackend
import indextranslator.core.exists
import indextranslator.core.list
import indextranslator.core.log
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readString
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

/** CPU threads for the parts of the model that do not run on the GPU. */
private const val THREADS = 4

/** What a voice id has between words, which its name shows as spaces. */
private val VOICE_SEPARATORS = Regex("[_-]+")

/** The file of Silero VAD's weights, which `zigbuild_audiocpp.ts` copies next to the library. */
private const val SILERO_WEIGHTS = "silero_vad_16k.safetensors"

class SpeechRequest(
    val text: String,
    val lang: String,
    /** A voice id from [SpeechService.voices]. */
    val voice: String,
    val speed: Double,
)

class TranscribeRequest(
    /** The recording, in an anonymous file the caller closes when the transcription has ended. */
    val file: AnonymousFile,
    val separate: SeparateMode,
)

/** An uploaded voice. `users`: utterances reading the file now; a deleted voice's file is closed when the last is done. */
private class Upload(val name: String, val file: AnonymousFile) {
    var users = 0
    var deleted = false
}

class SpeechService(private val config: Config, private val scope: CoroutineScope) {
    private val lock = SynchronizedObject()

    /** The thread that owns libaudiocpp, started by the first request. */
    private val thread = EngineThread("speech") { SpeechException("the speech engine has stopped") }

    /** Touched on [thread] only. */
    private val worker = SpeechWorker()

    /**
     * Set while a sample is being separated or a recording transcribed, which needs the GPU to itself; completes when
     * it is over.
     */
    private var exclusive: CompletableDeferred<Unit>? = null

    /** Utterances that found the model loaded and are being sent to the thread or run there; changed under [lock]. */
    private val sending = MutableStateFlow(0)

    /** Uploaded voices: id to an anonymous file (gone with the process). Ids never become paths. */
    private val uploads = LinkedHashMap<String, Upload>()

    private val model = LazyModel(
        parentScope = scope,
        tag = "speech",
        label = "speech model",
        idleUnload = config.speechIdleUnload.seconds,
        missing = ::missing,
        failure = { message, _ -> SpeechException(message) },
        load = { onThread { load(options(config.speechModelDir, ModelFamily.IndexTts)) } },
        unload = { onThread { unload() } },
    )

    private fun backend() = when (config.speechBackend) {
        SpeechBackend.Vulkan -> Backend.Vulkan
        SpeechBackend.Cpu -> Backend.Cpu
    }

    private fun options(path: Path, family: ModelFamily, backend: Backend = backend()) =
        ModelOptions(path.toString(), family, backend, THREADS)

    /** Runs `block` on the speech thread. What it throws that is not a cancellation is a [SpeechException]. */
    private suspend fun <T> onThread(block: SpeechWorker.() -> T): T = thread.run { worker.guarded(block) }

    /** Why speech cannot run at all, checked each time so an install does not need a restart. */
    private fun missing(): String? = when {
        !config.speech -> "reading aloud is turned off (SPEECH=0)"

        !config.speechModelDir.exists() ->
            "the speech model is not installed; ${fetchAdvice(SPEECH_MODEL_ID)}"

        else -> null
    }

    val state: FeatureStatus get() = model.state

    val error: String? get() = model.error

    /** The speech and separation models that are not installed (`fetch_models.ts` ids), for turned-on features. */
    fun missingModels(): List<String> = buildList {
        if (config.speech && !config.speechModelDir.exists()) add(SPEECH_MODEL_ID)
        if (config.speech && findSeparationModel(config) == null) add(SEPARATION_MODEL_ID)
    }

    /** The installed voices (the WAV files of `VOICES_DIR`) and the uploads. */
    fun voices(): List<Voice> {
        // A missing voices directory still leaves the uploads.
        val installed = config.voicesDir.list()
            .map { it.name }
            .filter { it.endsWith(".wav") && !it.startsWith(".") }
            .sorted()
            .map { file ->
                val id = file.removeSuffix(".wav")
                Voice(id, id.replace(VOICE_SEPARATORS, " ").replaceFirstChar { it.uppercase() })
            }
        val uploaded = synchronized(lock) { uploads.map { (id, upload) -> Voice(id, upload.name) } }
        return installed + uploaded
    }

    /**
     * Keeps a WAV recording as a voice until the server stops, with its voice separated from music and noise when the
     * separation model is installed. Throws [UnusableAudio] if it is not a usable WAV, and [SeparationException] if the
     * separation failed.
     */
    suspend fun addVoice(name: String, wav: ByteArray): Voice {
        // Decoded once here, so a recording the engine could not read is refused when it is uploaded.
        val sample = validateSample(wav)
        fun tooMany() = UnusableAudio("too many uploaded voices")
        if (synchronized(lock) { uploads.size } >= MAX_UPLOADED_VOICES) throw tooMany()
        val voice = if (separationInstalled()) writeWav(separate(sample)) else wav
        // Not cancellable: a file made just as the client left would be lost unclosed; it is closed below instead.
        val file = withContext(NonCancellable + Dispatchers.IO) { AnonymousFile.create(voice) }
        val context = currentCoroutineContext()
        val id = "$UPLOAD_PREFIX${Uuid.random()}"
        synchronized(lock) {
            // The client left meanwhile: nobody would learn the voice's id
            if (!context.isActive) {
                file.close()
                context.ensureActive()
            }
            // Uploads that finished while this one was being separated may have filled the slots.
            if (uploads.size >= MAX_UPLOADED_VOICES) {
                file.close()
                throw tooMany()
            }
            uploads[id] = Upload(name, file)
        }
        return Voice(id, name)
    }

    /** Forgets an uploaded voice; false when `id` is not one (an installed voice cannot be removed). */
    fun removeVoice(id: String): Boolean {
        // Gone from the list at once; an utterance that already took the file reads it to its end.
        val unused = synchronized(lock) {
            val upload = uploads.remove(id) ?: return false
            upload.deleted = true
            upload.file.takeIf { upload.users == 0 }
        }
        unused?.close()
        return true
    }

    /** The Mel-Band RoFormer GGUF in `SEPARATION_MODEL_DIR`, if the speech model is installed too. */
    private fun separationModel(): Path? = if (missing() != null) null else findSeparationModel(config)

    private fun separationInstalled(): Boolean = separationModel() != null

    /** Whether the separation model is installed for transcription (`separate=true` needs it). */
    fun canSeparate(): Boolean = findSeparationModel(config) != null

    /**
     * Runs `block` with the GPU to itself: the speech model is freed for it (by the thread) and loaded again by the
     * next utterance. One such job runs at a time, and utterances not yet sent to the thread wait until it is over.
     */
    private suspend fun <T> alone(block: suspend () -> T): T {
        val mine = CompletableDeferred<Unit>()
        while (true) {
            val other = synchronized(lock) { exclusive.also { if (it == null) exclusive = mine } } ?: break
            other.await()
        }
        try {
            // Utterances that found the model loaded run first: the thread would otherwise free it before they are posted.
            sending.first { it == 0 }
            // A load in progress ends first, or it would report a model that is gone.
            model.settled()
            model.unloaded()
            return block()
        } finally {
            synchronized(lock) { exclusive = null }
            mine.complete(Unit)
        }
    }

    /** The voice of a recording without music and noise. */
    private suspend fun separate(sample: Pcm): Pcm = alone {
        val path = separationModel() ?: throw SeparationException("the separation model is gone")
        val started = TimeSource.Monotonic.markNow()
        val vocals = try {
            onThread { separate(options(path, ModelFamily.Separation), sample) }
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            // Whatever the engine throws is a separation failure
            throw SeparationException("separating the voice failed: ${e.message}", e)
        }
        log("speech", "voice separated (${started.elapsedNow().inWholeMilliseconds} ms)")
        vocals
    }

    /** Why transcription cannot run, or null when it can be tried. */
    fun transcribeProblem(): String? = when {
        !config.transcribe -> "transcription is turned off (TRANSCRIBE=0)"

        // Reading aloud may be off or its model missing: transcription needs only the engine and its own model.
        findTranscribeModel(config) == null ->
            "the transcription model is not installed; ${fetchAdvice(TRANSCRIBE_MODEL_ID)}"

        else -> null
    }

    /**
     * Transcribes a recording [validateRecording] accepted, calling `onProgress` (on the speech thread) with each stage
     * and segment. The caller holds the speech line meanwhile. Cancelling the coroutine raises the abort flag and waits
     * for the engine to confirm before it throws, so the line is not given to the next one beside a run still going.
     */
    suspend fun transcribe(request: TranscribeRequest, onProgress: (TranscribeProgress) -> Unit): Transcribed = alone {
        val models = transcribeModels(request)
        val started = TimeSource.Monotonic.markNow()
        val flag = AbortFlag()
        try {
            val result = runToConfirmation(flag) { transcribe(models, request.file, flag, onProgress) }
            log(
                "speech",
                (
                    if (result !=
                        null
                    ) {
                        "recording of ${kotlin.math.round(result.duration).toLong()} s transcribed"
                    } else {
                        "transcription stopped"
                    }
                    ) +
                    " (${started.elapsedNow().inWholeMilliseconds} ms)",
            )
            result ?: throw Cancelled()
        } finally {
            flag.close()
        }
    }

    /** The models a transcription of `request` loads. Throws [SpeechException] (or [SeparationException]) when one is missing. */
    private fun transcribeModels(request: TranscribeRequest): TranscribeModels {
        val modelPath = findTranscribeModel(config)
        val problem = transcribeProblem()
        if (problem != null || modelPath == null) throw SpeechException(problem ?: "the transcription model is gone")
        val separation = if (request.separate == SeparateMode.Off) null else findSeparationModel(config)
        val musicModel = Path(config.transcribeModelDir, MUSIC_MODEL_FILE)
        if (request.separate == SeparateMode.On &&
            separation == null
        ) {
            throw SeparationException("the separation model is gone")
        }
        return TranscribeModels(
            transcriber = options(modelPath, ModelFamily.Transcribe),
            voiceActivity = options(Path(sileroDirectory, SILERO_WEIGHTS), ModelFamily.VoiceActivity, Backend.Cpu),
            separator = separation?.let { options(it, ModelFamily.Separation) },
            // Without CED, `auto` separates whenever the separation model is installed.
            musicDetector = if (request.separate == SeparateMode.Auto && musicModel.exists()) {
                options(musicModel, ModelFamily.MusicDetector, Backend.Cpu)
            } else {
                null
            },
        )
    }

    /**
     * Runs `block` on the speech thread, not as a child of the caller: it must run to the engine's confirmation even
     * when the caller is cancelled, which raises `flag` and waits for `block` to end before it rethrows.
     */
    private suspend fun <T> runToConfirmation(flag: AbortFlag, block: SpeechWorker.() -> T): T =
        thread.run(onCancel = flag::raise) {
            try {
                worker.guarded(block)
            } catch (e: SpeechException) {
                throw SpeechException("the transcription failed: ${e.message}", e)
            }
        }

    /**
     * One utterance. Cancelling the coroutine answers at once; the engine is told to stop and does so within its
     * current step. `done` is called exactly once, when the engine no longer works on the utterance: it finished,
     * failed, stopped, or was never started because the caller left first. The caller keeps its queue slot until then,
     * so the next utterance is never started beside one still being stopped.
     */
    suspend fun synthesize(request: SpeechRequest, done: () -> Unit): Pcm {
        missing()?.let {
            done()
            throw SpeechException(it)
        }
        val abort = AbortFlag()
        val started = atomic(false)
        val unhold = model.hold()
        val work = scope.async { runUtterance(request, abort) { started.value = true } }
        // Once, however the work ends: also when it was cancelled before it ever ran, which skips its body
        work.invokeOnCompletion {
            unhold()
            abort.close()
            done()
        }
        try {
            return work.await()
        } catch (e: CancellationException) {
            // A posted utterance is stopped through the flag, at the library's next step, and `done` waits for the thread
            // to say so. One not posted yet is never sent, and its `done` need not wait for the model to load.
            abort.raise()
            if (!started.value) work.cancel()
            throw e
        }
    }

    /** One utterance, once the model is loaded and no separation is under way. */
    private suspend fun runUtterance(request: SpeechRequest, abort: AbortFlag, started: () -> Unit): Pcm {
        // The model is checked again after every wait: a separation or transcription that starts in between frees it.
        // The last check counts the utterance in [sending] under the lock [alone] claims the GPU under, so no such job
        // can free the model between the check and the post to the thread.
        while (true) {
            val other = synchronized(lock) { exclusive }
            if (other != null) {
                other.await()
                continue
            }
            model.ready()
            val claimed = synchronized(lock) { (exclusive == null && model.loaded).also { if (it) sending.value++ } }
            if (claimed) break
        }
        try {
            // Gone while the model was loading: the utterance is never sent.
            if (abort.raised) throw Cancelled()
            started()
            val upload = synchronized(lock) { uploads[request.voice]?.also { it.users++ } }
            if (upload == null &&
                request.voice.startsWith(UPLOAD_PREFIX)
            ) {
                throw SpeechException("the voice was deleted")
            }
            val source = if (upload != null) {
                VoiceSource.Upload(upload.file)
            } else {
                VoiceSource.Installed(Path(config.voicesDir, "${request.voice}.wav"))
            }
            val speech = try {
                onThread { synthesize(request.text, request.lang, source, request.speed, abort) }
            } finally {
                if (upload != null) {
                    val last = synchronized(lock) { --upload.users == 0 && upload.deleted }
                    if (last) upload.file.close()
                }
            }
            // Nobody receives this: the caller was answered with its cancellation when it left.
            return speech ?: throw SpeechException("the utterance was stopped")
        } finally {
            synchronized(lock) { sending.value-- }
        }
    }

    /** Frees the model and ends the thread, after a running utterance. Uploads are closed. */
    suspend fun stop() {
        model.unloaded()
        // A running transcription is told to stop through its abort flag and a running utterance is let finish, then
        // the model is freed
        thread.close {
            try {
                worker.unload()
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                // Freeing the model must not stop the shutdown
                log("speech", "the speech model could not be freed: ${e.message}")
            }
        }
        val files = synchronized(lock) { uploads.values.map { it.file }.also { uploads.clear() } }
        files.forEach { it.close() }
    }
}

/** Runs `block` on the worker, turning what it throws into a [SpeechException] (cancellations pass). */
private fun <T> SpeechWorker.guarded(block: SpeechWorker.() -> T): T = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (e: SpeechException) {
    throw e
} catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
    // Whatever the engine throws is a speech failure
    throw SpeechException(e.message ?: e.toString(), e)
}

/**
 * The directory of libaudiocpp, where its Silero weights are: that of the library mapped into this process (it is
 * linked at build time, so it is there from the start), else `vendor/audio.cpp` of the repository the server runs from.
 */
private val sileroDirectory: Path by lazy {
    val mapped = try {
        SystemFileSystem.source(Path("/proc/self/maps")).buffered().use { it.readString() }.lineSequence()
            .map { it.substringAfterLast(' ') }
            .firstOrNull { it.substringAfterLast('/').startsWith("libaudiocpp.so") }
            ?.substringBeforeLast('/')
    } catch (_: Exception) {
        null
    }
    val candidates = listOfNotNull(mapped, "../vendor/audio.cpp", "vendor/audio.cpp").map(::Path)
    candidates.firstOrNull { Path(it, SILERO_WEIGHTS).exists() } ?: candidates.first()
}
