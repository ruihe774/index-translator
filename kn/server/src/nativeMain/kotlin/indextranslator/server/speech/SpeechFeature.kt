// STUB, to be replaced: POST /speech, GET and POST /voices, DELETE /voices/{id}, on the :audio module.

package indextranslator.server.speech

import indextranslator.api.FeatureStatus
import indextranslator.api.SpeechHealth
import indextranslator.core.Config
import indextranslator.core.Line
import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.CoroutineScope

class SpeechFeature(private val config: Config, private val line: Line, private val scope: CoroutineScope) {
    fun health(): SpeechHealth = SpeechHealth(FeatureStatus.Unavailable, "not implemented yet")

    /** Models of turned-on features that are missing (`index-tts-2.5`, `mel-band-roformer`). */
    fun missingModels(): List<String> = emptyList()

    suspend fun speak(call: ApplicationCall): Unit = TODO()

    suspend fun voices(call: ApplicationCall): Unit = TODO()

    suspend fun addVoice(call: ApplicationCall): Unit = TODO()

    suspend fun deleteVoice(call: ApplicationCall, id: String): Unit = TODO()

    suspend fun stop() {}
}
