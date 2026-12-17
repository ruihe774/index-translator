// libaudiocpp (audio.cpp's C API, include/audiocpp.h) through cinterop: the synchronous calls the speech thread needs to
// load a text-to-speech model and synthesize with it, to load a source separation model and take the vocals out of a
// recording, and to find the speech in a recording (Silero VAD), hear whether it has music (CED) and transcribe it
// (MOSS-Transcribe-Diarize). Every call here blocks its thread, so this file is only used from [SpeechWorker].
//
// The library must be the build of scripts/zigbuild_audiocpp.ts, which has its own ggml linked in and hidden:
// audio.cpp's ggml is a fork with the same library name as llama.cpp's. libsoxr must be loaded before it
// (audio.cpp dlopens it by name and otherwise resamples with a different resampler); the executables link soxr first.

package indextranslator.audio

import cnames.structs.audiocpp_model
import cnames.structs.audiocpp_registry
import cnames.structs.audiocpp_session
import indextranslator.audio.capi.audiocpp_backend_config
import indextranslator.audio.capi.audiocpp_event_as_result
import indextranslator.audio.capi.audiocpp_event_free
import indextranslator.audio.capi.audiocpp_last_error
import indextranslator.audio.capi.audiocpp_model_config
import indextranslator.audio.capi.audiocpp_model_free
import indextranslator.audio.capi.audiocpp_model_load
import indextranslator.audio.capi.audiocpp_options_create
import indextranslator.audio.capi.audiocpp_options_free
import indextranslator.audio.capi.audiocpp_options_set
import indextranslator.audio.capi.audiocpp_registry_create
import indextranslator.audio.capi.audiocpp_registry_free
import indextranslator.audio.capi.audiocpp_request_create
import indextranslator.audio.capi.audiocpp_request_free
import indextranslator.audio.capi.audiocpp_request_set_audio
import indextranslator.audio.capi.audiocpp_request_set_option
import indextranslator.audio.capi.audiocpp_request_set_text
import indextranslator.audio.capi.audiocpp_request_set_voice_audio
import indextranslator.audio.capi.audiocpp_result_audio
import indextranslator.audio.capi.audiocpp_result_custom_schema
import indextranslator.audio.capi.audiocpp_result_free
import indextranslator.audio.capi.audiocpp_result_named_audio
import indextranslator.audio.capi.audiocpp_result_named_audio_count
import indextranslator.audio.capi.audiocpp_result_segment
import indextranslator.audio.capi.audiocpp_result_segment_count
import indextranslator.audio.capi.audiocpp_result_text
import indextranslator.audio.capi.audiocpp_session_create
import indextranslator.audio.capi.audiocpp_session_free
import indextranslator.audio.capi.audiocpp_session_run
import indextranslator.audio.capi.audiocpp_set_abort_flag
import indextranslator.audio.capi.audiocpp_stream_next_event
import indextranslator.audio.capi.audiocpp_stream_reset
import indextranslator.audio.capi.audiocpp_stream_start
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.FloatVar
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.MemScope
import kotlinx.cinterop.ULongVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.cstr
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import platform.posix.memcpy

/** audio.cpp failed; the message is the library's own detail (`audiocpp_last_error()`). */
class AudioCppException(message: String) : Exception(message)

/** The utterance or transcription was given up because its abort flag was raised. */
class AbortedException : Exception("the utterance was aborted")

/**
 * One Int32 of native memory that another thread raises to stop a run: audio.cpp (patched,
 * scripts/patches/audiocpp-abort.patch) looks at it before every decoding step, diffusion step and the vocoder. It is
 * freed by [close], which must come after the run that reads it has ended; [raise] after that does nothing.
 *
 * The word is written with a plain store: Kotlin/Native has no atomic access to native memory, and the library only
 * ever reads it to see whether it is non-zero, so what matters is that the aligned 4-byte store is not torn, which
 * it is not on x86-64 and AArch64. [raise] and [close] are serialized by a lock; the library's read is the only
 * unlocked one, and a late sight of the 1 costs one more step.
 */
