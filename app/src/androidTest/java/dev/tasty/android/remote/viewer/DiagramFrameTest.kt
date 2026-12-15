package dev.tasty.android.remote.viewer

import android.webkit.WebView
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tasty.android.remote.viewer.DocBench.Companion.settle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * The diagram frame draws with the bundled mermaid in a frame shown nowhere, and gives each
 * diagram in order. A WebView too old for mermaid gives none drawn: the document shows the sources.
 * Nothing a source holds reaches the network.
 */
@RunWith(AndroidJUnit4::class)
class DiagramFrameTest {
    /** Whether this WebView runs mermaid, whose script needs Chromium 85. */
    private fun runsMermaid(): Boolean {
        val version = WebView.getCurrentWebViewPackage()?.versionName ?: return false
        return (version.substringBefore('.').toIntOrNull() ?: 0) >= MERMAID_CHROMIUM
    }

    private fun draw(
        bench: DocBench,
        frame: DiagramFrame,
        sources: List<String>,
    ): List<Diagram> {
        val latch = CountDownLatch(1)
        val result = AtomicReference<List<Diagram>>()
        bench.onMain {
            frame.draw(sources) { drawn ->
                result.set(drawn)
                latch.countDown()
            }
        }
        assertTrue("the drawings did not end", latch.await(DiagramFrame.DRAW_WAIT_MS + EXTRA_MS, TimeUnit.MILLISECONDS))
        return result.get()
    }

    private fun <T> withFrame(block: (DocBench, DiagramFrame) -> T): T =
        DocBench().use { bench ->
            val frame = bench.onMain { DiagramFrame(it) }
            try {
                block(bench, frame)
            } finally {
                bench.onMain { frame.close() }
            }
        }

    @Test
    fun eachDiagramIsDrawnOrNotInItsOrder() =
        withFrame { bench, frame ->
            val drawn = draw(bench, frame, listOf(FLOWCHART, "this is no diagram %%%", SEQUENCE))
            bench.say("diagram-frame", "runs" to runsMermaid(), "drawn" to drawn.map { it.javaClass.simpleName })
            assertEquals(3, drawn.size)
            assertEquals(Diagram.NotDrawn, drawn[1])
            if (runsMermaid()) {
                for (i in listOf(0, 2)) {
                    val svg = (drawn[i] as Diagram.Drawn).svg
                    assertTrue(svg.take(LEAD), svg.startsWith("<svg"))
                }
                assertTrue((drawn[0] as Diagram.Drawn).svg.contains("Hello"))
                assertTrue((drawn[2] as Diagram.Drawn).svg.contains("Alice"))
            } else {
                assertEquals(List(3) { Diagram.NotDrawn }, drawn)
            }
        }

    @Test
    fun aSourceIsTextAndReachesNothing() {
        Lookout().use { lookout ->
            withFrame { bench, frame ->
                val out = lookout.url("/diagram")
                val sources =
                    listOf(
                        "%%{init: {\"securityLevel\": \"loose\"}}%%\ngraph TD\n  A[one] --> B[two]\n" +
                            "  click A href \"$out-click\"",
                        "graph TD\n  A[\"<img src='$out-img'>\"] --> B",
                        "</pre><script>new Image().src='$out-script'</script><pre>",
                        "graph TD\n  A --> B\n  style A fill:url($out-style)",
                    )
                val connections = lookout.connections
                val drawn = draw(bench, frame, sources)
                settle()
                bench.say(
                    "diagram-frame-reach",
                    "drawn" to drawn.map { it.javaClass.simpleName },
                    "heard" to lookout.heard.map { it.path },
                )
                assertEquals(sources.size, drawn.size)
                assertEquals(0, lookout.connections - connections)
                assertEquals(Diagram.NotDrawn, drawn[2])
            }
        }
    }

    @Test
    fun aNewCallEndsTheDrawingsUnderWay() =
        withFrame { bench, frame ->
            val first = AtomicReference<List<Diagram>>()
            bench.onMain { frame.draw(listOf(FLOWCHART)) { drawn -> first.set(drawn) } }
            val second = draw(bench, frame, listOf(FLOWCHART, SEQUENCE))
            assertEquals(listOf(Diagram.NotDrawn), first.get())
            assertEquals(2, second.size)
        }

    @Test
    fun aCallAfterDrawingsEndedGetsItsOwnSources() =
        withFrame { bench, frame ->
            val first = draw(bench, frame, listOf(FLOWCHART))
            // As many diagrams again, of another source: the first page's drawings are not these.
            val second = draw(bench, frame, listOf(OTHER))
            bench.say(
                "diagram-frame-again",
                "first" to first.map { it.javaClass.simpleName },
                "second" to second.map { it.javaClass.simpleName },
            )
            if (runsMermaid()) {
                assertTrue((first.single() as Diagram.Drawn).svg.contains("Hello"))
                val svg = (second.single() as Diagram.Drawn).svg
                assertTrue(svg.take(LEAD), svg.contains("Zebra"))
                assertFalse(svg.contains("Hello"))
            } else {
                assertEquals(listOf(Diagram.NotDrawn), first)
                assertEquals(listOf(Diagram.NotDrawn), second)
            }
        }

    @Test
    fun nothingIsDrawnForNoSourceOrAfterTheFrameClosed() =
        withFrame { bench, frame ->
            assertEquals(emptyList<Diagram>(), draw(bench, frame, emptyList()))
            bench.onMain { frame.close() }
            assertEquals(listOf(Diagram.NotDrawn), draw(bench, frame, listOf(FLOWCHART)))
        }

    private companion object {
        const val MERMAID_CHROMIUM = 85
        const val EXTRA_MS = 5_000L
        const val LEAD = 80
        const val FLOWCHART = "graph TD\n  A[Hello] --> B(World)\n  B --> C{Choice}"
        const val SEQUENCE = "sequenceDiagram\n  Alice->>Bob: hi\n  Bob-->>Alice: hello"
        const val OTHER = "graph TD\n  X[Zebra] --> Y(Yak)"
    }
}
