package indextranslator.server.translation

import indextranslator.api.GpuMemory
import indextranslator.llama.LlamaEngine
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull

private val MEMORY_TTL = 1.seconds
private val MEMORY_WAIT = 500.milliseconds

/**
 * One reading of the GPU memory, shared by whoever asks within a second, so polling `/health` does not queue a request
 * per call. The reading is taken on the engine thread, which a model load blocks: a caller gives it up after half a
 * second, and the reading still waiting there is shared until it is answered, so a long load queues only one.
 */
internal class MemoryReader(private val engine: LlamaEngine, private val scope: CoroutineScope) {
    private class Reading(val at: TimeMark, val value: Deferred<GpuMemory?>) {
        val usable: Boolean get() = !value.isCompleted || at.elapsedNow() <= MEMORY_TTL
    }

    private val lock = SynchronizedObject()
    private var reading: Reading? = null

    suspend fun read(): GpuMemory? {
        val pending = synchronized(lock) {
            reading?.takeIf { it.usable }?.value
                ?: scope.async {
                    try {
                        engine.gpuMemory()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                }.also { reading = Reading(TimeSource.Monotonic.markNow(), it) }
        }
        return withTimeoutOrNull(MEMORY_WAIT) { pending.await() }
    }
}
