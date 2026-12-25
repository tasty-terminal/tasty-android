package dev.tasty.android.ui.parts

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.FlowRowScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import dev.tasty.android.ui.TastyIcons
import io.github.tasty_terminal.tasty.R
import dev.tasty.android.ui.TastyTokens as T

/**
 * How grave a piece of feedback is. The words carry the meaning; the tone picks the glyph and its
 * hue, which only repeat it. [Empty] is for a [Replace] that stands for an empty list.
 */
enum class FeedbackTone(
    internal val glyph: ImageVector?,
    internal val ink: Color,
) {
    Empty(null, T.textSecondary),
    Info(TastyIcons.info, T.accentInfoRaised),
    Success(TastyIcons.check, T.accentSuccessRaised),
    Warning(TastyIcons.alertTriangle, T.accentWarningGlyph),
    Error(TastyIcons.alertCircle, T.accentDanger),
    ;

    /** A warning or an error interrupts a screen reader; the other tones wait their turn. */
    internal val liveRegion: LiveRegionMode
        get() = if (this == Warning || this == Error) LiveRegionMode.Assertive else LiveRegionMode.Polite
}

/**
 * A button of the feedback frame, of a form's bottom bar and of a progress part. The [primary] one
 * is the main action and is filled. [block] takes the full width, for a [Replace]. Its words are
 * never cut: a long label wraps and the button grows. A button that is not [enabled] stays in
 * place.
 */
@Composable
fun FrameButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    primary: Boolean = false,
    enabled: Boolean = true,
    block: Boolean = false,
) {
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
    val edge =
        when {
            primary && !enabled -> T.stateDisabledBorder
            primary -> Color.Transparent
            else -> T.borderDefault
        }
    val ink =
        when {
            !enabled -> T.stateDisabledFg
            primary -> T.buttonPrimaryFg
            else -> T.textPrimary
        }
    Box(
        modifier
            .then(if (block) Modifier.fillMaxWidth() else Modifier)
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
            .border(T.borderWidth, edge, shape)
            .background(if (pressed && enabled) T.overlayActive else Color.Transparent, shape)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            ).padding(horizontal = T.androidPopupPaddingX),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = lineStyle(T.androidPopupFontSize, ink, T.fontWeightSemibold),
            textAlign = TextAlign.Center,
        )
    }
}

/**
 * Feedback that takes the place of the content: an empty list, a load that failed, a connection
 * that failed. It fills the area it is given and stands in its middle.
 *
 * [glyph] is the kind glyph of an empty list, drawn instead of the tone's. [detail] is a
 * [RemoteText] under the words. [actions] are [FrameButton]s with `block` set, the main one
 * first; they stack at the full block width.
 */
@Composable
fun Replace(
    title: String,
    modifier: Modifier = Modifier,
    tone: FeedbackTone = FeedbackTone.Error,
    glyph: ImageVector? = null,
    body: String? = null,
    detail: (@Composable () -> Unit)? = null,
    actions: (@Composable ColumnScope.() -> Unit)? = null,
) {
    val shown = glyph ?: tone.glyph
    CenteredBlock(modifier.semantics { liveRegion = tone.liveRegion }) {
        if (shown != null) {
            Icon(
                shown,
                contentDescription = null,
                tint = if (glyph != null) T.textSecondary else tone.ink,
                modifier = Modifier.size(T.iconSizeLg),
            )
        }
        Text(
            text = title,
            style = lineStyle(T.androidPopupFontSize, T.textPrimary, T.fontWeightSemibold),
            textAlign = TextAlign.Center,
        )
        if (body != null) {
            Text(text = body, style = lineStyle(T.fontSizeBody, T.textSecondary), textAlign = TextAlign.Center)
        }
        if (detail != null) {
            Box(Modifier.fillMaxWidth()) { detail() }
        }
        if (actions != null) {
            Column(
                Modifier.fillMaxWidth().padding(top = T.spaceXs),
                verticalArrangement = Arrangement.spacedBy(T.spaceSm),
                content = actions,
            )
        }
    }
}

