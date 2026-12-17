// `GET /health`, polled by the page: the translation engine's state decides the status code, the other features
// only report theirs.

package indextranslator.server

import indextranslator.api.Availability
import indextranslator.api.EngineStatus
import indextranslator.api.Health
import indextranslator.api.MissingModels
import indextranslator.api.OptionalFeature
import indextranslator.api.QueueStatus
import indextranslator.api.StartedFrom
import indextranslator.core.invalid
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import kotlinx.atomicfu.atomic
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

class HealthService(private val app: App) {
    /** The page polls; the files change rarely, so the list of missing models is reused for two seconds. */
    private val missing = atomic<Pair<TimeMark, MissingModels>?>(null)

    private fun missingModels(): MissingModels {
        missing.value?.let { (at, value) -> if (at.elapsedNow() < 2.seconds) return value }
        val value = MissingModels(
            required = app.translation.missingModels(),
            optional = app.speech.missingModels() + app.segment.missingModels() + app.transcription.missingModels(),
        )
        missing.value = TimeSource.Monotonic.markNow() to value
        return value
    }

    suspend fun respondHealth(call: ApplicationCall) {
        when (call.request.queryParameters["visible"]) {
            // QoS leases are a Windows matter (src/qos.ts); this server runs on Linux, so the value is only checked
            null, "true", "false" -> Unit

            else -> throw invalid("visible must be true or false", "visible")
        }
        val translation = app.translation
        val health = Health(
            status = translation.status,
            error = translation.error,
            model = translation.loadedModel,
            limits = app.config.limits,
            missingModels = missingModels(),
            startedFrom = StartedFrom.Source,
            gpuMemory = translation.gpuMemory(),
            queue = QueueStatus(app.translationLine.running, app.translationLine.depth, app.config.maxQueue),
            speech = app.speech.health(),
            segment = app.segment.segmentHealth(),
            align = app.segment.alignHealth(),
            transcribe = app.transcription.health(),
            webpage = OptionalFeature(Availability.Unavailable, "this server does not fetch web pages"),
            push = OptionalFeature(Availability.Unavailable, "push notifications are not implemented by this server"),
        )
        call.respond(
            if (health.status ==
                EngineStatus.Ready
            ) {
                HttpStatusCode.OK
            } else {
                HttpStatusCode.ServiceUnavailable
            },
            health,
        )
    }
}
