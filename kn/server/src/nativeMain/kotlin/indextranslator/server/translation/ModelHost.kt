// What the engine holds as the translation side sees it: nothing, a model on its way, a model, or the reason the last
// load failed. Swapping models frees the loaded one and loads the other.

package indextranslator.server.translation

import indextranslator.core.Config
import indextranslator.core.exists
import indextranslator.core.inferenceThreads
import indextranslator.core.log
import indextranslator.llama.EngineException
import indextranslator.llama.ModelOptions
import indextranslator.llama.TextEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.files.Path
import kotlin.concurrent.Volatile

/** How to download a model; the repository's script does it, and it is what the Bun server tells its user. */
internal const val FETCH_ADVICE = "run bun scripts/fetch_models.ts"

internal class ModelHost(
    private val config: Config,
    private val engine: TextEngine,
    private val scope: CoroutineScope,
) {
    sealed interface State {
        data object Stopped : State
        data class Loading(val model: ModelSpec) : State
        data class Ready(val model: ModelSpec) : State
        data class Failed(val error: String) : State
    }

    @Volatile
    var state: State = State.Stopped
        private set

    /** The model that is loaded or loading. */
    val loaded: ModelSpec?
        get() = when (val s = state) {
            is State.Loading -> s.model
            is State.Ready -> s.model
            else -> null
        }

    /** One swap at a time: a newer one waits for the older, then replaces what it loaded. */
    private val swap = Mutex()

    /**
     * Makes `model` the loaded one, replacing any other. Callers hold the translation line's slot, so no generation runs
     * while the model is being swapped. The load goes on when the caller gives up (a client that went away): the next
     * request finds the model ready, or the failure recorded.
     */
    suspend fun load(model: ModelSpec) {
        scope.async { swap.withLock { replace(model) } }.await()
    }

    private suspend fun replace(model: ModelSpec) {
        if ((state as? State.Ready)?.model?.id == model.id) return
        // Loading for the whole swap, as /health shows it: the engine frees the old model itself before it loads
        state = State.Loading(model)
        try {
            val path = Path(config.modelsDir, model.file)
            if (!path.exists()) {
                // Nothing stays loaded behind a failed swap, as when the load itself fails
                engine.unload()
                throw EngineException("model not found at $path; $FETCH_ADVICE")
            }
            engine.load(
                ModelOptions(
                    path = path.toString(),
                    gpuLayers = config.gpuLayers,
                    ctxSize = config.ctxSize,
                    threads = inferenceThreads(config.threads),
                    mtp = config.mtp && model.mtp,
                ),
            )
            state = State.Ready(model)
            log("engine", "${model.id} ready")
        } catch (e: CancellationException) {
            state = State.Stopped
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Throwable) {
            // A failed load is recorded and reported, whatever it threw
            val failure = e as? EngineException ?: EngineException(e.message ?: e.toString(), e)
            state = State.Failed(failure.message.orEmpty())
            log("engine", "could not load ${model.id}: ${failure.message}")
            throw failure
        }
    }

    /** Frees the loaded model, if any. */
    suspend fun unload() = swap.withLock {
        state = State.Stopped
        engine.unload()
    }

    /**
     * Ends the engine for good: the state is `Stopped`, and a later `load` fails as the engine says. The engine is
     * shut down first, so the swaps waiting behind the one under way fail instead of each loading a model in turn.
     */
    suspend fun shutdown() {
        engine.shutdown()
        swap.withLock { state = State.Stopped }
    }
}
