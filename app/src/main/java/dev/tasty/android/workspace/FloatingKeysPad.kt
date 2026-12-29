package dev.tasty.android.workspace

import android.app.Activity
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.core.view.children
import dev.tasty.android.settings.AppSettings
import dev.tasty.android.settings.FloatingKeys
import dev.tasty.android.settings.KeyChord
import dev.tasty.android.settings.PadAxis
import dev.tasty.android.settings.PadPlace
import dev.tasty.android.settings.UserIcon
import dev.tasty.android.terminal.TerminalView
import dev.tasty.android.ui.parts.KeyChip
import dev.tasty.android.ui.parts.KeyFace
import io.github.tasty_terminal.tasty.R
import kotlin.math.roundToInt
import dev.tasty.android.ui.TastyTokens as T

/** The length of the pad over [cells] cells, its edge included. */
internal fun padLength(cells: Int): Dp = T.androidPadKeySize * cells + T.androidPadGap * (cells + 1) + T.borderWidth * 2

/**
 * The pad's size and the area it moves in, in pixels. [whole] is the area's height with the on-screen
 * keyboard closed.
 */
private data class PadRoom(
    val size: Size,
    val area: Size,
    val whole: Float,
    val snap: Float,
) {
    fun offset(place: PadPlace): Offset =
        Offset(place.x.offset(size.width, area.width), place.y.offset(size.height, area.height, whole))

    /** Where a pad dragged to [at] goes. */
    fun placeOf(at: Offset): PadPlace =
        PadPlace(
            PadAxis.moved(at.x, size.width, area.width, snap),
            PadAxis.moved(at.y, size.height, area.height, snap, whole),
        )
}

/** What the pad shows of the finger on it. */
private class PadTouch {
    /** The cell under a finger that has not moved. */
    var pressed by mutableStateOf<Int?>(null)

    /** The cell held long enough for its name to show. */
    var named by mutableStateOf<Int?>(null)

    /** Where the pad is while a finger moves it. */
    var moving by mutableStateOf<PadPlace?>(null)
}

/**
 * The floating keys: a translucent pad of keys over the workspace, under the tab bar of the top
 * row. A key released where it was pressed is given to [onType] once. A finger that moves,
 * anywhere on the pad, moves the pad instead, and a key held long shows its name; neither types.
 * The pad takes every touch inside its edge, never the focus, and is clear of the keyboard. It moves
 * in the area it is placed in, between the bays.
 */
@Composable
internal fun FloatingKeysPad(
    pad: FloatingKeys,
    icons: Map<String, UserIcon>,
    savedPlace: PadPlace,
    onPlace: (PadPlace) -> Unit,
    onType: (KeyChord) -> Unit,
) {
    val density = LocalDensity.current
    val keyboard = WindowInsets.ime.exclude(WindowInsets.navigationBars).getBottom(density)
    var rested by remember(savedPlace) { mutableStateOf(savedPlace) }
    val touch = remember { PadTouch() }
    BoxWithConstraints(
        Modifier
            .padding(top = T.androidTabHeight + T.borderWidth)
            .fillMaxSize()
            .clipToBounds(),
    ) {
        val area = Size(constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat())
        val room =
            with(density) {
                PadRoom(
                    Size(padLength(pad.cols).toPx(), padLength(pad.rows).toPx()),
                    area,
                    area.height + keyboard,
                    T.androidPadSnap.toPx(),
                )
            }
        val at = room.offset(touch.moving ?: rested)
        val view = LocalView.current
        val now by rememberUpdatedState(PadNow(pad, room, at, onType))
        var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
        PadGrid(
            pad,
            icons,
            touch,
            PadEdges.of(at, room.size, area),
            onType,
            Modifier
                .offset { IntOffset(at.x.roundToInt(), at.y.roundToInt()) }
                .onGloballyPositioned { coordinates = it }
                .pointerInput(Unit) {
                    padGestures(
                        touch = touch,
                        now = { now },
                        toRoot = { coordinates?.takeIf { c -> c.isAttached }?.localToRoot(it) ?: it },
                        onHeld = { view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS) },
                        onMoved = {
                            rested = it
                            onPlace(it)
                        },
                    )
                },
        )
        touch.named?.let { index ->
            pad.keys.getOrNull(index)?.let { key ->
                KeyName(key.chord, keyMiddle(index % pad.cols), at, room)
            }
        }
    }
}

/** The pad as it is at the moment of a touch. */
private class PadNow(
    val pad: FloatingKeys,
    val room: PadRoom,
    val at: Offset,
    val onType: (KeyChord) -> Unit,
)

/** The middle of the cells of column [col], from the pad's left. */
private fun keyMiddle(col: Int): Dp =
    T.borderWidth + T.androidPadGap + (T.androidPadKeySize + T.androidPadGap) * col + T.androidPadKeySize / 2

