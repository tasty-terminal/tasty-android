package dev.tasty.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Where a scroll with places to rest ends, also when an end of it is none, and that it ends at all. */
@RunWith(AndroidJUnit4::class)
class RestingFlingTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val scroll = ScrollState(0)

    /**
     * How often the places were asked for. After [MOST_ASKED] there are none any more, so that a
     * scroll that begins again and again ends, and the test with it: such a one holds the main
     * thread, which no time limit of a test gets back.
     */
    private var asked = 0

    /** Where the scroll was, one after the other, and how often the places had been asked for by then. */
    private val passed = mutableListOf<Pair<Int, Int>>()

    private fun show(vararg rests: Int) {
        rule.setContent {
            val fling = rememberRestingFling(scroll) { rests.toList().takeIf { asked++ < MOST_ASKED } }
            LaunchedEffect(Unit) { snapshotFlow { scroll.value }.collect { passed += it to asked } }
            Box(
                Modifier
                    .testTag(RUN)
                    .width(200.dp)
                    .height(200.dp)
                    .verticalScroll(scroll, flingBehavior = fling),
            ) { Box(Modifier.width(200.dp).height(600.dp)) }
        }
        rule.waitForIdle()
        assertEquals("it opens where it is", 0, scroll.value)
        assertEquals(0, asked)
    }

    /** Moves a finger by [by] pixels, up the run when it is more than 0, and holds it still before it goes. */
    private fun TouchInjectionScope.finger(by: Float) {
        down(Offset(centerX, if (by > 0) top + 1f else bottom - 1f))
        repeat(STEPS) { moveBy(Offset(0f, by / STEPS)) }
        advanceEventTime(STILL_MS)
        up()
    }

    private fun drag(by: Float) = rule.onNodeWithTag(RUN).performTouchInput { finger(by) }

    /** It ended, at [at], and nothing begins again. */
    private fun assertRestsAt(at: Int) {
        rule.waitForIdle()
        val asked = asked
        assertTrue("asked $asked times", asked < MOST_ASKED)
        assertEquals(at, scroll.value)
        rule.mainClock.advanceTimeBy(LATER_MS)
        rule.waitForIdle()
        assertEquals("it stays", at, scroll.value)
        assertEquals("nothing begins again", asked, this.asked)
    }

    @Test
    fun aDragAgainstAnEndGoesBackToThePlaceNextToIt() {
        show(REST, FAR)
        repeat(2) {
            drag(300f)
            assertRestsAt(REST)
        }
    }

    @Test
    fun aPlaceThatIsOutOfReachIsNotTriedAgain() {
        show(OUT)
        drag(-60f)
        rule.waitForIdle()
        assertRestsAt(scroll.maxValue)
    }

    @Test
    fun aFingerThatComesMeanwhileWins() {
        show(REST, FAR)
        // Both in one go: a stretched end is drawn again and again, so with the clock held the screen is
        // never idle, which a second go would wait for.
        rule.onNodeWithTag(RUN).performTouchInput {
            finger(120f)
            advanceEventTime(MEANWHILE_MS)
            finger(-500f)
        }
        assertRestsAt(FAR)
        // The fling asks first. What moves after the second time is the way back from the end.
        val back = passed.filter { it.second == 2 }.map { it.first }
        assertTrue("it was on its way back: $passed", back.any { it in 1 until REST })
        assertFalse("it was not there yet: $passed", REST in back)
    }

    private companion object {
        const val RUN = "run"
        const val REST = 16
        const val FAR = 240
        const val OUT = 100_000
        const val STEPS = 8
        const val STILL_MS = 400L
        const val MEANWHILE_MS = 600L
        const val LATER_MS = 1_000L
        const val MOST_ASKED = 200
    }
}