class AbortFlag : AutoCloseable {
    private val lock = SynchronizedObject()
    private var flag: CPointer<IntVar>? = nativeHeap.alloc<IntVar>().also { it.value = 0 }.ptr

    internal val pointer: CPointer<IntVar> get() = flag ?: error("the abort flag is closed")

    /** Whether the run should stop: raised, or closed (a closed flag has nothing left to run). */
    val raised: Boolean get() = synchronized(lock) { flag?.let { it.pointed.value != 0 } ?: true }

    fun raise() = synchronized(lock) { flag?.pointed?.value = 1 }

    override fun close() = synchronized(lock) {
        flag?.let { nativeHeap.free(it.rawValue) }
        flag = null
    }
}

/** Status codes are `audiocpp_status`; anything but 0 leaves its detail in `audiocpp_last_error()`. */
private fun check(status: UInt, what: String) {
    if (status == 0u) return
    val detail = audiocpp_last_error()?.toKString().orEmpty()
    throw AudioCppException(detail.ifEmpty { "$what failed with status $status" })
}

/** The last error's detail, for the one failure of a transcription that leaves a usable text. */
private fun lastError(): String = audiocpp_last_error()?.toKString().orEmpty()

/** audio.cpp's name for a model family (`family_hint`, and the prefix of its session options). */
internal enum class ModelFamily(val cName: String) {
    IndexTts("index_tts2"),

    /** Mel-Band RoFormer, which separates the vocals of a recording from the rest. */
    Separation("mel_band_roformer"),

    /** MOSS-Transcribe-Diarize, which transcribes with speakers and times. */
    Transcribe("moss_transcribe_diarize"),
    MusicDetector("ced"),
    VoiceActivity("silero_vad"),
}

/** Where audio.cpp runs a model. */
internal enum class Backend(val cName: String) { Vulkan("vulkan"), Cpu("cpu") }

/** Where a model is and how it runs. */
internal class ModelOptions(
    /** The model's GGUF, or the directory of its GGUF. */
    val modelPath: String,
    val family: ModelFamily,
    val backend: Backend,
    val threads: Int,
)

private class Handles(
    val registry: CPointer<audiocpp_registry>,
    val model: CPointer<audiocpp_model>,
    val session: CPointer<audiocpp_session>,
)

/**
 * Loads the model and creates its session for `task` (`tts`, `sep`, ...) in `mode` (`offline` or `streaming`), with
 * `sessionOptions` (audiocpp_cli's `--session-option`).
 */
private fun open(options: ModelOptions, task: String, mode: String, sessionOptions: Map<String, String>): Handles =
    memScoped {
        val out = alloc<CPointerVar<audiocpp_registry>>()
        check(audiocpp_registry_create(null, out.ptr), "audiocpp_registry_create")
        val registry = out.value ?: throw AudioCppException("audiocpp_registry_create returned no registry")
        // Each handle is freed only once it exists, newest first. audiocpp.h keeps parents alive internally, so the order
        // is a courtesy, and freeing NULL would be a no-op anyway.
        var model: CPointer<audiocpp_model>? = null
        var session: CPointer<audiocpp_session>? = null
        try {
            val config = alloc<audiocpp_model_config>()
            config.family_hint = options.family.cName.cstr.ptr
            config.config_id = null
            config.weight_id = null
            config.model_spec_override = null
            val modelOut = alloc<CPointerVar<audiocpp_model>>()
            check(
                audiocpp_model_load(registry, options.modelPath, config.ptr, null, modelOut.ptr),
                "audiocpp_model_load",
            )
            model = modelOut.value ?: throw AudioCppException("audiocpp_model_load returned no model")

            val backend = alloc<audiocpp_backend_config>()
            backend.backend = options.backend.cName.cstr.ptr
            backend.device = 0
            backend.threads = options.threads
            // audio.cpp copies the options into the session, so they are freed right after.
            val sessionConfig = audiocpp_options_create() ?: throw AudioCppException("audiocpp_options_create failed")
            val sessionOut = alloc<CPointerVar<audiocpp_session>>()
            try {
                for ((key, value) in sessionOptions) {
                    check(
                        audiocpp_options_set(sessionConfig, key, value),
                        "audiocpp_options_set",
                    )
                }
                check(
                    audiocpp_session_create(model, task, mode, backend.ptr, sessionConfig, sessionOut.ptr),
                    "audiocpp_session_create",
                )
            } finally {
                audiocpp_options_free(sessionConfig)
            }
            session = sessionOut.value ?: throw AudioCppException("audiocpp_session_create returned no session")
            Handles(registry, model, session)
        } catch (@Suppress("TooGenericExceptionCaught") e: Throwable) {
            // Frees what was created, then rethrows
            session?.let { audiocpp_session_free(it) }
            model?.let { audiocpp_model_free(it) }
            audiocpp_registry_free(registry)
            throw e
        }
    }

