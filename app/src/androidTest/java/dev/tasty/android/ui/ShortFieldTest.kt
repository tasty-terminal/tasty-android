package dev.tasty.android.ui

import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tasty.android.net.SshQuestion
import dev.tasty.android.ui.ScreenShots.shot
import dev.tasty.android.ui.remote.RoundPopup
import dev.tasty.android.ui.remote.SecretPopup
import dev.tasty.android.ui.theme.TastyTheme
import io.github.tasty_terminal.tasty.R
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The popups with a field in areas too short for all of them: the field and the words under it stay
 * in view, the rest is reached by scrolling, and the keyboard's action key is the confirming button.
 */
@RunWith(AndroidJUnit4::class)
class ShortFieldTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val keyboard = KeyboardSetting()

    /** The height the popup gets, which a test changes while it is open. */
    private var free by mutableStateOf(400.dp)

    /** What the popup handed on, in turn. */
    private val given = mutableListOf<String>()
    private var dismissed = 0

    @Before
    fun showKeyboard() = keyboard.show()

    @After
    fun putBack() = keyboard.putBack()

    private fun open(
        height: Dp,
        popup: @Composable () -> Unit,
    ) {
        free = height
        rule.runOnUiThread { rule.activity.enableEdgeToEdge() }
        rule.setContent {
            TastyTheme(darkTheme = true) {
                Box(Modifier.fillMaxSize().statusBarsPadding(), contentAlignment = Alignment.TopCenter) {
                    Box(Modifier.width(400.dp).height(free).testTag(AREA)) { popup() }
                }
            }
        }
        rule.waitForIdle()
    }

    private fun openName(
        height: Dp,
        reason: String = REASON,
        blankConfirms: Boolean = false,
    ) = open(height) {
        InputPopup(
            title = TITLE,
            initial = "build",
            placeholder = "Name",
            confirmLabel = OK,
            cancelLabel = CANCEL,
            onConfirm = { given += it },
            onDismiss = { dismissed++ },
            refusal = { if (it.startsWith(BAD)) reason else null },
            blankConfirms = blankConfirms,
        )
    }

    private fun become(height: Dp) {
        free = height
        rule.waitForIdle()
    }

    /** A height given in pixels, as a phone leaves it over its keyboard. */
    private val Int.px: Dp get() = (this / rule.density.density).dp

    private fun field(index: Int = 0) = rule.onAllNodes(hasSetTextAction())[index]

    private fun words(text: String) = rule.onNode(hasText(text), useUnmergedTree = true)

    private fun button(label: String) = rule.onNode(hasText(label) and hasClickAction())

    private val run get() = rule.onNode(hasScrollAction() and !hasSetTextAction(), useUnmergedTree = true)

    /** Whether all of it, no lower than [least], is in view in the area and in the part that scrolls. */
    private fun SemanticsNodeInteraction.isWhole(least: Dp = ROW): Boolean {
        val at = runCatching { getUnclippedBoundsInRoot() }.getOrNull() ?: return false
        return at.height >= least - HALF && at.isIn(rule.onNodeWithTag(AREA).getUnclippedBoundsInRoot()) &&
            at.isIn(inView())
    }

    /** The part of the popup that scrolls, or the whole area when nothing does. */
    private fun inView(): DpRect =
        runCatching { run.getUnclippedBoundsInRoot() }
            .getOrElse { rule.onNodeWithTag(AREA).getUnclippedBoundsInRoot() }

    private fun DpRect.isIn(all: DpRect) = top >= all.top - HALF && bottom <= all.bottom + HALF

    private fun hasTitle(): Boolean = runCatching { words(TITLE).isDisplayedWhole() }.getOrDefault(false)

    private fun SemanticsNodeInteraction.isDisplayedWhole(): Boolean =
        fetchSemanticsNode().layoutInfo.isPlaced &&
            getUnclippedBoundsInRoot().isIn(rule.onNodeWithTag(AREA).getUnclippedBoundsInRoot())

    /** Drags what scrolls by [by], down the run when it is more than 0, and lets it go at rest. */
    private fun drag(by: Dp) {
        run.performTouchInput {
            // From a side, beside the field and the buttons.
            down(Offset(2f, if (by > 0.dp) height - 2f else 2f))
            val slop = viewConfiguration.touchSlop
            val all = by.toPx() + if (by > 0.dp) slop else -slop
            repeat(STEPS) { moveBy(Offset(0f, -all / STEPS)) }
            advanceEventTime(STILL_MS)
            up()
        }
        rule.waitForIdle()
    }

    private fun reach(
        what: SemanticsNodeInteraction,
        least: Dp = ROW,
        by: Dp = ROW,
    ) {
        var drags = 0
        while (!what.isWhole(least)) {
            assertTrue("it is not reached", drags++ < MOST_DRAGS)
            drag(by)
        }
    }

    private fun keyboardUp(): Boolean =
        rule.runOnUiThread {
            ViewCompat
                .getRootWindowInsets(rule.activity.window.decorView)
                ?.isVisible(WindowInsetsCompat.Type.ime()) == true
        }

    @Test
    fun thePartsGiveWayInTurnAndComeBack() {
        openName(400.dp)
        assertTrue(hasTitle())
        for ((height, title) in listOf(
            180.dp to true,
            160.dp to true,
            156.dp to false,
            122.dp to false,
            111.dp to false,
        )) {
            become(height)
            assertEquals("the title at $height", title, hasTitle())
            assertTrue("the field at $height", field().isWhole())
            assertTrue("the buttons at $height", button(OK).isWhole() && button(CANCEL).isWhole())
        }
        become(400.dp)
        assertTrue(hasTitle())
    }

    @Test
    fun aPhoneOnItsSideHasTheFieldAndBothButtons() {
        openName(320.px)
        for (height in listOf(320, 330)) {
            become(height.px)
            assertTrue("the field in $height", field().isWhole())
            assertTrue("the buttons in $height", button(OK).isWhole() && button(CANCEL).isWhole())
            shot("field-short-$height")
        }
    }

    @Test
    fun aPhoneOnItsSideHasTheReasonUnderTheField() {
        openName(400.dp)
        for (height in listOf(320, 330)) {
            become(height.px)
            field().performTextReplacement("good")
            field().performTextReplacement(BAD)
            rule.waitForIdle()
            shot("field-short-$height-reason")
            assertTrue("the field in $height", field().isWhole())
            assertTrue("the reason in $height", words(REASON).isWhole(LINE))
            reach(button(OK))
            shot("field-short-$height-reason-end")
            reach(button(CANCEL))
            // The action key brings the reason back.
            button(OK).assertIsNotEnabled()
            field().performImeAction()
            rule.waitForIdle()
            assertTrue("the reason again in $height", field().isWhole() && words(REASON).isWhole(LINE))
        }
        assertEquals(emptyList<String>(), given)
    }

    @Test
    fun theLeastHeights() {
        openName(400.dp)
        val dense = rule.density.density == DENSE
        become(if (dense) 291.px else 111.dp)
        assertTrue(field().isWhole() && button(OK).isWhole() && button(CANCEL).isWhole())
        // The first to go out of view is the room under the buttons, then the buttons do as a whole.
        become(if (dense) 290.px else 109.dp)
        assertTrue(field().isWhole() && button(OK).isWhole())
        become(if (dense) 278.px else 104.dp)
        assertTrue(field().isWhole() && !button(OK).isWhole())
        become(if (dense) 132.px else 51.dp)
        assertTrue(field().isWhole())
        reach(button(OK))
        for (height in SPECIMENS) {
            become(height.dp)
            shot("field-short-dp$height")
        }
    }

    @Test
    fun aReasonLongerThanTheRoomStartsUnderAWholeField() {
        val long = List(30) { "word$it" }.joinToString(" ")
        openName(400.dp, reason = long)
        field().performTextReplacement(BAD)
        become(122.dp)
        shot("field-short-long-reason")
        assertTrue(field().isWhole())
        val top = words(long).getUnclippedBoundsInRoot().top
        assertTrue("some of it is in view", top < inView().bottom - 10.dp)
        reach(button(OK))
        // The user stays there when the height changes, and typing brings the field back.
        become(124.dp)
        assertTrue(button(OK).isWhole())
        field().performTextInput("more")
        rule.waitForIdle()
        assertTrue(field().isWhole())
    }

    @Test
    fun theFieldKeepsItsFocusTextAndSelection() {
        openName(400.dp)
        field().performTextReplacement("another name")
        field().performTextInputSelection(TextRange(2, 6))
        for (height in listOf(180.dp, 122.dp, 100.dp, 51.dp, 122.dp, 400.dp)) {
            become(height)
            field().assertIsFocused()
            val now = field().fetchSemanticsNode().config
            assertEquals("another name", now[SemanticsProperties.EditableText].text)
            assertEquals(TextRange(2, 6), now[SemanticsProperties.TextSelectionRange])
        }
    }

    @Test
    fun theActionKeyDoesNothingWhileTheButtonIsOff() {
        openName(122.dp)
        rule.waitUntil(WAIT_MS) { keyboardUp() }
        for (text in listOf(BAD, "")) {
            field().performTextReplacement(text)
            button(OK).assertIsNotEnabled()
            field().performImeAction()
            Thread.sleep(REST_MS)
            assertTrue("the keyboard stays", keyboardUp())
            field().assertIsFocused()
            assertEquals(emptyList<String>() to 0, given to dismissed)
        }
        field().performTextReplacement("fine")
        field().performImeAction()
        rule.waitForIdle()
        assertEquals(listOf("fine") to 1, given to dismissed)
    }

    @Test
    fun theActionKeyConfirmsAnEmptyFieldWhereTheButtonDoes() {
        openName(122.dp, blankConfirms = true)
        field().performTextReplacement("")
        field().performImeAction()
        rule.waitForIdle()
        assertEquals(listOf(""), given)
    }

    @Test
    fun aPasswordHasItsFieldWholeUnderItsWords() {
        val line = "Password for me@build.example.org"
        open(400.dp) {
            SecretPopup(TITLE, listOf(line), OK, onAnswer = { given += String(it) }, onDismiss = { dismissed++ })
        }
        assertTrue(hasTitle())
        for (height in listOf(330, 320, 291, 200, 132)) {
            become(height.px)
            shot("secret-short-$height")
            assertTrue("the field in $height", field().isWhole())
            val at = words(line).getUnclippedBoundsInRoot()
            val top = inView().top
            assertTrue("the line in $height", at.top >= top - HALF || at.bottom <= top + HALF)
        }
        reach(button(OK))
        // An empty answer is one too.
        field().performImeAction()
        rule.waitForIdle()
        assertEquals(listOf(""), given)
    }

    @Test
    fun theActionKeyGoesThroughTheFieldsOfASignIn() {
        val prompts = List(3) { SshQuestion.KeyboardInteractive.Line("Prompt $it", true) }
        open(320.px) {
            RoundPopup(
                SshQuestion.KeyboardInteractive("Sign-in", "Answer all of them.", prompts),
                onAnswer = { all -> given += all.map { String(it) } },
                onDismiss = { dismissed++ },
            )
        }
        rule.waitUntil(WAIT_MS) { keyboardUp() }
        for (index in prompts.indices) {
            rule.waitForIdle()
            shot("round-short-$index")
            field(index).assertIsFocused()
            assertTrue("field $index", field(index).isWhole())
            assertEquals(emptyList<String>(), given)
            assertTrue("the keyboard stays", keyboardUp())
            if (index != 1) field(index).performTextInput("answer $index")
            field(index).performImeAction()
        }
        rule.waitForIdle()
        assertEquals(listOf("answer 0", "", "answer 2"), given)
    }

    /** Whether it is all in view or all out of it. */
    private fun SemanticsNodeInteraction.isNotCut(): Boolean {
        val at = getUnclippedBoundsInRoot()
        val view = inView()
        return at.isIn(view) || at.bottom <= view.top + HALF || at.top >= view.bottom - HALF
    }

    @Test
    fun scrolledBackToTheWordsOverAFieldNothingIsCut() {
        val prompts = listOf("Password", "Code").map { SshQuestion.KeyboardInteractive.Line(it, true) }
        open(340.px) {
            RoundPopup(SshQuestion.KeyboardInteractive("", "", prompts), onAnswer = {}, onDismiss = {})
        }

        /** Goes to the end and back to the top, and looks at every place it rests on. */
        fun look(
            used: Int,
            height: Int,
        ) {
            become(height.px)
            assertTrue("field $used in $height", field(used).isWhole())
            val asks =
                rule.onAllNodes(
                    hasText(rule.activity.getString(R.string.ssh_server_asks)),
                    useUnmergedTree = true,
                )
            val lines = listOf(asks[0], words("Password"), asks[1], words("Code"))
            val parts = lines + field(0) + field(1) + button(CANCEL)
            for (by in listOf(ROW, -ROW)) {
                val last = if (by > 0.dp) button(CANCEL) else words("Password")
                repeat(DRAGS) { step ->
                    drag(by)
                    for ((index, part) in parts.withIndex()) {
                        assertTrue("part $index in $height, field $used, by $by, step $step", part.isNotCut())
                    }
                }
                assertTrue("its end in $height by $by", last.isWhole(LINE))
                shot("round-short-$height-field-$used-${if (by > 0.dp) "end" else "back"}")
            }
        }
        for (height in listOf(340, 390)) look(used = 0, height)
        field(0).performImeAction()
        rule.waitForIdle()
        for (height in listOf(390, 620)) look(used = 1, height)
    }

    @Test
    fun theWordsOverAPasswordAreReachedWhereTheFieldDoesNotFitUnderThem() {
        val line = "Password for me@build.example.org"
        open(200.px) { SecretPopup(TITLE, listOf(line), OK, onAnswer = {}, onDismiss = {}) }
        assertTrue(field().isWhole())
        reach(words(line), LINE, by = -ROW)
        shot("secret-short-200-back")
        reach(button(OK))
        // Typing brings the field back.
        field().performTextInput("a")
        rule.waitForIdle()
        assertTrue(field().isWhole())
    }

    private companion object {
        const val AREA = "area"
        const val TITLE = "Rename tab"
        const val OK = "Rename"
        const val CANCEL = "Cancel"
        const val BAD = "bad"
        const val REASON = "This name is not taken"

        /** A field, and the least a button is high. */
        val ROW = 48.dp

        /** More than it takes from one end to the other. */
        const val DRAGS = 12

        /** Less than a line of the smallest text. */
        val LINE = 12.dp

        /** Less than a pixel of rounding. */
        val HALF = 0.5.dp

        /** The pixels in a dp of the screens the least heights are reckoned for. */
        const val DENSE = 2.625f
        val SPECIMENS = listOf(180, 150, 122, 110, 100, 50)
        const val STEPS = 8
        const val STILL_MS = 400L
        const val MOST_DRAGS = 30
        const val WAIT_MS = 10_000L

        /** Longer than the keyboard takes to go. */
        const val REST_MS = 1_500L
    }
}
