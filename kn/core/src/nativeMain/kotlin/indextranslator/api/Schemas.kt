// The bodies of docs/openapi.yaml (components/schemas) that the server writes. A required property has no default; an
// optional one defaults to null, which ApiJson leaves out (encodeDefaults is off), while a required nullable one
// (`Health.model`) is written as null.

package indextranslator.api

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** How every body and event is written. */
val ApiJson: Json = Json {
    encodeDefaults = false
    explicitNulls = true
}

@Serializable
enum class ErrorCode {
    @SerialName("invalid_request")
    InvalidRequest,

    @SerialName("unsupported_language_pair")
    UnsupportedLanguagePair,

    @SerialName("input_too_long")
    InputTooLong,

    @SerialName("body_too_large")
    BodyTooLarge,

    @SerialName("image_too_large")
    ImageTooLarge,

    @SerialName("image_unavailable")
    ImageUnavailable,

    @SerialName("queue_full")
    QueueFull,

    @SerialName("engine_error")
    EngineError,

    @SerialName("engine_unavailable")
    EngineUnavailable,

    @SerialName("speech_error")
    SpeechError,

    @SerialName("speech_unavailable")
    SpeechUnavailable,

    @SerialName("transcribe_unavailable")
    TranscribeUnavailable,

    @SerialName("segment_error")
    SegmentError,

    @SerialName("segment_unavailable")
    SegmentUnavailable,

    @SerialName("align_unavailable")
    AlignUnavailable,

    @SerialName("webpage_error")
    WebpageError,

    @SerialName("webpage_unavailable")
    WebpageUnavailable,

    @SerialName("forbidden_webpage")
    ForbiddenWebpage,

    @SerialName("push_unavailable")
    PushUnavailable,

    @SerialName("not_found")
    NotFound,

    @SerialName("method_not_allowed")
    MethodNotAllowed,

    @SerialName("unsupported_media_type")
    UnsupportedMediaType,

    @SerialName("forbidden_origin")
    ForbiddenOrigin,

    @SerialName("forbidden_host")
    ForbiddenHost,

    @SerialName("internal_error")
    InternalError,

    /** Only ever the code of an `error` event: a client that went away is sent no response. */
    @SerialName("cancelled")
    Cancelled,
}

@Serializable
data class ErrorDetails(
    val field: String? = null,
    @SerialName("prompt_tokens") val promptTokens: Int? = null,
    @SerialName("max_input_tokens") val maxInputTokens: Int? = null,
    @SerialName("context_tokens") val contextTokens: Int? = null,
    @SerialName("max_image_bytes") val maxImageBytes: Long? = null,
    @SerialName("max_queue") val maxQueue: Int? = null,
    val supported: List<String>? = null,
)

@Serializable
data class ErrorBody(val code: ErrorCode, val message: String, val details: ErrorDetails? = null)

@Serializable
data class ErrorResponse(val error: ErrorBody)

// Translation

@Serializable
enum class FinishReason {
    @SerialName("stop")
    Stop,

    @SerialName("length")
    Length,
}

@Serializable
data class Usage(
    @SerialName("prompt_tokens") val promptTokens: Int,
    @SerialName("completion_tokens") val completionTokens: Int,
)

@Serializable
data class Timings(
    @SerialName("queue_ms") val queueMs: Long,
    @SerialName("prompt_ms") val promptMs: Long,
    @SerialName("generation_ms") val generationMs: Long,
    @SerialName("tokens_per_second") val tokensPerSecond: Double,
)

@Serializable
data class Limits(
    @SerialName("context_tokens") val contextTokens: Int,
    @SerialName("max_input_tokens") val maxInputTokens: Int,
)

@Serializable
data class TranslateResponse(
    val translation: String,
    @SerialName("finish_reason") val finishReason: FinishReason,
    val model: String,
    val usage: Usage,
    val timings: Timings,
)

@Serializable
data class TokenizeResponse(
    val model: String,
    @SerialName("counted_with") val countedWith: String,
    @SerialName("prompt_tokens") val promptTokens: Int,
    val fits: Boolean,
    @SerialName("available_output_tokens") val availableOutputTokens: Int,
    val limits: Limits,
)

@Serializable
enum class ModelKind {
    @SerialName("chat")
    Chat,

    @SerialName("document")
    Document,
}

@Serializable
data class ModelInfo(
    val id: String,
    val label: String,
    val kind: ModelKind,
    val image: Boolean,
    val directions: List<String>? = null,
)

@Serializable
data class ImageLimits(
    val formats: List<String>,
    @SerialName("max_bytes") val maxBytes: Long,
    @SerialName("max_pixels") val maxPixels: Long,
)

@Serializable
data class ModelList(
    val default: String,
    val loaded: String?,
    val models: List<ModelInfo>,
    val image: ImageLimits? = null,
)

@Serializable
data class Language(val code: String, val name: String)

@Serializable
data class LanguageList(val languages: List<Language>)

// Events of POST /translate (text/event-stream)

@Serializable
data class QueuedEvent(val position: Int)

@Serializable
data class StartEvent(
    val model: String,
    @SerialName("prompt_tokens") val promptTokens: Int,
    @SerialName("max_output_tokens") val maxOutputTokens: Int,
    @SerialName("queue_ms") val queueMs: Long,
)