/** A loaded model with a session for one task; [close] releases the handles. */
internal abstract class Loaded(
    options: ModelOptions,
    task: String,
    mode: String = "offline",
    sessionOptions: Map<String, String> = emptyMap(),
) : AutoCloseable {
    private val handles = open(options, task, mode, sessionOptions)
    private var freed = false
    protected val session: CPointer<audiocpp_session> get() = handles.session

    /** Runs `block` with a new request, which is freed afterwards. */
    protected fun <T> withRequest(block: (CPointer<cnames.structs.audiocpp_request>) -> T): T {
        val request =
            audiocpp_request_create()
                ?: throw AudioCppException("audio.cpp could not create a request (out of memory?)")
        try {
            return block(request)
        } finally {
            audiocpp_request_free(request)
        }
    }

    /** Runs `block` with a result, which is freed afterwards: what `block` borrows from it must be copied. */
    protected fun <T> withResult(result: CPointer<cnames.structs.audiocpp_result>, block: () -> T): T {
        try {
            return block()
        } finally {
            audiocpp_result_free(result)
        }
    }

    protected fun setAudio(request: CPointer<cnames.structs.audiocpp_request>, pcm: Pcm) {
        pcm.samples.usePinned {
            check(
                audiocpp_request_set_audio(
                    request,
                    it.addressOf(0),
                    (pcm.samples.size / pcm.channels).convert(),
                    pcm.sampleRate,
                    pcm.channels,
                ),
                "audiocpp_request_set_audio",
            )
        }
    }

    protected fun setOptions(request: CPointer<cnames.structs.audiocpp_request>, options: Map<String, String>) {
        for ((key, value) in options) {
            check(
                audiocpp_request_set_option(request, key, value),
                "audiocpp_request_set_option",
            )
        }
    }

    protected fun run(request: CPointer<cnames.structs.audiocpp_request>): CPointer<cnames.structs.audiocpp_result> =
        memScoped {
            val out = alloc<CPointerVar<cnames.structs.audiocpp_result>>()
            check(audiocpp_session_run(session, request, out.ptr), "audiocpp_session_run")
            out.value ?: throw AudioCppException("audiocpp_session_run returned no result")
        }

    override fun close() {
        if (freed) return
        freed = true
        audiocpp_session_free(handles.session)
        audiocpp_model_free(handles.model)
        audiocpp_registry_free(handles.registry)
    }
}

/** The out parameters of `audiocpp_result_audio` and `audiocpp_result_named_audio`. */
private class AudioSlots(scope: MemScope) {
    val samples = scope.alloc<CPointerVar<FloatVar>>()
    val frames = scope.alloc<ULongVar>()
    val sampleRate = scope.alloc<IntVar>()
    val channels = scope.alloc<IntVar>()

    /** The audio the library wrote to the slots, copied out of the result's memory; `empty` is the error for none. */
    fun read(empty: String): Pcm {
        val count = frames.value.toLong() * channels.value
        val borrowed = samples.value
        if (count < 1 || borrowed == null) throw AudioCppException(empty)
        val out = FloatArray(count.toInt())
        out.usePinned { memcpy(it.addressOf(0), borrowed, (count * 4).convert()) }
        return Pcm(out, sampleRate.value, channels.value)
    }
}

