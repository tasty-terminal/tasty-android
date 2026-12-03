package dev.tasty.android.ui.parts

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.tasty.android.ui.ScrollLane

/**
 * The content of a page that is not a run of rows: a form, the editor, a block in place of the
 * content. When it is taller than the area it scrolls, and for as long as part of it is out of
 * view the page's scroll lane stands at its end. It has no row edges, so it rests where the scroll
 * stops.
 *
 * [content] is given the height of the area, to fill it at least. In a place without a height of
 * its own, such as inside something that scrolls, there is no area to scroll in: the content is
 * laid out at its own height, without a lane, and the height it is given is zero.
 */
@Composable
internal fun PageScroll(
    modifier: Modifier = Modifier,
    state: ScrollState = rememberScrollState(),
    content: @Composable (area: Dp) -> Unit,
) {
    BoxWithConstraints(modifier) {
        if (constraints.hasBoundedHeight) {
            val area = maxHeight
            Row(Modifier.fillMaxWidth()) {
                Box(Modifier.weight(1f).verticalScroll(state)) { content(area) }
                PageLane(state)
            }
        } else {
            Box(Modifier.fillMaxWidth()) { content(0.dp) }
        }
    }
}

/** The lane of [state], there only while something is out of view. */
@Composable
private fun PageLane(state: ScrollState) {
    val place by remember(state) {
        derivedStateOf { LanePlace.ofScroll(state.value, state.maxValue, state.viewportSize) }
    }
    if (!state.canScrollBackward && !state.canScrollForward) return
    ScrollLane(state.canScrollBackward, state.canScrollForward, share = place.share, at = place.at)
}
