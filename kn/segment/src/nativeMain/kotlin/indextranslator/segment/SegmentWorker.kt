// The thread that owns the models of sentence work: SaT (sentence ends, on libsat) and LaBSE (sentence embeddings, for
// alignment, on libllama). Running a model blocks, so it runs here and the server's threads stay free to answer
// requests. Every call is handled to its end before the next one. A request runs in batches, and between two batches
// this thread looks at whether the client has gone (the calling coroutine's cancellation).

@file:OptIn(ExperimentalCoroutinesApi::class)

package indextranslator.segment

import indextranslator.api.AlignUnit
import indextranslator.api.AlignedPair
import indextranslator.api.SegmentedText
import indextranslator.core.Config
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CloseableCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.withContext
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import kotlinx.io.readString
import kotlinx.serialization.json.Json

private class LoadedSat(val engine: SatEngine, val tokenizer: XlmrTokenizer)

private class LoadedLabse(val encoder: Embedder, val tokenizer: WordPieceTokenizer, val dense: Dense)

private val tokenizerJson = Json { ignoreUnknownKeys = true }

private fun readText(path: Path): String = SystemFileSystem.source(path).buffered().use { it.readString() }

private fun readBytes(path: Path): ByteArray = SystemFileSystem.source(path).buffered().use { it.readByteArray() }

internal class SegmentWorker {
    private var thread: CloseableCoroutineDispatcher? = null
    private val threadLock = kotlinx.atomicfu.locks.SynchronizedObject()

    @Volatile
    var started = false
        private set

    // Touched on the thread only
    private var sat: LoadedSat? = null
    private var labse: LoadedLabse? = null

    /** The thread, started by the first request. */
    @OptIn(DelicateCoroutinesApi::class)
    private fun dispatcher(): CoroutineDispatcher = kotlinx.atomicfu.locks.synchronized(threadLock) {
        thread ?: newSingleThreadContext("segment").also {
            thread = it
            started = true
        }
    }

    fun close() {
        kotlinx.atomicfu.locks.synchronized(threadLock) {
            thread?.close()
            thread = null
            started = false
        }
    }

    suspend fun load(model: SegmentModel, config: Config, threads: Int) = withContext(dispatcher()) {
        unloadNow(model)
        val dir = model.dir(config)
        when (model) {
            SegmentModel.Sat -> {
                val json = tokenizerJson.decodeFromString(TokenizerJson.serializer(), readText(Path(dir, "tokenizer.json")))
                val tokenizer = XlmrTokenizer(json)
                sat = LoadedSat(SatEngine.load(Path(dir, "model.onnx").toString(), threads), tokenizer)
            }
            SegmentModel.Labse -> {
                val tokenizer = WordPieceTokenizer(readText(Path(dir, "vocab.txt")))
                val dense = readDense(readBytes(Path(dir, "dense.safetensors")))
                labse = LoadedLabse(Embedder.load(Path(dir, "model.gguf").toString(), threads, DIMENSIONS), tokenizer, dense)
            }
        }
    }

    suspend fun unload(model: SegmentModel) = withContext(dispatcher()) { unloadNow(model) }

    private fun unloadNow(model: SegmentModel) {
        when (model) {
            SegmentModel.Sat -> {
                sat?.engine?.close()
                sat = null
            }
            SegmentModel.Labse -> {
                labse?.encoder?.close()
                labse = null
            }
        }
    }

    suspend fun segment(texts: List<String>, minProbability: Double): List<SegmentedText> = withContext(dispatcher()) {
        val (engine, tokenizer) = checkNotNull(sat) { "the segmentation model is not loaded" }.let { it.engine to it.tokenizer }
        val context = currentCoroutineContext()
        findBoundaries(tokenizer, texts, engine, minProbability) { context.ensureActive() }
    }

    suspend fun align(unit: AlignUnit, source: List<String>, target: List<String>): List<AlignedPair> =
        withContext(dispatcher()) {
            val loaded = checkNotNull(labse) { "the alignment model is not loaded" }
            val context = currentCoroutineContext()
            // A paragraph is read by its opening and weighed by its whole length.
            val read = if (unit == AlignUnit.Paragraphs) openings(source, target).let { it.source to it.target } else source to target
            val embeddings = embed(loaded.tokenizer, loaded.dense, read.first + read.second, loaded.encoder) { context.ensureActive() }
            val lengths = if (unit == AlignUnit.Paragraphs) {
                translatedLengths(source, target)
            } else {
                Lengths(source.map(::lengthOf), target.map(::lengthOf))
            }
            alignSentences(
                Sentences(embeddings.subList(0, source.size), lengths.source),
                Sentences(embeddings.subList(source.size, embeddings.size), lengths.target),
                unit,
            )
        }
}
