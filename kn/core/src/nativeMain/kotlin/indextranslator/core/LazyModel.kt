// One model of an engine thread as the requests see it: loaded by the first request that needs it, held while requests
// use it, freed after a time without one, and loaded again by the next. A failed load is remembered (for /health) and
// tried again by the next request. The speech model and the two segmentation models are each one of these.

package indextranslator.core

import indextranslator.api.FeatureStatus
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Duration
import kotlin.time.TimeSource

class LazyModel(
    parentScope: CoroutineScope,
    /** The log prefix: `speech`. */
    private val tag: String,
    /** What is loaded, in messages: "the speech model could not be loaded" is `speech model`. */
    private val label: String,
    /** How long without a request before the model is freed; zero keeps it. */
    private val idleUnload: Duration,
    /** Why the model cannot run at all, checked each time so an install does not need a restart. */
    private val missing: () -> String?,
    /** The engine module's failure for a message (and its cause), thrown by a failed load. */
    private val failure: (String, Throwable?) -> Exception,
    /** Loads it on the engine's thread. */
    private val load: suspend () -> Unit,
    /** Frees it on the engine's thread. */
    private val unload: suspend () -> Unit,
) {
    private sealed interface State {
        data object Stopped : State
        class Loading(val done: Deferred<Unit>) : State
        data object Ready : State
        class Failed(val message: String) : State
    }

    /** Loads do not cancel what they run under when they fail, and run on when the request that asked has left. */
    private val scope = CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]))
    private val lock = SynchronizedObject()

    /** Held while the model is being loaded or freed, so the two reach the engine's thread in the order they began. */
    private val lifecycle = Mutex()

    private var current: State = State.Stopped

    /** Requests handed out by [hold] and not released. */
    private var pending = 0

    /** The idle timer; null once it has fired and begun freeing the model, which nothing may cancel then. */
    private var idle: Job? = null

    val loaded: Boolean get() = synchronized(lock) { current == State.Ready }

    val state: FeatureStatus
        get() {
            if (missing() != null) return FeatureStatus.Unavailable
            return when (synchronized(lock) { current }) {
                State.Stopped -> FeatureStatus.Stopped
                is State.Loading -> FeatureStatus.Starting
                State.Ready -> FeatureStatus.Ready
                is State.Failed -> FeatureStatus.Error
            }
        }

    val error: String? get() = missing() ?: (synchronized(lock) { current } as? State.Failed)?.message

    /**
     * Runs one request of the model once it is loaded, holding it meanwhile. A request whose client left during the
     * load is not run. Throws the engine's failure when the model is missing or fails to load.
     */
    suspend fun <T> use(block: suspend () -> T): T {
        missing()?.let { throw failure(it, null) }
        val release = hold()
        try {
            ready()
            currentCoroutineContext().ensureActive()
            return block()
        } finally {
            release()
        }
    }

    /** Loads the model if it is not loaded, or waits for the load that is under way. */
    suspend fun ready() {
        val load = synchronized(lock) {
            when (val state = current) {
                State.Ready -> return
                is State.Loading -> state.done
                else -> scope.async(start = CoroutineStart.LAZY) { loadNow() }.also { current = State.Loading(it) }
            }
        }
        load.start()
        load.await()
    }

    /** Waits for a load in progress, whatever its outcome. */
    suspend fun settled() {
        (synchronized(lock) { current } as? State.Loading)?.done?.join()
    }

    private suspend fun loadNow() = lifecycle.withLock {
        val started = TimeSource.Monotonic.markNow()
        try {
            load()
        } catch (e: CancellationException) {
            synchronized(lock) { current = State.Stopped }
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            // A failed load is recorded and reported, whatever it threw
            val message = "the $label could not be loaded: ${e.message}"
            synchronized(lock) { current = State.Failed(message) }
            log(tag, message)
            throw failure(message, e)
        }
        synchronized(lock) {
            current = State.Ready
            // The request that asked may have left during the load, and nothing else would start the idle timer
            scheduleUnload()
        }
        log(tag, "$label ready (${started.elapsedNow().inWholeMilliseconds} ms)")
    }

    /** Marks a request as using the model, so it is not freed under it; calling the result (once or more) ends that. */
    fun hold(): () -> Unit {
        synchronized(lock) {
            idle?.cancel()
            idle = null
            pending++
        }
        var released = false
        return {
            synchronized(lock) {
                if (!released) {
                    released = true
                    pending--
                    scheduleUnload()
                }
            }
        }
    }

    /** Frees the model once nothing has been asked of it for the idle time. Under [lock]. */
    private fun scheduleUnload() {
        idle?.cancel()
        idle = null
        if (pending > 0 || current != State.Ready || idleUnload <= Duration.ZERO) return
        idle = scope.launch {
            delay(idleUnload)
            lifecycle.withLock {
                // From here on the unload is committed: a request that arrives now loads the model again after it
                val go = synchronized(lock) {
                    (pending == 0 && current == State.Ready).also {
                        if (it) {
                            current = State.Stopped
                            idle = null
                        }
                    }
                }
                if (!go) return@withLock
                withContext(NonCancellable) {
                    try {
                        unload()
                        log(tag, "$label unloaded after being idle")
                    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                        // A failed unload is recorded, whatever it threw
                        val message = "the $label could not be unloaded: ${e.message}"
                        synchronized(lock) { current = State.Failed(message) }
                        log(tag, message)
                    }
                }
            }
        }
    }

    /** The engine's thread freed the model (or is about to) by itself; the next request loads it again. */
    fun unloaded() = synchronized(lock) {
        idle?.cancel()
        idle = null
        if (current == State.Ready) current = State.Stopped
    }
}
