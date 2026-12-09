package dev.tasty.android.ui

import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** What the input popup hands on when its entry is confirmed. */
@RunWith(AndroidJUnit4::class)
class InputPopupTest {
    @get:Rule
    val rule = createComposeRule()

    private fun confirmed(trim: Boolean): String? {
        var given: String? = null
        rule.setContent {
            InputPopup(
                title = "Title",
                initial = "",
                placeholder = "",
                confirmLabel = CONFIRM,
                cancelLabel = "Cancel",
                onConfirm = { given = it },
                onDismiss = {},
                trim = trim,
            )
        }
        rule.onNode(hasSetTextAction()).performTextInput(TYPED)
        rule.onNodeWithText(CONFIRM).performClick()
        rule.waitForIdle()
        return given
    }

    @Test
    fun theEntryIsTrimmedByDefault() {
        assertEquals(TYPED.trim(), confirmed(trim = true))
    }

    @Test
    fun anEntryWhoseSpacesCountIsHandedOnAsTyped() {
        assertEquals(TYPED, confirmed(trim = false))
    }

    private companion object {
        const val CONFIRM = "Check"
        const val TYPED = "  git  status "
    }
}
