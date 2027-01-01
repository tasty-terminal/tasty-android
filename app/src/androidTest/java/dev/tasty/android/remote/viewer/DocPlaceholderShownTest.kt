package dev.tasty.android.remote.viewer

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.remote.viewer.DocBench.Companion.settle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import kotlin.math.abs

/**
 * The placeholder of a lost image is drawn wherever an HTML page places it: an `img` with a size
 * and without one, a background covered and repeated, an SVG image. Each place is looked for on
 * the screen by the placeholder's ground.
 */
@RunWith(AndroidJUnit4::class)
class DocPlaceholderShownTest {
    private fun measure(
        name: String,
        place: String,
    ): Rect =
        DocBench().use { bench ->
            bench.reply = { resource ->
                if (resource.path.endsWith("/lost.png")) {
                    DocReply.Body(ByteArrayInputStream(DocPlaceholder.lostImage), DocPlaceholder.MIME)
                } else {
                    DocBench.smallFile(resource)
                }
            }
            val text = """<!doctype html><html><body style="background:#fff">$place<img src="done.png"></body></html>"""
            bench.showAndWait(DocPage(DocKind.Html, "${Attempts.FOLDER}/$name.html", text))
            groundBounds(bench, name)
        }

    private fun groundBounds(
        bench: DocBench,
        name: String,
    ): Rect {
        settle()
        val screen =
            InstrumentationRegistry
                .getInstrumentation()
                .uiAutomation
                .takeScreenshot()
                .copy(Bitmap.Config.ARGB_8888, false)
        val pixels = IntArray(screen.width * screen.height)
        screen.getPixels(pixels, 0, screen.width, 0, 0, screen.width, screen.height)
        bench.say("placeholder-shown", "screen" to "${screen.width}x${screen.height}")
        val bounds = Rect()
        var count = 0
        for (index in pixels.indices) {
            if (!isGround(pixels[index])) continue
            val x = index % screen.width
            val y = index / screen.width
            bounds.union(x, y, x + 1, y + 1)
            count++
        }
        bench.say("placeholder-shown", "place" to name, "ground" to count, "bounds" to bounds)
        assertTrue("$name: $count", count >= LEAST)
        return bounds
    }

    private fun isGround(pixel: Int): Boolean =
        abs(Color.red(pixel) - Color.red(GROUND)) <= SLACK &&
            abs(Color.green(pixel) - Color.green(GROUND)) <= SLACK &&
            abs(Color.blue(pixel) - Color.blue(GROUND)) <= SLACK

    @Test
    fun theLostPlaceholderIsDrawnWhereverThePagePlacesIt() {
        val places =
            mapOf(
                "cover" to "<div style=\"width:300px;height:120px;background:url(lost.png) center/cover\"></div>",
                "repeat" to "<div style=\"width:300px;height:120px;background:url(lost.png) repeat\"></div>",
                "svg" to
                    "<svg width=\"300\" height=\"120\"><image href=\"lost.png\" width=\"300\" height=\"120\"/></svg>",
            )
        for ((name, place) in places) measure(name, place)
    }

    @Test
    fun anUnsizedImageUsesTheWebViewDefaultOf300By150() {
        val sized = measure("sized", """<img src="lost.png" style="width:300px;height:120px">""")
        val unsized = measure("unsized", """<img src="lost.png">""")
        // Both pages use the same scale, which depends on the WebView's viewport.
        assertEquals(sized.width().toDouble(), unsized.width().toDouble(), PIXEL_SLACK)
        assertEquals(sized.width() * 0.4, sized.height().toDouble(), PIXEL_SLACK)
        assertEquals(unsized.width() * 0.5, unsized.height().toDouble(), PIXEL_SLACK)
    }

    private companion object {
        const val PIXEL_SLACK = 3.0
        val GROUND = Color.rgb(0x31, 0x32, 0x44)
        const val SLACK = 3

        /** Fewer ground pixels than a strip a placeholder cell high would hold is no placeholder. */
        const val LEAST = 2_000
    }
}
