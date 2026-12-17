// Streamed work (translations, transcriptions) as jobs independent of the response that reads them. Every event is
// kept, numbered, so a resumable job can be read again from any point after its connection drops (iOS cuts it when the
// page leaves the screen). Each kind of job says how long one runs on with nobody reading it, and how long a finished
// one is kept; a job whose client did not ask for `resumable` is cancelled as soon as nobody reads it.

package indextranslator.server

import indextranslator.api.ApiJson
import indextranslator.api.ErrorCode
import indextranslator.api.ErrorEvent
import indextranslator.api.QueuedEvent
import indextranslator.core.ApiException
import indextranslator.core.Ticket
import indextranslator.core.notFound
import indextranslator.core.unavailable
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.server.application.ApplicationCall
import io.ktor.server.http.HttpRequestCloseHandlerKey
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import io.ktor.utils.io.InternalAPI
import io.ktor.utils.io.charsets.Charsets
import io.ktor.utils.io.writeStringUtf8
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.IOException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

private val KEEPALIVE = 15.seconds
private val ID_SHAPE = Regex("^[0-9a-f-]{36}$")

/** What sets one kind of job apart. */
class JobKind(
    /** In paths, messages and the id header: `translation` is `/translations/{id}` and `x-translation-id`. */
    val noun: String,
    /** How long a running job goes on with nobody reading it; null: until it ends. */
    val grace: Duration?,
    /** How long a finished job can still be read. */
    val keep: Duration,
    /** Finished jobs kept at most; the oldest go first. */
    val maxKept: Int,
    /** `DELETE` also forgets a finished job (otherwise it only cancels a running one). */
    val deleteForgets: Boolean,
)

/** A translation runs on for 2 minutes without a reader (a phone in the background) and is kept 10 minutes. */
val TRANSLATION_JOBS = JobKind("translation", grace = 2.minutes, keep = 10.minutes, maxKept = 16, deleteForgets = false)

/** A transcription takes minutes, which its user may spend with the phone locked: it is never cancelled for that. */
val TRANSCRIPTION_JOBS = JobKind("transcription", grace = null, keep = 30.minutes, maxKept = 16, deleteForgets = true)

/** Emits the events of one job. */
fun interface Emitter {
    fun emit(event: String, data: JsonElement)
}

inline fun <reified T> Emitter.emit(event: String, data: T) = emit(event, ApiJson.encodeToJsonElement(data))

/** One connection reading a job, told apart from the next one by identity. */
private class Reader

/** What a reader takes in one look under the lock: the frames it has not sent, whether the job has ended, whether a newer reader took its place. */
private class Read(val frames: List<String>, val finished: Boolean, val replaced: Boolean)

class Jobs(private val kind: JobKind, private val scope: CoroutineScope) {
    private val lock = SynchronizedObject()

    /** In insertion order, so the oldest finished jobs are dropped first. */
    private val jobs = LinkedHashMap<String, Entry>()

    private inner class Entry(val id: String, val resumable: Boolean) {
        val frames = mutableListOf<String>()
        var finished = false
        lateinit var work: Job

        /** Bumped on every frame, on the end and when a reader is replaced, so readers wake up. */
        val changes = MutableStateFlow(0L)

        /** The reader now attached; a newer one replaces it (the old connection is a dead socket not noticed yet). */
        var reader: Reader? = null
        var timer: Job? = null

        /** `DELETE` asked to forget it once it has ended. */
        var forget = false

        /** The frames from the `from`th on, copied (callers hold [lock]). */
        fun framesFrom(from: Int): List<String> = frames.subList(minOf(from, frames.size), frames.size).toList()

        fun emit(event: String, data: JsonElement) {
            synchronized(lock) {
                frames += "id: ${frames.size + 1}\nevent: $event\ndata: $data\n\n"
            }
            changes.update { it + 1 }
        }
    }

    /**
     * Starts a job that streams what `run` emits and answers `call` with its first read. `enter` takes a place in the
     * line before the response starts, so a full line is a plain 429; it is given what to do when the position changes.
     * What `run` throws is the job's `error` event. `onEnd` frees what the job holds once it has ended, however it ends
     * (also when it is cancelled before `run` was ever called).
     */
    suspend fun start(
        call: ApplicationCall,
        resumable: Boolean,
        enter: (onPosition: (Int) -> Unit) -> Ticket,
        onEnd: () -> Unit = {},
        run: suspend (Ticket, Emitter) -> Unit,
    ) {
        val job = Entry(Uuid.random().toString(), resumable)
        val ticket = enter { position -> job.emit("queued", ApiJson.encodeToJsonElement(QueuedEvent(position))) }
        // Set when `run` returned: a cancel that came too late to stop it does not make a finished job a cancelled one
        val ran = atomic(false)
        job.work = scope.launch(start = CoroutineStart.LAZY) {
            try {
                run(ticket, job::emit)
                ran.value = true
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Throwable) {
                // A job's failure ends it with an error event, whatever it threw
                // Cancelled meanwhile: the failure is the work being stopped (an engine told to abort), not an error
                ensureActive()
                val error = e.toApiError()
                job.emit(
                    "error",
                    ApiJson.encodeToJsonElement(ErrorEvent(error.code, error.message ?: "", error.details)),
                )
            }
        }
        // Here rather than in the body's `finally`: a coroutine cancelled before its first dispatch never runs its body.
        job.work.invokeOnCompletion { cause ->
            ticket.leave()
            onEnd()
            // A reader of a resumable job (now or later) learns why the stream stops; for any other nobody is left.
            if (cause is CancellationException && resumable && !ran.value) {
                job.emit(
                    "error",
                    ApiJson.encodeToJsonElement(ErrorEvent(ErrorCode.Cancelled, "the ${kind.noun} was cancelled")),
                )
            }
            finish(job)
        }
        synchronized(lock) { jobs[job.id] = job }
        job.work.start()
        read(call, job, after = 0)
    }

