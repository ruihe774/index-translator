// The engines' failures as the API reports them. The engine modules throw their own exceptions, which know nothing of
// HTTP; this is where each becomes its feature's `502`.

package indextranslator.server

import indextranslator.api.ErrorCode
import indextranslator.audio.SpeechException
import indextranslator.core.ApiException
import indextranslator.core.toApiException
import indextranslator.llama.EngineException
import indextranslator.segment.SegmentException

/** Any failure as the Error envelope: an engine's is `502` with its feature's code, the rest as [toApiException]. */
fun Throwable.toApiError(): ApiException = when (this) {
    is EngineException -> engineFailure(ErrorCode.EngineError)
    is SpeechException -> engineFailure(ErrorCode.SpeechError)
    is SegmentException -> engineFailure(ErrorCode.SegmentError)
    else -> toApiException()
}

private fun Throwable.engineFailure(code: ErrorCode) = ApiException(502, code, message.orEmpty(), cause = this)
