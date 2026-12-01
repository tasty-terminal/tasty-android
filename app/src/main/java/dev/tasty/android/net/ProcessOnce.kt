package dev.tasty.android.net

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext

/**
 * One value of the process, made by the first caller of [get] on [context]. The making and the
 * publication of the value run without cancellation: a first caller cancelled meanwhile still
 * leaves the value, and what [get]'s block published with it, for the next caller. A block that
 * throws leaves nothing, so the next caller tries again.
 */
internal class ProcessOnce<T : Any>(
    private val context: CoroutineContext,
) {
    private val lock = Mutex()

    /** The value once made; null before. */
    @Volatile var current: T? = null
        private set

    /** The value, made by [make] when there is none yet; callers meanwhile wait for it. */
    suspend fun get(make: () -> T): T {
        current?.let { return it }
        return lock.withLock {
            current ?: withContext(context + NonCancellable) { make().also { current = it } }
        }
    }
}
