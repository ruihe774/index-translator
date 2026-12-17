// POST /transcriptions (a job; GET and DELETE /transcriptions/{id} are the Jobs'), on the speech engine of the :audio
// module.

package indextranslator.server.speech

import indextranslator.api.Availability
import indextranslator.api.ErrorCode
import indextranslator.api.IntBounds
import indextranslator.api.TranscribeHealth
import indextranslator.api.TranscriptSegment
import indextranslator.api.TranscriptionDoneEvent
import indextranslator.api.TranscriptionStageEvent
import indextranslator.api.TranscriptionStartEvent
import indextranslator.audio.AnonymousFile
import indextranslator.audio.MAX_TRANSCRIBE_BYTES
import indextranslator.audio.MAX_TRANSCRIBE_RATE
import indextranslator.audio.MAX_TRANSCRIBE_SECONDS
import indextranslator.audio.MIN_TRANSCRIBE_RATE
import indextranslator.audio.SeparateMode
import indextranslator.audio.SpeechException
import indextranslator.audio.TRANSCRIBE_MODEL_ID
import indextranslator.audio.TranscribeProgress
import indextranslator.audio.TranscribeRequest
import indextranslator.audio.UPLOAD_TYPES
import indextranslator.audio.UnusableAudio
import indextranslator.audio.findTranscribeModel
import indextranslator.audio.validateRecording
import indextranslator.core.ApiException
import indextranslator.core.Config
import indextranslator.core.Line
import indextranslator.core.Ticket
import indextranslator.core.invalid
import indextranslator.core.unavailable
import indextranslator.server.Emitter
import indextranslator.server.Jobs
import indextranslator.server.emit
import indextranslator.server.readBody
import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext

class TranscriptionFeature(
    private val config: Config,
    private val speech: SpeechFeature,
    private val line: Line,
    private val jobs: Jobs,
) {
    private val service get() = speech.service

    fun health(): TranscribeHealth {
        val problem = service.transcribeProblem()
        return TranscribeHealth(
            status = if (problem == null) Availability.Available else Availability.Unavailable,
            error = problem,
            separation = service.canSeparate(),
            maxSeconds = MAX_TRANSCRIBE_SECONDS,
            maxBytes = MAX_TRANSCRIBE_BYTES,
            sampleRate = IntBounds(MIN_TRANSCRIBE_RATE, MAX_TRANSCRIBE_RATE),
            uploadTypes = UPLOAD_TYPES,
        )
    }

    /** `moss-transcribe-diarize` when transcription is on and its model is missing. */
    fun missingModels(): List<String> =
        if (config.transcribe && findTranscribeModel(config) == null) listOf(TRANSCRIBE_MODEL_ID) else emptyList()

    /** `separate` of `POST /transcriptions`: `auto` (the default), `true` or `false`; `true` needs the separation model. */
    private fun parseSeparate(value: String?): SeparateMode = when (value) {
        null, "auto" -> SeparateMode.Auto
        "false" -> SeparateMode.Off
        "true" -> if (service.canSeparate()) SeparateMode.On else {
            throw invalid("separate is true but the voice separation model is not installed", "separate")
        }
        else -> throw invalid("separate must be auto, true or false", "separate")
    }

    /**
     * `POST /transcriptions`: checks the recording before anything is queued, then runs it as a job in the speech
     * line, which it holds until it ends.
     */
    suspend fun start(call: ApplicationCall) {
        service.transcribeProblem()?.let { throw unavailable(ErrorCode.TranscribeUnavailable, it) }
        call.uploadType().let { type ->
            val separate = parseSeparate(call.request.queryParameters["separate"])
            val recording = call.readBody(MAX_TRANSCRIBE_BYTES) {
                ApiException(413, ErrorCode.BodyTooLarge, "the recording is too large")
            }
            if (recording.isEmpty()) throw invalid("the body must be a WAV or Ogg Opus recording", "body")
            // Up to 160 MiB to read, and for Ogg a CRC over all of it: not on the threads that serve the connections
            val duration = try {
                withContext(Dispatchers.Default) { validateRecording(recording, type) }
            } catch (e: UnusableAudio) {
                throw invalid(e.message ?: "the recording cannot be used", "body")
            }
            // A waiting transcription holds only a descriptor: a full line of uploads in memory would be gigabytes.
            val file = withContext(Dispatchers.IO) { AnonymousFile.create(recording) }
            var queued = false
            try {
                jobs.start(
                    call,
                    resumable = true,
                    enter = { onPosition -> line.enter(onPosition).also { queued = true } },
                    onEnd = file::close,
                ) { ticket, emit -> run(TranscribeRequest(file, separate), duration, ticket, emit) }
            } finally {
                // Refused before it started (a full line): nothing else will close the file.
                if (!queued) file.close()
            }
        }
    }

    /** One transcription, once it is its turn in the speech line. */
    private suspend fun run(request: TranscribeRequest, duration: Double, ticket: Ticket, emit: Emitter) {
        ticket.awaitTurn()
        emit.emit("start", TranscriptionStartEvent(duration))
        val speakers = LinkedHashSet<String>()
        val done = service.transcribe(request) { progress ->
            when (progress) {
                is TranscribeProgress.Stage -> emit.emit("stage", TranscriptionStageEvent(progress.stage))
                is TranscribeProgress.Found -> {
                    speakers += progress.segment.speaker
                    val s = progress.segment
                    emit.emit("segment", TranscriptSegment(s.start, s.end, s.speaker, s.text))
                }
            }
        }
        // Stopped before it wrote a single segment: music or noise it cannot write down, not a recording with nothing
        // said (which finishes, with no segments).
        if (done.truncated && speakers.isEmpty()) {
            throw SpeechException(
                "no speech could be written down: the model only repeated itself" +
                    if (done.separated) "" else " (music? try separate=true)",
            )
        }
        emit.emit("done", TranscriptionDoneEvent(done.duration, speakers.toList(), done.separated, done.trimmed, done.truncated))
    }
}
