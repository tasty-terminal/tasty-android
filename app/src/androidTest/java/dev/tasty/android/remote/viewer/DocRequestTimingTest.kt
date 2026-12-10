package dev.tasty.android.remote.viewer

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tasty.android.remote.viewer.Attempts.page
import dev.tasty.android.remote.viewer.DocBench.Companion.settle
import dev.tasty.android.remote.viewer.DocBench.Companion.waitFor
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicInteger

/**
 * When the frame asks the app for a page's resources: in what order, how long after the page was
 * shown and after it finished, on how many threads at once, and which ones only come when the page
 * is scrolled to them. The log (tag [DocBench.TAG], label `timing`) records each request; the
 * report reads it. Every answer takes [DELAY_MS], as a remote read would.
 */
@RunWith(AndroidJUnit4::class)
class DocRequestTimingTest {
    @Test
    fun resourcesOfADocumentAreAskedForAsItLoads() {
        Lookout().use { lookout ->
            DocBench().use { bench ->
                val style = DocBench.asset("timing-style.css")
                val inFlight = AtomicInteger()
                val most = AtomicInteger()
                bench.reply = { resource ->
                    val now = inFlight.incrementAndGet()
                    most.accumulateAndGet(now) { a, b -> maxOf(a, b) }
                    bench.say(
                        "timing-start",
                        "path" to resource.path,
                        "inFlight" to now,
                        "thread" to Thread.currentThread().name,
                    )
                    Thread.sleep(DELAY_MS)
                    inFlight.decrementAndGet()
                    if (resource.path.endsWith("/style.css")) {
                        DocReply.Body(ByteArrayInputStream(style.toByteArray()))
                    } else {
                        DocBench.smallFile(resource)
                    }
                }
                val shownAt = bench.events.size
                val generation = bench.show(page(DocKind.Html, "timing.html", lookout))
                val url = DocAddress.of(generation, "${Attempts.FOLDER}/timing.html").documentUrl
                assertTrue(waitFor { bench.seen<DocEvent.PageFinished>().any { it.url == url } })
                settle(IDLE_MS)
                val beforeScroll = bench.resources.size
                bench.onMain { bench.frame.view.scrollBy(0, SCROLL_PX) }
                settle(IDLE_MS)
                val events = bench.events.drop(shownAt)
                val start = events.first().at
                for (event in events) {
                    val value = event.value
                    val text =
                        when (value) {
                            is DocEvent.Request -> "request ${value.route} ${value.url.substringAfter(".invalid")}"
                            is DocEvent.PageStarted -> "started"
                            is DocEvent.PageFinished -> "finished"
                            else -> value.toString()
                        }
                    bench.say("timing", "t" to event.at - start, "thread" to event.thread, "event" to text)
                }
                bench.say(
                    "timing-summary",
                    "resources" to bench.resources.size,
                    "beforeScroll" to beforeScroll,
                    "mostAtOnce" to most.get(),
                    "delayMs" to DELAY_MS,
                )
                // Every image of the page was asked for once it was in view.
                for (name in listOf(
                    "1.png",
                    "8.png",
                    "background.png",
                    "doc.woff2",
                    "far-eager.png",
                    "far-lazy-3.png",
                )) {
                    assertTrue(name, bench.asked(generation, name) >= 1)
                }
            }
        }
    }

    private companion object {
        const val DELAY_MS = 150L
        const val IDLE_MS = 3_000L
        const val SCROLL_PX = 20_000
    }
}
