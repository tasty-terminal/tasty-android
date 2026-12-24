package dev.tasty.android.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import dev.tasty.android.ui.parts.Reason
import dev.tasty.android.ui.parts.ReasonTone
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.abs
import dev.tasty.android.ui.TastyTokens as T

/**
 * The words, the fields and the buttons of a [FieldPopup], which scroll as one in an area too short
 * for them. It knows which field is in use and where each line, field and button stands.
 */
internal class FieldRun {
    val parts = WholeParts()
    val scroll = ScrollState(0)

    /** The length of the run without the room after its end. */
    var length by mutableIntStateOf(0)

    /** What is in view of it, or null while all of it is. */
    var view by mutableStateOf<FieldView?>(null)

    /** The field or the button with the focus last. */
    var focused by mutableStateOf<Any?>(null)
        private set

    /** The field with the focus last; the first one before any had it. */
    var field by mutableStateOf<Any>(0)
        private set

    /** The words under the field. */
    var reason by mutableStateOf<String?>(null)

    /** Counts what asks for the field to come back into view. */
    var asked by mutableIntStateOf(0)
        private set

    /** Brings the field in use and the words under it back into view. */
    fun ask() {
        asked++
    }

    /** What was typed goes into a field in view. */
    fun typed() {
        val now = view ?: return
        val part = parts[field].firstOrNull() ?: return
        if (!now.shows(part, scroll.value)) ask()
    }

    /** What [parts] show of this run in [room]. */
    fun viewIn(
        room: Int,
        pad: Int,
    ): FieldView {
        val at = parts[field].firstOrNull()
        val foot = parts[ReasonKey].maxOfOrNull { it.bottom } ?: at?.bottom ?: 0
        return FieldView.of(parts.all, length, room, at, foot, pad)
    }

    /** The field number [index], from 0, has the focus. */
    fun useField(index: Int) {
        field = index
        focused = index
    }

    /** The button called [label] has the focus. */
    fun useButton(label: String) {
        focused = label
    }

    /** A text over a field. [index] tells it from the others. */
    @Composable
    fun Words(
        text: String,
        index: Int,
        color: Color = T.textPrimary,
        fontSize: TextUnit = T.androidPopupFontSize,
    ) = parts.Words(text, color, fontSize, key = WordsKey(index))

    /** Why what is in the field is not taken, under it. */
    @Composable
    fun ReasonUnder(
        text: String,
        modifier: Modifier = Modifier,
    ) {
        val lines = parts.lines(ReasonKey)
        Reason(text, modifier.then(lines.modifier), ReasonTone.Error, lines::laid)
    }

    private object ReasonKey

    private data class WordsKey(
        val index: Int,
    )
}

/** Makes what it is on the field number [index] of [run], from 0. */
internal fun Modifier.fieldOf(
    run: FieldRun,
    index: Int,
): Modifier = part(run.parts, index).onFocusChanged { if (it.hasFocus) run.useField(index) }

private fun Modifier.buttonOf(
    run: FieldRun,
    label: String,
): Modifier = part(run.parts, label).onFocusChanged { if (it.hasFocus) run.useButton(label) }

/**
 * A popup with one or more fields: [words] holds them with the text over and under them, [gap]
 * apart, and [actions] are its buttons. It stands in the frame of every popup.
 *
 * In a short area, with or without an on-screen keyboard, the margin, the insets and the title row
 * give way ([fitField]). When that is not enough, the words and the buttons scroll as one beside
 * the lane, and the field in use stays in view with the [reason] under it. The keyboard is left
 * open. The parts are the same all the time, so a field keeps its focus, text and selection.
 */
