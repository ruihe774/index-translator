package indextranslator.audio

import indextranslator.api.FeatureStatus
import indextranslator.core.log
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** One model's life on its thread: loaded by the first request that needs it, freed when idle. */
internal class LazyModel(
    parentScope: CoroutineScope,
    /** The log prefix: `speech`. */
    private val tag: String,
    /** What is loaded, in messages: "the speech model" is `speech model`. */
    private val model: String,
    /** Seconds without a request after which the model is freed; 0 keeps it. */
    private val idleUnload: Int,
    /** Why the model cannot run at all, checked each time so an install does not need a restart. */
    private val missing: () -> String?,
    /** Loads it on the thread. */
    private val load: suspend () -> Unit,
    /** Frees it on the thread. */
    private val unload: suspend () -> Unit,
) {
    /** A failed load or unload is reported to whoever asks for it, and does not cancel what the loads run under. */
    private val scope = CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]))
    private val lock = SynchronizedObject()

    /** Held while the model is being loaded or freed, so the two never overtake each other on the thread. */
    private val lifecycle = Mutex()
    private var isLoaded = false
    private var loading: Deferred<Unit>? = null
    private var failure: String? = null

    /** Requests handed out by [hold] and not released. */
    private var pending = 0
    private var idle: Job? = null

    val loaded: Boolean get() = synchronized(lock) { isLoaded }

    val state: FeatureStatus
        get() {
            if (missing() != null) return FeatureStatus.Unavailable
            return synchronized(lock) {
                when {
                    isLoaded -> FeatureStatus.Ready
                    loading?.isCompleted == false -> FeatureStatus.Starting
                    failure != null -> FeatureStatus.Error
                    else -> FeatureStatus.Stopped
                }
            }
        }

    val error: String?
        get() = missing() ?: synchronized(lock) { if (isLoaded || loading?.isCompleted == false) null else failure }

    /** Loads the model if it is not loaded, or waits for the load that is under way. Throws [SpeechException]. */
    suspend fun ready() {
        val pendingLoad = synchronized(lock) {
            if (isLoaded) return
            loading?.takeUnless { it.isCompleted } ?: scope.async(start = CoroutineStart.LAZY) { loadNow() }.also { deferred ->
                loading = deferred
                deferred.invokeOnCompletion { synchronized(lock) { if (loading === deferred) loading = null } }
                deferred.start()
            }
        }
        pendingLoad.await()
    }

    /** Waits for a load in progress, whatever its outcome. */
    suspend fun settled() {
        val current = synchronized(lock) { loading } ?: return
        try {
            current.await()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // its failure is recorded
        }
    }

    private suspend fun loadNow() {
        lifecycle.withLock {
            if (synchronized(lock) { isLoaded }) return
            val started = TimeSource.Monotonic.markNow()
            try {
                load()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val message = "the $model could not be loaded: ${e.message}"
                synchronized(lock) { failure = message }
                log(tag, message)
                throw SpeechException(message)
            }
            synchronized(lock) {
                isLoaded = true
                failure = null
                // The request that asked may have left during the load, and nothing else would start the idle timer
                scheduleUnload()
            }
            log(tag, "$model ready (${started.elapsedNow().inWholeMilliseconds} ms)")
        }
    }

    /** Marks a request as using the model, so it is not freed under it; the result ends that. */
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
        if (pending > 0 || !isLoaded || idleUnload <= 0) return
        idle = scope.launch {
            delay(idleUnload.seconds)
            lifecycle.withLock {
                // A request that arrives from here on loads the model again, after this has freed it.
                val go = synchronized(lock) {
                    if (pending > 0 || !isLoaded) false else { isLoaded = false; true }
                }
                if (!go) return@withLock
                try {
                    unload()
                    log(tag, "$model unloaded after being idle")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val message = "the $model could not be unloaded: ${e.message}"
                    synchronized(lock) { failure = message }
                    log(tag, message)
                }
            }
        }
    }

    /** The thread freed the model (or is about to) for another use; the next request loads it again. */
    fun unloaded() = synchronized(lock) {
        idle?.cancel()
        idle = null
        isLoaded = false
    }
}
