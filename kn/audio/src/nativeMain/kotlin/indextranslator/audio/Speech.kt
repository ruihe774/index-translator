// What reading aloud, voices and transcription share: the limits of the API, the errors and the checks of an upload.

package indextranslator.audio

import indextranslator.core.Config
import indextranslator.core.list
import kotlinx.io.files.Path
import kotlin.math.pow
import kotlin.math.roundToLong

/** The languages IndexTTS-2.5 speaks. Any other text comes out as noise, so it is refused. */
val SPEECH_LANGUAGES: List<String> = listOf("zh", "en", "ja", "es", "ar")

/** Longest text of one request, in code points. Clients send a document sentence by sentence. */
const val MAX_SPEECH_CHARS = 1000

/** Range of the model's duration control: speed 2 halves the duration, 0.5 doubles it. */
const val MIN_SPEED = 0.5
const val MAX_SPEED = 2.0

/** What an uploaded voice's id starts with; the rest is a UUID. */
const val UPLOAD_PREFIX = "upload-"

/** Largest uploaded voice sample, and how many uploads are kept until the server stops. */
const val MAX_SAMPLE_BYTES = 8L * 1024 * 1024
const val MAX_UPLOADED_VOICES = 16

/** Longest name `POST /voices` keeps; a longer one is cut off. */
const val MAX_VOICE_NAME_CHARS = 60

/**
 * Recording limits of an uploaded sample: a few seconds suffice, and audio.cpp's IndexTTS-2 keeps only the first 15 s
 * of a reference, so more would only slow the separation.
 */
const val MIN_SAMPLE_SECONDS = 1
const val MAX_SAMPLE_SECONDS = 15

/** The one rate Mel-Band RoFormer accepts; the client resamples a WAV, the server an Ogg Opus sample. */
const val SAMPLE_RATE = 44_100

/** Mel-Band RoFormer takes mono or stereo; a mono sample is duplicated by audio.cpp. */
private const val MAX_SAMPLE_CHANNELS = 2

/** Channels a recording to transcribe may have; it is mixed down to mono. */
private const val MAX_RECORDING_CHANNELS = 2

/** Longest recording `POST /transcriptions` takes: VRAM beside the translation model was measured up to here. */
const val MAX_TRANSCRIBE_SECONDS = 30 * 60

/** Its largest body: 30 minutes of 16-bit mono at 44.1 kHz. */
const val MAX_TRANSCRIBE_BYTES = 160L * 1024 * 1024

/** Sample rates it takes; the server resamples. */
const val MIN_TRANSCRIBE_RATE = 16_000
const val MAX_TRANSCRIBE_RATE = 48_000

/** The `fetch_models.ts` ids of the models. */
const val SPEECH_MODEL_ID = "index-tts-2.5"
const val SEPARATION_MODEL_ID = "mel-band-roformer"
const val TRANSCRIBE_MODEL_ID = "moss-transcribe-diarize"

/** The speech engine failed; the server reports it as `502 speech_error`. */
open class SpeechException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Separating the voice from an uploaded sample failed in the engine; the sample itself may be fine. */
class SeparationException(message: String, cause: Throwable? = null) : SpeechException(message, cause)

/** `x` with `digits` decimals, as JavaScript's toFixed writes it. */
internal fun fixed(x: Double, digits: Int): String {
    val scale = 10.0.pow(digits).roundToLong()
    val scaled = (x * scale).roundToLong()
    if (digits == 0) return scaled.toString()
    return "${scaled / scale}.${(scaled % scale).toString().padStart(digits, '0')}"
}

private fun cannotUse(what: String, e: UnusableAudio) = UnusableAudio("the $what cannot be used: ${e.message}")

/** Decodes an uploaded sample and checks its sample rate and duration. Throws [UnusableAudio]. */
fun validateSample(wav: ByteArray): Pcm {
    val pcm = try {
        readWav(wav)
    } catch (e: UnusableAudio) {
        throw cannotUse("sample", e)
    }
    if (pcm.sampleRate != SAMPLE_RATE) {
        throw UnusableAudio("the sample rate of ${pcm.sampleRate} Hz is not supported (it must be $SAMPLE_RATE Hz)")
    }
    if (pcm.channels > MAX_SAMPLE_CHANNELS) {
        throw UnusableAudio("the sample has ${pcm.channels} channels (at most $MAX_SAMPLE_CHANNELS)")
    }
    val seconds = pcm.seconds
    if (seconds < MIN_SAMPLE_SECONDS) {
        throw UnusableAudio("the sample is too short (${fixed(seconds, 2)} s; at least $MIN_SAMPLE_SECONDS s)")
    }
    if (seconds > MAX_SAMPLE_SECONDS) {
        throw UnusableAudio("the sample is too long (${fixed(seconds, 1)} s; at most $MAX_SAMPLE_SECONDS s)")
    }
    return pcm
}

