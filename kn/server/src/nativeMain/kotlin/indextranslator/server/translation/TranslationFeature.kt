// POST /translate, POST /tokenize, GET /models, GET /languages and the engine's part of /health, on the :llama module.

package indextranslator.server.translation

import indextranslator.api.EngineStatus
import indextranslator.api.ErrorCode
import indextranslator.api.GpuMemory
import indextranslator.api.LanguageList
import indextranslator.api.ModelInfo
import indextranslator.api.ModelList
import indextranslator.api.StartEvent
import indextranslator.api.DeltaEvent
import indextranslator.api.DoneEvent
import indextranslator.core.Config
import indextranslator.core.Line
import indextranslator.core.exists
import indextranslator.core.invalid
import indextranslator.core.unavailable
import indextranslator.core.withTicket
import indextranslator.core.present
import indextranslator.llama.LlamaEngine
import indextranslator.server.untilClientGone
import indextranslator.server.Emitter
import indextranslator.server.Jobs
import indextranslator.server.emit
import indextranslator.server.receiveJsonObject
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.io.files.Path

class TranslationFeature(
    private val config: Config,
    private val line: Line,
    private val jobs: Jobs,
    private val scope: CoroutineScope,
) {
    private val engine = LlamaEngine()
    private val host = ModelHost(config, engine, scope)
    private val translator = Translator(config, host, engine, line)
    private val memory = MemoryReader(engine, scope)

    val status: EngineStatus
        get() = when (host.state) {
            ModelHost.State.Stopped -> EngineStatus.Stopped
            is ModelHost.State.Loading -> EngineStatus.Loading
            is ModelHost.State.Ready -> EngineStatus.Ready
            is ModelHost.State.Failed -> EngineStatus.Error
        }

    val error: String? get() = (host.state as? ModelHost.State.Failed)?.error

    /** The id of the loaded model, or null. */
    val loadedModel: String? get() = host.loaded?.id

    /** The GPU's memory (null without one, or while the engine cannot answer quickly). */
    suspend fun gpuMemory(): GpuMemory? = if (host.state is ModelHost.State.Ready) memory.read() else null

    /** Translation models whose files are missing (`missing_models.required`). */
    fun missingModels(): List<String> = Models.all.filterNot { Path(config.modelsDir, it.file).exists() }.map { it.id }

    /**
     * The models and what is loaded. Every `image` is false: this server does not read images (a request with one
     * answers `503 image_unavailable`), and no image limits are listed.
     */
    fun models(): ModelList = ModelList(
        default = config.defaultModel,
        loaded = host.loaded?.id,
        models = Models.all.map { ModelInfo(it.id, it.label, it.kind, image = false, directions = it.directions) },
    )

    fun languages(): LanguageList = LanguageList(languageList())

    /** Loads the default model in the background, holding the line. */
    fun start() {
        scope.launch {
            try {
                line.withTicket { host.load(Models.default(config.defaultModel)) }
            } catch (_: CancellationException) {
                // stopping
            } catch (_: Exception) {
                // recorded as the engine's error, and logged by the host
            }
        }
    }

    suspend fun translate(call: ApplicationCall) {
        val body = call.receiveJsonObject(extraBytes = MAX_IMAGE_CHARS, allowance = ::imageLength)
        val request = parseTranslateRequest(body, config.defaultModel)
        if (request.hasImage) {
            throw unavailable(ErrorCode.ImageUnavailable, "this server does not translate images")
        }
        if (!request.stream) {
            call.respond(call.untilClientGone { translator.translateJson(request) })
            return
        }
        jobs.start(
            call,
            resumable = request.resumable,
            enter = { onPosition -> line.enter(onPosition) },
            run = { ticket, emitter -> emitTranslation(translator.run(request, ticket), emitter) },
        )
    }

    suspend fun tokenize(call: ApplicationCall) {
        val body = call.receiveJsonObject()
        // Counting an image means preparing it on the engine thread, which would have to wait for the line
        if (body.present("image") != null) {
            throw invalid("image is not supported by /tokenize", "image")
        }
        call.respond(translator.tokenize(parseTranslateRequest(body, config.defaultModel)))
    }

    /** Stops a running generation, frees the model and ends the engine thread. */
    suspend fun stop() {
        engine.shutdown()
    }

    companion object {
        /** Why the machine cannot run the translator (no CPU backend, no Vulkan GPU, the default model missing), or null. */
        fun preflight(config: Config): String? = indextranslator.server.translation.preflight(config)
    }
}

/** A translation's run events as the events of `POST /translate`. */
internal suspend fun emitTranslation(events: Flow<RunEvent>, emitter: Emitter) {
    events.collect { event ->
        when (event) {
            is RunEvent.Start ->
                emitter.emit("start", StartEvent(event.model, event.promptTokens, event.maxOutputTokens, event.queueMs))
            is RunEvent.Delta -> emitter.emit("delta", DeltaEvent(event.text))
            is RunEvent.Done -> emitter.emit("done", DoneEvent(event.finishReason, event.usage, event.timings))
        }
    }
}
