// The HTTP surface: the route table of /api/v1, the error envelope and the access checks. What each route does lives in
// the feature it calls (translation, segment, speech, transcription); there is no file serving.

package indextranslator.server

import indextranslator.api.ApiJson
import indextranslator.api.ErrorBody
import indextranslator.api.ErrorCode
import indextranslator.api.ErrorResponse
import indextranslator.core.ApiException
import indextranslator.core.Cancelled
import indextranslator.core.Config
import indextranslator.core.Line
import indextranslator.core.hostAllowed
import indextranslator.core.hostRules
import indextranslator.core.invalid
import indextranslator.core.log
import indextranslator.core.notFound
import indextranslator.core.originAllowed
import indextranslator.core.sameOrigin
import indextranslator.core.unavailable
import indextranslator.server.segment.SegmentFeature
import indextranslator.server.speech.SpeechFeature
import indextranslator.server.speech.TranscriptionFeature
import indextranslator.server.translation.TranslationFeature
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.HttpMethodRouteSelector
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingNode
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import platform.posix._exit
import platform.posix.fflush
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Everything the routes call, built once per server. */
class App(val config: Config) {
    /** Where jobs run: they outlive the request that started them. */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    // Each engine runs on its own thread and has its own line: speech does not hold the translation engine, and
    // segmentation (with alignment, on the same thread) neither.
    val translationLine = Line("translations", config.maxQueue)
    val speechLine = Line("speech requests", config.maxQueue)
    val segmentLine = Line("segmentations and alignments", config.maxQueue)

    val translationJobs = Jobs(TRANSLATION_JOBS, scope)
    val transcriptionJobs = Jobs(TRANSCRIPTION_JOBS, scope)

    val translation = TranslationFeature(config, translationLine, translationJobs, scope)
    val segment = SegmentFeature(config, segmentLine, scope)
    val speech = SpeechFeature(config, speechLine, scope)
    val transcription = TranscriptionFeature(config, speech, speechLine, transcriptionJobs)
    val health = HealthService(this)

    /**
     * Jobs end first: a cancelled transcription raises its engine's abort flag and waits for the engine to stop, so the
     * engines are not freed behind a run of up to half an hour, and no job meets a stopped engine.
     */
    suspend fun stop() {
        scope.coroutineContext.job.cancelAndJoin()
        speech.stop()
        segment.stop()
        translation.stop()
    }
}

/**
 * How long the engines get to stop. A transcription inside a step that cannot be stopped (CED, a separation, Silero,
 * MOSS's prefill) would otherwise hold a SIGTERM for minutes; past this the process exits without freeing them.
 */
private val SHUTDOWN_LIMIT = 10.seconds

/**
 * Stops `app`, or exits the process once `limit` has passed. `_exit`, not `exit`: the engines' threads are still
 * running native code, and the libraries' exit handlers would free what they use.
 */
private fun stopWithin(app: App, limit: Duration) = runBlocking {
    log("server", "shutting down")
    val stopping = launch(Dispatchers.Default) { app.stop() }
    if (withTimeoutOrNull(limit) { stopping.join() } == null) {
        log("server", "the engines are still busy after $limit; exiting without freeing them")
        fflush(null)
        _exit(0)
    }
}

fun Application.indexTranslator(app: App) {
    install(ContentNegotiation) { json(ApiJson) }
    install(StatusPages) {
        exception<Throwable> { call, cause -> call.respondError(cause) }
    }
    monitor.subscribe(ApplicationStopped) { stopWithin(app, SHUTDOWN_LIMIT) }
    // Load the default model before the first request arrives; requests that come earlier wait in line.
    app.translation.start()

    routing {
        route("/api/v1") {
            install(AccessControl) { config = app.config }

            endpoint("/health") { get { app.health.respondHealth(call) } }
            endpoint("/models") { get { call.respond(app.translation.models()) } }
            endpoint("/languages") { get { call.respond(app.translation.languages()) } }
            endpoint("/openapi.yaml") {
                get { call.respondText(OPENAPI_SPEC, ContentType.parse("application/yaml")) }
            }
            endpoint("/translate") { post { app.translation.translate(call) } }
            endpoint("/tokenize") { post { app.translation.tokenize(call) } }
            app.translationJobs.routes(this)
            endpoint("/segment") { post { app.segment.segment(call) } }
            endpoint("/align") { post { app.segment.align(call) } }
            endpoint("/speech") { post { app.speech.speak(call) } }
            endpoint("/voices") {
                get { app.speech.voices(call) }
                post { app.speech.addVoice(call) }
            }
            endpoint("/voices/{id}") { delete { app.speech.deleteVoice(call, call.parameters["id"]!!) } }
            endpoint("/transcriptions") { post { app.transcription.start(call) } }
            app.transcriptionJobs.routes(this)
            endpoint("/webpage") {
                post {
                    throw unavailable(ErrorCode.WebpageUnavailable, "this server does not fetch web pages")
                }
            }
            route("{...}") {
                handle { throw notFound("no such endpoint: ${call.request.path()}") }
            }
        }
    }
}

/**
 * A path of the API: `build` adds its methods; any other method is `405 method_not_allowed` with an `Allow` header
 * listing them.
 */
fun Route.endpoint(path: String, build: Route.() -> Unit): Route = route(path) {
    build()
    val allow = (this as RoutingNode).children
        .mapNotNull { (it.selector as? HttpMethodRouteSelector)?.method?.value }
        .joinToString(", ")
    handle { throw methodNotAllowed(allow) }
}

fun methodNotAllowed(allow: String) =
    ApiException(405, ErrorCode.MethodNotAllowed, "use $allow", headers = mapOf(HttpHeaders.Allow to allow))

/** Any failure as the Error envelope. A cancelled request gets nothing: nobody reads it. */
suspend fun ApplicationCall.respondError(cause: Throwable) {
    if (cause is Cancelled) return
    if (cause is CancellationException) throw cause
    val error = cause.toApiError()
    error.headers.forEach { (name, value) -> response.header(name, value) }
    respond(
        HttpStatusCode.fromValue(error.status),
        ErrorResponse(ErrorBody(error.code, error.message ?: "", error.details)),
    )
}

class AccessConfig {
    lateinit var config: Config
}

/** Anti DNS-rebinding (`Host`) and cross-origin pages (`Origin`); a request without an Origin is not from a page. */
val AccessControl = createRouteScopedPlugin("AccessControl", ::AccessConfig) {
    val config = pluginConfig.config
    val hosts = hostRules(config.host.removeSurrounding("[", "]").lowercase(), config.allowedHosts)
    onCall { call ->
        val host = call.request.headers[HttpHeaders.Host].orEmpty()
        if (!hostAllowed(hosts, host)) {
            throw ApiException(
                403,
                ErrorCode.ForbiddenHost,
                "this Host header is not allowed; add the host name to ALLOWED_HOSTS",
            )
        }
        val origin = call.request.headers[HttpHeaders.Origin] ?: return@onCall
        if (!sameOrigin(origin, host) && !originAllowed(config.allowedOrigins, origin)) {
            throw ApiException(
                403,
                ErrorCode.ForbiddenOrigin,
                "cross-origin requests are not allowed; add the origin to ALLOWED_ORIGINS",
            )
        }
    }
}
