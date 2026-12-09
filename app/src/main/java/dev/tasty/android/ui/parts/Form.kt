package dev.tasty.android.ui.parts

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.FlowRowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import dev.tasty.android.ui.TastyTokens as T

/**
 * A field of a form: its [label] above it and its [reason] under it. The field is one row unit
 * tall. With focus its edge takes the focus color and a ring of the same color stands just outside
 * it. A field that is [invalid] draws the same two lines in the refusal color, and its [reason]
 * says why with a glyph, so a refusal is never told by color alone. [mono] draws a value that is
 * not a word, such as a host name.
 *
 * To a screen reader the field is named by its [label], and a field that is [invalid] is in error
 * with its [reason] as the error, so each is read once, with the field.
 *
 * The field with focus keeps itself and its reason in view in a form that scrolls: when it takes
 * focus, when the on-screen keyboard opens or closes, and when its reason changes.
 */
@Composable
fun FormField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    invalid: Boolean = false,
    reason: String? = null,
    mono: Boolean = false,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
) {
    require(!invalid || reason != null) { "A field that refuses its value says why." }
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val edge =
        when {
            invalid -> T.inputBorderInvalid
            focused -> T.inputBorderFocus
            else -> T.inputBorder
        }
    val ring = invalid || focused
    val shape = RoundedCornerShape(T.inputRadius)
    val inView = remember { BringIntoViewRequester() }
    val keyboard = WindowInsets.ime.getBottom(LocalDensity.current)
    LaunchedEffect(focused, keyboard, reason) { if (focused) inView.bringIntoView() }
    Column(
        modifier.fillMaxWidth().bringIntoViewRequester(inView),
        verticalArrangement = Arrangement.spacedBy(T.spaceXs),
    ) {
        // The field itself is named by the label, so the label is not read a second time.
        Text(
            text = label,
            style = lineStyle(T.fontSizeCaption, T.textSecondary, T.fontWeightSemibold),
            modifier = Modifier.clearAndSetSemantics {},
        )
        CompositionLocalProvider(
            LocalTextSelectionColors provides TextSelectionColors(T.inputBorderFocus, T.selectionBg),
        ) {
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                interactionSource = interaction,
                textStyle =
                    TextStyle(
                        color = T.inputFg,
                        fontSize = T.androidPopupFontSize,
                        fontFamily = if (mono) T.fontMono else T.fontUi,
                    ),
                cursorBrush = SolidColor(T.textPrimary),
                keyboardOptions = keyboardOptions,
                keyboardActions = keyboardActions,
                modifier =
                    Modifier.fillMaxWidth().semantics {
                        contentDescription = label
                        if (invalid) error(reason.orEmpty())
                    },
                decorationBox = { field ->
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(T.androidPopupRowHeight)
                            .drawBehind {
                                if (ring) {
                                    // The ring is one border width wide, flush outside the field's edge.
                                    val width = T.borderWidth.toPx()
                                    drawRoundRect(
                                        color = edge,
                                        topLeft = Offset(-width / 2, -width / 2),
                                        size = Size(size.width + width, size.height + width),
                                        cornerRadius = CornerRadius(T.inputRadius.toPx() + width / 2),
                                        style = Stroke(width),
                                    )
                                }
                            }.background(T.inputBg, shape)
                            .border(T.borderWidth, edge, shape)
                            .padding(horizontal = T.inputPaddingX),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (value.isEmpty()) {
                            Text(
                                text = placeholder,
                                color = T.inputPlaceholder,
                                fontSize = T.androidPopupFontSize,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        field()
                    }
                },
            )
        }
        if (reason != null) {
            // The reason of a refusal is the field's error, read with the field.
            Reason(
                reason,
                modifier = if (invalid) Modifier.clearAndSetSemantics {} else Modifier,
                tone = if (invalid) ReasonTone.Error else ReasonTone.Muted,
            )
        }
    }
}

/**
 * The fields of a form in a column, with the form's inset. When the fields do not fit, as under an
 * open on-screen keyboard, the form scrolls in the area it is given and the page's scroll lane
 * stands at its end. In a place without a height of its own it does not scroll.
 */
@Composable
fun Form(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    PageScroll(modifier.fillMaxWidth()) {
        Column(
            Modifier.fillMaxWidth().padding(T.androidPopupPaddingX),
            verticalArrangement = Arrangement.spacedBy(T.androidPopupPaddingX),
            content = content,
        )
    }
}

/**
 * The action bar at the bottom of a page: [FrameButton]s at its end, the confirming one last.
 * Buttons that do not fit on one line wrap; none is shortened.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FormBar(
    modifier: Modifier = Modifier,
    content: @Composable FlowRowScope.() -> Unit,
) {
    FlowRow(
        modifier
            .fillMaxWidth()
            .background(T.bgPanel)
            .topRule(T.menuSeparator)
            .padding(start = T.spaceSm, top = T.borderWidth + T.spaceSm, end = T.spaceSm, bottom = T.spaceSm),
        horizontalArrangement = Arrangement.spacedBy(T.spaceSm, Alignment.End),
        verticalArrangement = Arrangement.spacedBy(T.spaceSm),
        content = content,
    )
}
