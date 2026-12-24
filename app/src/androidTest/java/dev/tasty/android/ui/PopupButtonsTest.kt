package dev.tasty.android.ui

import android.os.Build
import android.view.KeyEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.ui.ScreenShots.shot
import dev.tasty.android.ui.remote.PopupActions
import dev.tasty.android.ui.remote.PopupBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import androidx.compose.material3.Text as MaterialText

/** The buttons of a popup in windows too narrow for them in a row, and with large text. */
@RunWith(AndroidJUnit4::class)
class PopupButtonsTest {
    @get:Rule
    val rule = createComposeRule()

    /** Whether the window on screen is in touch mode, in which a button takes no focus. */
    private lateinit var input: InputModeManager

    private fun show(
        width: Dp,
        height: Dp = 600.dp,
        scale: Float = 1f,
        body: String = "Body",
        labels: List<String> = listOf(SAME, OWN),
    ) = rule.setContent {
        val manager = LocalInputModeManager.current
        SideEffect { input = manager }
        CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale)) {
            Box(Modifier.size(width, height)) {
                PopupFrame("New screen size", onDismiss = {}) {
                    PopupBody { MaterialText(body, color = TastyTokens.textPrimary) }
                    PopupActions(*labels.map { label -> label to {} }.toTypedArray())
                }
            }
        }
    }

    private fun button(label: String) = rule.onNode(hasText(label) and hasClickAction())

    private fun bounds(label: String): DpRect = button(label).getUnclippedBoundsInRoot()

    @Test
    fun buttonsThatFitStandInARow() {
        show(360.dp)
        assertEquals(bounds(SAME).top, bounds(OWN).top)
        assertTrue(bounds(SAME).right < bounds(OWN).left)
        assertEquals(48f, bounds(OWN).height.value, HALF)
    }

    @Test
    fun buttonsThatDoNotFitAreStackedWithTheMainOneOnTop() {
        show(320.dp)
        shot("popup-buttons-stacked")
        assertEquals(8f, (bounds(SAME).top - bounds(OWN).bottom).value, HALF)
        assertEquals(bounds(SAME).width, bounds(OWN).width)
        assertEquals(48f, bounds(OWN).height.value, HALF)
    }

    /**
     * Takes the window out of touch mode. Up to Android 12L a window that is open already does not hear of
     * the new mode, but it leaves touch mode at a navigation key that comes the way of a real one.
     */
    private fun leaveTouchMode() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        rule.waitForIdle()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN)
        }
        rule.waitUntil(WAIT_MS) { input.inputMode == InputMode.Keyboard }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun tabGoesDownTheStack() {
        show(240.dp, labels = listOf("Discard", "Cancel", "Save"))
        leaveTouchMode()
        assertTrue(bounds("Save").bottom < bounds("Cancel").top)
        assertTrue(bounds("Cancel").bottom < bounds("Discard").top)
        button("Save").requestFocus()
        button("Save").assertIsFocused()
        button("Save").performKeyInput { pressKey(Key.Tab) }
        button("Cancel").assertIsFocused()
        button("Cancel").performKeyInput { pressKey(Key.Tab) }
        button("Discard").assertIsFocused()
    }

    @Test
    fun aLabelOfLargeTextWrapsAndIsNotCut() {
        show(240.dp, scale = 2f)
        shot("popup-buttons-large-text")
        assertTrue(bounds(OWN).height > 64.dp)
    }

    @Test
    fun inALowWindowTheBodyScrollsAndTheButtonsStay() {
        show(320.dp, height = 300.dp, body = "A long line of the body. ".repeat(40))
        shot("popup-buttons-low")
        button(OWN).assertIsDisplayed()
        button(SAME).assertIsDisplayed()
        assertTrue(bounds(SAME).bottom <= 284.dp)
    }

    @Test
    fun aRunThatScrollsCutsNoLineAndNoButtonWhereItRests() {
        val labels = listOf("Discard", "Cancel", "Save")
        rule.setContent {
            Box(Modifier.size(240.dp, 260.dp)) {
                PopupFrame("New screen size", onDismiss = {}) {
                    ScrollingWhole { parts ->
                        parts.Words("A line of the body. ".repeat(6), TastyTokens.textPrimary, TastyTokens.fontSizeBody)
                        PopupButtons(
                            labels.map { PopupAction(it, primary = it == "Save") {} },
                            part = { Modifier.part(parts, it) },
                        )
                    }
                }
            }
        }
        // In the merged tree the panel, which takes taps, stands for what is in it.
        val run = rule.onNode(hasScrollAction(), useUnmergedTree = true)

        fun noneIsCut() {
            rule.waitForIdle()
            val view = run.getUnclippedBoundsInRoot()
            for (label in labels) {
                val at = bounds(label)
                val inside = at.top >= view.top - 1.dp && at.bottom <= view.bottom + 1.dp
                assertTrue(
                    "$label $at in $view",
                    inside || at.bottom <= view.top + 1.dp || at.top >= view.bottom - 1.dp,
                )
            }
        }
        noneIsCut()
        shot("popup-whole-start")
        run.performTouchInput { swipeUp(startY = height * 0.7f, endY = height * 0.4f, durationMillis = 400) }
        noneIsCut()
        shot("popup-whole-middle")
        repeat(3) { run.performTouchInput { swipeUp() } }
        noneIsCut()
        shot("popup-whole-end")
        button("Discard").assertIsDisplayed()
    }

    private companion object {
        const val WAIT_MS = 10_000L
        const val SAME = "Same settings"
        const val OWN = "Set up separately"

        /** Less than one pixel of rounding on the devices the tests run on. */
        const val HALF = 0.5f
    }
}
