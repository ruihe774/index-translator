// The engine: one model at a time on a thread of its own, with token counting and streamed generation. Every libllama
// call blocks its thread, so the model lives on a single-thread dispatcher; a generation gives the thread back after
// each decode, which is when a token count is answered and a cancellation is seen.

package indextranslator.llama

import indextranslator.api.FinishReason
import indextranslator.api.GpuMemory
import indextranslator.api.Usage
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.roundToLong
import kotlin.time.DurationUnit
import kotlin.time.TimeSource
import kotlinx.coroutines.CloseableCoroutineDispatcher
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

/** How long a generation took, as the engine measured it. */
data class EngineTimings(val promptMs: Long, val generationMs: Long, val tokensPerSecond: Double)

sealed interface GenerationEvent {
    data class Delta(val text: String) : GenerationEvent
    data class Done(val finishReason: FinishReason, val usage: Usage, val timings: EngineTimings) : GenerationEvent
}

@OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
class LlamaEngine {
    private val thread: CloseableCoroutineDispatcher = newSingleThreadContext("llama")

    /** The loaded model; only touched on [thread]. */
    private var model: LlamaModel? = null

    /** Loads, unloads and generations run one after another, in arrival order; token counts and memory readings do not wait. */
    private val exclusive = Mutex()

    /** Set by [shutdown] at its start: a running generation stops at its next decode. */
    @kotlin.concurrent.Volatile
    private var closing = false

    /** Set once the model is freed, before the thread ends: every call after it fails cleanly. */
    @kotlin.concurrent.Volatile
    private var stopped = false

    private fun ensureRunning() {
        if (stopped) throw EngineException("the engine has been shut down")
    }

    /** Frees the loaded model, if any, and loads another. A failure leaves none loaded. */
    suspend fun load(options: ModelOptions) {
        exclusive.withLock {
            ensureRunning()
            withContext(thread) {
                model?.close()
                model = null
                model = LlamaModel.load(options, Devices.gpuMemory()?.totalBytes ?: 0)
            }
        }
    }

    suspend fun unload() {
        exclusive.withLock {
            if (stopped) return // nothing is loaded any more
            withContext(thread) {
                model?.close()
                model = null
            }
        }
    }

    /**
     * Tokens a user message with this content occupies in the context, chat template included. Answered between the
     * decodes of a running generation, not after it.
     */
    suspend fun countTokens(content: String): Int {
        ensureRunning()
        return withContext(thread) { countOnThread(content) }
    }

    private fun countOnThread(content: String): Int {
        val loaded = model ?: throw EngineException("the model is not loaded")
        return try {
            loaded.tokenize(content).size
        } catch (e: IllegalStateException) {
            throw EngineException(e.message ?: "tokenizing failed", e)
        }
    }

    /** Free and total GPU memory, or null without a GPU. Answered on the engine thread, between decodes. */
    suspend fun gpuMemory(): GpuMemory? {
        if (stopped) return null
        return withContext(thread) { Devices.gpuMemory() }
    }

    /**
     * Answers one user message, greedily, with at most `maxTokens` tokens (0: as many as the context holds): deltas as
     * they are decoded, then `Done`. Cancelling the collector stops it at the next decode.
     */
    fun generate(content: String, maxTokens: Int): Flow<GenerationEvent> = flow {
        exclusive.withLock {
            ensureRunning()
            val loaded = model ?: throw EngineException("generation failed: the model is not loaded")
            try {
                generateWith(loaded, content, maxTokens)
            } catch (e: CancellationException) {
                throw e
            } catch (e: EngineException) {
                throw e
            } catch (e: Throwable) {
                throw EngineException("generation failed: ${e.message}", e)
            }
        }
    }.flowOn(thread)

    private suspend fun kotlinx.coroutines.flow.FlowCollector<GenerationEvent>.generateWith(
        m: LlamaModel,
        content: String,
        maxTokens: Int,
    ) {
        val tokens = m.tokenize(content)
        val promptTokens = tokens.size
        val room = m.ctxSize - promptTokens
        if (room < 1) throw EngineException("generation failed: the prompt ($promptTokens tokens) does not fit the ${m.ctxSize}-token context")
        val limit = if (maxTokens > 0) minOf(maxTokens, room) else room

        m.reset()
        val promptStart = TimeSource.Monotonic.markNow()
        var i = 0
        while (i < tokens.size) {
            stopIfClosing()
            m.decode(tokens, i, minOf(m.promptStep, tokens.size - i))
            i += m.promptStep
            yield()
        }

        val generationStart = TimeSource.Monotonic.markNow()
        // Holds back the bytes of a character until its last token arrives
        val utf8 = Utf8Stream()
        var produced = 0
        var finishReason = FinishReason.Length
        // Tokens chosen and not sent yet; the last of them is not decoded yet. With multi-token prediction one decode
        // may choose several.
        var chosen = intArrayOf(m.sample())
        var sent = 0
        while (true) {
            stopIfClosing()
            val token = chosen[sent++]
            produced++
            if (m.isEnd(token)) {
                finishReason = FinishReason.Stop
                break
            }
            val text = utf8.push(m.piece(token))
            if (text.isNotEmpty()) emit(GenerationEvent.Delta(text))
            if (produced >= limit) break
            if (sent == chosen.size) {
                chosen = m.next(token, limit - produced)
                sent = 0
                yield()
            }
        }

        val now = TimeSource.Monotonic.markNow()
        val generationMs = (now - generationStart).toDouble(DurationUnit.MILLISECONDS)
        emit(
            GenerationEvent.Done(
                finishReason,
                Usage(promptTokens = promptTokens, completionTokens = produced),
                EngineTimings(
                    promptMs = (generationStart - promptStart).toDouble(DurationUnit.MILLISECONDS).roundToLong(),
                    generationMs = generationMs.roundToLong(),
                    tokensPerSecond = if (generationMs > 0) (produced * 1000.0 / generationMs * 100).roundToLong() / 100.0 else 0.0,
                ),
            ),
        )
    }

    private fun stopIfClosing() {
        if (closing) throw CancellationException("the engine is stopping")
    }

    /**
     * Stops a running generation, waits for it, frees the model and ends the engine thread. Afterwards `load` and
     * `countTokens` fail with an [EngineException]; `unload` does nothing. Calling it again is harmless.
     */
    suspend fun shutdown() {
        closing = true
        exclusive.withLock {
            if (stopped) return
            withContext(thread) {
                model?.close()
                model = null
            }
            stopped = true
        }
        thread.close()
    }
}
