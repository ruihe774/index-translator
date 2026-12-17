// POST /speech, GET and POST /voices, DELETE /voices/{id}, on the :audio module's speech service.

package indextranslator.server.speech

import indextranslator.api.ErrorCode
import indextranslator.api.ErrorDetails
import indextranslator.api.FeatureStatus
import indextranslator.api.IntBounds
import indextranslator.api.NumberRange
import indextranslator.api.SpeechHealth
import indextranslator.api.Voice
import indextranslator.api.VoiceList
import indextranslator.audio.MAX_SAMPLE_BYTES
import indextranslator.audio.MAX_SAMPLE_SECONDS
import indextranslator.audio.MAX_SPEECH_CHARS
import indextranslator.audio.MAX_SPEED
import indextranslator.audio.MAX_UPLOADED_VOICES
import indextranslator.audio.MAX_VOICE_NAME_CHARS
import indextranslator.audio.MIN_SAMPLE_SECONDS
import indextranslator.audio.MIN_SPEED
import indextranslator.audio.OPUS_TYPE
import indextranslator.audio.OpusStream
import indextranslator.audio.Pcm
import indextranslator.audio.SAMPLE_RATE
import indextranslator.audio.SPEECH_LANGUAGES
import indextranslator.audio.SpeechRequest
import indextranslator.audio.SpeechService
import indextranslator.audio.UPLOAD_TYPES
import indextranslator.audio.UnusableAudio
import indextranslator.audio.WAV_TYPE
import indextranslator.audio.acceptWeight
import indextranslator.audio.opusSampleToWav
import indextranslator.audio.writeWav
import indextranslator.core.ApiException
import indextranslator.core.Config
import indextranslator.core.Line
import indextranslator.core.invalid
import indextranslator.core.log
import indextranslator.core.notFound
import indextranslator.core.optionalString
import indextranslator.core.present
import indextranslator.core.requiredString
import indextranslator.core.unavailable
import indextranslator.core.withTicket
import indextranslator.server.mediaType
import indextranslator.server.readBody
import indextranslator.server.receiveJsonObject
import indextranslator.server.untilClientGone
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondBytesWriter
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

/** Runs of white space in a voice's name, which become one space. */
private val WHITESPACE = Regex("\\s+")

class SpeechFeature(private val config: Config, private val line: Line, scope: CoroutineScope) {
    internal val service = SpeechService(config, scope)

    fun health(): SpeechHealth = SpeechHealth(service.state, service.error)

    /** Models of turned-on features that are missing (`index-tts-2.5`, `mel-band-roformer`). */
    fun missingModels(): List<String> = service.missingModels()

    private fun unavailableError() = unavailable(
        ErrorCode.SpeechUnavailable,
        service.error ?: "reading aloud is not available",
    )

    /** `POST /speech`: one utterance as WAV, or as Ogg Opus when `Accept` names it. */
    suspend fun speak(call: ApplicationCall) {
        val request = parse(call)
        // Closing the connection cancels the utterance: waiting in line, it is dropped; being synthesized, the engine is
        // told to stop and the slot is kept until it has.
        val speech = call.untilClientGone {
            line.withTicket { held ->
                // Once the utterance is handed to the engine the slot is kept until the engine's `done`: the engine stops
                // an abandoned utterance within one step of the model, and the next one must not be started beside it.
                held.keep()
                service.synthesize(request) { held.ticket.leave() }
            }
        }
        respondSpeech(call, speech)
    }

