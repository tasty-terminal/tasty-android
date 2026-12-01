package dev.tasty.android.net

/**
 * Waits until this thread is parked or has ended, by its state, not by time; true when it is
 * parked. A thread that is parked waits on a lock, a condition or a latch, so a test that saw it
 * start the call under test knows it reached a wait point inside it.
 */
internal fun Thread.parks(): Boolean {
    while (true) {
        when (state) {
            Thread.State.WAITING, Thread.State.TIMED_WAITING, Thread.State.BLOCKED -> return true
            Thread.State.TERMINATED -> return false
            else -> Thread.yield()
        }
    }
}
