// Sentence boundaries with SaT (Segment any Text, sat-3l-sm), in-process on libsat, and sentence alignment with LaBSE
// through libllama. Both run on one thread of their own ([SegmentWorker]); this file is the other side of it. Each model
// is loaded by the first request that needs it and freed again after `SEGMENT_IDLE_UNLOAD` seconds without one. They
// run on the processor, beside the translation and speech engines.

package indextranslator.segment

import indextranslator.api.AlignUnit
import indextranslator.api.AlignedPair
import indextranslator.api.ErrorCode
import indextranslator.api.FeatureStatus
import indextranslator.api.SegmentedText
import indextranslator.core.ApiException
import indextranslator.core.Config
import indextranslator.core.exists
import indextranslator.core.inferenceThreads
import indextranslator.core.log
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.io.files.Path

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

/** A failure of the segmentation or alignment engine: `502 segment_error`. */
class SegmentException(message: String, cause: Throwable? = null) :
    ApiException(502, ErrorCode.SegmentError, message, cause = cause)

/** The two models of the segmentation thread: what each is called in messages and logs, what it needs. */
enum class SegmentModel(
    internal val label: String,
    /** What `missing` says when the setting turns the model off. */
    internal val disabledMessage: String,
    internal val files: List<String>,
    /** The `scripts/fetch_models.ts` id. */
    val fetchId: String,
) {
    Sat("segmentation", "sentence segmentation is turned off (SEGMENT=0)", listOf("model.onnx", "tokenizer.json"), "sat-3l-sm"),
    Labse("alignment", "sentence alignment is turned off (ALIGN=0)", listOf("model.gguf", "vocab.txt", "dense.safetensors"), "labse");

    internal fun enabled(config: Config) = when (this) {
        Sat -> config.segment
        Labse -> config.align
    }

    internal fun dir(config: Config): Path = when (this) {
        Sat -> config.segmentModelDir
        Labse -> config.alignModelDir
    }
}

/** The ids of the segmentation and alignment models that are turned on and not installed. */
fun missingSegmentModels(config: Config): List<String> = SegmentModel.entries
    .filter { it.enabled(config) && it.files.any { f -> !Path(it.dir(config), f).exists() } }
    .map { it.fetchId }

/**
 * One model on the shared thread: lazily loaded, held while a request uses it, freed after the idle time. A failed
 * load is remembered and the next request tries again.
 */
