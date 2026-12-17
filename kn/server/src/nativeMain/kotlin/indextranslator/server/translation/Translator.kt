// Translating and counting on the chat engine: the prompt's token budget, the generation as events, and the cleaning of
// what the model says.

package indextranslator.server.translation

import indextranslator.api.ErrorCode
import indextranslator.api.ErrorDetails
import indextranslator.api.FinishReason
import indextranslator.api.Limits
import indextranslator.api.Timings
import indextranslator.api.TokenizeResponse
import indextranslator.api.TranslateResponse
import indextranslator.api.Usage
import indextranslator.core.ApiException
import indextranslator.core.CONTEXT_MARGIN
import indextranslator.core.Config
import indextranslator.core.Line
import indextranslator.core.Ticket
import indextranslator.core.unavailable
import indextranslator.core.withTicket
import indextranslator.llama.EngineException
import indextranslator.llama.GenerationEvent
import indextranslator.llama.LlamaEngine
import kotlin.time.DurationUnit
import kotlin.time.TimeSource
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

private const val DEFAULT_OUTPUT_RATIO = 4
private const val DEFAULT_OUTPUT_FLOOR = 512

/** What a generation yields: the budget it starts with, the text as it comes, how it ended. */
sealed interface RunEvent {
    data class Start(val model: String, val promptTokens: Int, val maxOutputTokens: Int, val queueMs: Long) : RunEvent
    data class Delta(val text: String) : RunEvent
    data class Done(val finishReason: FinishReason, val usage: Usage, val timings: Timings) : RunEvent
}

/** What a prompt of `promptTokens` leaves of the context window for the translation. */
private fun Config.budget(promptTokens: Int): Int = maxOf(0, ctxSize - promptTokens - CONTEXT_MARGIN)

internal class Translator(
    private val config: Config,
    private val host: ModelHost,
    private val engine: LlamaEngine,
    private val line: Line,
) {
    private class Budget(val prompt: String, val promptTokens: Int, val maxOutputTokens: Int)

    private suspend fun prepare(request: TranslateRequest): Budget {
        val prompt = request.promptText
        val promptTokens = engine.countTokens(prompt)
        if (promptTokens > config.maxInputTokens) {
            throw ApiException(
                413,
                ErrorCode.InputTooLong,
                "the input exceeds the token limit for a single translation",
                ErrorDetails(promptTokens = promptTokens, maxInputTokens = config.maxInputTokens),
            )
        }
        val available = config.budget(promptTokens)
        // A non-positive budget would reach the engine as a limit <= 0, which it reads as unlimited
        if (available < 1) {
            throw ApiException(
                413,
                ErrorCode.InputTooLong,
                "the input leaves no room for a translation in the context window",
                ErrorDetails(promptTokens = promptTokens, contextTokens = config.ctxSize),
            )
        }
        // A translation is rarely several times longer than its source, while a model stuck in a loop will fill
        // whatever it is given; the default leaves room for the former only.
        val fallback = promptTokens.toLong() * DEFAULT_OUTPUT_RATIO + DEFAULT_OUTPUT_FLOOR
        return Budget(prompt, promptTokens, minOf(request.maxOutputTokens ?: fallback, available.toLong()).toInt())
    }

    /**
     * Waits for the line's slot, loads the requested model if needed, then generates. The ticket's place is the
     * caller's; leaving it while waiting cancels the run ([indextranslator.core.Cancelled]).
     */
    fun run(request: TranslateRequest, ticket: Ticket): Flow<RunEvent> = flow {
        val queuedAt = TimeSource.Monotonic.markNow()
        ticket.awaitTurn()
        val queueMs = queuedAt.elapsedNow().toDouble(DurationUnit.MILLISECONDS).toLong().coerceAtLeast(0)

        host.load(request.model)
        val budget = prepare(request)
        emit(RunEvent.Start(request.model.id, budget.promptTokens, budget.maxOutputTokens, queueMs))

        val cleaner = OutputCleaner()
        engine.generate(budget.prompt, budget.maxOutputTokens).collect { event ->
            when (event) {
                is GenerationEvent.Delta -> cleaner.push(event.text).takeIf { it.isNotEmpty() }?.let { emit(RunEvent.Delta(it)) }
                is GenerationEvent.Done -> {
                    cleaner.flush().takeIf { it.isNotEmpty() }?.let { emit(RunEvent.Delta(it)) }
                    val usage = if (event.usage.promptTokens != 0) event.usage else event.usage.copy(promptTokens = budget.promptTokens)
                    emit(
                        RunEvent.Done(
                            event.finishReason,
                            usage,
                            Timings(queueMs, event.timings.promptMs, event.timings.generationMs, event.timings.tokensPerSecond),
                        ),
                    )
                }
            }
        }
    }

    /** The whole translation as one answer. Cancelled with the coroutine, which ends when the client goes away. */
    suspend fun translateJson(request: TranslateRequest): TranslateResponse =
        // `run` waits for the slot itself, to say how long it took
        line.withTicket(waitForSlot = false) { held ->
            val translation = StringBuilder()
            var done: RunEvent.Done? = null
            run(request, held.ticket).collect { event ->
                when (event) {
                    is RunEvent.Delta -> translation.append(event.text)
                    is RunEvent.Done -> done = event
                    is RunEvent.Start -> Unit
                }
            }
            val result = done ?: throw indextranslator.core.Cancelled()
            TranslateResponse(translation.toString(), result.finishReason, request.model.id, result.usage, result.timings)
        }

    /**
     * Counts a request's prompt without entering the line and without loading or swapping a model. The prompt is built
     * for the requested model's kind, but counted by the loaded engine's tokenizer: the two 9B checkpoints share a
     * tokenizer family, and `counted_with` says which model did the counting.
     */
    suspend fun tokenize(request: TranslateRequest): TokenizeResponse {
        val notReady = {
            unavailable(
                ErrorCode.EngineUnavailable,
                "the engine is loading or switching models; retry in a moment",
                mapOf("retry-after" to "2"),
            )
        }
        val counter = host.loaded
        if (host.state !is ModelHost.State.Ready || counter == null) throw notReady()
        val promptTokens = try {
            engine.countTokens(request.promptText)
        } catch (_: EngineException) {
            // The model went away between the check above and the count (a swap freed it)
            throw notReady()
        }
        return TokenizeResponse(
            model = request.model.id,
            countedWith = counter.id,
            promptTokens = promptTokens,
            fits = promptTokens <= config.maxInputTokens,
            availableOutputTokens = config.budget(promptTokens),
            limits = Limits(config.ctxSize, config.maxInputTokens),
        )
    }
}
