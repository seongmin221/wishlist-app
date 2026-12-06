package app.wishlist.shared.presentation

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * One re-read per burst of [app.wishlist.shared.core.ItemChange] hints, for a summary-type screen (home
 * summary, purpose tab summary, purpose/category header). [request] schedules [read] on the lane behind
 * the hints already queued there, so a burst becomes one read; hints that arrive while it is in flight
 * make exactly one more. At most one in flight plus one pending; never a timer. Lane-confined.
 *
 * @param read runs the re-read on the lane and returns when it ended. It should first wait for a read of
 *   the same data already in flight (it may predate the change, and cancelling it could strand its
 *   loading state), then start its own quiet one.
 */
internal class ChangeReread(private val scope: CoroutineScope, private val read: suspend () -> Unit) {
    private var loop: Job? = null
    private var again = false

    fun request() {
        if (loop?.isActive == true) {
            again = true
            return
        }
        loop = scope.launch {
            do {
                again = false
                read()
            } while (again)
        }
    }

    /** Session change or reset: the scheduled or running re-read is dropped. */
    fun cancel() {
        loop?.cancel()
        loop = null
        again = false
    }
}

/**
 * Waits out the read in flight ([current]). True when, meanwhile, another read took its place (a user refresh):
 * that read started after the change and already sees it, and a quiet re-read now would cancel it (PR #29 review).
 */
internal suspend fun awaitReadInFlight(current: () -> Job?): Boolean {
    val before = current() ?: return false
    before.join()
    val now = current()
    return now != null && now !== before
}
