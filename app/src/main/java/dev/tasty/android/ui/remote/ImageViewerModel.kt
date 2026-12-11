package dev.tasty.android.ui.remote

import android.graphics.Bitmap
import androidx.annotation.WorkerThread
import dev.tasty.android.net.AttemptInfo
import dev.tasty.android.net.AttemptStatus
import dev.tasty.android.net.CloseReason
import dev.tasty.android.net.OpenFailure
import dev.tasty.android.net.OpenResult
import dev.tasty.android.net.ReopenReason
import dev.tasty.android.net.SshNotice
import dev.tasty.android.net.StopReason
import dev.tasty.android.remote.files.DecodeTarget
import dev.tasty.android.remote.files.FileFormat
import dev.tasty.android.remote.files.ImageDecode
import dev.tasty.android.remote.files.ImageResult
import dev.tasty.android.remote.files.ReadMode
import dev.tasty.android.remote.files.Received
import dev.tasty.android.remote.files.Receiving
import dev.tasty.android.remote.files.SizeLimit
import dev.tasty.android.remote.files.TextureLimit
import dev.tasty.android.remote.files.Viewer
import dev.tasty.android.remote.files.ViewerDispatch
import dev.tasty.android.remote.files.ViewerFailure
import dev.tasty.android.remote.files.textureTarget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** An image on screen: its pixels, and the size the image names, which the bitmap may be smaller than. */
class ShownImage(
    val bitmap: Bitmap,
    val width: Int,
    val height: Int,
)

/** What takes the image's place, or the image. */
sealed interface ImageBody {
    /** Receiving: [received] bytes of [size] (null: the server gave none). */
    data class Receiving(
        val received: Long,
        val size: ULong?,
    ) : ImageBody

    /** Opening again, in line behind [ahead] (null between two). */
    data class Queued(
        val ahead: AttemptInfo?,
    ) : ImageBody

    data class Shown(
        val image: ShownImage,
    ) : ImageBody

    data class Failed(
        val fault: ImageFault,
    ) : ImageBody
}

/** Why the viewer shows no image. */
sealed interface ImageFault {
    /** The SFTP session did not open. */
    data class Open(
        val failure: OpenFailure,
    ) : ImageFault

    /** Receiving or decoding the file gave no image. */
    data class File(
        val failure: ViewerFailure,
    ) : ImageFault

    /** Closed in the background; it opens again once when the app comes back and receives again. */
    data object Background : ImageFault

    data class NoNetwork(
        val back: Boolean,
    ) : ImageFault

    data object NetworkChanged : ImageFault
}

/** What the viewer shows: the image or what takes its place, and the band of a wait for a network. */
data class ImageViewerState(
    val body: ImageBody,
    val noNetwork: Boolean = false,
)

/** Turns received bytes into pixels; a test gives its own. */
fun interface ImageDecoding {
    @WorkerThread
    fun decode(
        bytes: ByteArray,
        viewer: Viewer.Image,
        target: DecodeTarget,
    ): ImageResult
}

/**
 * The image viewer of [file]: it opens an SFTP session of its own, receives the file within the
 * image limits and closes the session, then decodes the bytes. Once the image is on screen it holds
 * no session, so a connection lost after that changes nothing here. A cancel while it receives,
 * opens again or waits in line closes the viewer ([closed]). A session the app closed in the
 * background opens again once when the app comes back and receives again. Reconnect and Try again
 * receive again.
 *
 * The bitmap is within the decode target; a bitmap with a side longer than the GPU takes
 * ([textureSide]) is decoded again, smaller, so it can be drawn.
 */