/** One text-to-speech model with one session. Not thread-safe. */
internal class SpeechModel(options: ModelOptions) : Loaded(options, "tts") {
    /**
     * One utterance in the voice of the recording `voice`. `options` are the family's request options
     * (`--request-option` of audiocpp_cli). Blocks until the whole utterance is synthesized, or until another thread
     * raises `abort`: the library looks at it before every step of the model, gives up, and this throws
     * [AbortedException]. The model can be used again at once.
     */
    fun synthesize(text: String, lang: String, voice: Pcm, options: Map<String, String>, abort: AbortFlag): Pcm {
        val result = withRequest { request ->
            check(audiocpp_request_set_text(request, text, lang), "audiocpp_request_set_text")
            voice.samples.usePinned {
                check(
                    audiocpp_request_set_voice_audio(
                        request,
                        it.addressOf(0),
                        voice.frames.convert(),
                        voice.sampleRate,
                        voice.channels,
                    ),
                    "audiocpp_request_set_voice_audio",
                )
            }
            setOptions(request, options)
            val status = try {
                audiocpp_set_abort_flag(abort.pointer)
                memScoped {
                    val out = alloc<CPointerVar<cnames.structs.audiocpp_result>>()
                    val status = audiocpp_session_run(session, request, out.ptr)
                    // A run that failed while the flag was up is taken to have failed because of it.
                    if (status != 0u && abort.raised) throw AbortedException()
                    check(status, "audiocpp_session_run")
                    out.value ?: throw AudioCppException("audiocpp_session_run returned no result")
                }
            } finally {
                // The library must not keep a pointer to memory that is about to be freed.
                audiocpp_set_abort_flag(null)
            }
            status
        }
        return withResult(result) {
            memScoped {
                val audio = AudioSlots(this)
                check(
                    audiocpp_result_audio(
                        result,
                        audio.samples.ptr,
                        audio.frames.ptr,
                        audio.sampleRate.ptr,
                        audio.channels.ptr,
                    ),
                    "audiocpp_result_audio",
                )
                audio.read("audio.cpp returned no audio")
            }
        }
    }
}

/** A source separation model (Mel-Band RoFormer) with one session. */
internal class VoiceSeparator(options: ModelOptions, overlap: Int? = null) :
    Loaded(
        options,
        "sep",
        sessionOptions = if (overlap ==
            null
        ) {
            emptyMap()
        } else {
            mapOf("${options.family.cName}.num_overlap" to overlap.toString())
        },
    ) {
    /**
     * The vocals of `mixture`, which must have the model's sample rate (44.1 kHz) and one or two channels, with the
     * model's channel count. Blocks until the whole recording is done.
     */
    fun vocals(mixture: Pcm): Pcm {
        val result = withRequest { request ->
            setAudio(request, mixture)
            run(request)
        }
        return withResult(result) {
            // The stems come as named audio: "vocals" and "instrumental" (the mixture minus the vocals).
            val count = audiocpp_result_named_audio_count(result).toInt()
            for (i in 0 until count) {
                val vocals = memScoped {
                    val id = alloc<CPointerVar<kotlinx.cinterop.ByteVar>>()
                    val audio = AudioSlots(this)
                    check(
                        audiocpp_result_named_audio(
                            result,
                            i.convert(),
                            id.ptr,
                            audio.samples.ptr,
                            audio.frames.ptr,
                            audio.sampleRate.ptr,
                            audio.channels.ptr,
                        ),
                        "audiocpp_result_named_audio",
                    )
                    if (id.value?.toKString() == "vocals") audio.read("audio.cpp returned no vocals") else null
                }
                if (vocals != null) return@withResult vocals
            }
            throw AudioCppException("audio.cpp returned no vocals stem")
        }
    }
}