@Composable
internal fun FieldPopup(
    title: String,
    actions: List<PopupAction>,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    run: FieldRun = remember { FieldRun() },
    reason: String? = null,
    gap: Dp = T.spaceSm,
    words: @Composable () -> Unit,
) {
    SideEffect { run.reason = reason }
    KeepsFieldInView(run)
    // The margin is what the popup leaves of the area.
    PopupShell(onDismiss, modifier, onDismiss, fit = { _, _ -> PopupFit(margin = 0, rows = 1) }) { free, width, _ ->
        val density = LocalDensity.current
        val lengths =
            remember(density) {
                with(density) {
                    FieldLengths(
                        border = T.borderWidth.roundToPx(),
                        title = T.androidPopupTitleHeight.roundToPx(),
                        inset = T.androidPopupPaddingX.roundToPx(),
                        tight = T.spaceXs.roundToPx(),
                    )
                }
            }
        val stand = remember(run, free, width, lengths) { FieldStand(run, free, width - lengths.border * 2, lengths) }
        val lane = with(density) { T.androidPopupLaneWidth.roundToPx() }
        Layout(
            content = {
                Box { PopupTitle(title, null) }
                RunOfParts(run, stand, actions, gap, words)
                run.view?.let { Lane(run, it) }
            },
        ) { children, _ ->
            val (head, body) = children
            val content = body.minIntrinsicHeight(stand.width)
            val fit = stand.fit(content)
            if (fit.scrolls) {
                val view = run.viewIn(stand.room, lengths.tight)
                run.view = view
                val shown = body.measure(Constraints.fixed(stand.width - lane, view.height))
                val beside = children.getOrNull(2)?.measure(Constraints.fixed(lane, view.height))
                layout(stand.width, view.height) {
                    shown.place(0, 0)
                    beside?.place(stand.width - lane, 0)
                }
            } else {
                run.view = null
                val over = if (fit.title) head.measure(Constraints.fixedWidth(stand.width)) else null
                val shown = body.measure(Constraints.fixed(stand.width, content + fit.inset * INSETS))
                val top = over?.height ?: 0
                layout(stand.width, top + shown.height) {
                    over?.place(0, 0)
                    shown.place(0, top)
                }
            }
        }
    }
}

/** The area of a popup with a field: [free] high, with [width] for what is inside the border of the popup. */
private class FieldStand(
    private val run: FieldRun,
    private val free: Int,
    val width: Int,
    private val lengths: FieldLengths,
) : MeasurePolicy {
    /** The height for a popup that scrolls. */
    val room: Int = maxOf(0, free - lengths.border * 2)

    /** How the popup stands with words and buttons [content] high at its whole width, where no lane narrows them. */
    fun fit(content: Int): FieldFit = fitField(free, content, lengths)

    /** The words over the buttons, with the insets of [fit]. */
    override fun MeasureScope.measure(
        measurables: List<Measurable>,
        constraints: Constraints,
    ): MeasureResult {
        val fit = fit(contentHeight(measurables, width))
        val inner = Constraints.fixedWidth(maxOf(0, constraints.maxWidth - lengths.inset * 2))
        val (words, buttons) = measurables.map { it.measure(inner) }
        val length = words.height + buttons.height + fit.inset * INSETS
        run.length = length
        val tail = if (fit.scrolls) run.view?.tail ?: 0 else 0
        return layout(constraints.maxWidth, length + tail) {
            words.place(lengths.inset, fit.inset)
            buttons.place(lengths.inset, fit.inset * 2 + words.height)
        }
    }

    /** The height without the insets, which depend on it. */
    override fun IntrinsicMeasureScope.minIntrinsicHeight(
        measurables: List<IntrinsicMeasurable>,
        width: Int,
    ): Int = contentHeight(measurables, width)

    private fun contentHeight(
        children: List<IntrinsicMeasurable>,
        width: Int,
    ): Int = children.sumOf { it.minIntrinsicHeight(maxOf(0, width - lengths.inset * 2)) }
}

