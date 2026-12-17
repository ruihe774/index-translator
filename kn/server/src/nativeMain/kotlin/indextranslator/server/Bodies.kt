// Request bodies: read up to the route's limit (a chunked body declares no length), and JSON objects.

package indextranslator.server

import indextranslator.api.ApiJson
import indextranslator.api.ErrorCode
import indextranslator.core.ApiException
import indextranslator.core.invalid
import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveChannel
import io.ktor.utils.io.readBuffer
import kotlinx.io.readByteArray
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject

const val MAX_BODY_BYTES: Long = 4L * 1024 * 1024

/** The request's `Content-Type` without parameters, lower case; empty when there is none. */
fun ApplicationCall.mediaType(): String =
    request.headers[HttpHeaders.ContentType].orEmpty().substringBefore(';').trim().lowercase()

/** The body, read until it passes `max` bytes, when it throws `tooLarge()`. */
suspend fun ApplicationCall.readBody(max: Long, tooLarge: () -> ApiException): ByteArray {
    request.headers[HttpHeaders.ContentLength]?.toLongOrNull()?.let { if (it > max) throw tooLarge() }
    val bytes = receiveChannel().readBuffer(max + 1).readByteArray()
    if (bytes.size > max) throw tooLarge()
    return bytes
}

/**
 * The body as a JSON object; it must be declared `application/json` (a browser sends a cross-site form as text/plain
 * without a preflight). `allowance(body)` is what of its size does not count towards [MAX_BODY_BYTES] (an image).
 */
suspend fun ApplicationCall.receiveJsonObject(
    extraBytes: Long = 0,
    allowance: (JsonObject) -> Long = { 0 },
): JsonObject {
    if (mediaType() != "application/json") {
        throw ApiException(415, ErrorCode.UnsupportedMediaType, "request body must be application/json")
    }
    val tooLarge = { ApiException(413, ErrorCode.BodyTooLarge, "request body exceeds $MAX_BODY_BYTES bytes") }
    val bytes = readBody(MAX_BODY_BYTES + extraBytes, tooLarge)
    val body = try {
        ApiJson.parseToJsonElement(bytes.decodeToString())
    } catch (_: SerializationException) {
        throw invalid("request body must be valid JSON")
    } catch (_: IllegalArgumentException) {
        throw invalid("request body must be valid JSON")
    }
    if (body !is JsonObject) throw invalid("request body must be a JSON object")
    if (bytes.size - allowance(body) > MAX_BODY_BYTES) throw tooLarge()
    return body
}
