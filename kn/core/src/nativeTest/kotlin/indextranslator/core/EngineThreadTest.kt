package indextranslator.core

import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private class Closed : Exception("closed")

class EngineThreadTest {
    private fun test(block: suspend kotlinx.coroutines.CoroutineScope.(EngineThread) -> Unit) = runBlocking {
        val thread = EngineThread("test") { Closed() }
        try {
            withTimeout(10_000) { block(this, thread) }
        } finally {
            thread.close()
        }
    }

    @Test
    fun calls_run_one_at_a_time_on_a_thread_started_by_the_first() = test { thread ->
        assertFalse(thread.started)
        val inside = atomic(0)
        val most = atomic(0)
        (1..8).map {
            async(kotlinx.coroutines.Dispatchers.Default) {
                thread.run {
                    most.value = maxOf(most.value, inside.incrementAndGet())
                    platform.posix.usleep(2_000u)
                    inside.decrementAndGet()
                }
            }
        }.awaitAll()
        assertTrue(thread.started)
        assertEquals(1, most.value)
    }

    @Test
    fun a_cancelled_caller_raises_its_flag_and_waits_for_the_call_to_end() = test { thread ->
        val running = CompletableDeferred<Unit>()
        val raised = atomic(false)
        val ended = atomic(false)
        val caller = launch {
            thread.run(onCancel = { raised.value = true }) {
                running.complete(Unit)
                // A native call: it notices nothing until it returns, and it returns when told to stop
                while (!raised.value) platform.posix.usleep(1_000u)
                ended.value = true
            }
        }
        running.await()
        caller.cancelAndJoin()
        assertTrue(raised.value)
        assertTrue(ended.value, "the caller returned before its call ended")
    }

    @Test
    fun close_stops_what_runs_frees_on_the_thread_and_refuses_later_calls() = runBlocking {
        val thread = EngineThread("test") { Closed() }
        val running = CompletableDeferred<Unit>()
        val call = async {
            runCatching {
                thread.run {
                    running.complete(Unit)
                    awaitCancellation()
                }
            }
        }
        running.await()
        val freed = atomic(false)
        thread.close { freed.value = true }
        assertTrue(call.await().exceptionOrNull() is Closed, "a call stopped by close fails as the engine says")
        assertTrue(freed.value)
        assertTrue(thread.isClosed)
        assertFailsWith<Closed> { thread.run { } }
        thread.close { error("closed twice") }
    }

    @Test
    fun a_thread_never_started_is_closed_without_starting_it() = runBlocking {
        val thread = EngineThread("test") { Closed() }
        var freed = false
        thread.close { freed = true }
        assertFalse(freed)
        assertFalse(thread.started)
        delay(1)
    }
}
