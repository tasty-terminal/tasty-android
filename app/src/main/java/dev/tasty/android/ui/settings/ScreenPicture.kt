package dev.tasty.android.ui.settings

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.tasty.android.settings.BayWidget
import dev.tasty.android.settings.Edge
import dev.tasty.android.settings.FloatingKeys
import dev.tasty.android.settings.LayoutSetup
import dev.tasty.android.settings.ScreenSize
import dev.tasty.android.settings.ShownLayout
import dev.tasty.android.workspace.padLength
import io.github.tasty_terminal.tasty.R
import kotlin.math.roundToInt
import dev.tasty.android.ui.TastyTokens as T

/** Lengths of the screen, in its dp, as a picture that fits with its border in [width] by [height] draws them. */
private class PictureScale(
    size: ScreenSize,
    width: Dp,
    height: Dp,
) {
    private val scale =
        minOf(
            (width - T.borderWidth * 2).value / maxOf(1, size.width),
            (height - T.borderWidth * 2).value / maxOf(1, size.height),
        )

    fun of(length: Float): Dp = maxOf(1, (length * scale).roundToInt()).dp

    fun of(length: Int): Dp = of(length.toFloat())
}

/**
 * The picture of a layout on a screen of [size]: the screen in its own proportions, with the bays, the tab bar, the
 * [buttons] and the floating keys where [setup] puts them, every bay open. It is no control: it holds no words and
 * takes no touch. [label] says what it is.
 */
@Composable
internal fun ScreenPicture(
    size: ScreenSize,
    setup: LayoutSetup,
    buttons: Int,
    pad: FloatingKeys,
    label: String,
) {
    val scale = PictureScale(size, T.androidScreenPictureWidth, T.androidScreenPictureHeight)
    Picture(
        size,
        setup,
        buttons,
        pad,
        scale,
        Modifier.semantics {
            contentDescription = label
            role = Role.Image
        },
    )
}

/** The picture of a layout at the start of its row, in a box that is the same in every row. */
internal fun smallPicture(
    size: ScreenSize,
    setup: LayoutSetup,
    buttons: Int,
    pad: FloatingKeys,
): @Composable () -> Unit =
    {
        Box(
            Modifier.size(T.androidScreenPictureSmallWidth, T.androidScreenPictureSmallHeight),
            contentAlignment = Alignment.Center,
        ) {
            val scale = PictureScale(size, T.androidScreenPictureSmallWidth, T.androidScreenPictureSmallHeight)
            Picture(size, setup, buttons, pad, scale)
        }
    }

@Composable
private fun Picture(
    size: ScreenSize,
    setup: LayoutSetup,
    buttons: Int,
    pad: FloatingKeys,
    scale: PictureScale,
    modifier: Modifier = Modifier,
) {
    val shown = ShownLayout(setup)
    val widths = shown.drawnWidths(size.width.toFloat())
    val shape = RoundedCornerShape(T.radius)
    Column(
        modifier
            .size(scale.of(size.width) + T.borderWidth * 2, scale.of(size.height) + T.borderWidth * 2)
            .clip(shape)
            .background(T.surfaceBedFocused)
            .border(T.borderWidth, T.borderControl, shape)
            .padding(T.borderWidth),
    ) {
        if (shown.standing(Edge.Top)) AcrossPicture(Edge.Top, setup, buttons, scale)
        Row(Modifier.weight(1f).fillMaxWidth()) {
            widths[Edge.Left]?.let { SidePicture(Edge.Left, scale.of(it.dp), setup, buttons, scale) }
            WorkspacePicture(setup, buttons, pad, scale, Modifier.weight(1f))
            widths[Edge.Right]?.let { SidePicture(Edge.Right, scale.of(it.dp), setup, buttons, scale) }
        }
        if (shown.standing(Edge.Bottom)) AcrossPicture(Edge.Bottom, setup, buttons, scale)
    }
}

/** The line of a bay of [edge], or of the tab bar as one at the top, toward the workspace, inside its size. */
private fun Modifier.lineToward(edge: Edge): Modifier =
    drawBehind {
        val line = T.borderWidth.toPx()
        when (edge) {
            Edge.Left -> drawRect(T.borderControl, Offset(size.width - line, 0f), Size(line, size.height))
            Edge.Right -> drawRect(T.borderControl, size = Size(line, size.height))
            Edge.Top -> drawRect(T.borderControl, Offset(0f, size.height - line), Size(size.width, line))
            Edge.Bottom -> drawRect(T.borderControl, size = Size(size.width, line))
        }
    }.padding(
        start = if (edge == Edge.Right) T.borderWidth else 0.dp,
        top = if (edge == Edge.Bottom) T.borderWidth else 0.dp,
        end = if (edge == Edge.Left) T.borderWidth else 0.dp,
        bottom = if (edge == Edge.Top) T.borderWidth else 0.dp,
    )

