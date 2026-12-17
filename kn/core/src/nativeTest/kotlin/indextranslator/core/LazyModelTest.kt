package indextranslator.core

import indextranslator.api.FeatureStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private class TestFailure(message: String, cause: Throwable?) : Exception(message, cause)

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class LazyModelTest {
    @Test
    fun loads_once_for_concurrent_requests_and_frees_when_idle() = runTest {
        var loads = 0
        var unloads = 0
        val gate = CompletableDeferred<Unit>()
        val model = LazyModel(
            parentScope = backgroundScope,
            tag = "test",
            label = "model",
            idleUnload = 60.seconds,
            missing = {
                null
            },
            failure = ::TestFailure,
            load = {
                gate.await()
                loads++
            },
            unload = { unloads++ },
        )
        assertEquals(FeatureStatus.Stopped, model.state)
        val a = launch { model.ready() }
        val b = launch { model.ready() }
        advanceTimeBy(1)
        assertEquals(FeatureStatus.Starting, model.state)
        gate.complete(Unit)
        a.join()
        b.join()
        assertEquals(1, loads)
        assertEquals(FeatureStatus.Ready, model.state)
        val release = model.hold()
        advanceTimeBy(120_000)
        assertTrue(model.loaded, "held, so not freed")
        release()
        advanceTimeBy(59_000)
        assertTrue(model.loaded)
        advanceTimeBy(2_000)
        delay(1)
        assertFalse(model.loaded)
        assertEquals(1, unloads)
        model.ready()
        assertEquals(2, loads)
    }

    @Test
    fun a_model_loaded_after_its_request_left_is_freed_when_idle() = runTest {
        var unloads = 0
        val gate = CompletableDeferred<Unit>()
        val model = LazyModel(
            parentScope = backgroundScope,
            tag = "test",
            label = "model",
            idleUnload = 60.seconds,
            missing = {
                null
            },
            failure = ::TestFailure,
            load = { gate.await() },
            unload = { unloads++ },
        )
        val release = model.hold()
        val request = launch {
            try {
                model.ready()
            } finally {
                release()
            }
        }
        advanceTimeBy(1)
        // The client leaves during the load, which goes on without it
        request.cancel()
        request.join()
        gate.complete(Unit)
        advanceTimeBy(1)
        assertTrue(model.loaded)
        advanceTimeBy(61_000)
        delay(1)
        assertFalse(model.loaded)
        assertEquals(1, unloads)
    }

    @Test
    fun a_failed_load_is_recorded_and_tried_again_by_the_next_request() = runTest {
        var attempts = 0
        val model = LazyModel(
            parentScope = backgroundScope,
            tag = "test",
            label = "model",
            idleUnload = Duration.ZERO,
            missing = {
                null
            },
            failure = ::TestFailure,
            load = { if (++attempts == 1) throw IllegalStateException("no memory") },
            unload = {},
        )
        val e = assertFailsWith<TestFailure> { model.ready() }
        assertEquals("the model could not be loaded: no memory", e.message)
        assertEquals(FeatureStatus.Error, model.state)
        assertEquals("the model could not be loaded: no memory", model.error)
        model.ready()
        assertEquals(FeatureStatus.Ready, model.state)
        assertEquals(null, model.error)
    }

    @Test
    fun a_missing_model_is_unavailable_whatever_else_is_true() = runTest {
        val model =
            LazyModel(backgroundScope, "test", "model", Duration.ZERO, { "not installed" }, ::TestFailure, {}, {})
        assertEquals(FeatureStatus.Unavailable, model.state)
        assertEquals("not installed", model.error)
    }

    @Test
    fun a_request_arriving_as_the_idle_unload_begins_does_not_stop_it_halfway() = runTest {
        var unloads = 0
        var loads = 0
        val unloading = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val model = LazyModel(
            parentScope = backgroundScope,
            tag = "test",
            label = "model",
            idleUnload = 1.seconds,
            missing = {
                null
            },
            failure = ::TestFailure,
            load = { loads++ },
            unload = {
                unloading.complete(Unit)
                finish.await()
                unloads++
            },
        )
        model.ready()
        advanceTimeBy(1_001)
        unloading.await()
        // The timer has fired and the thread is freeing the model; a request now must not cancel that
        val request = launch { model.use { } }
        advanceTimeBy(1)
        finish.complete(Unit)
        request.join()
        assertEquals(1, unloads)
        assertEquals(2, loads)
        assertTrue(model.loaded)
    }
}