/**
 * Feedback that sits on top of the content and hides none of it: a past result, or a condition
 * that still holds. Several bands stack in the order they came.
 *
 * [title] is an optional first line; [text] the words. [detail] is a [RemoteText] under them.
 * [actions] are [FrameButton]s in a row under the words, at the end, the main one last; they wrap
 * to a new line when they do not fit. A band for a past result takes [onClose] and gets a close
 * button; a band for a condition has none and goes when the condition goes.
 * The close button stands beside the title and the words only: [detail] and [actions] run under it.
 * [busy] runs a bar on the bottom edge while what the band names is under way.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun Band(
    modifier: Modifier = Modifier,
    tone: FeedbackTone = FeedbackTone.Info,
    title: String? = null,
    text: String? = null,
    detail: (@Composable () -> Unit)? = null,
    actions: (@Composable FlowRowScope.() -> Unit)? = null,
    onClose: (() -> Unit)? = null,
    busy: Boolean = false,
) {
    Box(
        modifier
            .fillMaxWidth()
            .heightIn(min = T.androidPopupRowHeight)
            .background(T.bgSidebar)
            .bottomRule(T.separator)
            .drawBehind { drawRect(tone.ink, size = Size(T.tintEdgeWidth.toPx(), size.height)) }
            .semantics { liveRegion = tone.liveRegion },
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = T.tintEdgeWidth + T.androidPopupPaddingX, end = T.androidPopupPaddingX),
            horizontalArrangement = Arrangement.spacedBy(T.spaceMd),
        ) {
            if (tone.glyph != null) {
                Box(
                    Modifier.padding(top = T.spaceMd).height(lineHeight(T.fontSizeBody)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        tone.glyph,
                        contentDescription = null,
                        tint = tone.ink,
                        modifier = Modifier.size(T.iconSizeMd),
                    )
                }
            }
            Column(
                // The rule on the bottom edge is inside the band's least height.
                Modifier.weight(1f).padding(top = T.spaceMd, bottom = T.spaceMd + T.borderWidth),
                verticalArrangement = Arrangement.spacedBy(T.spaceSm),
            ) {
                val under = if (detail != null || actions != null) T.spaceSm else T.spaceMd
                // Only the words leave the close button its room; what comes after them starts under it.
                val beside =
                    if (onClose == null) {
                        Modifier
                    } else {
                        Modifier
                            .padding(end = T.androidPopupRowHeight + T.spaceMd - T.androidPopupPaddingX)
                            .heightIn(min = T.androidPopupRowHeight - T.spaceMd - under)
                    }
                Column(beside) {
                    if (title != null) {
                        Text(text = title, style = lineStyle(T.fontSizeBody, T.textPrimary, T.fontWeightSemibold))
                    }
                    if (text != null) {
                        val ink = if (title != null) T.textSecondary else T.textPrimary
                        Text(text = text, style = lineStyle(T.fontSizeBody, ink))
                    }
                }
                detail?.invoke()
                if (actions != null) {
                    FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(T.spaceSm, Alignment.End),
                        verticalArrangement = Arrangement.spacedBy(T.spaceSm),
                        content = actions,
                    )
                }
            }
        }
        if (onClose != null) CloseButton(onClose, Modifier.align(Alignment.TopEnd))
        // On the band's bottom edge, over its rule.
        if (busy) ProgressBar(Modifier.align(Alignment.BottomStart))
    }
}

/** The button that closes a band, one row unit square. */
@Composable
private fun CloseButton(
    onClose: () -> Unit,
    modifier: Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val dismiss = stringResource(R.string.btn_dismiss)
    Box(
        modifier
            .size(T.androidPopupRowHeight)
            .background(if (pressed) T.overlayActive else Color.Transparent)
            .clickable(
                interactionSource = interaction,
                indication = null,
                role = Role.Button,
                onClick = onClose,
            ).semantics { contentDescription = dismiss },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            TastyIcons.close,
            contentDescription = null,
            tint = T.iconButtonFg,
            modifier = Modifier.size(T.iconSizeMd),
        )
    }
}

/** Why a [Reason] is shown: it picks the ink and, but for [Muted], a glyph before the words. */
enum class ReasonTone(
    internal val ink: Color,
    internal val glyph: ImageVector?,
    internal val glyphInk: Color,
) {
    /** Why a row cannot be used. */
    Muted(T.textMuted, null, T.textMuted),

    /** Why a field is refused. */
    Error(T.accentDangerRaised, TastyIcons.alertCircle, T.accentDanger),

    /** A problem that does not stop the user. */
    Warning(T.accentWarningRaised, TastyIcons.alertTriangle, T.accentWarningGlyph),
}

/** A short reason inside a row or under a field. It wraps; nothing of it is cut. */
@Composable
fun Reason(
    text: String,
    modifier: Modifier = Modifier,
    tone: ReasonTone = ReasonTone.Muted,
    onTextLayout: (TextLayoutResult) -> Unit = {},
) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(T.spaceXs)) {
        if (tone.glyph != null) {
            Box(Modifier.height(lineHeight(T.fontSizeCaption)), contentAlignment = Alignment.Center) {
                Icon(
                    tone.glyph,
                    contentDescription = null,
                    tint = tone.glyphInk,
                    modifier = Modifier.size(T.iconSizeXs),
                )
            }
        }
        Text(text = text, style = lineStyle(T.fontSizeCaption, tone.ink), onTextLayout = onTextLayout)
    }
}

/**
 * Words that belong to the list row above them, when its detail line has no room: they wrap, and
 * start where the row's name does. With [lead] the row begins with a check box or an icon, and the
 * name stands after it. [content] is one [Reason] or more.
 */
@Composable
fun RowNote(
    modifier: Modifier = Modifier,
    lead: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier
            .fillMaxWidth()
            .padding(
                start = T.androidPopupPaddingX + if (lead) T.iconSizeMd + T.spaceMd else 0.dp,
                end = T.androidPopupPaddingX,
                bottom = T.spaceMd,
            ),
        verticalArrangement = Arrangement.spacedBy(T.spaceXs),
        content = content,
    )
}

/** The height of one line of UI text at [size]. */
@Composable
internal fun lineHeight(size: TextUnit) = with(LocalDensity.current) { (size * T.lineHeightUi.value).toDp() }
