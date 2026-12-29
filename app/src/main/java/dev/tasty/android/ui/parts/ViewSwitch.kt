package dev.tasty.android.ui.parts

import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import dev.tasty.android.ui.rightClickAsLongPress
import dev.tasty.android.ui.TastyTokens as T

/** One view of a [ViewSwitch]: its [label], and whether it can be used ([enabled]). */
data class SwitchView<K>(
    val key: K,
    val label: String,
    val enabled: Boolean = true,
)

/**
 * The view switch: a strip of views under a page's head, one row unit tall, each view an equal
 * share of the width and its own target. The [selected] view's name is in the primary ink and
 * carries an edge at its bottom; the others are in the secondary ink. A view that cannot be used
 * stays in place in the disabled ink and is not a target, and its reason is one of the [reasons]
 * under the strip, so the strip never changes its shape. A name is one line, cut at its end.
 *
 * The strip sits on the page ground over a rule. A view under a finger takes the pressed ground,
 * and its inks take their raised step.
 */
@Composable
fun <K> ViewSwitch(
    views: List<SwitchView<K>>,
    selected: K?,
    onSelect: (K) -> Unit,
    modifier: Modifier = Modifier,
    reasons: List<String> = emptyList(),
) {
    Column(modifier.fillMaxWidth().bottomRule(T.menuSeparator)) {
        Row(Modifier.fillMaxWidth().height(T.androidPopupRowHeight)) {
            for (view in views) {
                SwitchTab(view, on = view.key == selected && view.enabled, Modifier.weight(1f)) { onSelect(view.key) }
            }
        }
        if (reasons.isNotEmpty()) {
            Column(
                Modifier.fillMaxWidth().padding(
                    start = T.androidPopupPaddingX,
                    end = T.androidPopupPaddingX,
                    bottom = T.spaceSm,
                ),
                verticalArrangement = Arrangement.spacedBy(T.spaceXs),
            ) {
                reasons.forEach { Reason(it) }
            }
        }
    }
}

@Composable
private fun <K> SwitchTab(
    view: SwitchView<K>,
    on: Boolean,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val isPressed by interaction.collectIsPressedAsState()
    val pressed = isPressed && view.enabled
    val ink =
        when {
            !view.enabled -> T.textDisabled
            on -> T.textPrimary
            pressed -> T.textSecondaryRaised
            else -> T.textSecondary
        }
    val edge = if (pressed) T.accentPrimaryRaised else T.accentPrimary
    Box(
        modifier
            .fillMaxHeight()
            .background(if (pressed) T.overlayActive else Color.Transparent)
            .drawBehind {
                if (on) {
                    val h = T.selectionEdgeWidth.toPx()
                    drawRect(edge, Offset(0f, size.height - h), Size(size.width, h))
                }
            }.rightClickAsLongPress()
            .selectable(
                selected = on,
                enabled = view.enabled,
                role = Role.Tab,
                interactionSource = interaction,
                indication = null,
                onClick = onClick,
            ).semantics { if (!view.enabled) disabled() }
            .padding(horizontal = T.spaceSm),
        contentAlignment = Alignment.Center,
    ) {
        LineText(
            view.label,
            T.androidPopupFontSize,
            ink,
            weight = if (on) T.fontWeightSemibold else FontWeight.Normal,
        )
    }
}
