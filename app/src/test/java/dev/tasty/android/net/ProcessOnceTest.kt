package dev.tasty.android.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** The one value of the process, made by the first caller even when that caller is cancelled. */
class ProcessOnceTest {
    @Test
    fun aCancelledFirstCallerStillLeavesTheValue() =
        runBlocking {
            val once = ProcessOnce<String>(Dispatchers.IO)
            val making = CountDownLatch(1)
            val go = CountDownLatch(1)
            val made = AtomicInteger()
            val first =
                launch(Dispatchers.Default) {
                    once.get {
                        made.incrementAndGet()
                        making.countDown()
                        check(go.await(5, TimeUnit.SECONDS))
                        "first"
                    }
                }
            assertTrue(making.await(5, TimeUnit.SECONDS))
            first.cancel()
            go.countDown()
            first.join()
            assertEquals("first", once.current)
            assertEquals(
                "first",
                once.get {
                    made.incrementAndGet()
                    "second"
                },
            )
            assertEquals(1, made.get())
        }

    @Test
    fun aFailedMakeIsNotKept() =
        runBlocking {
            val once = ProcessOnce<String>(Dispatchers.IO)
            val failed =
                try {
                    once.get { throw IOException("for the test") }
                } catch (e: IOException) {
                    e.message
                }
            assertEquals("for the test", failed)
            assertEquals("made", once.get { "made" })
        }
}
