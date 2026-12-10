package dev.tasty.android.remote.viewer

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.remote.viewer.DocBench.Companion.settle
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
    private fun groundPixels(bench: DocBench): Int {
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
        return pixels.count { isGround(it) }
    }

    private fun isGround(pixel: Int): Boolean =
        abs(Color.red(pixel) - Color.red(GROUND)) <= SLACK &&
            abs(Color.green(pixel) - Color.green(GROUND)) <= SLACK &&
            abs(Color.blue(pixel) - Color.blue(GROUND)) <= SLACK

    @Test
    fun theLostPlaceholderIsDrawnWhereverThePagePlacesIt() {
        val places =
            mapOf(
                "sized" to "<img src=\"lost.png\" style=\"width:300px;height:120px\">",
                "unsized" to "<img src=\"lost.png\">",
                "cover" to "<div style=\"width:300px;height:120px;background:url(lost.png) center/cover\"></div>",
                "repeat" to "<div style=\"width:300px;height:120px;background:url(lost.png) repeat\"></div>",
                "svg" to
                    "<svg width=\"300\" height=\"120\"><image href=\"lost.png\" width=\"300\" height=\"120\"/></svg>",
            )
        for ((name, place) in places) {
            DocBench().use { bench ->
                bench.reply = { resource ->
                    if (resource.path.endsWith("/lost.png")) {
                        DocReply.Body(ByteArrayInputStream(DocPlaceholder.lostImage), DocPlaceholder.MIME)
                    } else {
                        DocBench.smallFile(resource)
                    }
                }
                val text =
                    "<!doctype html><html><body style=\"background:#fff\">$place<img src=\"done.png\"></body></html>"
                bench.showAndWait(DocPage(DocKind.Html, "${Attempts.FOLDER}/$name.html", text))
                val ground = groundPixels(bench)
                bench.say("placeholder-shown", "place" to name, "ground" to ground)
                assertTrue("$name: $ground", ground >= LEAST)
            }
        }
    }

    private companion object {
        val GROUND = Color.rgb(0x31, 0x32, 0x44)
        const val SLACK = 3

        /** Fewer ground pixels than a strip a placeholder cell high would hold is no placeholder. */
        const val LEAST = 2_000
    }
}
