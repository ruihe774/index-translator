package indextranslator.llama

import indextranslator.api.GpuMemory
import kotlinx.coroutines.flow.Flow

/** What the translation side needs of an engine: [LlamaEngine], or a scripted one in tests. */
interface TextEngine {
    /** Frees the loaded model, if any, and loads another. A failure leaves none loaded. */
    suspend fun load(options: ModelOptions)

    /** Frees the loaded model, if any. */
    suspend fun unload()

    /** Tokens a user message with this content occupies in the context, chat template included. */
    suspend fun countTokens(content: String): Int

    /** Free and total GPU memory, or null without a GPU or once shut down. */
    suspend fun gpuMemory(): GpuMemory?

    /** Answers one user message with at most `maxTokens` tokens (0: as many as fit): deltas, then `Done`. */
    fun generate(content: String, maxTokens: Int): Flow<GenerationEvent>

    /** Stops a running generation, frees the model and ends the engine for good. */
    suspend fun shutdown()
}
