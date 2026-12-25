package dev.tasty.android.ui

import android.app.Instrumentation
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private const val IDLE_WAIT_MS = 2_000L

/**
 * Waits until the main thread has nothing to do, but not for ever, as `waitForIdleSync` does: while a
 * progress bar slides there is always a next frame, and on a slow device it is due before the thread
 * comes to rest. False when it did not come to rest in time.
 */
internal fun Instrumentation.awaitIdle(): Boolean {
    val idle = CountDownLatch(1)
    waitForIdle(idle::countDown)
    return idle.await(IDLE_WAIT_MS, TimeUnit.MILLISECONDS)
}
