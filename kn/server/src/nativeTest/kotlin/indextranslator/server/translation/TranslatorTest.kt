// The translation side on a scripted engine: the model host's loads and swaps, the token budget, the run's events,
// the JSON answer and /tokenize.

package indextranslator.server.translation

import indextranslator.api.ErrorCode
import indextranslator.api.FinishReason
import indextranslator.api.GpuMemory
import indextranslator.api.Usage
import indextranslator.core.ApiException
import indextranslator.core.Cancelled
import indextranslator.core.Config
import indextranslator.core.Line
import indextranslator.llama.EngineException
import indextranslator.llama.EngineTimings
import indextranslator.llama.GenerationEvent
import indextranslator.llama.ModelOptions
import indextranslator.llama.TextEngine
import indextranslator.server.Emitter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.files.SystemTemporaryDirectory
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

private val TIMINGS = EngineTimings(promptMs = 5, generationMs = 10, tokensPerSecond = 200.0)

/** An engine that loads instantly (or when `loadGate` opens), counts `count` tokens and says `script`. */
private class ScriptedEngine : TextEngine {
    /** The model files loaded, in order. */
    val loads = mutableListOf<String>()
    var unloads = 0
    var loaded: String? = null
    var loadGate: CompletableDeferred<Unit>? = null
    var failNextLoad = false
    var count: (String) -> Int = { 10 }
    var script: List<GenerationEvent> = listOf(
        GenerationEvent.Delta("  你好"),
        GenerationEvent.Delta("。\n"),
        GenerationEvent.Done(FinishReason.Stop, Usage(promptTokens = 10, completionTokens = 3), TIMINGS),
    )

    /** What each generation was asked: the prompt and the token limit. */
    val generations = mutableListOf<Pair<String, Int>>()

    override suspend fun load(options: ModelOptions) {
        loaded = null
        loadGate?.await()
        if (failNextLoad) {
            failNextLoad = false
            throw EngineException("out of memory")
        }
        loads += Path(options.path).name
        loaded = options.path
    }

    override suspend fun unload() {
        unloads++
        loaded = null
    }

    override suspend fun countTokens(content: String): Int {
        if (loaded == null) throw EngineException("the model is not loaded")
        return count(content)
    }

    override suspend fun gpuMemory(): GpuMemory? = null

    override fun generate(content: String, maxTokens: Int): Flow<GenerationEvent> = flow {
        generations += content to maxTokens
        script.forEach { emit(it) }
    }

    override suspend fun shutdown() = unload()
}

private val CHAT = Models.all.first { it.id == "index-translate-9b" }
private val DOCUMENT = Models.all.first { it.id == "index-nailong-9b" }

private fun request(json: String) = parseTranslateRequest(Json.parseToJsonElement(json).jsonObject, CHAT.id)

private val chatRequest = request("""{"text":"Hello.","target_lang":"zh"}""")
private val documentRequest =
    request("""{"text":"Hello.","source_lang":"en","target_lang":"zh","model":"index-nailong-9b"}""")

@OptIn(ExperimentalCoroutinesApi::class)
class TranslatorTest {
    /** A models directory with an empty file for each model in `installed`. */
    private val modelsDir = Path(SystemTemporaryDirectory, "kn-translator-test-${Random.nextLong().toULong()}")

    @AfterTest
    fun removeModelsDir() {
        SystemFileSystem.list(modelsDir).forEach { SystemFileSystem.delete(it) }
        SystemFileSystem.delete(modelsDir)
    }

    private inner class Setup(scope: CoroutineScope, installed: List<ModelSpec> = Models.all) {
        init {
            SystemFileSystem.createDirectories(modelsDir)
            installed.forEach { SystemFileSystem.sink(Path(modelsDir, it.file)).close() }
        }

        val config = Config.load(
            mapOf(
                "MODELS_DIR" to modelsDir.toString(),
                "CTX_SIZE" to "4096",
                "MAX_INPUT_TOKENS" to "1000",
                "MTP" to "0",
            ),
        )
        val engine = ScriptedEngine()
        val line = Line("translations", 4)
        val host = ModelHost(config, engine, scope)
        val translator = Translator(config, host, engine, line)

        /** One run's events; the slot is left after it, as the job that holds it in the server does. */
        suspend fun run(request: TranslateRequest): List<RunEvent> {
            val ticket = line.enter()
            try {
                return translator.run(request, ticket).toList()
            } finally {
                ticket.leave()
            }
        }
    }

