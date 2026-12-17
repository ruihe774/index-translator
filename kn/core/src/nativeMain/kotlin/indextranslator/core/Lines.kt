// Waiting lines: each engine thread has one, and a request holds a place in it while it uses the thread. One holder
// at a time; up to `maxWaiting` wait behind it in order, and the next one is refused with `429 queue_full`.

package indextranslator.core

import indextranslator.api.ErrorCode
import indextranslator.api.ErrorDetails
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred

/** A place in a line. */
class Ticket internal constructor(private val line: Line, internal val onPosition: ((Int) -> Unit)?) {
    internal val granted = CompletableDeferred<Boolean>()

    /** `true` once this ticket holds the slot, `false` when it left while still waiting. Never fails. */
    val ready: Deferred<Boolean> get() = granted

    /** Gives up the slot or the place in line. Safe to call more than once. */
    fun leave() = line.leave(this)

    /** Waits for the slot; a ticket that left while waiting means the request is over: [Cancelled]. */
    suspend fun awaitTurn() {
        if (!granted.await()) throw Cancelled()
    }
}

class Line(
    /** What waits in it, for the `queue_full` message: "translations", "speech requests", ... */
    val name: String,
    val maxWaiting: Int,
) {
    private val lock = SynchronizedObject()
    private var active: Ticket? = null
    private val waiting = ArrayDeque<Ticket>()

    val running: Boolean get() = synchronized(lock) { active != null }
    val depth: Int get() = synchronized(lock) { waiting.size }

    /**
     * Takes a place, or throws `429 queue_full`. `onPosition` is told the number of requests ahead each time it
     * changes while this one waits (under the line's lock: it must not enter or leave a line).
     */
    fun enter(onPosition: ((Int) -> Unit)? = null): Ticket = synchronized(lock) {
        val ticket = Ticket(this, onPosition)
        when {
            active == null -> {
                active = ticket
                ticket.granted.complete(true)
            }

            waiting.size >= maxWaiting -> throw ApiException(
                429,
                ErrorCode.QueueFull,
                "too many $name are waiting; try again later",
                ErrorDetails(maxQueue = maxWaiting),
                mapOf("retry-after" to "10"),
            )

            else -> {
                waiting.addLast(ticket)
                onPosition?.invoke(waiting.size)
            }
        }
        ticket
    }

    internal fun leave(ticket: Ticket) = synchronized(lock) {
        if (active === ticket) {
            active = waiting.removeFirstOrNull()?.also { it.granted.complete(true) }
        } else if (waiting.remove(ticket)) {
            ticket.granted.complete(false)
        } else {
            return@synchronized
        }
        waiting.forEachIndexed { i, t -> t.onPosition?.invoke(i + 1) }
    }
}

/** What [withTicket] gives its block. */
class Held internal constructor(val ticket: Ticket) {
    internal var kept = false
        private set

    /**
     * Keeps the place after the block ends or is cancelled: the caller leaves it itself, for work that cannot be
     * stopped at once (the next one must not start beside it).
     */
    fun keep() {
        kept = true
    }
}

/**
 * Runs `block` holding a place in this line, leaving it when the block ends or the coroutine is cancelled (a client
 * that went away). The block runs once the slot is held, unless `waitForSlot` is false: then it waits itself
 * ([Ticket.awaitTurn]), to measure how long that took.
 */
suspend fun <T> Line.withTicket(waitForSlot: Boolean = true, block: suspend (Held) -> T): T {
    val held = Held(enter())
    try {
        if (waitForSlot) held.ticket.awaitTurn()
        return block(held)
    } finally {
        if (!held.kept) held.ticket.leave()
    }
}
