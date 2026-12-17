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
 * per call. The reading is taken on the engine thread, which a model load blocks: a caller gives it up after half a second.
 */
internal class MemoryReader(private val engine: LlamaEngine, private val scope: CoroutineScope) : SynchronizedObject() {
    private var reading: Pair<TimeMark, Deferred<GpuMemory?>>? = null

    suspend fun read(): GpuMemory? {
        val pending = synchronized(this) {
            reading?.takeIf { it.first.elapsedNow() <= MEMORY_TTL }?.second
                ?: scope.async {
                    try {
                        engine.gpuMemory()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                }.also { reading = TimeSource.Monotonic.markNow() to it }
        }
        return withTimeoutOrNull(MEMORY_WAIT) { pending.await() }
    }
}
