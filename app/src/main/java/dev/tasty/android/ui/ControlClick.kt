package dev.tasty.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role

/** Buttons and menu items share a single action for a long press and a right-click. */
internal fun Modifier.controlClick(
    interactionSource: MutableInteractionSource,
    role: Role,
    enabled: Boolean = true,
    onClickLabel: String? = null,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
): Modifier {
    val target = rightClickAsLongPress(if (enabled) onLongClick else null)
    return if (onLongClick == null) {
        target.clickable(
            interactionSource = interactionSource,
            indication = null,
            enabled = enabled,
            onClickLabel = onClickLabel,
            role = role,
            onClick = onClick,
        )
    } else {
        target.combinedClickable(
            interactionSource = interactionSource,
            indication = null,
            enabled = enabled,
            onClickLabel = onClickLabel,
            role = role,
            onLongClick = onLongClick,
            onClick = onClick,
        )
    }
}

// On Android, Compose also accepts the secondary button as a regular click. Consume the down before
// the control sees it, even when the control has no long-press action.
internal fun Modifier.rightClickAsLongPress(onLongClick: (() -> Unit)? = null): Modifier =
    pointerInput(onLongClick) {
        awaitEachGesture {
            val down = awaitFirstDown(pass = PointerEventPass.Initial)
            if (down.type == PointerType.Mouse && currentEvent.buttons.isSecondaryPressed) {
                down.consume()
                val up = waitForUpOrCancellation(pass = PointerEventPass.Initial) ?: return@awaitEachGesture
                up.consume()
                onLongClick?.invoke()
            }
        }
    }
