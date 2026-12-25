package dev.tasty.android.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.FlingBehavior
import androidx.compose.foundation.gestures.snapping.SnapLayoutInfoProvider
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.TextUnit
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

/** A line of text or a button in a run that scrolls: where it starts and ends, in px of the run. */
internal data class Part(
    val top: Int,
    val bottom: Int,
)

/**
 * How a run too tall for its room is shown so that no part of it is cut: [height] of it is in view,
 * and [tail] is empty room after its end that lets the scroll rest on the top of a part there too.
 */
internal data class Cut(
    val height: Int,
    val tail: Int,
) {
    /**
     * Where the scroll of a run [length] long may rest: on the top of a part, with no part cut at
     * the lower edge. A part that is whole at none of these places has its own top added.
     */
    fun rests(
        parts: Collection<Part>,
        length: Int,
    ): List<Int> {
        val tops = (parts.map { it.top } + 0).filter { it <= length + tail - height }.distinct()
        val clean = tops.filter { top -> parts.none { it.top < top + height && it.bottom > top + height } }
        val hidden = parts.filter { part -> clean.none { it <= part.top && part.bottom <= it + height } }
        return (clean + hidden.map { it.top }.filter { it in tops }).distinct().sorted()
    }

    companion object {
        /** The cut of a run [length] long in [room], or null when all of it fits. */
        fun of(
            parts: Collection<Part>,
            length: Int,
            room: Int,
        ): Cut? {
            if (length <= room) return null
            val height = parts.map { it.bottom }.filter { it in 1..room }.maxOrNull() ?: room
            val end = length - height
            val rest = parts.map { it.top }.filter { it >= end }.minOrNull() ?: end
            return Cut(height, rest - end)
        }
    }
}

/** The parts of a run that scrolls as they are placed: its [Words] and what is a [part] of it. */
internal class WholeParts {
    private val spans = mutableStateMapOf<Any, List<Part>>()
    private var run: LayoutCoordinates? = null

    /** The length of the run, without the room after its end. */
    var length by mutableIntStateOf(0)
        private set

    /** The height there is for the run. */
    var room = 0

    val all: List<Part> get() = spans.values.flatten()

    fun placed(coordinates: LayoutCoordinates) {
        run = coordinates
        length = coordinates.size.height
    }

    fun keep(
        key: Any,
        coordinates: LayoutCoordinates,
        lines: List<Pair<Float, Float>>,
    ) {
        val y = run?.takeIf { it.isAttached }?.localPositionOf(coordinates, Offset.Zero)?.y ?: return
        val parts = lines.map { (top, bottom) -> Part(floor(y + top).toInt(), ceil(y + bottom).toInt()) }
        if (spans[key] != parts) spans[key] = parts
    }

    /** The parts kept as [key]: the lines of a text, or one for anything else. */
    operator fun get(key: Any): List<Part> = spans[key].orEmpty()

    /** Keeps the lines of the text it is given to as parts, for as long as the text is there. */
    inner class Lines(
        private val key: Any,
    ) {
        private var layout: TextLayoutResult? = null

        val modifier: Modifier =
            Modifier.onGloballyPositioned { at ->
                layout?.let { l -> keep(key, at, List(l.lineCount) { l.getLineTop(it) to l.getLineBottom(it) }) }
            }

        fun laid(result: TextLayoutResult) {
            layout = result
        }

        fun drop() {
            spans.remove(key)
        }
    }

    @Composable
    fun lines(key: Any): Lines {
        val lines = remember(key) { Lines(key) }
        DisposableEffect(lines) { onDispose(lines::drop) }
        return lines
    }

    /** A text each line of which is a part. [key] tells it from others with the same [text]. */
    @Composable
    fun Words(
        text: String,
        color: Color,
        fontSize: TextUnit,
        lineHeight: TextUnit = TextUnit.Unspecified,
        key: Any = text,
    ) {
        val lines = lines(key)
        Text(
            text,
            color = color,
            fontSize = fontSize,
            lineHeight = lineHeight,
            onTextLayout = lines::laid,
            modifier = lines.modifier,
        )
    }
}

/** Makes what it is on one of [parts], such as a button. It is kept too when only what is over it changes. */
internal fun Modifier.part(
    parts: WholeParts,
    key: Any,
): Modifier = onGloballyPositioned { parts.keep(key, it, listOf(0f to it.size.height.toFloat())) }

/** Has a scroll of [state] come to rest at one of [rests], or anywhere when there are none. */
@Composable
internal fun rememberRestingFling(
    state: ScrollState,
    rests: () -> List<Int>?,
): FlingBehavior {
    val stops by rememberUpdatedState(rests)
    val snap =
        remember(state) {
            object : SnapLayoutInfoProvider {
                override fun calculateSnapOffset(velocity: Float): Float {
                    val ahead =
                        stops().orEmpty().map { it - state.value }.filter { velocity == 0f || it * velocity >= 0f }
                    return (ahead.minByOrNull(::abs) ?: 0).toFloat()
                }
            }
        }
    // An end of the scroll need not be a place to rest: a drag against it stays there, whatever the fling does.
    LaunchedEffect(state) {
        // Before anything moved it stands where it was opened, and that stays.
        snapshotFlow { state.isScrollInProgress }.drop(1).collect { moving ->
            val rest = if (moving) null else stops()?.minByOrNull { abs(it - state.value) }
            // It goes there once, wherever that ends. The wait keeps the collector from its own movement, which
            // would begin again without end. A finger that comes meanwhile cancels the movement and nothing else.
            if (rest != null && rest != state.value) launch { state.animateScrollTo(rest) }.join()
        }
    }
    return rememberSnapFlingBehavior(snap)
}

/**
 * [content] in what is left of a popup's height. When it is taller it scrolls as one, beside a
 * scroll lane, and where it rests no line of text and no button is cut.
 */
@Composable
internal fun ColumnScope.ScrollingWhole(content: @Composable (WholeParts) -> Unit) {
    val parts = remember { WholeParts() }
    val state = rememberScrollState()
    val at by remember { derivedStateOf { state.value.toFloat() / maxOf(1, state.maxValue) } }
    val fling =
        rememberRestingFling(state) {
            Cut.of(parts.all, parts.length, parts.room)?.rests(parts.all, parts.length)
        }
    BoxWithConstraints(Modifier.fillMaxWidth().weight(1f, fill = false)) {
        val room = constraints.maxHeight
        val cut = Cut.of(parts.all, parts.length, room)
        SideEffect { parts.room = room }
        val density = LocalDensity.current
        Row(if (cut == null) Modifier else Modifier.height(with(density) { cut.height.toDp() })) {
            Column(
                Modifier
                    .weight(1f)
                    .verticalScroll(state, flingBehavior = fling)
                    .padding(bottom = with(density) { (cut?.tail ?: 0).toDp() })
                    .onPlaced(parts::placed),
            ) { content(parts) }
            if (cut != null) {
                ScrollLane(
                    above = state.canScrollBackward,
                    below = state.canScrollForward,
                    share = cut.height.toFloat() / (parts.length + cut.tail),
                    at = at,
                )
            }
        }
    }
}
