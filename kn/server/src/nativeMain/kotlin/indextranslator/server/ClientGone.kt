package indextranslator.server

import indextranslator.core.Cancelled
import io.ktor.server.application.ApplicationCall
import io.ktor.server.http.HttpRequestCloseHandlerKey
import io.ktor.utils.io.InternalAPI
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/**
 * Runs `block` and cancels it when the client closes the connection before the answer is written (a JSON translation,
 * an utterance). Ktor's CIO engine calls the handler stored under [HttpRequestCloseHandlerKey] when the connection
 * closes; the `HttpRequestLifecycle` plugin that sets it up for a route is not supported by the native server, hence
 * the internal key. An event stream needs none of this: its writes fail when the client is gone.
 */
@OptIn(InternalAPI::class)
suspend fun <T> ApplicationCall.untilClientGone(block: suspend () -> T): T = coroutineScope {
    val work = async { block() }
    attributes.put(HttpRequestCloseHandlerKey) { work.cancel(Cancelled("the client went away")) }
    work.await()
}
