// Streamed jobs over HTTP, on a test application with scripted runs: numbering and replay, what is kept, cancels and
// failures as `error` events, and the line's 429.

package indextranslator.server

import indextranslator.api.ApiJson
import indextranslator.core.Line
import indextranslator.core.Ticket
import indextranslator.core.invalid
import indextranslator.llama.EngineException
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.preparePost
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private data class Frame(val id: Int, val event: String, val data: JsonObject) {
    val code: String? get() = data["code"]?.jsonPrimitive?.content
}

/** The frames of an event stream; comments (keepalives) are skipped. */
private fun frames(text: String): List<Frame> = text.split("\n\n").filter { it.isNotBlank() }.mapNotNull { block ->
    val fields = block.lines().filterNot { it.startsWith(":") }.associate {
        it.substringBefore(": ") to
            it.substringAfter(": ")
    }
    val id = fields["id"] ?: return@mapNotNull null
    Frame(id.toInt(), fields.getValue("event"), ApiJson.parseToJsonElement(fields.getValue("data")).jsonObject)
}

private fun text(value: String) = JsonObject(mapOf("text" to JsonPrimitive(value)))

private class Harness(kind: JobKind, maxWaiting: Int) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val line = Line("tests", maxWaiting)
    val jobs = Jobs(kind, scope)

    /** What the next job runs, once it holds the line's slot. */
    var script: suspend (Emitter) -> Unit = {}
}

private fun jobsTest(
    kind: JobKind = TRANSLATION_JOBS,
    maxWaiting: Int = 4,
    block: suspend ApplicationTestBuilder.(Harness) -> Unit,
) = testApplication {
    val harness = Harness(kind, maxWaiting)
    application {
        install(ContentNegotiation) { json(ApiJson) }
        install(StatusPages) { exception<Throwable> { call, cause -> call.respondError(cause) } }
        routing {
            post("/start") {
                val script = harness.script
                harness.jobs.start(
                    call,
                    resumable = call.request.queryParameters["resumable"] == "true",
                    enter = { onPosition -> harness.line.enter(onPosition) },
                ) { ticket: Ticket, emitter ->
                    ticket.awaitTurn()
                    script(emitter)
                }
            }
            harness.jobs.routes(this)
        }
    }
    try {
        withTimeout(30_000) { block(harness) }
    } finally {
        harness.scope.cancel()
    }
}

class JobsTest {
    @Test
    fun events_are_numbered_and_a_resumable_job_is_read_again_from_any_point() = jobsTest { harness ->
        harness.script = { emitter ->
            emitter.emit("delta", text("a"))
            emitter.emit("delta", text("b"))
            emitter.emit("done", text("ab"))
        }
        val response = client.post("/start?resumable=true")
        val id = assertNotNull(response.headers["x-translation-id"])
        assertEquals(
            listOf(1 to "delta", 2 to "delta", 3 to "done"),
            frames(response.bodyAsText()).map {
                it.id to
                    it.event
            },
        )

        val afterTwo = client.get("/translations/$id/events") { header("Last-Event-ID", "2") }
        assertEquals(listOf(3), frames(afterTwo.bodyAsText()).map { it.id })
        val afterOne = client.get("/translations/$id/events?after=1")
        assertEquals(listOf(2, 3), frames(afterOne.bodyAsText()).map { it.id })
    }

    @Test
    fun a_job_that_is_not_resumable_has_no_id_and_is_not_kept() = jobsTest { harness ->
        harness.script = { emitter -> emitter.emit("done", text("")) }
        val response = client.post("/start")
        assertNull(response.headers["x-translation-id"])
        assertEquals(listOf("done"), frames(response.bodyAsText()).map { it.event })
    }

