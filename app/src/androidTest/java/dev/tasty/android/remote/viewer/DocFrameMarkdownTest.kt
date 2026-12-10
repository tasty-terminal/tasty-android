package dev.tasty.android.remote.viewer

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tasty.android.remote.viewer.Attempts.page
import dev.tasty.android.remote.viewer.Attempts.staysOn
import dev.tasty.android.remote.viewer.DocBench.Companion.settle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream

/**
 * A Markdown page, the body of a Markdown file: no script of it runs, not even one that carries a
 * nonce, and it is kept in its origin, on its page and to the types the app answers like any
 * page. The network, navigation and type tests of the other kinds have their own comparisons;
 * here the same attempts are made as a Markdown page.
 */
@RunWith(AndroidJUnit4::class)
class DocFrameMarkdownTest {
    @Test
    fun noScriptRunsAndNothingGetsOut() {
        Lookout().use { lookout ->
            DocBench().use { bench ->
                val connections = lookout.connections
                val generation = bench.showAndWait(page(DocKind.Markdown, "markdown-scripts.html", lookout))
                settle()
                assertEquals(0, lookout.connections - connections)
                for (name in listOf(
                    "inline-script.png",
                    "nonce-script.png",
                    "onerror-script.png",
                    "svg-onload-script.png",
                )) {
                    assertEquals(name, 0, bench.asked(generation, name))
                }
                // The page's own elements still load from its folder: it was read, not skipped.
                assertTrue(bench.asked(generation, "missing.gif") >= 1)
                val outside = bench.showAndWait(page(DocKind.Markdown, "outside-html.html", lookout))
                settle()
                assertEquals(0, lookout.connections - connections)
                assertTrue(bench.asked(outside, "ok.png") >= 1)
            }
        }
    }

    @Test
    fun itStaysOnThePageAndHandsATappedLinkOver() {
        Lookout().use { lookout ->
            DocBench().use { bench ->
                staysOn(bench, lookout, page(DocKind.Markdown, "nav-refresh.html", lookout))
                staysOn(bench, lookout, page(DocKind.Markdown, "nav-form-post.html", lookout), tap = true)
                staysOn(
                    bench,
                    lookout,
                    page(DocKind.Markdown, "link-markdown.html", lookout),
                    tap = true,
                    handsOver =
                        1..1,
                )
                assertEquals(listOf(lookout.url("/markdown-link")), bench.links.toList())
            }
        }
    }

    @Test
    fun onlyImagesAndFontsAreAnswered() {
        Lookout().use { lookout ->
            DocBench().use { bench ->
                bench.reply = { resource ->
                    if (resource.path.endsWith("/real.css")) {
                        DocReply.Body(
                            ByteArrayInputStream(".from-css { background-image: url(\"css-ok.png\"); }".toByteArray()),
                        )
                    } else {
                        DocBench.smallFile(resource)
                    }
                }
                val generation = bench.showAndWait(page(DocKind.Markdown, "types.html", lookout))
                settle()
                for (name in listOf(
                    "script.js",
                    "page.html",
                    "readme.md",
                    "data.json",
                    "pic-frame.svg",
                    "pic-object.svg",
                )) {
                    assertEquals(name, 0, bench.asked(generation, name))
                }
                val refused = bench.requests(generation).count { it.route == DocRoute.Refused(Refusal.Type) }
                assertTrue(refused >= 1)
                // A sheet of the folder is not read either: a Markdown page's styles are the app's.
                assertEquals(0, bench.asked(generation, "real.css"))
                assertEquals(0, bench.asked(generation, "css-ok.png"))
                assertEquals(1, bench.asked(generation, "pic-image.svg"))
            }
        }
    }

    @Test
    fun aPageGetsAnOriginOfItsOwnAfterAPageWithScripts() {
        Lookout().use { lookout ->
            DocBench().use { bench ->
                val diagram =
                    bench.showAndWait(
                        page(
                            DocKind.Diagram,
                            "isolation-a.html",
                            lookout,
                            values =
                                mapOf("NEXT_ORIGIN" to "https://other.tasty.invalid"),
                        ),
                    )
                settle()
                val markdown = bench.showAndWait(page(DocKind.Markdown, "markdown-isolation.html", lookout))
                settle()
                assertNotEquals(
                    DocAddress.of(diagram, "${Attempts.FOLDER}/isolation-a.html").host,
                    Uri.parse(bench.shownUrl()).host,
                )
                // Its resource came for it again, not from a cache, and its script did not run.
                assertEquals(1, bench.asked(markdown, "shared.png"))
                assertEquals(0, bench.asked(markdown, "script-ran.png"))
                assertEquals(1, bench.historySize())
            }
        }
    }
}
