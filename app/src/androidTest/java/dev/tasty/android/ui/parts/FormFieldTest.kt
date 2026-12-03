package dev.tasty.android.ui.parts

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** What a screen reader is told about the fields of a form. */
@RunWith(AndroidJUnit4::class)
class FormFieldTest {
    @get:Rule
    val rule = createComposeRule()

    private fun stage() {
        rule.setContent {
            Column {
                FormField("Alias", "my host", {}, invalid = true, reason = REFUSAL)
                FormField("HostName", "build.example.com", {}, reason = HINT)
                FormField("User", "", {}, placeholder = "git")
            }
        }
    }

    private fun field(label: String) = rule.onNode(hasSetTextAction() and hasContentDescription(label))

    @Test
    fun eachFieldIsNamedByItsLabel() {
        stage()
        for (label in listOf("Alias", "HostName", "User")) {
            field(label).assertExists()
            // The label is drawn, and read only as the field's name.
            rule.onAllNodesWithText(label).assertCountEquals(0)
        }
    }

    @Test
    fun aRefusedFieldIsInErrorWithItsReason() {
        stage()
        field("Alias").assert(SemanticsMatcher.expectValue(SemanticsProperties.Error, REFUSAL))
        // The reason is drawn, and read only as the field's error.
        rule.onAllNodesWithText(REFUSAL).assertCountEquals(0)
    }

    @Test
    fun aFieldThatIsNotRefusedIsNotInError() {
        stage()
        field("HostName").assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Error))
        field("User").assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Error))
        // A reason that is not a refusal stays a text of its own.
        rule.onAllNodesWithText(HINT).assertCountEquals(1)
    }

    private companion object {
        const val REFUSAL = "No spaces, control characters or * ? ! , \""
        const val HINT = "A name or an address"
    }
}