class ModelSlot internal constructor(
    private val model: SegmentModel,
    private val config: Config,
    private val scope: CoroutineScope,
    private val worker: SegmentWorker,
) {
    private val lock = SynchronizedObject()
    private var loaded = false
    private var loading: Deferred<Unit>? = null
    private var failure: String? = null

    /** Requests handed out by [hold] and not released. */
    private var pending = 0
    private var idle: Job? = null

    /** The idle unload under way, which a load must wait for: the thread does them in the order they are sent. */
    private var unloading: Job? = null

    /** Why the model cannot run at all, checked each time so an install does not need a restart. */
    fun missing(): String? {
        if (!model.enabled(config)) return model.disabledMessage
        if (model.files.any { !Path(model.dir(config), it).exists() }) {
            return "the ${model.label} model is not installed; run bun scripts/fetch_models.ts --model ${model.fetchId}"
        }
        return null
    }

    val state: FeatureStatus
        get() = when {
            missing() != null -> FeatureStatus.Unavailable
            else -> synchronized(lock) {
                when {
                    loaded -> FeatureStatus.Ready
                    loading != null -> FeatureStatus.Starting
                    failure != null -> FeatureStatus.Error
                    else -> FeatureStatus.Stopped
                }
            }
        }

    val error: String?
        get() = missing() ?: synchronized(lock) { if (loaded || loading != null) null else failure }

    /**
     * Runs one request of the model once it is loaded. A cancelled request stops at its next batch (`block` checks);
     * the thread's next request waits for it.
     */
    internal suspend fun <T> run(block: suspend () -> T): T {
        missing()?.let { throw SegmentException(it) }
        hold()
        try {
            ready()
            // Gone while the model was loading: the request is never sent.
            currentCoroutineContext().ensureActive()
            return try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: SegmentException) {
                throw e
            } catch (e: Exception) {
                // The engine failed: 502 segment_error, as a failed load
                throw SegmentException("the ${model.label} model failed: ${e.message}", e)
            }
        } finally {
            release()
        }
    }

    private suspend fun ready() {
        val load = synchronized(lock) {
            if (loaded) return
            loading ?: scope.async { load() }.also { started ->
                loading = started
                started.invokeOnCompletion { synchronized(lock) { if (loading === started) loading = null } }
            }
        }
        load.await()
    }

    /** Loads the model on the thread; the request that asked may be gone by the end, the load goes on. */
    private suspend fun load() {
        synchronized(lock) { unloading }?.join()
        val started = TimeSource.Monotonic.markNow()
        val threads = inferenceThreads(config.segmentThreads)
        try {
            worker.load(model, config, threads)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            val message = "the ${model.label} model could not be loaded: ${e.message}"
            synchronized(lock) { failure = message }
            log("segment", message)
            throw SegmentException(message, e)
        }
        synchronized(lock) {
            loaded = true
            failure = null
            // The request that asked may have left during the load, and nothing else would start the idle timer
            unloadWhenIdle()
        }
        log("segment", "${model.label} model ready (${started.elapsedNow().inWholeMilliseconds} ms, $threads threads)")
    }

    private fun hold() = synchronized(lock) {
        idle?.cancel()
        pending++
    }

    private fun release() = synchronized(lock) {
        pending--
        unloadWhenIdle()
    }

    /** Frees the model once nothing has been asked of it for the idle time. A failure is recorded and logged. */
    private fun unloadWhenIdle() {
        idle?.cancel()
        val seconds = config.segmentIdleUnload
        if (pending > 0 || !loaded || seconds <= 0) return
        idle = scope.launch {
            delay(seconds.seconds)
            val unload = coroutineContext.job
            synchronized(lock) {
                if (pending > 0 || !loaded) return@launch
                // A request that arrives from here on loads the model again, after the thread has freed it
                loaded = false
                unloading = unload
            }
            try {
                worker.unload(model)
                log("segment", "${model.label} model unloaded after being idle")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                val message = "the ${model.label} model could not be unloaded: ${e.message}"
                synchronized(lock) { failure = message }
                log("segment", message)
            } finally {
                synchronized(lock) { if (unloading === unload) unloading = null }
            }
        }
    }

    /** The thread was stopped, and the model with it. */
    internal fun stopped() = synchronized(lock) {
        idle?.cancel()
        loaded = false
    }
}

class Segmenter(config: Config, scope: CoroutineScope) {
    private val worker = SegmentWorker()
    val sentences = ModelSlot(SegmentModel.Sat, config, scope, worker)
    val aligner = ModelSlot(SegmentModel.Labse, config, scope, worker)

    /**
     * The likely sentence ends of each text, in UTF-16 code units, as `POST /segment` answers them. Throws
     * [SegmentException], or [CancellationException] when the request is cancelled: it stops after its current batch.
     */
    suspend fun segment(texts: List<String>): List<SegmentedText> =
        sentences.run { worker.segment(texts, MIN_BOUNDARY_PROBABILITY) }

    /** Which sentences or paragraphs of `target` translate which of `source`, as `POST /align` answers it. */
    suspend fun align(unit: AlignUnit, source: List<String>, target: List<String>): List<AlignedPair> =
        aligner.run { worker.align(unit, source, target) }

    /** Waits for a running request, then frees the models and ends the thread. */
    suspend fun stop() {
        if (worker.started) {
            for (model in SegmentModel.entries) {
                try {
                    worker.unload(model)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // The thread ends with the process anyway
                }
            }
            worker.close()
        }
        sentences.stopped()
        aligner.stopped()
    }
}