@Composable
private fun SidePicture(
    edge: Edge,
    width: Dp,
    setup: LayoutSetup,
    buttons: Int,
    scale: PictureScale,
) {
    Column(
        Modifier
            .width(width)
            .fillMaxHeight()
            .clipToBounds()
            .background(T.bgSidebar)
            .lineToward(edge)
            .padding(vertical = scale.of(SIDE_INSET)),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(scale.of(GAP)),
    ) {
        for (widget in setup.bay(edge).widgets) {
            when (widget) {
                BayWidget.Logo -> {
                    Logo(scale)
                }

                BayWidget.Workspaces -> {
                    repeat(WORKSPACES) { row ->
                        Box(
                            Modifier
                                .fillMaxWidth(ROW_SHARE)
                                .height(scale.of(ROW))
                                .background(if (row == 0) T.accentPrimary else T.textMuted),
                        )
                    }
                }

                BayWidget.Buttons -> {
                    if (setup.easy) repeat(minOf(buttons, SIDE_BUTTONS)) { Dot(scale) }
                }
            }
        }
    }
}

@Composable
private fun AcrossPicture(
    edge: Edge,
    setup: LayoutSetup,
    buttons: Int,
    scale: PictureScale,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .height(scale.of(T.androidBayHeight.value))
            .clipToBounds()
            .background(T.bgSidebar)
            .lineToward(edge)
            .padding(horizontal = scale.of(ACROSS_INSET)),
        horizontalArrangement = Arrangement.spacedBy(scale.of(GAP)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (widget in setup.bay(edge).widgets) {
            if (widget == BayWidget.Logo) Logo(scale)
            if (widget == BayWidget.Buttons && setup.easy) repeat(minOf(buttons, ACROSS_BUTTONS)) { Dot(scale) }
        }
    }
}

/** The workspace between the bays: one tab bar over it, with what no bay holds, and the floating keys. */
@Composable
private fun WorkspacePicture(
    setup: LayoutSetup,
    buttons: Int,
    pad: FloatingKeys,
    scale: PictureScale,
    modifier: Modifier,
) {
    Column(modifier.fillMaxHeight()) {
        Row(
            Modifier
                .fillMaxWidth()
                .height(scale.of(TAB_BAR))
                .background(T.surfaceRaised)
                .lineToward(Edge.Top)
                .padding(horizontal = scale.of(TAB_BAR_INSET)),
            horizontalArrangement = Arrangement.spacedBy(scale.of(TAB_BAR_GAP), Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (setup.easy && setup.bayOf(BayWidget.Buttons) == null) {
                repeat(minOf(buttons, SIDE_BUTTONS)) { Dot(scale) }
            }
            if (setup.list) {
                Box(
                    Modifier
                        .size(scale.of(LIST_BUTTON), scale.of(BUTTON))
                        .background(T.accentPrimary, RoundedCornerShape(T.radiusSm)),
                )
            }
            if (setup.bayOf(BayWidget.Logo) == null) Logo(scale)
        }
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().clipToBounds()) {
            if (setup.pad) {
                val width = scale.of(padLength(pad.cols).value)
                val height = scale.of(padLength(pad.rows).value)
                val x = setup.place.x.offset(width.value, maxWidth.value)
                val y = setup.place.y.offset(height.value, maxHeight.value)
                Box(
                    Modifier
                        .offset(x.dp, y.dp)
                        .size(width, height)
                        .background(T.bgPanel)
                        .border(T.borderWidth, T.borderControl),
                )
            }
        }
    }
}

@Composable
private fun Logo(scale: PictureScale) {
    Image(painterResource(R.drawable.tasty_logo), contentDescription = null, modifier = Modifier.size(scale.of(LOGO)))
}

@Composable
private fun Dot(scale: PictureScale) {
    Box(Modifier.size(scale.of(BUTTON)).background(T.textSecondary, RoundedCornerShape(T.radiusSm)))
}

// The parts of the picture, in dp of the screen it shows.
private const val TAB_BAR = 34
private const val TAB_BAR_INSET = 10
private const val TAB_BAR_GAP = 14
private const val SIDE_INSET = 14
private const val ACROSS_INSET = 12
private const val GAP = 16
private const val LOGO = 22
private const val BUTTON = 12
private const val LIST_BUTTON = 22
private const val ROW = 8

/** A workspace row's share of its sidebar's width. */
private const val ROW_SHARE = 0.6f

/** How many of each the picture draws at most. */
private const val WORKSPACES = 3
private const val SIDE_BUTTONS = 3
private const val ACROSS_BUTTONS = 5
