package dev.tasty.android.ui.remote

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import dev.tasty.android.ui.TastyIcons
import dev.tasty.android.ui.parts.FeedbackTone
import dev.tasty.android.ui.parts.FrameButton
import dev.tasty.android.ui.parts.ListRow
import dev.tasty.android.ui.parts.PageFrame
import dev.tasty.android.ui.parts.ProgressBlock
import dev.tasty.android.ui.parts.RowValue
import dev.tasty.android.ui.parts.TitleAction
import io.github.tasty_terminal.tasty.R
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt
import dev.tasty.android.ui.TastyTokens as T

/** How far two fingers zoom: 800%, eight screen pixels for one image pixel. */
const val MAX_ZOOM = 8f

/**
 * The zoom that fits an image of [width] × [height] image pixels into an area of [areaWidth] ×
 * [areaHeight] screen pixels, keeping its shape: never above 100%, so a small image is not enlarged.
 */
fun fitZoom(
    width: Int,
    height: Int,
    areaWidth: Float,
    areaHeight: Float,
): Float {
    if (width <= 0 || height <= 0 || areaWidth <= 0f || areaHeight <= 0f) return 1f
    return minOf(1f, areaWidth / width, areaHeight / height)
}

/**
 * The image viewer of [file] in [state]: the image on the page ground with its info row, or what
 * takes its place. Two fingers zoom from fitted to [MAX_ZOOM] and move the image; Fit goes back to
 * fitted. Cancel and Back close the viewer ([onBack] and the Cancel action).
 */
@Composable
fun ImageViewerContent(
    file: ViewerFile,
    state: ImageViewerState,
    place: FeedbackPlace,
    maybeLost: Boolean,
    onBack: () -> Unit,
    onAction: (FeedbackAction) -> Unit,
) {
    val body = state.body
    val image = (body as? ImageBody.Shown)?.image
    // Null while fitted; else screen pixels for one image pixel.
    var zoom by remember(image) { mutableStateOf<Float?>(null) }
    var offset by remember(image) { mutableStateOf(Offset.Zero) }
    val fit =
        TitleAction(TastyIcons.fit, stringResource(R.string.image_fit), image != null && zoom != null) {
            zoom = null
            offset = Offset.Zero
        }
    val bar: (@Composable () -> Unit)? =
        image?.let { shown ->
            {
                InfoRow(shown, file.size, zoom)
            }
        }
    PageFrame(file.name, onBack, sub = file.path, subIsPath = true, actions = listOf(fit), bar = bar) {
        val receiving = body is ImageBody.Receiving
        if (state.noNetwork && receiving) {
            FeedbackBand(
                Feedback(
                    FeedbackTone.Warning,
                    words(R.string.conn_no_network_title),
                    words(R.string.conn_no_network_wait),
                ),
                onAction = {},
            )
        }
        if (maybeLost && receiving) {
            FeedbackBand(Feedback(FeedbackTone.Warning, body = words(R.string.conn_maybe_lost_band)), onAction = {})
        }
        when (body) {
            is ImageBody.Receiving -> {
                ReceivingBlock(body.received, body.size, onAction)
            }

            is ImageBody.Queued -> {
                OpeningBlock(
                    queued = true,
                    ahead = body.ahead?.let { queuedWords(it) },
                    alias = place.alias,
                    onAction = onAction,
                )
            }

            is ImageBody.Shown -> {
                ImageArea(
                    body.image,
                    zoom,
                    offset,
                    onChange = { nextZoom, nextOffset ->
                        zoom = nextZoom
                        offset = nextOffset
                    },
                )
            }

            is ImageBody.Failed -> {
                val fault = body.fault
                imageFeedback(fault, file.name, place)?.let { feedback ->
                    FeedbackReplace(
                        feedback,
                        onAction = onAction,
                        enabled = { action ->
                            action != FeedbackAction.Reconnect || fault != ImageFault.NoNetwork(back = false)
                        },
                    )
                }
            }
        }
    }
}

/**
 * The receiving block of a viewer: [received] bytes of [size] as the share and the amount when the
 * size is known, the amount alone when not, and Cancel.
 */
@Composable
internal fun ReceivingBlock(
    received: Long,
    size: ULong?,
    onAction: (FeedbackAction) -> Unit,
) {
    val amount =
        if (size != null) {
            stringResource(R.string.recv_amount_known, FileValues.size(received), FileValues.size(size))
        } else {
            stringResource(R.string.recv_amount_unknown, FileValues.size(received))
        }
    val share =
        size?.takeIf { it > 0u }?.let { (received.toDouble() / it.toDouble()).coerceIn(0.0, 1.0).toFloat() }
    ProgressBlock(
        stringResource(R.string.recv_title),
        body = amount,
        value = share,
        actions = {
            FrameButton(stringResource(R.string.btn_cancel), { onAction(FeedbackAction.Cancel) }, block = true)
        },
    )
}

