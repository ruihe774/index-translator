package indextranslator.server.translation

import indextranslator.core.Cancelled
import io.ktor.server.application.ApplicationCall
import io.ktor.server.http.HttpRequestCloseHandlerKey
import io.ktor.utils.io.InternalAPI
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/**
 * Runs `block` and cancels it when the client closes the connection before the answer is written. Ktor's CIO engine
 * calls the handler stored under [HttpRequestCloseHandlerKey] when the connection closes; the `HttpRequestLifecycle`
 * plugin, which sets it up for a whole route, is not installed by the application, so a single call does it here.
 */
@OptIn(InternalAPI::class)
internal suspend fun <T> ApplicationCall.untilClientGone(block: suspend () -> T): T = coroutineScope {
    val work = async { block() }
    attributes.put(HttpRequestCloseHandlerKey) { work.cancel(Cancelled("the client went away")) }
    work.await()
}
