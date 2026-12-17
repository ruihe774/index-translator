// The engine's failure, as the API reports it: `502 engine_error`.

package indextranslator.llama

import indextranslator.api.ErrorCode
import indextranslator.core.ApiException

/** The engine could not load a model or generate: `502 engine_error`; a failed load is attempted again by the next request. */
open class EngineException(message: String, cause: Throwable? = null) :
    ApiException(502, ErrorCode.EngineError, message, cause = cause)
