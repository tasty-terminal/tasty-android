package dev.tasty.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import dev.tasty.android.ui.TastyTokens as T

/**
 * The Android input popup, for a short text entry such as a new tab name. It shares the list
 * popup's frame. The field takes focus with [initial] fully selected, so typing replaces it.
 * Rename, Enter or the keyboard's action key confirm; Cancel, Esc, back or the scrim cancel.
 * While Rename is disabled these keys change nothing and leave the keyboard open. A blank entry
 * leaves it disabled. The confirmed text is trimmed unless [trim] is false, for
 * an entry whose spaces at either end count, such as a command.
 *
 * [refusal] gives why an entry is not taken, shown under the field while Rename stays disabled;
 * a blank entry gets [blankReason], or none. [literal] is for a name typed as it must be stored, such as a key
 * name: the keyboard neither corrects it nor capitalizes it. With [blankConfirms] an empty entry
 * can be confirmed too, for a value whose empty form means its default.
 */
@Composable
fun InputPopup(
    title: String,
    initial: String,
    placeholder: String,
    confirmLabel: String,
    cancelLabel: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    refusal: (String) -> String? = { null },
    literal: Boolean = false,
    trim: Boolean = true,
    blankConfirms: Boolean = false,
    blankReason: String? = null,
) {
    var value by remember { mutableStateOf(TextFieldValue(initial, TextRange(0, initial.length))) }
    val blank = value.text.isBlank() && !blankConfirms
    val reason = if (value.text.isBlank()) blankReason else refusal(value.text)
    val confirm = {
        if (!blank && reason == null) {
            onDismiss()
            onConfirm(if (trim) value.text.trim() else value.text)
        }
    }
    val takes = !blank && reason == null
    val run = remember { FieldRun() }
    val done = { if (takes) confirm() else run.ask() }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    FieldPopup(
        title,
        listOf(
            PopupAction(cancelLabel, primary = false, onClick = onDismiss),
            PopupAction(confirmLabel, primary = true, enabled = takes, onClick = confirm),
        ),
        onDismiss,
        modifier,
        run,
        reason,
        gap = T.spaceXs,
    ) {
        Box(
            Modifier.fieldOf(run, 0).onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (event.key) {
                    Key.Enter, Key.NumPadEnter -> {
                        done()
                        true
                    }

                    Key.Escape -> {
                        onDismiss()
                        true
                    }

                    else -> {
                        false
                    }
                }
            },
        ) {
            PopupField(
                value,
                placeholder,
                focus,
                onChange = {
                    if (it.text != value.text) run.typed()
                    value = it
                },
                onDone = done,
                literal = literal,
            )
        }
        if (reason != null) run.ReasonUnder(reason)
    }
}

/**
 * The one-line field of the Android popups. [visualTransformation] and [keyboardType] let a popup
 * hide what is typed; [imeAction] other than Done moves on to the next field. [literal] turns the
 * keyboard's corrections and capitals off.
 */
@Composable
internal fun PopupField(
    value: TextFieldValue,
    placeholder: String,
    focus: FocusRequester,
    onChange: (TextFieldValue) -> Unit,
    onDone: () -> Unit,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardType: KeyboardType = KeyboardType.Text,
    imeAction: ImeAction = ImeAction.Done,
    literal: Boolean = false,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val shape = RoundedCornerShape(T.inputRadius)
    CompositionLocalProvider(LocalTextSelectionColors provides TextSelectionColors(T.inputBorderFocus, T.selectionBg)) {
        BasicTextField(
            value = value,
            onValueChange = onChange,
            singleLine = true,
            interactionSource = interaction,
            textStyle = TextStyle(color = T.inputFg, fontSize = T.androidPopupFontSize),
            cursorBrush = SolidColor(T.textPrimary),
            visualTransformation = visualTransformation,
            keyboardOptions =
                if (literal) {
                    KeyboardOptions(
                        capitalization = KeyboardCapitalization.None,
                        autoCorrectEnabled = false,
                        keyboardType = keyboardType,
                        imeAction = imeAction,
                    )
                } else {
                    KeyboardOptions(keyboardType = keyboardType, imeAction = imeAction)
                },
            keyboardActions = KeyboardActions(onDone = { onDone() }),
            modifier = Modifier.fillMaxWidth().focusRequester(focus),
            decorationBox = { field ->
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(T.androidPopupRowHeight)
                        .background(T.inputBg, shape)
                        // Focused: the border and a ring of the same color just outside it.
                        .border(
                            if (focused) T.borderWidth * 2 else T.borderWidth,
                            if (focused) T.inputBorderFocus else T.inputBorder,
                            shape,
                        ).padding(horizontal = T.inputPaddingX),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (value.text.isEmpty()) {
                        Text(placeholder, color = T.inputPlaceholder, fontSize = T.androidPopupFontSize, maxLines = 1)
                    }
                    field()
                }
            },
        )
    }
}