/** The row under the image: its dimensions and size, and the zoom at its end. */
@Composable
private fun InfoRow(
    image: ShownImage,
    size: ULong?,
    zoom: Float?,
) {
    val dimensions = stringResource(R.string.image_dimensions, image.width, image.height)
    val name = listOfNotNull(dimensions, size?.let(FileValues::size)).joinToString(" · ")
    val end = zoom?.let { "${(it * 100).roundToInt()}%" } ?: stringResource(R.string.image_zoom_fit)
    ListRow(name = name, modifier = Modifier.fillMaxWidth(), end = { RowValue(end) }, rule = true)
}

/**
 * The image in the middle of the area, on the page ground, fitted or at [zoom] and moved by
 * [offset] from the middle. An image with transparent parts has a checker under its own rectangle.
 */
@Composable
private fun ImageArea(
    image: ShownImage,
    zoom: Float?,
    offset: Offset,
    onChange: (Float?, Offset) -> Unit,
) {
    val bitmap = remember(image) { image.bitmap.asImageBitmap() }
    val cell = with(LocalDensity.current) { T.spaceSm.toPx() }
    // The gesture reads the zoom and the offset as they are when the fingers move.
    val shownZoom by rememberUpdatedState(zoom)
    val shownOffset by rememberUpdatedState(offset)
    val change by rememberUpdatedState(onChange)
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val areaWidth = constraints.maxWidth.toFloat()
        val areaHeight = constraints.maxHeight.toFloat()
        val fitted = fitZoom(image.width, image.height, areaWidth, areaHeight)
        val scale = zoom ?: fitted
        val gestures =
            Modifier.pointerInput(image, areaWidth, areaHeight) {
                detectTransformGestures { centroid, pan, gestureZoom, _ ->
                    val before = shownZoom ?: fitted
                    val after = (before * gestureZoom).coerceIn(fitted, max(fitted, MAX_ZOOM))
                    val middle = Offset(areaWidth / 2, areaHeight / 2)
                    // The image point under the fingers stays under them.
                    val moved = centroid - middle - (centroid - middle - shownOffset) * (after / before) + pan
                    if (after <= fitted) {
                        change(null, Offset.Zero)
                    } else {
                        change(after, clampOffset(moved, image, after, areaWidth, areaHeight))
                    }
                }
            }
        // A zoomed image is cut at the edges of its area, not drawn over the title row.
        Canvas(Modifier.fillMaxSize().clipToBounds().then(gestures)) {
            val width = image.width * scale
            val height = image.height * scale
            val shift = if (zoom == null) Offset.Zero else offset
            val left = (size.width - width) / 2 + shift.x
            val top = (size.height - height) / 2 + shift.y
            val rect = Rect(left, top, left + width, top + height)
            if (image.bitmap.hasAlpha()) checker(rect, cell)
            drawImage(
                bitmap,
                srcOffset = IntOffset.Zero,
                srcSize = IntSize(bitmap.width, bitmap.height),
                dstOffset = IntOffset(rect.left.roundToInt(), rect.top.roundToInt()),
                dstSize = IntSize(max(1, width.roundToInt()), max(1, height.roundToInt())),
            )
        }
    }
}

/** [offset] kept so a zoomed image larger than the area does not leave its edge; a smaller side stays centred. */
private fun clampOffset(
    offset: Offset,
    image: ShownImage,
    scale: Float,
    areaWidth: Float,
    areaHeight: Float,
): Offset {
    val spareX = max(0f, (image.width * scale - areaWidth) / 2)
    val spareY = max(0f, (image.height * scale - areaHeight) / 2)
    return Offset(offset.x.coerceIn(-spareX, spareX), offset.y.coerceIn(-spareY, spareY))
}

/** A checker of the two canon grounds in squares of [cell], under [rect] only, drawn where it is seen. */
private fun DrawScope.checker(
    rect: Rect,
    cell: Float,
) {
    val seen = rect.intersect(Rect(Offset.Zero, size))
    if (seen.isEmpty || cell <= 0f) return
    clipRect(seen.left, seen.top, seen.right, seen.bottom) {
        val firstColumn = floor((seen.left - rect.left) / cell).toInt()
        val firstRow = floor((seen.top - rect.top) / cell).toInt()
        var row = firstRow
        while (rect.top + row * cell < seen.bottom) {
            var column = firstColumn
            while (rect.left + column * cell < seen.right) {
                val color = if ((row + column) % 2 == 0) T.bgSidebar else T.surfaceRaised
                drawRect(color, Offset(rect.left + column * cell, rect.top + row * cell), Size(cell, cell))
                column++
            }
            row++
        }
    }
}
