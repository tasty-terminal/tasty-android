package dev.tasty.android.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.MouseButton
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.rightClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tasty.android.settings.FloatingKeys
import dev.tasty.android.settings.PadPlace
import dev.tasty.android.ui.parts.FrameButton
import dev.tasty.android.ui.parts.ListRow
import dev.tasty.android.ui.parts.SwitchView
import dev.tasty.android.ui.parts.ViewSwitch
import dev.tasty.android.workspace.FloatingKeysPad
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class ControlClickTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun rightClickAndLongPressOpenTheSameMenuWithoutSelectingTheItem() {
        val actions = mutableListOf<String>()
        rule.setContent {
            ListPopup(
                title = "Workspaces",
                items =
                    listOf(
                        PopupItem.Action("Build", onLongClick = { actions.add("menu") }) { actions.add("select") },
                        PopupItem.Action("New") { actions.add("new") },
                        PopupItem.Action("Disabled", enabled = false, onLongClick = { actions.add("disabled") }) {},
                    ),
                onDismiss = { actions.add("dismiss") },
            )
        }
        val row = rule.onNodeWithText("Build")
        row.performMouseInput { rightClick() }
        rule.onNodeWithText("New").performMouseInput { rightClick() }
        rule.onNodeWithText("Disabled").performMouseInput { rightClick() }
        rule.runOnIdle { assertEquals(listOf("menu"), actions) }
        row.performTouchInput { longClick() }
        rule.runOnIdle { assertEquals(listOf("menu", "menu"), actions) }
        row.performMouseInput { click() }
        rule.runOnIdle { assertEquals(listOf("menu", "menu", "dismiss", "select"), actions) }
    }

    @Test
    fun rightClickDoesNotActivateButtonsWithoutALongPressAction() {
        val actions = mutableListOf<String>()
        rule.setContent {
            Column {
                FrameButton("Save", { actions.add("save") })
                ListRow("Check", checked = false, onClick = { actions.add("check") })
                ViewSwitch(listOf(SwitchView(1, "View")), selected = null, onSelect = { actions.add("view") })
            }
        }
        for (name in listOf("Save", "Check", "View")) {
            rule.onNodeWithText(name).performMouseInput { rightClick() }
        }
        rule.runOnIdle { assertEquals(emptyList<String>(), actions) }
        rule.onNodeWithText("Save").performTouchInput { click() }
        rule.onNodeWithText("Check").performMouseInput { click() }
        rule.onNodeWithText("View").performMouseInput { click() }
        rule.runOnIdle { assertEquals(listOf("save", "check", "view"), actions) }
    }

    @Test
    fun theRightButtonShowsTheKeyNameWithoutTyping() {
        val keys = mutableListOf<String>()
        rule.setContent {
            FloatingKeysPad(FloatingKeys.FIRST, emptyMap(), PadPlace.FIRST, {}, { keys.add(it.label) })
        }
        val key = rule.onNodeWithContentDescription("Up")
        key.performMouseInput {
            moveTo(center)
            press(MouseButton.Secondary)
        }
        rule.onNodeWithText("Up").assertIsDisplayed()
        key.performMouseInput { release(MouseButton.Secondary) }
        rule.onNodeWithText("Up").assertDoesNotExist()
        rule.runOnIdle { assertEquals(emptyList<String>(), keys) }
        key.performMouseInput { click() }
        rule.runOnIdle { assertEquals(listOf("Up"), keys) }
    }
}
