// STUB, to be replaced: POST /transcriptions (a job; GET and DELETE /transcriptions/{id} are the Jobs'), on the speech
// engine of the :audio module.

package indextranslator.server.speech

import indextranslator.api.Availability
import indextranslator.api.IntRange
import indextranslator.api.TranscribeHealth
import indextranslator.core.Config
import indextranslator.core.Line
import indextranslator.server.Jobs
import io.ktor.server.application.ApplicationCall

class TranscriptionFeature(
    private val config: Config,
    private val speech: SpeechFeature,
    private val line: Line,
    private val jobs: Jobs,
) {
    fun health(): TranscribeHealth = TranscribeHealth(
        status = Availability.Unavailable,
        error = "not implemented yet",
        separation = false,
        maxSeconds = 1800,
        maxBytes = 160L * 1024 * 1024,
        sampleRate = IntRange(16_000, 48_000),
        uploadTypes = listOf("audio/wav", "audio/ogg"),
    )

    /** `moss-transcribe-diarize` when transcription is on and its model is missing. */
    fun missingModels(): List<String> = emptyList()

    suspend fun start(call: ApplicationCall): Unit = TODO()
}
