// Sentence boundaries with SaT (Segment any Text, sat-3l-sm), in-process on libsat, and sentence alignment with LaBSE
// through libllama. Both run on one thread of their own ([SegmentWorker]); this file is the other side of it. Each model
// is loaded by the first request that needs it and freed again after `SEGMENT_IDLE_UNLOAD` seconds without one. They
// run on the processor, beside the translation and speech engines.

package indextranslator.segment

import indextranslator.api.AlignUnit
import indextranslator.api.AlignedPair
import indextranslator.api.SegmentedText
import indextranslator.core.Config
import indextranslator.core.LazyModel
import indextranslator.core.exists
import indextranslator.core.inferenceThreads
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.io.files.Path
import kotlin.time.Duration.Companion.seconds

/** Most UTF-16 code units one request may hold in all its texts: about a second of work on a few cores. */
const val MAX_SEGMENT_CHARS = 20_000

/** Most texts in one request. */
const val MAX_SEGMENT_TEXTS = 256

/** Positions less likely than this to end a sentence are not reported. */
private const val MIN_BOUNDARY_PROBABILITY = 0.001

/** Most sentences or paragraphs on each side of one `POST /align`. */
const val MAX_ALIGN_SENTENCES = 256

/**
 * Most UTF-16 code units in all the sentences of one `POST /align`. Paragraphs are not limited by it: only their
 * openings are read, at most 2 x 256 of a few hundred characters.
 */
const val MAX_ALIGN_CHARS = MAX_SEGMENT_CHARS

/** A failure of the segmentation or alignment engine; the server reports it as `502 segment_error`. */
class SegmentException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** The two models of the segmentation thread: what each is called in messages and logs, what it needs. */
enum class SegmentModel(
    internal val label: String,
    /** What `missing` says when the setting turns the model off. */
    internal val disabledMessage: String,
    internal val files: List<String>,
    /** The `scripts/fetch_models.ts` id. */
    val fetchId: String,
    /** The setting that turns it on. */
    internal val enabled: (Config) -> Boolean,
    /** The directory its files are in. */
    internal val dir: (Config) -> Path,
) {
    Sat(
        "segmentation",
        "sentence segmentation is turned off (SEGMENT=0)",
        listOf("model.onnx", "tokenizer.json"),
        "sat-3l-sm",
        Config::segment,
        Config::segmentModelDir,
    ),
    Labse(
        "alignment",
        "sentence alignment is turned off (ALIGN=0)",
        listOf("model.gguf", "vocab.txt", "dense.safetensors"),
        "labse",
        Config::align,
        Config::alignModelDir,
    ),
    ;

    /** Why the model cannot run at all, checked each time so an install does not need a restart. */
    internal fun missing(config: Config): String? = when {
        !enabled(config) -> disabledMessage

        files.any { !Path(dir(config), it).exists() } ->
            "the $label model is not installed; run bun scripts/fetch_models.ts --model $fetchId"

        else -> null
    }
}

/** The ids of the segmentation and alignment models that are turned on and not installed. */
fun missingSegmentModels(config: Config): List<String> = SegmentModel.entries
    .filter { it.enabled(config) && it.missing(config) != null }
    .map { it.fetchId }

class Segmenter(private val config: Config, private val scope: CoroutineScope) {
    private val worker = SegmentWorker()

    private fun lazyModel(model: SegmentModel) = LazyModel(
        parentScope = scope,
        tag = "segment",
        label = "${model.label} model",
        idleUnload = config.segmentIdleUnload.seconds,
        missing = { model.missing(config) },
        failure = ::SegmentException,
        load = { worker.load(model, config, inferenceThreads(config.segmentThreads)) },
        unload = { worker.unload(model) },
    )

    val sentences = lazyModel(SegmentModel.Sat)
    val aligner = lazyModel(SegmentModel.Labse)

    /**
     * The likely sentence ends of each text, in UTF-16 code units, as `POST /segment` answers them. Throws
     * [SegmentException], or [CancellationException] when the request is cancelled: it stops after its current batch.
     */
    suspend fun segment(texts: List<String>): List<SegmentedText> =
        sentences.request(SegmentModel.Sat) { worker.segment(texts, MIN_BOUNDARY_PROBABILITY) }

    /** Which sentences or paragraphs of `target` translate which of `source`, as `POST /align` answers it. */
    suspend fun align(unit: AlignUnit, source: List<String>, target: List<String>): List<AlignedPair> =
        aligner.request(SegmentModel.Labse) { worker.align(unit, source, target) }

    /** Stops a running request, frees the models and ends the thread; later requests fail. */
    suspend fun stop() {
        // The idle timers first: one firing now would otherwise queue an unload behind the close
        sentences.unloaded()
        aligner.unloaded()
        worker.close()
    }
}

/** One request of `model` once it is loaded; what the engine throws is a [SegmentException] (`502 segment_error`). */
private suspend fun <T> LazyModel.request(model: SegmentModel, block: suspend () -> T): T = use {
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: SegmentException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        // Whatever the engine throws is a segmentation failure
        throw SegmentException("the ${model.label} model failed: ${e.message}", e)
    }
}