    private fun finish(job: Entry) {
        synchronized(lock) {
            job.finished = true
            job.timer?.cancel()
            if (!job.resumable || job.forget) {
                jobs.remove(job.id)
            } else {
                job.timer = scope.launch {
                    delay(kind.keep)
                    drop(job)
                }
                val finished = jobs.values.filter { it.finished }
                finished.take((finished.size - kind.maxKept).coerceAtLeast(0)).forEach {
                    it.timer?.cancel()
                    jobs.remove(it.id)
                }
            }
        }
        job.changes.update { it + 1 }
    }

    private fun drop(job: Entry) = synchronized(lock) {
        job.timer?.cancel()
        jobs.remove(job.id)
    }

    /**
     * `reader` stopped reading `job`: unless a newer reader took its place, cancel the job now, after the grace period,
     * or never. The cancel is outside [lock]: a job cancelled before it started completes at once, and its completion
     * takes the waiting line's lock, which is taken before ours when a position is emitted.
     */
    private fun orphan(job: Entry, reader: Reader) {
        val cancelNow = synchronized(lock) {
            if (job.reader !== reader) return
            job.reader = null
            if (job.finished) return
            if (!job.resumable) return@synchronized true
            job.timer?.cancel()
            job.timer = kind.grace?.let { grace ->
                scope.launch {
                    delay(grace)
                    job.work.cancel()
                }
            }
            false
        }
        if (cancelNow) job.work.cancel()
    }

    /** Answers `call` with `job`'s events from the one after `after` on: what was kept, then what follows. */
    @OptIn(InternalAPI::class)
    private suspend fun read(call: ApplicationCall, job: Entry, after: Int) {
        call.response.header(HttpHeaders.CacheControl, "no-cache, no-transform")
        call.response.header("x-accel-buffering", "no")
        if (job.resumable) call.response.header("x-${kind.noun}-id", job.id)
        call.respondBytesWriter(ContentType.Text.EventStream.withCharset(Charsets.UTF_8)) {
            val me = Reader()
            // A closed connection is otherwise seen only when a write fails, which while the job waits in the line or
            // reads its prompt is a keepalive away; CIO tells at once (see untilClientGone).
            val writer = currentCoroutineContext().job
            call.attributes.put(HttpRequestCloseHandlerKey) { writer.cancel() }
            synchronized(lock) {
                job.timer?.takeUnless { job.finished }?.cancel()
                job.reader = me
            }
            job.changes.update { it + 1 }
            var next = after
            try {
                while (true) {
                    val seen = job.changes.value
                    val read = synchronized(lock) { Read(job.framesFrom(next), job.finished, job.reader !== me) }
                    if (read.replaced) return@respondBytesWriter
                    read.frames.forEach { writeStringUtf8(it) }
                    next += read.frames.size
                    flush()
                    if (read.finished) return@respondBytesWriter
                    if (withTimeoutOrNull(KEEPALIVE) { job.changes.first { it != seen } } == null) {
                        writeStringUtf8(": keepalive\n\n")
                        flush()
                    }
                }
            } catch (_: IOException) {
                // the client went away
            } finally {
                orphan(job, me)
            }
        }
    }

    /**
     * `/<noun>s/{id}` (DELETE cancels, or forgets), `/<noun>s/{id}/events` (GET reads again from `Last-Event-ID` or
     * `?after`), and `/<noun>s/{id}/push` (PUT; Web Push is not implemented by this server).
     */
    fun routes(route: Route) = with(route) {
        val base = "/${kind.noun}s/{id}"
        endpoint(base) {
            delete {
                val job = find(call)
                if (kind.deleteForgets) {
                    // A running job is forgotten when it has ended, so its reader still gets `cancelled`
                    val finished = synchronized(lock) {
                        job.forget = true
                        job.finished
                    }
                    if (finished) drop(job)
                }
                job.work.cancel()
                call.respond(HttpStatusCode.NoContent)
            }
        }
        endpoint("$base/events") {
            get {
                val job = find(call)
                val last = (call.request.headers["last-event-id"] ?: call.request.queryParameters["after"])
                    ?.toIntOrNull()
                read(call, job, after = last?.takeIf { it > 0 } ?: 0)
            }
        }
        endpoint("$base/push") {
            put {
                find(call)
                throw unavailable(ErrorCode.PushUnavailable, "push notifications are not implemented by this server")
            }
        }
    }

    /** Only ids that look like ours name a job; any other path is no endpoint, as in src/jobs.ts. */
    private fun find(call: ApplicationCall): Entry {
        val id = call.parameters["id"]!!
        if (!ID_SHAPE.matches(id)) throw notFound("no such endpoint: ${call.request.path()}")
        return synchronized(lock) { jobs[id] }?.takeIf { it.resumable }
            ?: throw notFound("no such ${kind.noun} (it may have expired)")
    }
}