    @Test
    fun a_failure_is_the_streams_error_event_with_the_engines_code() = jobsTest { harness ->
        harness.script = { throw EngineException("the model could not be loaded") }
        val engine = frames(client.post("/start?resumable=true").bodyAsText()).single()
        assertEquals("error", engine.event)
        assertEquals("engine_error", engine.code)

        harness.script = { throw invalid("no", "text") }
        assertEquals("invalid_request", frames(client.post("/start").bodyAsText()).single().code)
    }

    @Test
    fun delete_cancels_a_running_job_and_its_reader_learns_it() = jobsTest { harness ->
        val running = CompletableDeferred<Unit>()
        harness.script = { emitter ->
            emitter.emit("start", text(""))
            running.complete(Unit)
            awaitCancellation()
        }
        val id = CompletableDeferred<String>()
        val body = harness.scope.async {
            client.preparePost("/start?resumable=true").execute { response ->
                id.complete(response.headers["x-translation-id"]!!)
                response.bodyAsText()
            }
        }
        running.await()
        assertEquals(HttpStatusCode.NoContent, client.delete("/translations/${id.await()}").status)
        val events = frames(body.await())
        assertEquals(listOf("start", "error"), events.map { it.event })
        assertEquals("cancelled", events.last().code)
    }

    @Test
    fun a_cancel_that_comes_after_the_work_ended_leaves_the_job_done() = jobsTest { harness ->
        val finishing = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        harness.script = { emitter ->
            emitter.emit("done", text("all of it"))
            finishing.complete(Unit)
            // An engine call that cannot be stopped, and returns normally after the cancel
            withContext(NonCancellable) { gate.await() }
        }
        val id = CompletableDeferred<String>()
        val body = harness.scope.async {
            client.preparePost("/start?resumable=true").execute { response ->
                id.complete(response.headers["x-translation-id"]!!)
                response.bodyAsText()
            }
        }
        finishing.await()
        assertEquals(HttpStatusCode.NoContent, client.delete("/translations/${id.await()}").status)
        gate.complete(Unit)
        assertEquals(listOf("done"), frames(body.await()).map { it.event })
        assertEquals(
            listOf("done"),
            frames(client.get("/translations/${id.await()}/events").bodyAsText()).map {
                it.event
            },
        )
    }

    @Test
    fun a_full_line_is_a_plain_429() = jobsTest(maxWaiting = 0) { harness ->
        val running = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        harness.script = { emitter ->
            running.complete(Unit)
            gate.await()
            emitter.emit("done", text(""))
        }
        val first = harness.scope.async { client.post("/start").bodyAsText() }
        running.await()
        val refused = client.post("/start")
        assertEquals(HttpStatusCode.TooManyRequests, refused.status)
        assertTrue("queue_full" in refused.bodyAsText())
        gate.complete(Unit)
        assertEquals(listOf("done"), frames(first.await()).map { it.event })
    }

    @Test
    fun delete_forgets_a_finished_transcription() = jobsTest(kind = TRANSCRIPTION_JOBS) { harness ->
        harness.script = { emitter -> emitter.emit("done", text("")) }
        val response = client.post("/start?resumable=true")
        val id = assertNotNull(response.headers["x-transcription-id"])
        response.bodyAsText()
        assertEquals(HttpStatusCode.OK, client.get("/transcriptions/$id/events").status)
        assertEquals(HttpStatusCode.NoContent, client.delete("/transcriptions/$id").status)
        assertEquals(HttpStatusCode.NotFound, client.get("/transcriptions/$id/events").status)
    }

    @Test
    fun only_ids_shaped_like_ours_name_a_job() = jobsTest {
        val unknown = client.get("/translations/00000000-0000-0000-0000-000000000000/events")
        assertEquals(HttpStatusCode.NotFound, unknown.status)
        assertTrue("expired" in unknown.bodyAsText())
        val malformed = client.get("/translations/abc/events")
        assertEquals(HttpStatusCode.NotFound, malformed.status)
        assertTrue("no such endpoint" in malformed.bodyAsText())
    }
}
