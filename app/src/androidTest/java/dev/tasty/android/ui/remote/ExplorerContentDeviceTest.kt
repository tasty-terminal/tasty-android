package dev.tasty.android.ui.remote

import android.graphics.Bitmap
import android.graphics.Color
import android.util.Log
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.remote.files.RemoteEntry
import dev.tasty.android.ui.ScreenShots.shot
import dev.tasty.android.ui.theme.TastyTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.tasty_net.SftpFileKindRecord

/** Explorer's page and the image viewer drawn from made-up states, with no connection. */
@RunWith(AndroidJUnit4::class)
class ExplorerContentDeviceTest {
    @get:Rule
    val rule = createComposeRule()

    private val place = FeedbackPlace("build-box", 10) { FeedbackAction.TryAgain }

    /**
     * Two names that were not UTF-8 can come as the same text, so two rows have the same path; the
     * listing shows both.
     */
    @Test
    fun twoRowsOfTheSameNameAreBothShown() {
        val name = "caf�.txt"
        val entry = RemoteEntry(name, "/home/dev/$name", SftpFileKindRecord.FILE, 12u, null, 0x1A4u, null)
        val listing = ExplorerBody.Listing(listOf(ShownEntry(entry), ShownEntry(entry)))
        val state = ExplorerState(history = listOf("/home/dev"), opens = 1, body = listing)
        rule.setContent {
            TastyTheme(darkTheme = true) {
                ExplorerContent("build-box", state, place, false, {}, {}, {}, {}, {}, {})
            }
        }
        rule.onAllNodesWithText(name).assertCountEquals(2)
    }

    /** An image zoomed past its area is cut at the area's edges: the title row stays as it is. */
    @Test
    fun aZoomedImageStaysInItsArea() {
        val bitmap = Bitmap.createBitmap(640, 400, Bitmap.Config.ARGB_8888).apply { eraseColor(IMAGE_COLOR) }
        val file = ViewerFile("/home/dev/photo.png", "photo.png", 2048u)
        val state = ImageViewerState(ImageBody.Shown(ShownImage(bitmap, 640, 400)))
        rule.setContent {
            TastyTheme(darkTheme = true) { ImageViewerContent(file, state, place, false, {}, {}) }
        }
        // Two fingers apart in steps, each drawn before the next, as a hand moves them.
        val root = rule.onRoot()
        root.performTouchInput {
            down(0, center - Offset(PINCH_STEP, 0f))
            down(1, center + Offset(PINCH_STEP, 0f))
        }
        repeat(PINCH_STEPS) {
            root.performTouchInput {
                updatePointerBy(0, Offset(-PINCH_STEP, 0f))
                updatePointerBy(1, Offset(PINCH_STEP, 0f))
                move()
            }
            rule.waitForIdle()
        }
        root.performTouchInput {
            up(0)
            up(1)
        }
        rule.waitForIdle()
        rule.onNodeWithText("800%").assertExists()
        shot("viewer-zoomed")
        // The title's own text, not the node it is merged into.
        val title = rule.onNodeWithText("photo.png", useUnmergedTree = true).fetchSemanticsNode().boundsInWindow
        val screen = checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        assertTrue(title.toString(), title.bottom < screen.height / 4)
        // The title row past its name, where an image drawn over it would show; the image below it.
        val x = screen.width * 3 / 5
        val rowY = title.center.y.toInt()
        val imageY = screen.height / 2
        Log.i(TAG, "zoomed screen=${screen.width}x${screen.height} title=$title x=$x")
        assertEquals(IMAGE_COLOR, screen.getPixel(x, imageY))
        assertNotEquals(IMAGE_COLOR, screen.getPixel(x, rowY))
        assertNotEquals(IMAGE_COLOR, screen.getPixel(x, title.top.toInt()))
    }

    private companion object {
        const val TAG = "ExplorerContent"
        val IMAGE_COLOR = Color.rgb(255, 0, 255)
        const val PINCH_STEP = 24f
        const val PINCH_STEPS = 20
    }
}