/**
 * An uploaded Ogg Opus sample as the WAV [validateSample] takes: decoded at 48 kHz, the rate Opus codes at, and
 * resampled to [SAMPLE_RATE]. One longer than a sample may be is refused from its header, before it is decoded.
 * Throws [UnusableAudio].
 */
fun opusSampleToWav(bytes: ByteArray): ByteArray {
    val info = try {
        readOggOpusInfo(bytes)
    } catch (e: UnusableAudio) {
        throw cannotUse("sample", e)
    }
    val seconds = info.frames.toDouble() / info.sampleRate
    if (seconds > MAX_SAMPLE_SECONDS) {
        throw UnusableAudio("the sample is too long (${fixed(seconds, 1)} s; at most $MAX_SAMPLE_SECONDS s)")
    }
    val pcm = try {
        readOggOpus(bytes)
    } catch (e: UnusableAudio) {
        throw cannotUse("sample", e)
    }
    // Cut to the decoded length at the new rate: the resampler may give a sample or two more.
    val frames = (pcm.frames.toDouble() * (SAMPLE_RATE.toDouble() / pcm.sampleRate)).roundToLong().toInt()
    val resampled = resample(pcm.samples, pcm.channels, pcm.sampleRate, SAMPLE_RATE)
    val samples = resampled.copyOf(minOf(resampled.size, frames * pcm.channels))
    return writeWav(Pcm(samples, SAMPLE_RATE, pcm.channels))
}

/**
 * Checks the format and duration of an uploaded recording to transcribe, WAV or Ogg Opus (`type`, one of
 * [UPLOAD_TYPES]), from its header (the audio is decoded only by the speech thread) and answers its duration in
 * seconds. Throws [UnusableAudio].
 */
fun validateRecording(bytes: ByteArray, type: String): Double {
    val info = try {
        readRecordingInfo(bytes, type)
    } catch (e: UnusableAudio) {
        throw cannotUse("recording", e)
    }
    if (info.sampleRate < MIN_TRANSCRIBE_RATE || info.sampleRate > MAX_TRANSCRIBE_RATE) {
        throw UnusableAudio(
            "the sample rate of ${info.sampleRate} Hz is not supported ($MIN_TRANSCRIBE_RATE to $MAX_TRANSCRIBE_RATE Hz)",
        )
    }
    if (info.channels > MAX_RECORDING_CHANNELS) {
        throw UnusableAudio("the recording has ${info.channels} channels (at most $MAX_RECORDING_CHANNELS)")
    }
    val seconds = info.frames.toDouble() / info.sampleRate
    if (seconds > MAX_TRANSCRIBE_SECONDS) {
        throw UnusableAudio(
            "the recording is too long (${kotlin.math.round(seconds).toLong()} s; at most $MAX_TRANSCRIBE_SECONDS s)",
        )
    }
    return seconds
}

/** `auto` separates when the separation model is installed and CED hears music in the recording (with the separation model but not CED, always). */
enum class SeparateMode { Auto, On, Off }

/** The first GGUF in `dir` whose name starts with `prefix`, if there is one. */
internal fun findGguf(dir: Path, prefix: String = ""): Path? =
    dir.list().filter { it.name.endsWith(".gguf") && it.name.startsWith(prefix) }.minByOrNull { it.name }

/** The first Mel-Band RoFormer GGUF in `SEPARATION_MODEL_DIR`, if there is one. */
internal fun findSeparationModel(config: Config): Path? = findGguf(config.separationModelDir)

/** MOSS-Transcribe-Diarize's GGUF in `TRANSCRIBE_MODEL_DIR`, if there is one (CED's is beside it). */
fun findTranscribeModel(config: Config): Path? = findGguf(config.transcribeModelDir, "moss-")

/** The advice of `fetchAdvice` for `ids`. */
internal fun fetchAdvice(id: String) = "run bun scripts/fetch_models.ts --model $id"