/** The part of a [FieldPopup] that scrolls: [words] over [actions]. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RunOfParts(
    run: FieldRun,
    stand: FieldStand,
    actions: List<PopupAction>,
    gap: Dp,
    words: @Composable () -> Unit,
) {
    val fling = rememberRestingFling(run.scroll) { run.view?.rests(run.parts.all) }
    val usual = LocalBringIntoViewSpec.current
    CompositionLocalProvider(LocalBringIntoViewSpec provides Still) {
        Layout(
            content = {
                CompositionLocalProvider(LocalBringIntoViewSpec provides usual) {
                    Column(verticalArrangement = Arrangement.spacedBy(gap)) { words() }
                    ButtonRun(actions, Modifier.fillMaxWidth()) { Modifier.buttonOf(run, it) }
                }
            },
            modifier = Modifier.verticalScroll(run.scroll, flingBehavior = fling).onPlaced(run.parts::placed),
            measurePolicy = stand,
        )
    }
}

/** Moves nothing for the caret or the focus: [KeepsFieldInView] does, by whole parts. */
@OptIn(ExperimentalFoundationApi::class)
private object Still : BringIntoViewSpec {
    override fun calculateScrollDistance(
        offset: Float,
        size: Float,
        containerSize: Float,
    ): Float = 0f
}

@Composable
private fun Lane(
    run: FieldRun,
    view: FieldView,
) {
    val scroll = run.scroll
    val last by remember(run, view) { derivedStateOf { view.rests(run.parts.all).lastOrNull() ?: view.most } }
    val above by remember(run) { derivedStateOf { scroll.value > 0 } }
    val below by remember(run, view) { derivedStateOf { scroll.value < last } }
    val at by remember(run, view) {
        derivedStateOf { (scroll.value.toFloat() / maxOf(1, last)).coerceIn(0f, 1f) }
    }
    ScrollLane(above, below, share = view.height.toFloat() / maxOf(1, view.length + view.tail), at = at)
}

/** What decides where a [FieldRun] stands. */
private data class Aim(
    val view: FieldView?,
    val focused: Any?,
    val reason: String?,
    val asked: Int,
) {
    /** Whether the field comes back into view, wherever the user scrolled since [last]. */
    fun calls(last: Aim?): Boolean =
        last == null || focused != last.focused || asked != last.asked || (reason != null && reason != last.reason)
}

/**
 * Has the field in use whole in view with the words under it when the popup opens or gets another
 * height, when these words come or change, when the focus goes to another field, and when [run] is
 * asked to. A button that gets the focus comes into view too. Otherwise the run stays where the
 * user scrolled it, on the nearest place where no part is cut.
 */
@Composable
private fun KeepsFieldInView(run: FieldRun) {
    LaunchedEffect(run) {
        val scroll = run.scroll
        var own = false
        var byUser = false
        var last: Aim? = null
        launch {
            snapshotFlow { scroll.isScrollInProgress }.collect { if (it && !own) byUser = true }
        }
        snapshotFlow { Aim(run.view, run.focused, run.reason, run.asked) }.collectLatest { aim ->
            val view = aim.view
            if (view == null) {
                byUser = false
                last = aim
                return@collectLatest
            }
            snapshotFlow {
                !scroll.isScrollInProgress && scroll.viewportSize == view.height && scroll.maxValue == view.most
            }.first { it }
            val called = aim.calls(last)
            val rests = view.rests(run.parts.all)
            val button = aim.focused?.takeIf { it != run.field }?.let { run.parts[it].firstOrNull() }
            val to =
                when {
                    called && button != null -> {
                        rests.filter { view.shows(button, it) }.nearest(scroll.value)
                            ?: button.top
                    }

                    called || !byUser -> {
                        view.from
                    }

                    else -> {
                        rests.nearest(scroll.value) ?: view.from
                    }
                }
            byUser = button != null || (byUser && !called)
            own = true
            try {
                scroll.scrollTo(to)
            } finally {
                own = false
            }
            last = aim
        }
    }
}

private fun List<Int>.nearest(to: Int): Int? = minByOrNull { abs(it - to) }
