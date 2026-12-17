// The API's error: what a route throws, and what StatusPages or a job's `error` event turns into the Error envelope.
// The engine modules throw their own exceptions, which the server maps (`toApiError` in the server module).

package indextranslator.core

import indextranslator.api.ErrorCode
import indextranslator.api.ErrorDetails
import kotlinx.coroutines.CancellationException

open class ApiException(
    val status: Int,
    val code: ErrorCode,
    message: String,
    val details: ErrorDetails? = null,
    val headers: Map<String, String> = emptyMap(),
    cause: Throwable? = null,
) : Exception(message, cause)

/** A `400 invalid_request` naming the offending field (or `body`). */
fun invalid(message: String, field: String? = null, cause: Throwable? = null): ApiException =
    ApiException(400, ErrorCode.InvalidRequest, message, field?.let { ErrorDetails(field = it) }, cause = cause)

/** A feature that cannot serve now (503). */
fun unavailable(code: ErrorCode, message: String, headers: Map<String, String> = emptyMap()): ApiException =
    ApiException(503, code, message, headers = headers)

fun notFound(message: String): ApiException = ApiException(404, ErrorCode.NotFound, message)

/** The client went away, or a job was cancelled: nobody reads a response, and a job's reader gets `cancelled`. */
class Cancelled(message: String = "the request was cancelled") : CancellationException(message)

/**
 * Any failure as the API reports it. Something that is not an ApiException is logged and becomes `internal_error`,
 * whose message says nothing about it.
 */
fun Throwable.toApiException(): ApiException = when (this) {
    is ApiException -> this

    else -> {
        log("api", "unexpected error: ${stackTraceToString()}")
        ApiException(500, ErrorCode.InternalError, "internal server error")
    }
}
