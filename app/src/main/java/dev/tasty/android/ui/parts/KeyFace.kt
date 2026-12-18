package dev.tasty.android.ui.parts

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.tasty.android.settings.IconRef
import dev.tasty.android.settings.KeyChord
import dev.tasty.android.settings.PadKey
import dev.tasty.android.settings.UserIcon
import dev.tasty.android.ui.QuickIcon
import dev.tasty.android.ui.TastyIcons
import dev.tasty.android.ui.canDraw
import dev.tasty.android.ui.TastyTokens as T

/** The glyph of each key that has one, by its stored name. Any other key shows its legend. */
private val KEY_GLYPHS: Map<String, ImageVector> =
    mapOf(
        "up" to TastyIcons.arrowUp,
        "down" to TastyIcons.arrowDown,
        "left" to TastyIcons.arrowLeft,
        "right" to TastyIcons.arrowRight,
        "pageup" to TastyIcons.chevronsUp,
        "pagedown" to TastyIcons.chevronsDown,
        "home" to TastyIcons.chevronFirst,
        "end" to TastyIcons.chevronLast,
        "escape" to TastyIcons.escKey,
        "tab" to TastyIcons.tabKey,
        "enter" to TastyIcons.enterKey,
        "space" to TastyIcons.spaceKey,
        "backspace" to TastyIcons.backspaceKey,
        "delete" to TastyIcons.deleteKey,
    )

/** Whether the key named [key] has a glyph. */
internal fun hasKeyGlyph(key: String): Boolean = key in KEY_GLYPHS

/**
 * The key named [key] alone: its glyph, [size] square, or its keycap's legend, which does not grow with the
 * font size.
 */
@Composable
internal fun KeyGlyph(
    key: String,
    ink: Color,
    size: Dp = T.androidPadGlyphSize,
) {
    val glyph = KEY_GLYPHS[key]
    if (glyph != null) {
        Icon(glyph, contentDescription = null, tint = ink, modifier = Modifier.size(size))
        return
    }
    val legend = with(LocalDensity.current) { T.androidPadLegendSize.toSp() }
    Text(
        if (key == "insert") "Ins" else KeyChord(key = key).keyName,
        color = ink,
        fontFamily = T.fontMono,
        fontSize = legend,
        lineHeight = legend,
        fontWeight = T.fontWeightSemibold,
        maxLines = 1,
        softWrap = false,
    )
}

/**
 * The face of a floating key: the icon the user picked, or the key's own picture, with a small
 * mark over it for each modifier, in the order Ctrl, Alt, Shift, Meta. An icon that cannot be
 * drawn gives way to the key's own picture. [icons] are the user's SVGs by file.
 */
@Composable
internal fun KeyFace(
    key: PadKey,
    icons: Map<String, UserIcon>,
    ink: Color = T.textPrimary,
) {
    val icon = key.icon
    if (icon != null && canDraw(icon)) {
        QuickIcon(
            icon,
            IconRef.Tasty("list"),
            ink,
            enabled = true,
            user = (icon as? IconRef.User)?.let { icons[it.file] },
            size = T.androidPadGlyphSize,
        )
        return
    }
    val chord = key.chord
    val marks =
        buildList {
            if (chord.ctrl) add(TastyIcons.ctrlKey)
            if (chord.alt) add(TastyIcons.optionKey)
            if (chord.shift) add(TastyIcons.shiftKey)
            if (chord.meta) add(TastyIcons.cmdKey)
        }
    if (marks.isEmpty()) {
        KeyGlyph(chord.key, ink)
        return
    }
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(T.spaceXs),
    ) {
        Row {
            for (mark in marks) {
                Icon(mark, contentDescription = null, tint = ink, modifier = Modifier.size(T.androidPadMarkSize))
            }
        }
        KeyGlyph(chord.key, ink, T.iconSizeMd)
    }
}

/**
 * A key on a settings page: a face on an opaque cell as tall as a floating key, read as [label].
 * [empty] is a cell with no key: a dashed edge and a plus. A [selected] key has a selection bar
 * along its bottom. [name] follows the face, for a key whose picture has to be learned.
 */
@Composable
internal fun PageKey(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    empty: Boolean = false,
    selected: Boolean? = null,
    role: Role = Role.Button,
    name: String? = null,
    face: @Composable () -> Unit = {},
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Box(
        modifier
            .height(T.androidPadKeySize)
            .clip(RoundedCornerShape(T.radius))
            .background(if (empty) Color.Transparent else T.surfaceRaised)
            .then(if (empty) Modifier.dashedEdge() else Modifier)
            .background(if (pressed) T.overlayActive else Color.Transparent)
            .clickable(interactionSource = interaction, indication = null, role = role, onClick = onClick)
            .semantics {
                contentDescription = label
                if (selected != null) this.selected = selected
            },
        contentAlignment = Alignment.Center,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(T.spaceSm),
        ) {
            if (empty) {
                Icon(TastyIcons.plus, null, tint = T.iconButtonFg, modifier = Modifier.size(T.iconSizeMd))
            } else {
                face()
            }
            if (name != null) {
                Text(
                    name,
                    color = T.textPrimary,
                    fontSize = T.fontSizeBody,
                    fontWeight = if (selected == true) T.fontWeightSemibold else FontWeight.Normal,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
        if (selected == true) {
            Box(
                Modifier
                    .align(Alignment.BottomCenter)
                    .padding(start = T.spaceSm, end = T.spaceSm, bottom = T.spaceXs)
                    .fillMaxWidth()
                    .height(T.selectionEdgeWidth)
                    .background(T.accentPrimary),
            )
        }
    }
}

private fun Modifier.dashedEdge(): Modifier =
    drawBehind {
        val line = T.borderWidth.toPx()
        val dash = DASH.toPx()
        drawRoundRect(
            T.borderControl,
            topLeft = Offset(line / 2, line / 2),
            size = Size(size.width - line, size.height - line),
            cornerRadius = CornerRadius(T.radius.toPx() - line / 2),
            style = Stroke(line, pathEffect = PathEffect.dashPathEffect(floatArrayOf(dash, dash))),
        )
    }

/** The dashes of an empty cell's edge, and the room between them. */
private val DASH = 3.dp
