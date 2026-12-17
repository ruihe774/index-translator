// The engine: one model at a time on a thread of its own, with token counting and streamed generation. Every libllama
// call blocks its thread, so the model lives on an [EngineThread]; a generation gives the thread back after each decode,
// which is when a token count is answered and a cancellation is seen.

package indextranslator.llama

import indextranslator.api.FinishReason
import indextranslator.api.GpuMemory
import indextranslator.api.Usage
import indextranslator.core.EngineThread
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.yield
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.roundToLong
import kotlin.time.DurationUnit
import kotlin.time.TimeSource

/** How long a generation took, as the engine measured it. */
data class EngineTimings(val promptMs: Long, val generationMs: Long, val tokensPerSecond: Double)

sealed interface GenerationEvent {
    data class Delta(val text: String) : GenerationEvent
    data class Done(val finishReason: FinishReason, val usage: Usage, val timings: EngineTimings) : GenerationEvent
}

class LlamaEngine : TextEngine {
    /** Started by the first call; [shutdown] ends it, after which every call fails with an [EngineException]. */
    private val thread = EngineThread("llama") { EngineException("the engine has been shut down") }

    /** The loaded model; only touched on [thread]. */
    private var model: LlamaModel? = null

    /** Loads, unloads and generations run one after another, in arrival order; token counts and memory readings do not wait. */
    private val exclusive = Mutex()

    private fun freeModel() {
        model?.close()
        model = null
    }

    /** Frees the loaded model, if any, and loads another. A failure leaves none loaded. */
    override suspend fun load(options: ModelOptions) {
        exclusive.withLock {
            thread.run {
                freeModel()
                model = LlamaModel.load(options, Devices.gpuMemory()?.totalBytes ?: 0)
            }
        }
    }

    /** Frees the loaded model, if any; after [shutdown] there is none. */
    override suspend fun unload() {
        exclusive.withLock {
            if (thread.started && !thread.isClosed) thread.run { freeModel() }
        }
    }

    /**
     * Tokens a user message with this content occupies in the context, chat template included. Answered between the
     * decodes of a running generation, not after it.
     */
    override suspend fun countTokens(content: String): Int = thread.run { countOnThread(content) }

    private fun countOnThread(content: String): Int {
        val loaded = model ?: throw EngineException("the model is not loaded")
        return try {
            loaded.tokenize(content).size
        } catch (e: IllegalStateException) {
            throw EngineException(e.message ?: "tokenizing failed", e)
        }
    }

    /** Free and total GPU memory, or null without a GPU or once shut down. Answered on the engine thread, between decodes. */
    override suspend fun gpuMemory(): GpuMemory? = try {
        thread.run { Devices.gpuMemory() }
    } catch (_: EngineException) {
        null
    }

    /**
     * Answers one user message, greedily, with at most `maxTokens` tokens (0: as many as the context holds): deltas as
     * they are decoded, then `Done`. Cancelling the collector stops it at the next decode; [shutdown] fails it with an
     * [EngineException].
     */
    override fun generate(content: String, maxTokens: Int): Flow<GenerationEvent> = channelFlow {
        exclusive.withLock {
            thread.run {
                val loaded = model ?: throw EngineException("generation failed: the model is not loaded")
                try {
                    generateWith(loaded, content, maxTokens) { send(it) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: EngineException) {
                    throw e
                } catch (@Suppress("TooGenericExceptionCaught") e: Throwable) {
                    // Whatever the engine throws is a generation failure
                    throw EngineException("generation failed: ${e.message}", e)
                }
            }
        }
    }

    private suspend fun generateWith(
        m: LlamaModel,
        content: String,
        maxTokens: Int,
        emit: suspend (GenerationEvent) -> Unit,
    ) {
        val tokens = m.tokenize(content)
        val promptTokens = tokens.size
        val room = m.ctxSize - promptTokens
        if (room <
            1
        ) {
            throw EngineException(
                "generation failed: the prompt ($promptTokens tokens) does not fit the ${m.ctxSize}-token context",
            )
        }
        val limit = if (maxTokens > 0) minOf(maxTokens, room) else room

        m.reset()
        val promptStart = TimeSource.Monotonic.markNow()
        var i = 0
        while (i < tokens.size) {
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
                    tokensPerSecond = if (generationMs >
                        0
                    ) {
                        (produced * 1000.0 / generationMs * 100).roundToLong() / 100.0
                    } else {
                        0.0
                    },
                ),
            ),
        )
    }

    /**
     * Stops a running generation, waits for it (or for a load, which cannot be stopped), frees the model and ends the
     * engine thread. Afterwards `load`, `countTokens` and `generate` fail with an [EngineException]; `unload` does
     * nothing. Calling it again is harmless.
     */
    override suspend fun shutdown() = thread.close { freeModel() }
}