class ImageViewerModel(
    private val file: ViewerFile,
    private val line: FilesLine,
    private val decoding: ImageDecoding =
        ImageDecoding { bytes, viewer, target -> ImageDecode.decode(bytes, viewer, target = target) },
    private val textureSide: () -> Int? = { TextureLimit.maxSide },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) : ScreenOwner,
    FileViewer {
    override val kind = OwnerKind.Viewer

    private val shown = MutableStateFlow(ImageViewerState(ImageBody.Receiving(0, file.size)))

    /** What the page shows now. */
    val state: StateFlow<ImageViewerState> = shown.asStateFlow()

    private val closing = MutableStateFlow(false)

    /** True once a cancel closed the viewer: the page goes back to Explorer. */
    val closed: StateFlow<Boolean> = closing.asStateFlow()

    // Guarded by this.
    private var turn = 0L
    private var attempt: FilesAttempt? = null
    private var receiving: Receiving? = null
    private var session: FilesSession? = null
    private var reopen = false
    private var ended = false
    private var watch: Job? = null

    /** Opens, receives and decodes the file. */
    override fun start() {
        val mine =
            synchronized(this) {
                if (ended) return
                reopen = false
                ++turn
            }
        shown.value = ImageViewerState(ImageBody.Receiving(0, file.size))
        scope.launch { run(mine) }
    }

    /** Reconnect or Try again: receives the file again. */
    fun retry() = start()

    @WorkerThread
    private fun run(mine: Long) {
        val open = line.start(this)
        synchronized(this) {
            if (ended || mine != turn) open.cancel()
            attempt = open
            watch?.cancel()
            watch = scope.launch { open.status.collect { showStatus(mine, it) } }
        }
        val result = open.await()
        synchronized(this) {
            if (attempt === open) attempt = null
            watch?.cancel()
        }
        when (result) {
            is OpenResult.Opened -> receive(mine, result.value)
            is OpenResult.Failed -> failedOpen(mine, result.failure)
            is OpenResult.Stopped -> stopped(mine, result.reason)
        }
    }

    private fun current(mine: Long) = synchronized(this) { !ended && mine == turn }

    private fun showStatus(
        mine: Long,
        status: AttemptStatus,
    ) {
        if (!current(mine)) return
        val body =
            when (status) {
                // Only a wait behind another screen is shown; the receiving block stands for the rest.
                is AttemptStatus.Waiting -> ImageBody.Queued(status.ahead)

                is AttemptStatus.Held, is AttemptStatus.Running -> ImageBody.Receiving(0, file.size)

                is AttemptStatus.Done -> return
            }
        shown.update { if (it.body is ImageBody.Receiving || it.body is ImageBody.Queued) it.copy(body = body) else it }
    }

    @WorkerThread
    private fun receive(
        mine: Long,
        opened: FilesSession,
    ) {
        val reading = opened.files.receive(file.path, SizeLimit.IMAGE, ReadMode.Ranges, file.size)
        val kept =
            synchronized(this) {
                if (ended || mine != turn) {
                    false
                } else {
                    session = opened
                    receiving = reading
                    true
                }
            }
        if (!kept) {
            opened.close()
            return
        }
        shown.update { it.copy(body = ImageBody.Receiving(0, file.size)) }
        val received =
            reading.run { count ->
                if (current(mine)) shown.update { it.copy(body = ImageBody.Receiving(count, file.size)) }
            }
        synchronized(this) {
            if (session === opened) session = null
            if (receiving === reading) receiving = null
        }
        // The bytes are all that is kept: the session closes before the decode.
        opened.close()
        if (!current(mine)) return
        when (received) {
            is Received.Bytes -> {
                decode(mine, received.bytes)
            }

            is Received.Failed -> {
                // The app closed it: its notice said why.
                if (received.failure !is ViewerFailure.Closed) fault(ImageFault.File(received.failure))
            }

            Received.Cancelled -> {
                Unit
            }
        }
    }

    @WorkerThread
    private fun decode(
        mine: Long,
        bytes: ByteArray,
    ) {
        val viewer = ViewerDispatch.viewerOf(file.name) as? Viewer.Image
        if (viewer == null) {
            val format = FileFormat.of(file.name)
            fault(ImageFault.File(ViewerFailure.Unsupported(format)))
            return
        }
        var result = decoding.decode(bytes, viewer, DecodeTarget.DRAWABLE)
        val side = textureSide()
        val first = result as? ImageResult.Decoded
        if (first != null && side != null) {
            val smaller = textureTarget(first.width, first.height, side)
            if (smaller != null && maxOf(first.bitmap.width, first.bitmap.height) > side) {
                first.bitmap.recycle()
                result = decoding.decode(bytes, viewer, smaller)
            }
        }
        if (!current(mine)) {
            (result as? ImageResult.Decoded)?.bitmap?.recycle()
            return
        }
        when (result) {
            is ImageResult.Decoded -> {
                val image = ShownImage(result.bitmap, result.width, result.height)
                shown.update { ImageViewerState(ImageBody.Shown(image)) }
            }

            is ImageResult.Failed -> {
                fault(ImageFault.File(result.failure))
            }
        }
    }

    private fun failedOpen(
        mine: Long,
        failure: OpenFailure,
    ) {
        if (!current(mine)) return
        if (openFeedback(failure, QUIET_PLACE) == null) {
            closing.value = true
            return
        }
        fault(ImageFault.Open(failure))
    }

    private fun stopped(
        mine: Long,
        reason: StopReason,
    ) {
        if (!current(mine)) return
        when (reason) {
            StopReason.UserCancel,
            StopReason.PassphraseTimedOut,
            StopReason.ProfileChanged,
            StopReason.RegistrationChanged,
            -> {
                closing.value = true
            }

            StopReason.Background -> {
                closedInBackground()
            }

            StopReason.NetworkChanged -> {
                fault(ImageFault.NetworkChanged)
            }

            StopReason.NetworkLost -> {
                fault(ImageFault.NoNetwork(back = false))
            }

            StopReason.OwnerGone -> {
                Unit
            }
        }
    }

    private fun closedInBackground() {
        synchronized(this) { reopen = true }
        fault(ImageFault.Background)
        if (line.foreground()) reopenOn(ReopenReason.Foreground)
    }

    private fun fault(fault: ImageFault) {
        shown.update { ImageViewerState(ImageBody.Failed(fault)) }
    }

    /** Cancel: stops what runs; the viewer closes. */
    fun cancel() {
        val (open, reading) = synchronized(this) { attempt to receiving }
        reading?.cancel()
        open?.cancel()
        closing.value = true
    }

    /** Cancels the attempt the viewer waits behind, when it is still [ahead]. */
    fun cancelAhead(ahead: AttemptInfo) {
        synchronized(this) { attempt }?.cancelAhead(ahead)
    }

    override fun onNotice(notice: SshNotice) {
        when (notice) {
            is SshNotice.Closed -> {
                closedByApp(notice.reason)
            }

            is SshNotice.NetworkMissing -> {
                shown.update { if (it.body is ImageBody.Receiving) it.copy(noNetwork = true) else it }
            }

            is SshNotice.CanReopen -> {
                reopenOn(notice.reason)
            }
        }
    }

    private fun closedByApp(reason: CloseReason) {
        val had = synchronized(this) { session.also { session = null } } != null
        // An image on screen holds no session; an attempt that was stopped says so itself.
        if (!had) return
        when (reason) {
            CloseReason.Background -> closedInBackground()
            CloseReason.NetworkChanged -> fault(ImageFault.NetworkChanged)
            CloseReason.NetworkLost -> fault(ImageFault.NoNetwork(back = false))
            CloseReason.ProfileRemoved -> fault(ImageFault.Open(OpenFailure.ProfileMissing))
            CloseReason.Owner, CloseReason.Late, CloseReason.Ended -> Unit
        }
    }

    private fun reopenOn(reason: ReopenReason) {
        when (reason) {
            ReopenReason.Foreground -> {
                val again = synchronized(this) { reopen.also { reopen = false } }
                if (again) start()
            }

            ReopenReason.NetworkAppeared, ReopenReason.NetworkReturned -> {
                val closed = ImageBody.Failed(ImageFault.NoNetwork(back = false))
                shown.update {
                    when {
                        it.body == closed -> ImageViewerState(ImageBody.Failed(ImageFault.NoNetwork(back = true)))
                        it.noNetwork -> it.copy(noNetwork = false)
                        else -> it
                    }
                }
            }

            ReopenReason.NetworkSettled -> {
                Unit
            }
        }
    }

    /** Ends the viewer: what runs stops and the session closes. Off the main thread. */
    @WorkerThread
    override fun end() {
        val reading =
            synchronized(this) {
                ended = true
                reopen = false
                receiving
            }
        reading?.cancel()
        line.release(this)
        scope.cancel()
    }

    private companion object {
        val QUIET_PLACE = FeedbackPlace("", 0) { FeedbackAction.TryAgain }
    }
}
