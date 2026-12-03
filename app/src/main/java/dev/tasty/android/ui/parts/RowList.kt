package dev.tasty.android.ui.parts

import androidx.compose.foundation.gestures.snapping.SnapPosition
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import dev.tasty.android.ui.ScrollLane

/** Where a list that scrolls stands, for its scroll lane. */
internal data class LanePlace(
    /** The share of the items in view, from 0 to 1. */
    val share: Float,
    /** How far the list is scrolled, from 0 at its start to 1 at its end. */
    val at: Float,
) {
    companion object {
        /**
         * The place of a list of [total] items that shows [visible] of them from the item at index
         * [first]. A list with nothing out of view is all in view, at its start.
         */
        fun of(
            first: Int,
            visible: Int,
            total: Int,
        ): LanePlace {
            if (total <= 0 || visible >= total) return LanePlace(1f, 0f)
            val shown = visible.coerceAtLeast(1)
            return LanePlace(shown.toFloat() / total, (first.toFloat() / (total - shown)).coerceIn(0f, 1f))
        }

        /**
         * The place of content scrolled [value] pixels of the [most] it can be, in an area [viewport]
         * pixels tall. Content with nothing out of view is all in view, at its start.
         */
        fun ofScroll(
            value: Int,
            most: Int,
            viewport: Int,
        ): LanePlace {
            if (most <= 0 || viewport <= 0) return LanePlace(1f, 0f)
            return LanePlace(viewport.toFloat() / (viewport + most), (value.toFloat() / most).coerceIn(0f, 1f))
        }
    }
}

/**
 * The content of a page as a list that scrolls: rows, group headings, bands and text blocks, one
 * item each. Scrolling comes to rest with an item's top edge at the top, so the first part in view
 * is never cut there. While any part is out of view a scroll lane stands at the end of the list
 * for the whole time, not only during a scroll. The list fills the area it is given.
 */
@Composable
fun RowList(
    modifier: Modifier = Modifier,
    state: LazyListState = rememberLazyListState(),
    content: LazyListScope.() -> Unit,
) {
    val fling = rememberSnapFlingBehavior(state, SnapPosition.Start)
    val above by remember(state) { derivedStateOf { state.canScrollBackward } }
    val below by remember(state) { derivedStateOf { state.canScrollForward } }
    val place by remember(state) {
        derivedStateOf {
            val info = state.layoutInfo
            // An item cut by the end of the list is not in view as a whole.
            val whole = info.visibleItemsInfo.count { it.offset >= 0 && it.offset + it.size <= info.viewportEndOffset }
            LanePlace.of(state.firstVisibleItemIndex, whole, info.totalItemsCount)
        }
    }
    Row(modifier.fillMaxSize()) {
        LazyColumn(
            state = state,
            flingBehavior = fling,
            modifier = Modifier.weight(1f).fillMaxHeight(),
            content = content,
        )
        if (above || below) {
            ScrollLane(above, below, share = place.share, at = place.at)
        }
    }
}
