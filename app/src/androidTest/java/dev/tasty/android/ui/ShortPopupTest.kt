package dev.tasty.android.ui

import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tasty.android.ui.ScreenShots.shot
import dev.tasty.android.ui.theme.TastyTheme
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** A list popup in areas too short for all of it: what gives way, where its list stands, and when the keyboard closes. */
@RunWith(AndroidJUnit4::class)
class ShortPopupTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val keyboard = KeyboardSetting()

    /** The height the popup gets, which a test changes while it is open. */
    private var free by mutableStateOf(400.dp)

    @Before
    fun showKeyboard() = keyboard.show()

    @After
    fun putBack() = keyboard.putBack()

    private fun open(
        height: Dp,
        items: List<PopupItem>,
        foot: PopupItem.Action? = null,
        typing: Boolean = false,
    ) {
        free = height
        // As the app is, so that the height of the keyboard reaches the popup.
        rule.runOnUiThread { rule.activity.enableEdgeToEdge() }
        rule.setContent {
            TastyTheme(darkTheme = true) {
                Box(Modifier.fillMaxSize().statusBarsPadding(), contentAlignment = Alignment.TopCenter) {
                    if (typing) {
                        val focus = remember { FocusRequester() }
                        BasicTextField("", {}, Modifier.focusRequester(focus))
                        LaunchedEffect(Unit) { focus.requestFocus() }
                    }
                    Box(Modifier.width(360.dp).height(free)) {
                        ListPopup(TITLE, items, onDismiss = {}, note = NOTE, foot = foot)
                    }
                }
            }
        }
        rule.waitForIdle()
    }

    private fun row(
        name: String,
        enabled: Boolean = true,
    ) = PopupItem.Action(name, enabled = enabled) {}

    private fun seesWhole(name: String) = rule.onNodeWithText(name).assertIsDisplayed().assertHeightIsEqualTo(T_ROW)

    private fun sees(name: String): Boolean = runCatching { rule.onNodeWithText(name).assertIsDisplayed() }.isSuccess

    private fun become(height: Dp) {
        free = height
        rule.waitForIdle()
    }

    private fun keyboardUp(): Boolean =
        rule.runOnUiThread {
            ViewCompat
                .getRootWindowInsets(rule.activity.window.decorView)
                ?.isVisible(WindowInsetsCompat.Type.ime()) == true
        }

    @Test
    fun whatStandsOverTheRowsGivesWayAndComesBack() {
        open(400.dp, listOf(row("one"), row("two")))
        assertTrue(sees(NOTE) && sees(TITLE))
        become(140.dp)
        assertTrue(!sees(NOTE) && sees(TITLE))
        seesWhole("one")
        become(100.dp)
        assertTrue(sees(TITLE))
        seesWhole("one")
        become(97.dp)
        assertTrue(!sees(TITLE))
        seesWhole("one")
        shot("short-popup-row")
        become(51.dp)
        seesWhole("one")
        become(400.dp)
        assertTrue(sees(NOTE) && sees(TITLE))
    }

    @Test
    fun aListOpensWhereARowCanBePickedAndEveryRowCanBeReached() {
        open(126.dp, listOf(PopupItem.Heading("group"), row("off", enabled = false), row("one"), row("two")))
        seesWhole("one")
        for ((index, name) in listOf("group", "off", "one", "two").withIndex()) {
            rule.onNode(hasScrollAction()).performScrollToIndex(index)
            // The words of a heading are lower than its row.
            if (index == 0) assertTrue(sees(name)) else seesWhole(name)
        }
    }

    @Test
    fun anotherHeightMovesTheListOnlyWhenNothingInViewCanBePicked() {
        val rows = List(4) { row("row $it") }
        open(400.dp, listOf(row("off", enabled = false)) + rows)
        seesWhole("off")
        // One row is left, and it is the one that cannot be picked.
        become(126.dp)
        seesWhole("row 0")
        rule.onNode(hasScrollAction()).performScrollToIndex(0)
        rule.waitForIdle()
        // The height is the same: the user put it there.
        seesWhole("off")
        rule.onNode(hasScrollAction()).performScrollToIndex(3)
        become(97.dp)
        seesWhole("row 2")
        become(178.dp)
        seesWhole("row 2")
    }

    /** Scrolls to the top item, [first], which cannot be picked, and changes the height while one row fits all the time. */
    private fun comesBackFrom(first: PopupItem) {
        open(126.dp, listOf(first) + List(3) { row("row $it") })
        seesWhole("row 0")
        for ((from, to) in listOf(126.dp to 97.dp, 97.dp to 126.dp)) {
            rule.onNode(hasScrollAction()).performScrollToIndex(0)
            rule.waitForIdle()
            assertTrue("at $from nothing can be picked", sees(FIRST) && !sees("row 0"))
            become(to)
            seesWhole("row 0")
        }
        // A row in view that can be picked stays there.
        rule.onNode(hasScrollAction()).performScrollToIndex(2)
        become(97.dp)
        seesWhole("row 1")
    }

    @Test
    fun anotherHeightWithAsManyRowsMovesAListThatShowsOnlyADisabledRow() = comesBackFrom(row(FIRST, enabled = false))

    @Test
    fun anotherHeightWithAsManyRowsMovesAListThatShowsOnlyAHeading() = comesBackFrom(PopupItem.Heading(FIRST))

    private fun closesUnder(
        least: Dp,
        foot: PopupItem.Action?,
    ) {
        open(400.dp, listOf(row("one"), row("two")), foot, typing = true)
        rule.waitUntil(WAIT_MS) { keyboardUp() }
        // Half a dp to each side: the border and the row take whole pixels.
        become(least + 0.5.dp)
        Thread.sleep(REST_MS)
        assertTrue("the keyboard stays at $least", keyboardUp())
        seesWhole("one")
        if (foot != null) seesWhole(foot.label)
        become(least - 0.5.dp)
        rule.waitUntil(WAIT_MS) { !keyboardUp() }
        become(400.dp)
        Thread.sleep(REST_MS)
        assertTrue("the keyboard does not open again", !keyboardUp())
    }

    @Test
    fun theKeyboardClosesUnderFiftyDp() = closesUnder(50.dp, foot = null)

    @Test
    fun theKeyboardClosesUnderNinetyEightDpWithARowUnderTheList() = closesUnder(98.dp, foot = row("new"))

    private companion object {
        const val TITLE = "Title"
        const val FIRST = "first"
        const val NOTE = "A description of the menu"
        val T_ROW = 48.dp
        const val WAIT_MS = 10_000L

        /** Longer than the keyboard takes to come in or go. */
        const val REST_MS = 1_500L
    }
}