/** A button of a popup: the [primary] one is filled, and one that is not [enabled] stays in place. */
internal class PopupAction(
    val label: String,
    val primary: Boolean,
    val enabled: Boolean = true,
    val onClick: () -> Unit,
)

/** The buttons of a popup, as [ButtonRun] has them, with the room around them. */
@Composable
internal fun PopupButtons(
    actions: List<PopupAction>,
    part: (String) -> Modifier = { Modifier },
) = ButtonRun(actions, Modifier.fillMaxWidth().padding(T.androidPopupPaddingX), part)

/**
 * The buttons of a popup, the confirming one last: in a row at the right while every label fits on one line. Otherwise
 * all of them are stacked over the whole width in the reverse order, so the confirming one is on top, and the focus goes
 * down them as they show. [part] gives each button, by its label, what a run that scrolls needs on it.
 */
@Composable
internal fun ButtonRun(
    actions: List<PopupAction>,
    modifier: Modifier = Modifier,
    part: (String) -> Modifier = { Modifier },
) = Layout(
    content = { actions.forEach { PopupButton(it, part(it.label)) } },
    modifier = modifier,
) { buttons, constraints ->
    val gap = T.spaceSm.roundToPx()
    val gaps = gap * (buttons.size - 1)
    val width = constraints.maxWidth
    if (buttons.sumOf { it.maxIntrinsicWidth(Constraints.Infinity) } + gaps <= width) {
        val row = buttons.map { it.measure(Constraints(maxWidth = width)) }
        layout(width, row.maxOfOrNull { it.height } ?: 0) {
            var x = width - row.sumOf { it.width } - gaps
            for (button in row) {
                button.placeRelative(x, 0)
                x += button.width + gap
            }
        }
    } else {
        // The focus goes by the order in which they are placed.
        val stack = buttons.map { it.measure(Constraints.fixedWidth(width)) }.asReversed()
        layout(width, stack.sumOf { it.height } + gaps) {
            var y = 0
            for (button in stack) {
                button.placeRelative(0, y)
                y += button.height + gap
            }
        }
    }
}

private val buttonStyle = TextStyle(fontSize = T.androidPopupFontSize, fontWeight = T.fontWeightSemibold)

/** One button of a popup. A label wider than it wraps and makes it taller: no label is cut. */
@Composable
private fun PopupButton(
    action: PopupAction,
    modifier: Modifier = Modifier,
) {
    val primary = action.primary
    val enabled = action.enabled
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val focused by interaction.collectIsFocusedAsState()
    val shape = RoundedCornerShape(T.radius)
    val fill =
        when {
            primary && !enabled -> T.stateDisabledFill
            primary -> T.buttonPrimaryBg
            else -> Color.Transparent
        }
    val ink =
        when {
            !enabled -> T.stateDisabledFg
            primary -> T.buttonPrimaryFg
            else -> T.textPrimary
        }
    Box(
        modifier
            .heightIn(min = T.androidPopupRowHeight)
            .drawBehind {
                if (focused) {
                    // The focus ring sits one border width outside the button.
                    val inset = -(T.borderWidth + T.focusRingWidth / 2).toPx()
                    drawRoundRect(
                        color = T.borderFocus,
                        topLeft = Offset(inset, inset),
                        size = Size(size.width - inset * 2, size.height - inset * 2),
                        cornerRadius = CornerRadius(T.radius.toPx()),
                        style = Stroke(T.focusRingWidth.toPx()),
                    )
                }
            }.background(fill, shape)
            .border(T.borderWidth, if (primary && !enabled) T.stateDisabledBorder else Color.Transparent, shape)
            .background(if (pressed && enabled) T.overlayActive else Color.Transparent, shape)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = action.onClick,
            ).padding(horizontal = T.androidPopupPaddingX, vertical = T.spaceSm),
        contentAlignment = Alignment.Center,
    ) {
        Text(action.label, color = ink, textAlign = TextAlign.Center, style = LocalTextStyle.current.merge(buttonStyle))
    }
}
