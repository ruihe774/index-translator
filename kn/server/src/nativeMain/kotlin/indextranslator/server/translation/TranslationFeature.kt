// STUB, to be replaced: POST /translate, POST /tokenize, GET /models, GET /languages and the engine's part of /health,
// on the :llama module.

package indextranslator.server.translation

import indextranslator.api.EngineStatus
import indextranslator.api.GpuMemory
import indextranslator.api.LanguageList
import indextranslator.api.ModelList
import indextranslator.core.Config
import indextranslator.core.Line
import indextranslator.server.Jobs
import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.CoroutineScope

class TranslationFeature(
    private val config: Config,
    private val line: Line,
    private val jobs: Jobs,
    private val scope: CoroutineScope,
) {
    val status: EngineStatus get() = EngineStatus.Stopped
    val error: String? get() = null
    /** The id of the loaded model, or null. */
    val loadedModel: String? get() = null

    /** The GPU's memory (null without one, or while the engine cannot answer quickly). */
    suspend fun gpuMemory(): GpuMemory? = null

    /** Translation models whose files are missing (`missing_models.required`). */
    fun missingModels(): List<String> = emptyList()

    fun models(): ModelList = ModelList(default = config.defaultModel, loaded = null, models = emptyList())

    fun languages(): LanguageList = LanguageList(emptyList())

    /** Loads the default model in the background, holding the line. */
    fun start() {}

    suspend fun translate(call: ApplicationCall): Unit = TODO()

    suspend fun tokenize(call: ApplicationCall): Unit = TODO()

    suspend fun stop() {}

    companion object {
        /** Why the machine cannot run the translator (no CPU backend, no Vulkan GPU, the default model missing), or null. */
        fun preflight(config: Config): String? = null
    }
}
