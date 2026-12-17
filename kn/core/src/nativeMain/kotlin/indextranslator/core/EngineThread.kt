// The thread a native engine runs on. Its library blocks the thread it is called from and is not safe to call from two
// threads, so every call goes through one single-thread dispatcher, started by the first call. Closing it is the one way
// to end it: calls under way are cancelled and waited for, the engine is freed on its thread, and any later call fails
// with the engine's own exception instead of reaching a closed dispatcher.

package indextranslator.core

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CloseableCoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.withContext

class EngineThread(
    private val name: String,
    /** What a call fails with once the thread is closed: the engine module's own failure. */
    private val closedError: () -> Exception,
) {
    private val lock = SynchronizedObject()
    private var dispatcher: CloseableCoroutineDispatcher? = null
    private var closed = false

    /** The parent of every call, so that [close] can stop them and wait for them. */
    private val calls = SupervisorJob()

    /** What each call under way does when it is cancelled, before it is waited for (raise an engine's abort flag). */
    private val hooks = HashMap<Any, () -> Unit>()

    /** Whether the thread was ever started. */
    val started: Boolean get() = synchronized(lock) { dispatcher != null }

    val isClosed: Boolean get() = synchronized(lock) { closed }

    /**
     * Runs `block` on the thread. Cancelling the caller calls `onCancel`, cancels the block and waits for it to end
     * (a native call is not interrupted), so the next call never starts beside one still running; then the caller gets
     * its cancellation. Throws the engine's exception once the thread is closed, also when [close] stopped this call.
     */
    @OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
    suspend fun <T> run(onCancel: () -> Unit = {}, block: suspend CoroutineScope.() -> T): T {
        val key = Any()
        val call = synchronized(lock) {
            if (closed) throw closedError()
            val thread = dispatcher ?: newSingleThreadContext(name).also { dispatcher = it }
            hooks[key] = onCancel
            CoroutineScope(calls + thread).async(block = block)
        }
        try {
            return call.await()
        } catch (e: CancellationException) {
            // The caller is still there: the call was stopped by close(), or the block itself gave up
            if (currentCoroutineContext().isActive) throw if (isClosed) closedError() else e
            onCancel()
            call.cancel()
            withContext(NonCancellable) { call.join() }
            throw e
        } finally {
            synchronized(lock) { hooks.remove(key) }
        }
    }

    /**
     * Takes no more calls, cancels those under way (each one's `onCancel` first) and waits for them, then runs `last`
     * on the thread to free the engine, and ends the thread. Nothing runs when the thread was never started. Calling
     * it again does nothing.
     */
    suspend fun close(last: () -> Unit = {}) {
        val (thread, cancels) = synchronized(lock) {
            if (closed) return
            closed = true
            dispatcher to hooks.values.toList()
        }
        cancels.forEach { it() }
        withContext(NonCancellable) {
            calls.cancelAndJoin()
            if (thread != null) {
                try {
                    withContext(thread) { last() }
                } finally {
                    thread.close()
                }
            }
        }
    }
}
