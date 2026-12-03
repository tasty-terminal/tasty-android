package dev.tasty.android.ui.parts

import android.provider.Settings
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.tasty.android.ui.TastyTokens as T

/** Where the filled part of a progress bar lies, each as a share of the bar's length. */
internal data class BarPart(
    val start: Float,
    val length: Float,
)

internal object ProgressSlide {
    /** The share of the bar an indeterminate part covers. */
    const val LENGTH = 1f / 3f

    /** Where the part stands when motion is reduced, as a share of its way from start to end. */
    const val STILL_AT = 0.3f

    /**
     * The part to fill. With a [value] it is that share from the start, kept between none and all.
     * Without one it is the sliding third, [at] of its way from the start to the end.
     */
    fun part(
        value: Float?,
        at: Float,
    ): BarPart =
        if (value == null) {
            BarPart(at.coerceIn(0f, 1f) * (1f - LENGTH), LENGTH)
        } else {
            BarPart(0f, value.coerceIn(0f, 1f))
        }
}

/**
 * A thin progress bar. With a [value] from 0 to 1 it fills that share. Without one it is
 * indeterminate: a third of its length slides from start to end and starts again, one pass per
 * `spinner-duration`. When the system's animations are turned off the part stands still.
 */
@Composable
fun ProgressBar(
    modifier: Modifier = Modifier,
    value: Float? = null,
) {
    val at = if (value == null) slidePosition() else null
    val semantics = if (value == null) Modifier.progressSemantics() else Modifier.progressSemantics(value)
    Canvas(modifier.fillMaxWidth().height(T.progressHeight).then(semantics)) {
        val radius = CornerRadius(T.progressRadius.toPx())
        drawRoundRect(T.surfaceRaised, cornerRadius = radius)
        val part = ProgressSlide.part(value, at?.value ?: 0f)
        drawRoundRect(
            color = T.progressFillBg,
            topLeft = Offset(size.width * part.start, 0f),
            size = Size(size.width * part.length, size.height),
            cornerRadius = radius,
        )
    }
}

/** The place of the sliding part, read when the bar is drawn so a frame does not recompose it. */
@Composable
private fun slidePosition(): State<Float> {
    val resolver = LocalContext.current.contentResolver
    val scale = remember(resolver) { Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) }
    if (scale == 0f) {
        return StillPosition
    }
    val pass = tween<Float>(T.SPINNER_DURATION_MILLIS, easing = LinearEasing)
    return rememberInfiniteTransition(label = "progress").animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(pass, RepeatMode.Restart),
        label = "slide",
    )
}

private object StillPosition : State<Float> {
    override val value: Float = ProgressSlide.STILL_AT
}

/**
 * A row unit that says what is in progress, for work started from a row: the [label], an optional
 * [cancel] button at its end, and the bar on the row's bottom edge.
 */
@Composable
fun ProgressRow(
    label: String,
    modifier: Modifier = Modifier,
    value: Float? = null,
    cancel: (@Composable () -> Unit)? = null,
) {
    Box(
        modifier
            .fillMaxWidth()
            .height(T.androidPopupRowHeight)
            .semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        Row(
            Modifier.fillMaxSize().padding(start = T.androidPopupPaddingX, end = T.spaceSm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(T.spaceMd),
        ) {
            LineText(label, T.androidPopupFontSize, T.textPrimary, Modifier.weight(1f))
            cancel?.invoke()
        }
        ProgressBar(Modifier.align(Alignment.BottomStart), value)
    }
}

/**
 * Takes the place of the content while a screen opens or loads: the [title] of what is in
 * progress, the bar, an optional [body] with more about it, and [actions], which are full width
 * [FrameButton]s with the screen's own Cancel first. It fills the area it is given and stands in
 * its middle; when it is taller than the area, it scrolls.
 */
@Composable
fun ProgressBlock(
    title: String,
    modifier: Modifier = Modifier,
    body: String? = null,
    value: Float? = null,
    actions: (@Composable ColumnScope.() -> Unit)? = null,
) {
    CenteredBlock(modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
        Text(
            text = title,
            style = lineStyle(T.androidPopupFontSize, T.textPrimary, T.fontWeightSemibold),
            textAlign = TextAlign.Center,
        )
        ProgressBar(value = value)
        if (body != null) {
            Text(text = body, style = lineStyle(T.fontSizeBody, T.textSecondary), textAlign = TextAlign.Center)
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
 * A block in the middle of the area it fills, as wide as a popup at most, its parts centred in a
 * column. The area scrolls when the block is taller than it.
 */
@Composable
internal fun CenteredBlock(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    BoxWithConstraints(modifier.fillMaxSize()) {
        // An area without a height of its own, such as a scrolling one, is as tall as the block.
        val least = if (constraints.hasBoundedHeight) maxHeight else 0.dp
        Box(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .heightIn(min = least)
                .padding(horizontal = T.androidPopupPaddingX, vertical = T.spaceXl),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                Modifier.widthIn(max = T.androidPopupMaxWidth).fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(T.spaceMd),
                content = content,
            )
        }
    }
}