    private suspend fun parse(call: ApplicationCall): SpeechRequest {
        val body = call.receiveJsonObject()
        val text = body.requiredString("text", MAX_SPEECH_CHARS)
        val lang = body.optionalString("lang", 16)?.trim()?.lowercase()
        if (lang.isNullOrEmpty() || lang !in SPEECH_LANGUAGES) {
            throw ApiException(
                400,
                ErrorCode.InvalidRequest,
                "lang must be one of ${SPEECH_LANGUAGES.joinToString(", ")}",
                ErrorDetails(field = "lang", supported = SPEECH_LANGUAGES),
            )
        }
        val sent = body.present("speed")
        val speed = if (sent == null) 1.0 else (sent as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull
        if (speed == null ||
            speed !in MIN_SPEED..MAX_SPEED
        ) {
            throw invalid("speed must be a number from 0.5 to 2", "speed")
        }
        if (service.state == FeatureStatus.Unavailable) throw unavailableError()
        val voices = service.voices()
        if (voices.isEmpty()) {
            throw unavailable(
                ErrorCode.SpeechUnavailable,
                "no voices: upload a sample or put a WAV recording into ${config.voicesDir}",
            )
        }
        val voice = body.optionalString("voice", 128) ?: voices.first().id
        if (voices.none { it.id == voice }) throw invalid("unknown voice \"$voice\"; see GET /api/v1/voices", "voice")
        return SpeechRequest(text, lang, voice, speed)
    }

    /** The utterance as the client asked for it: Ogg Opus when `Accept` names it, else WAV. */
    private suspend fun respondSpeech(call: ApplicationCall, pcm: Pcm) {
        call.response.header("Cache-Control", "no-store")
        call.response.header("Vary", "accept")
        if (acceptWeight(call.request.headers["Accept"], OPUS_TYPE) > 0) {
            val stream = try {
                if (pcm.samples.isNotEmpty()) withContext(Dispatchers.Default) { OpusStream(pcm) } else null
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                // Encoding is an optimization: any failure sends WAV
                log("speech", "the utterance could not be encoded as $OPUS_TYPE, sending WAV: ${e.message}")
                null
            }
            if (stream != null) {
                stream.use {
                    call.respondBytesWriter(ContentType.parse("$OPUS_TYPE; codecs=opus")) {
                        stream.pages().collect { page ->
                            writeFully(page)
                            flush()
                        }
                    }
                }
                return
            }
        }
        call.respondBytes(writeWav(pcm), ContentType.parse(WAV_TYPE))
    }

    suspend fun voices(call: ApplicationCall) {
        call.respond(
            VoiceList(
                status = service.state,
                error = service.error,
                languages = SPEECH_LANGUAGES,
                speed = NumberRange(MIN_SPEED, MAX_SPEED),
                maxChars = MAX_SPEECH_CHARS,
                maxVoices = MAX_UPLOADED_VOICES,
                maxNameChars = MAX_VOICE_NAME_CHARS,
                maxSampleBytes = MAX_SAMPLE_BYTES,
                sampleSeconds = NumberRange(MIN_SAMPLE_SECONDS.toDouble(), MAX_SAMPLE_SECONDS.toDouble()),
                sampleRate = IntBounds(SAMPLE_RATE, SAMPLE_RATE),
                uploadTypes = UPLOAD_TYPES,
                voices = if (service.state == FeatureStatus.Unavailable) emptyList() else service.voices(),
            ),
        )
    }

    /** `POST /voices`: keeps a WAV or Ogg Opus recording as a voice. */
    suspend fun addVoice(call: ApplicationCall) {
        if (service.state == FeatureStatus.Unavailable) throw unavailableError()
        val type = call.uploadType()
        val body = call.readBody(MAX_SAMPLE_BYTES) {
            ApiException(413, ErrorCode.BodyTooLarge, "the sample is too large")
        }
        if (body.isEmpty()) throw invalid("the body must be a WAV or Ogg Opus recording", "body")
        val name = (call.request.queryParameters["name"] ?: "").replace(
            WHITESPACE,
            " ",
        ).trim().take(MAX_VOICE_NAME_CHARS)
            .ifEmpty { "Uploaded voice" }
        val voice: Voice = try {
            // Kept and separated as WAV, whatever it was uploaded as.
            val wav = if (type == OPUS_TYPE) withContext(Dispatchers.Default) { opusSampleToWav(body) } else body
            service.addVoice(name, wav)
        } catch (e: UnusableAudio) {
            throw invalid(e.message ?: "the sample cannot be used", "body", e)
        }
        call.respond(HttpStatusCode.Created, voice)
    }

    /** `DELETE /voices/{id}`: forgets an uploaded voice (not an installed one). */
    suspend fun deleteVoice(call: ApplicationCall, id: String) {
        if (!service.removeVoice(id)) throw notFound("no such uploaded voice")
        call.respond(HttpStatusCode.NoContent)
    }

    suspend fun stop() = service.stop()
}

/** The media type of an upload, which must be one of [UPLOAD_TYPES]. */
internal fun ApplicationCall.uploadType(): String {
    val type = mediaType()
    if (type !in UPLOAD_TYPES) {
        throw ApiException(
            415,
            ErrorCode.UnsupportedMediaType,
            "request body must be ${UPLOAD_TYPES.joinToString(" or ")}",
        )
    }
    return type
}