/** The cell of [pad] at [position] in the pad, or null in a gap. */
private fun Density.cellAt(
    pad: FloatingKeys,
    position: Offset,
): Int? {
    val key = T.androidPadKeySize.toPx()
    val step = key + T.androidPadGap.toPx()
    val inset = (T.borderWidth + T.androidPadGap).toPx()

    fun index(
        along: Float,
        count: Int,
    ): Int? {
        val from = along - inset
        val cell = (from / step).toInt()
        return cell.takeIf { from >= 0 && it < count && from - it * step < key }
    }
    val row = index(position.y, pad.rows) ?: return null
    val col = index(position.x, pad.cols) ?: return null
    return row * pad.cols + col
}

/**
 * The pad's touches, one finger at a time. The finger is followed in the root's coordinates
 * ([toRoot]), since the pad moves under it.
 */
private suspend fun PointerInputScope.padGestures(
    touch: PadTouch,
    now: () -> PadNow,
    toRoot: (Offset) -> Offset,
    onHeld: () -> Unit,
    onMoved: (PadPlace) -> Unit,
) = awaitEachGesture {
    val down = awaitFirstDown(requireUnconsumed = false)
    down.consume()
    val start = toRoot(down.position)
    val from = now().at
    val cell = cellAt(now().pad, down.position)?.takeIf { now().pad.keys[it] != null }
    val secondary = down.type == PointerType.Mouse && currentEvent.buttons.isSecondaryPressed
    var held = secondary
    var last = down.uptimeMillis
    touch.pressed = cell
    if (secondary) touch.named = cell
    try {
        while (true) {
            val left = viewConfiguration.longPressTimeoutMillis - (last - down.uptimeMillis)
            val event =
                if (held || touch.moving != null) {
                    awaitPointerEvent()
                } else {
                    withTimeoutOrNull(left.coerceAtLeast(1)) { awaitPointerEvent() }
                }
            if (event == null) {
                held = true
                if (cell != null) {
                    touch.named = cell
                    onHeld()
                }
                continue
            }
            val change = event.changes.firstOrNull { it.id == down.id } ?: break
            // A touch the system takes back comes as a release that is already consumed.
            val cancelled = change.isConsumed
            event.changes.forEach { it.consume() }
            last = change.uptimeMillis
            val moved = toRoot(change.position) - start
            if (touch.moving != null || moved.getDistance() > viewConfiguration.touchSlop) {
                touch.pressed = null
                touch.named = null
                if (!secondary) touch.moving = now().room.placeOf(from + moved)
            }
            if (!change.pressed) {
                val key = cell?.let { now().pad.keys.getOrNull(it) }
                if (!held && !cancelled && touch.moving == null && key != null) now().onType(key.chord)
                break
            }
        }
    } finally {
        touch.moving?.let(onMoved)
        touch.pressed = null
        touch.named = null
        touch.moving = null
    }
}

/** The edges of its area the pad is on: there it has no line and no rounded corner. */
private data class PadEdges(
    val left: Boolean,
    val top: Boolean,
    val right: Boolean,
    val bottom: Boolean,
) {
    val shape: Shape =
        RoundedCornerShape(
            topStart = corner(left || top),
            topEnd = corner(right || top),
            bottomEnd = corner(right || bottom),
            bottomStart = corner(left || bottom),
        )

    private fun corner(square: Boolean): Dp = if (square) 0.dp else T.radius

    companion object {
        /** Half a pixel of rounding still counts as on the edge. */
        private const val TOUCHING = 0.5f

        fun of(
            at: Offset,
            size: Size,
            area: Size,
        ) = PadEdges(
            left = at.x <= TOUCHING,
            top = at.y <= TOUCHING,
            right = at.x + size.width >= area.width - TOUCHING,
            bottom = at.y + size.height >= area.height - TOUCHING,
        )
    }
}

private fun Outline.toPath(): Path = Path().also { it.addOutline(this) }

@Composable
private fun PadGrid(
    pad: FloatingKeys,
    icons: Map<String, UserIcon>,
    touch: PadTouch,
    edges: PadEdges,
    onType: (KeyChord) -> Unit,
    modifier: Modifier,
) {
    val name = stringResource(R.string.pad_name)
    Box(
        modifier
            .size(padLength(pad.cols), padLength(pad.rows))
            .semantics { contentDescription = name },
    ) {
        // The shadow only around the pad: under the translucent ground it would darken the terminal.
        Box(
            Modifier
                .matchParentSize()
                .drawWithContent {
                    val outline = edges.shape.createOutline(size, layoutDirection, this).toPath()
                    clipPath(outline, ClipOp.Difference) { this@drawWithContent.drawContent() }
                }.dropShadow(
                    edges.shape,
                    Shadow(radius = 18.dp, color = Color.Black, offset = DpOffset(0.dp, 6.dp), alpha = SHADOW_ALPHA),
                ),
        )
        Column(
            Modifier
                .matchParentSize()
                .background(T.androidPadBg, edges.shape)
                .padEdge(edges, if (touch.moving != null) T.borderControlRaised else T.borderFrame)
                .padding(T.borderWidth + T.androidPadGap),
            verticalArrangement = Arrangement.spacedBy(T.androidPadGap),
        ) {
            for (row in 0 until pad.rows) {
                Row(horizontalArrangement = Arrangement.spacedBy(T.androidPadGap)) {
                    for (col in 0 until pad.cols) {
                        PadCell(pad, row, col, icons, touch.pressed == row * pad.cols + col, onType)
                    }
                }
            }
        }
    }
}