    /** On a supervisor, as the server's scope is: a failed load fails its request, not the scope. */
    private fun TestScope.setup(installed: List<ModelSpec> = Models.all) = Setup(
        CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext.job)),
        installed,
    )

    @Test
    fun a_run_loads_the_model_once_and_says_start_deltas_and_done() = runTest {
        val s = setup()
        val events = s.run(chatRequest)
        val start = assertIs<RunEvent.Start>(events.first())
        assertEquals(RunEvent.Start(CHAT.id, 10, outputCap(10, null, contextBudget(4096, 10)), start.queueMs), start)
        // The cleaner drops the whitespace at either end
        assertEquals("你好。", events.filterIsInstance<RunEvent.Delta>().joinToString("") { it.text })
        val done = assertIs<RunEvent.Done>(events.last())
        assertEquals(FinishReason.Stop, done.finishReason)
        assertEquals(Usage(promptTokens = 10, completionTokens = 3), done.usage)
        assertEquals(start.queueMs, done.timings.queueMs)
        assertEquals(
            listOf(chatRequest.promptText to outputCap(10, null, contextBudget(4096, 10))),
            s.engine.generations,
        )

        s.run(chatRequest)
        assertEquals(listOf(CHAT.file), s.engine.loads, "a model already loaded is not loaded again")
    }

    @Test
    fun max_output_tokens_is_the_cap_the_engine_is_given() = runTest {
        val s = setup()
        s.translator.run(
            request("""{"text":"Hello.","target_lang":"zh","max_output_tokens":7}"""),
            s.line.enter(),
        ).toList()
        assertEquals(7, s.engine.generations.single().second)
    }

    @Test
    fun a_prompt_over_the_input_limit_is_413_and_never_generated() = runTest {
        val s = setup()
        s.engine.count = { 1001 }
        val e = assertFailsWith<ApiException> { s.run(chatRequest) }
        assertEquals(413, e.status)
        assertEquals(ErrorCode.InputTooLong, e.code)
        assertEquals(1001, e.details?.promptTokens)
        assertTrue(s.engine.generations.isEmpty())
    }

    @Test
    fun another_model_swaps_the_engine_and_the_host_shows_loading_throughout() = runTest {
        val s = setup()
        s.run(chatRequest)
        s.engine.loadGate = CompletableDeferred()
        val swap = launch { s.run(documentRequest) }
        runCurrent()
        assertEquals(ModelHost.State.Loading(DOCUMENT), s.host.state)
        s.engine.loadGate!!.complete(Unit)
        swap.join()
        assertEquals(ModelHost.State.Ready(DOCUMENT), s.host.state)
        assertEquals(listOf(CHAT.file, DOCUMENT.file), s.engine.loads)
        assertEquals(0, s.engine.unloads, "the engine frees the old model itself")
    }

    @Test
    fun a_failed_load_is_recorded_and_the_next_request_tries_again() = runTest {
        val s = setup()
        s.engine.failNextLoad = true
        val e = assertFailsWith<EngineException> { s.run(chatRequest) }
        assertEquals("out of memory", e.message)
        assertEquals(ModelHost.State.Failed("out of memory"), s.host.state)
        s.run(chatRequest)
        assertEquals(ModelHost.State.Ready(CHAT), s.host.state)
    }

    @Test
    fun a_missing_model_file_fails_the_swap_and_leaves_nothing_loaded() = runTest {
        val s = setup(installed = listOf(CHAT))
        s.run(chatRequest)
        val e = assertFailsWith<EngineException> { s.run(documentRequest) }
        assertTrue("model not found" in e.message!!, e.message)
        assertIs<ModelHost.State.Failed>(s.host.state)
        assertEquals(1, s.engine.unloads)
        assertEquals(null, s.engine.loaded)
    }

    @Test
    fun a_json_translation_is_the_deltas_joined() = runTest {
        val s = setup()
        val answer = s.translator.translateJson(chatRequest)
        assertEquals("你好。", answer.translation)
        assertEquals(FinishReason.Stop, answer.finishReason)
        assertEquals(CHAT.id, answer.model)
        assertEquals(10, answer.usage.promptTokens)
        assertEquals(false, s.line.running, "the JSON translation leaves the line")
    }

    @Test
    fun a_json_translation_whose_generation_never_finished_is_cancelled() = runTest {
        val s = setup()
        s.engine.script = listOf(GenerationEvent.Delta("你好"))
        assertFailsWith<Cancelled> { s.translator.translateJson(chatRequest) }
    }

    @Test
    fun tokenize_needs_a_ready_model_and_names_the_one_that_counted() = runTest {
        val s = setup()
        val notReady = assertFailsWith<ApiException> { s.translator.tokenize(chatRequest) }
        assertEquals(503, notReady.status)
        assertEquals(ErrorCode.EngineUnavailable, notReady.code)

        s.run(chatRequest)
        val counted = s.translator.tokenize(documentRequest)
        assertEquals(DOCUMENT.id, counted.model)
        assertEquals(CHAT.id, counted.countedWith)
        assertEquals(10, counted.promptTokens)
        assertTrue(counted.fits)
        assertEquals(contextBudget(4096, 10), counted.availableOutputTokens)

        s.engine.count = { throw EngineException("the model is not loaded") }
        assertEquals(
            ErrorCode.EngineUnavailable,
            assertFailsWith<ApiException> {
                s.translator.tokenize(chatRequest)
            }.code,
        )
    }

    @Test
    fun a_run_becomes_the_events_of_post_translate() = runTest {
        val s = setup()
        val names = mutableListOf<String>()
        val ticket = s.line.enter()
        emitTranslation(s.translator.run(chatRequest, ticket), Emitter { event, _ -> names += event })
        ticket.leave()
        assertEquals(listOf("start", "delta", "done"), names.distinct())
        assertEquals("done", names.last())
    }
}