/** Silero VAD with one offline session. */
internal class VoiceActivity(options: ModelOptions) : Loaded(options, "vad") {
    /** The stretches of speech in a mono recording, as [start, end) sample indexes, in order. */
    fun speech(pcm: Pcm): List<LongRange> {
        val result = withRequest { request ->
            setAudio(request, pcm)
            run(request)
        }
        return withResult(result) {
            val count = audiocpp_result_segment_count(result).toInt()
            memScoped {
                val start = alloc<LongVar>()
                val end = alloc<LongVar>()
                (0 until count).map { i ->
                    check(
                        audiocpp_result_segment(result, i.convert(), start.ptr, end.ptr, null, null),
                        "audiocpp_result_segment",
                    )
                    start.value until end.value
                }
            }
        }
    }
}

/** An audio tagger (CED) with one offline session, asked only how much a recording sounds like music. */
internal class MusicDetector(options: ModelOptions) : Loaded(options, "cls") {
    /** The probability (0 to 1) of AudioSet's "Music" in a short mono recording. */
    fun music(pcm: Pcm): Double {
        val result = withRequest { request ->
            setAudio(request, pcm)
            // Every category, so "Music" is there however low it scores.
            setOptions(request, mapOf("top_k" to "527"))
            run(request)
        }
        return withResult(result) {
            val json = memScoped {
                val data = alloc<CPointerVar<kotlinx.cinterop.ByteVar>>()
                check(audiocpp_result_custom_schema(result, null, data.ptr), "audiocpp_result_custom_schema")
                data.value?.toKString().orEmpty()
            }
            val scores = Json.parseToJsonElement(json).jsonObject["scores"]?.jsonArray.orEmpty()
            scores.map { it.jsonObject }.firstOrNull { it["label"]?.jsonPrimitive?.contentOrNull == "Music" }
                ?.get("score")?.jsonPrimitive?.doubleOrNull ?: 0.0
        }
    }
}

/** How a transcription ended: the model finished, or it was stopped before that (it would have gone on). */
internal enum class TranscriptEnd { Finished, MaxTokens, Stopped }

/**
 * A speech recognition model whose text is read while it is written (MOSS-Transcribe-Diarize), with one streaming
 * session.
 */
internal class Transcriber(options: ModelOptions) : Loaded(options, "asr", "streaming") {
    /**
     * Transcribes a mono recording, handing each piece of text to `onText` as the model writes it; the pieces joined
     * are the whole transcript. Blocks until the model is done, `onText` answers false ([TranscriptEnd.Stopped]), or the
     * model has written `options["max_tokens"]` tokens ([TranscriptEnd.MaxTokens]: audio.cpp fails the run then, but
     * the text handed over so far stands). Raising `abort` stops it between two pieces with [AbortedException]; the long
     * prefill of the audio is not stopped.
     */
    fun transcribe(
        pcm: Pcm,
        options: Map<String, String>,
        abort: AbortFlag,
        onText: (String) -> Boolean,
    ): TranscriptEnd {
        withRequest { request ->
            setAudio(request, pcm)
            setOptions(request, options)
            check(audiocpp_stream_start(session, request), "audiocpp_stream_start")
        }
        try {
            return memScoped {
                val out = alloc<CPointerVar<cnames.structs.audiocpp_event>>()
                val text = alloc<CPointerVar<kotlinx.cinterop.ByteVar>>()
                fun events(): TranscriptEnd {
                    while (true) {
                        if (abort.raised) throw AbortedException()
                        val status = audiocpp_stream_next_event(session, out.ptr)
                        if (status != 0u) {
                            // The one failure that leaves a usable transcript: the model went on past its budget.
                            if ("reached max_tokens" in lastError()) return TranscriptEnd.MaxTokens
                            check(status, "audiocpp_stream_next_event")
                        }
                        val event = out.value ?: return TranscriptEnd.Finished
                        var piece = ""
                        try {
                            val result = audiocpp_event_as_result(event)
                            if (result != null && audiocpp_result_text(result, text.ptr, null) == 0u) {
                                piece = text.value?.toKString().orEmpty()
                            }
                        } finally {
                            audiocpp_event_free(event)
                        }
                        if (piece.isNotEmpty() && !onText(piece)) return TranscriptEnd.Stopped
                    }
                }
                events()
            }
        } finally {
            // Frees the model's cache of this recording, however the stream ended.
            audiocpp_stream_reset(session)
        }
    }
}