@Serializable
data class DeltaEvent(val text: String)

@Serializable
data class DoneEvent(
    @SerialName("finish_reason") val finishReason: FinishReason,
    val usage: Usage,
    val timings: Timings,
)

/** The `error` event of a translation or a transcription. */
@Serializable
data class ErrorEvent(val code: ErrorCode, val message: String, val details: ErrorDetails? = null)

// Health

@Serializable
enum class EngineStatus {
    @SerialName("loading")
    Loading,

    @SerialName("ready")
    Ready,

    @SerialName("error")
    Error,

    @SerialName("stopped")
    Stopped,
}

/** SpeechStatus and SegmentStatus. */
@Serializable
enum class FeatureStatus {
    @SerialName("unavailable")
    Unavailable,

    @SerialName("stopped")
    Stopped,

    @SerialName("starting")
    Starting,

    @SerialName("ready")
    Ready,

    @SerialName("error")
    Error,
}

@Serializable
enum class Availability {
    @SerialName("available")
    Available,

    @SerialName("unavailable")
    Unavailable,
}

@Serializable
data class GpuMemory(@SerialName("total_bytes") val totalBytes: Long, @SerialName("free_bytes") val freeBytes: Long)

@Serializable
data class MissingModels(val required: List<String>, val optional: List<String>)

@Serializable
data class QueueStatus(val running: Boolean, val waiting: Int, @SerialName("max_waiting") val maxWaiting: Int)

@Serializable
data class SpeechHealth(val status: FeatureStatus, val error: String? = null)

/** `segment` and `align` of /health. */
@Serializable
data class SegmentHealth(
    val status: FeatureStatus,
    val error: String? = null,
    @SerialName("max_chars") val maxChars: Int,
)

@Serializable
data class IntBounds(val min: Int, val max: Int)

@Serializable
data class NumberRange(val min: Double, val max: Double)

@Serializable
data class TranscribeHealth(
    val status: Availability,
    val error: String? = null,
    val separation: Boolean,
    @SerialName("max_seconds") val maxSeconds: Int,
    @SerialName("max_bytes") val maxBytes: Long,
    @SerialName("sample_rate") val sampleRate: IntBounds,
    @SerialName("upload_types") val uploadTypes: List<String>,
)

/** `webpage` and `push` of /health. */
@Serializable
data class OptionalFeature(
    val status: Availability,
    val error: String? = null,
    @SerialName("public_key") val publicKey: String? = null,
)

/** How the server was started, which decides how the page tells the user to download a missing model. */
@Serializable
enum class StartedFrom {
    @SerialName("source")
    Source,

    @SerialName("appimage")
    Appimage,

    @SerialName("windows_launcher")
    WindowsLauncher,
}

@Serializable
data class Health(
    val status: EngineStatus,
    val error: String? = null,
    val model: String?,
    val limits: Limits,
    @SerialName("missing_models") val missingModels: MissingModels,
    @SerialName("started_from") val startedFrom: StartedFrom,
    @SerialName("gpu_memory") val gpuMemory: GpuMemory? = null,
    val queue: QueueStatus,
    val speech: SpeechHealth? = null,
    val segment: SegmentHealth? = null,
    val align: SegmentHealth? = null,
    val transcribe: TranscribeHealth? = null,
    val webpage: OptionalFeature? = null,
    val push: OptionalFeature? = null,
)

// Segmentation and alignment

@Serializable
data class SegmentedText(val offsets: List<Int>, val probabilities: List<Double>)

@Serializable
data class Segmentation(val texts: List<SegmentedText>)

@Serializable
enum class AlignUnit {
    @SerialName("sentences")
    Sentences,

    @SerialName("paragraphs")
    Paragraphs,
}

@Serializable
data class AlignedPair(val source: List<Int>, val target: List<Int>, val similarity: Double)

@Serializable
data class Alignment(val pairs: List<AlignedPair>)

// Speech

@Serializable
data class Voice(val id: String, val name: String)

@Serializable
data class VoiceList(
    val status: FeatureStatus,
    val error: String? = null,
    val languages: List<String>,
    val speed: NumberRange,
    @SerialName("max_chars") val maxChars: Int,
    @SerialName("max_voices") val maxVoices: Int,
    @SerialName("max_name_chars") val maxNameChars: Int,
    @SerialName("max_sample_bytes") val maxSampleBytes: Long,
    @SerialName("sample_seconds") val sampleSeconds: NumberRange,
    @SerialName("sample_rate") val sampleRate: IntBounds,
    @SerialName("upload_types") val uploadTypes: List<String>,
    val voices: List<Voice>,
)

// Events of POST /transcriptions

@Serializable
data class TranscriptionStartEvent(val duration: Double)

@Serializable
enum class TranscriptionStage {
    @SerialName("separating")
    Separating,

    @SerialName("transcribing")
    Transcribing,
}

@Serializable
data class TranscriptionStageEvent(val stage: TranscriptionStage)

@Serializable
data class TranscriptSegment(val start: Double, val end: Double, val speaker: String, val text: String)

@Serializable
data class TranscriptionDoneEvent(
    val duration: Double,
    val speakers: List<String>,
    val separated: Boolean,
    val trimmed: Boolean,
    val truncated: Boolean,
)