@Composable
private fun PadCell(
    pad: FloatingKeys,
    row: Int,
    col: Int,
    icons: Map<String, UserIcon>,
    pressed: Boolean,
    onType: (KeyChord) -> Unit,
) {
    val key = pad.at(row, col)
    if (key == null) {
        Box(Modifier.size(T.androidPadKeySize))
        return
    }
    val shape = RoundedCornerShape(T.radius)
    Box(
        Modifier
            .size(T.androidPadKeySize)
            .background(T.androidPadKeyBg, shape)
            .background(if (pressed) T.overlayActive else Color.Transparent, shape)
            .semantics(mergeDescendants = true) {
                contentDescription = key.chord.label
                role = Role.Button
                onClick {
                    onType(key.chord)
                    true
                }
            },
        contentAlignment = Alignment.Center,
    ) { KeyFace(key, icons) }
}

/** The pad's line in [color], left out along the edges it is attached to. */
private fun Modifier.padEdge(
    edges: PadEdges,
    color: Color,
): Modifier =
    drawBehind {
        val line = T.borderWidth.toPx()
        val outline = edges.shape.createOutline(size, layoutDirection, this).toPath()
        clipRect(
            left = if (edges.left) line else 0f,
            top = if (edges.top) line else 0f,
            right = size.width - if (edges.right) line else 0f,
            bottom = size.height - if (edges.bottom) line else 0f,
        ) {
            // Twice the line, of which the half outside the outline is cut.
            clipPath(outline) { drawPath(outline, color, style = Stroke(line * 2)) }
        }
    }

/** The name of a held key, over its column: above the pad, or below it when there is no room above. */
@Composable
private fun KeyName(
    chord: KeyChord,
    middle: Dp,
    at: Offset,
    room: PadRoom,
) {
    val shape = RoundedCornerShape(T.radius)
    Box(
        Modifier
            .layout { measurable, constraints ->
                val chip = measurable.measure(constraints.copy(minWidth = 0, minHeight = 0))
                val gap = T.spaceSm.toPx()
                val x = at.x + middle.toPx() - chip.width / 2f
                val above = at.y - gap - chip.height
                val y = if (above >= 0) above else at.y + room.size.height + gap
                layout(chip.width, chip.height) {
                    chip.place(
                        x.coerceIn(0f, (room.area.width - chip.width).coerceAtLeast(0f)).roundToInt(),
                        y.coerceIn(0f, (room.area.height - chip.height).coerceAtLeast(0f)).roundToInt(),
                    )
                }
            }.dropShadow(
                shape,
                Shadow(radius = 18.dp, color = Color.Black, offset = DpOffset(0.dp, 6.dp), alpha = SHADOW_ALPHA),
            ).background(T.bgPanel, shape)
            .border(T.borderWidth, T.borderFrame, shape)
            .padding(T.borderWidth + T.spaceSm),
    ) { KeyChip(chord.label) }
}

/**
 * Types [chord] as a hardware keyboard would: a combination Keybindings gives an action runs it
 * ([appKeys]), and any other goes to the terminal in use, whether or not a view has the focus after
 * the touch. With no terminal in use it goes to what has the focus.
 */
internal fun typeKey(
    activity: Activity,
    appKeys: AppKeys,
    chord: KeyChord,
) {
    val code = chord.keyCode ?: return
    val keys = AppSettings.of(activity).keys.value
    val terminal = activity.window.decorView.terminalInUse()
    val time = SystemClock.uptimeMillis()
    for (action in intArrayOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
        val event =
            KeyEvent(
                time,
                time,
                action,
                code,
                0,
                chord.metaState,
                KeyCharacterMap.VIRTUAL_KEYBOARD,
                0,
                KeyEvent.FLAG_SOFT_KEYBOARD or KeyEvent.FLAG_KEEP_TOUCH_MODE,
                InputDevice.SOURCE_KEYBOARD,
            )
        when {
            terminal == null -> activity.dispatchKeyEvent(event)
            !appKeys.dispatch(event, keys) -> terminal.dispatchKeyEvent(event)
        }
    }
}

/** The terminal under this view that takes the keys, or null when another kind of surface does. */
private fun View.terminalInUse(): TerminalView? =
    when (this) {
        is TerminalView -> takeIf { active && !covered }
        is ViewGroup -> children.firstNotNullOfOrNull { it.terminalInUse() }
        else -> null
    }

/** `shadow-popover`: black at 40%, 6 down, blurred by 18. */
private const val SHADOW_ALPHA = 0.4f
