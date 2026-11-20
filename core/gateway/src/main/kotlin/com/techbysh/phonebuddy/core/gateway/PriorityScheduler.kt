package com.techbysh.phonebuddy.core.gateway

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.PriorityQueue

/** Lower ordinal = higher priority. */
enum class WorkPriority { INTERACTIVE_CHAT, SPEECH, IMAGE, INDEXING }

/**
 * Admits at most [permits] heavy compute jobs at once and always wakes the highest-priority
 * waiter first (FIFO within a priority). Waiting is cancellable.
 *
 * Permit hand-off uses `resume(value, onCancellation)`: if the woken waiter turns out to be
 * cancelled, the permit is passed on exactly once from that callback.
 */
class PriorityScheduler(private val permits: Int = 1) {
    private class Waiter(val priority: WorkPriority, val seq: Long, val cont: CancellableContinuation<Unit>)

    private val lock = Any()
    private var available = permits
    private var seq = 0L
    private val queue = PriorityQueue(compareBy<Waiter>({ it.priority.ordinal }, { it.seq }))

    val waiting: Int get() = synchronized(lock) { queue.size }
    val free: Int get() = synchronized(lock) { available }

    suspend fun <T> run(priority: WorkPriority, block: suspend () -> T): T {
        acquire(priority)
        try {
            return block()
        } finally {
            release()
        }
    }

    private suspend fun acquire(priority: WorkPriority) {
        synchronized(lock) {
            if (available > 0 && queue.isEmpty()) {
                available--
                return
            }
        }
        suspendCancellableCoroutine { cont ->
            val waiter = synchronized(lock) { Waiter(priority, seq++, cont).also { queue.add(it) } }
            cont.invokeOnCancellation { synchronized(lock) { queue.remove(waiter) } }
        }
    }

    private fun release() {
        val next = synchronized(lock) {
            queue.poll().also { if (it == null) available++ }
        } ?: return
        @Suppress("DEPRECATION")
        next.cont.resume(Unit) { release() }
    }
}
