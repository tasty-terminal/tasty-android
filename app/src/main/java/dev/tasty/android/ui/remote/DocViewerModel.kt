package dev.tasty.android.ui.remote

import androidx.annotation.WorkerThread
import dev.tasty.android.net.AttemptInfo
import dev.tasty.android.net.AttemptStatus
import dev.tasty.android.net.CloseReason
import dev.tasty.android.net.OpenFailure
import dev.tasty.android.net.OpenResult
import dev.tasty.android.net.ReopenReason
import dev.tasty.android.net.SshNotice
import dev.tasty.android.net.StopReason
import dev.tasty.android.remote.files.FileFormat
import dev.tasty.android.remote.files.ReadMode
import dev.tasty.android.remote.files.Received
import dev.tasty.android.remote.files.Receiving
import dev.tasty.android.remote.files.SizeLimit
import dev.tasty.android.remote.files.ViewerFailure
import dev.tasty.android.remote.viewer.BlockedKind
import dev.tasty.android.remote.viewer.DocDrawn
import dev.tasty.android.remote.viewer.DocEvent
import dev.tasty.android.remote.viewer.DocKind
import dev.tasty.android.remote.viewer.DocRenderer
import dev.tasty.android.remote.viewer.DocRendering
import dev.tasty.android.remote.viewer.DocReply
import dev.tasty.android.remote.viewer.DocResource
import dev.tasty.android.remote.viewer.DocResourceListener
import dev.tasty.android.remote.viewer.DocResources
import dev.tasty.android.remote.viewer.WebViewFailure
import dev.tasty.android.remote.viewer.blockedKind
import dev.tasty.android.remote.viewer.webViewFailure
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

/** What takes the document's place, or the document. */
sealed interface DocBody {
    /** Receiving the body: [received] bytes of [size] (null: the server gave none). */
    data class Receiving(
        val received: Long,
        val size: ULong?,
    ) : DocBody

    /** Opening again, in line behind [ahead] (null between two). */
    data class Queued(
        val ahead: AttemptInfo?,
    ) : DocBody

    /** The document, drawn in its frame. */
    class Shown(
        val drawn: DocDrawn,
    ) : DocBody

    data class Failed(
        val fault: DocFault,
    ) : DocBody
}

/** Why the viewer shows no document. */
sealed interface DocFault {
    /** The SFTP session did not open. */
    data class Open(
        val failure: OpenFailure,
    ) : DocFault

    /** Receiving the body gave no bytes to show. */
    data class File(
        val failure: ViewerFailure,
    ) : DocFault

    /** The bytes are not a document of the format the name says, or the frame's renderer ended. */
    data class Doc(
        val failure: WebViewFailure,
    ) : DocFault

    /** Closed in the background while receiving; it opens again once when the app comes back. */
    data object Background : DocFault

    data class NoNetwork(
        val back: Boolean,
    ) : DocFault

    data object NetworkChanged : DocFault
}

/**
 * The bands over a shown document: the kinds of what the app blocked it from loading, and whether
 * it was left empty past its limit. A band the user closed shows again only when a new kind is
 * added to it; the emptied band has no kinds, so once closed it stays closed.
 */
data class DocBands(
    val blocked: Set<BlockedKind> = emptySet(),
    /** The kinds the blocked band showed when it was closed; null while it was not. */
    val blockedClosed: Set<BlockedKind>? = null,
    val emptied: Boolean = false,
    val emptiedClosed: Boolean = false,
) {
    /** The kinds of the blocked band in its order, empty while the band is not shown. */
    val blockedShown: List<BlockedKind>
        get() =
            if (blocked.isEmpty() || blocked == blockedClosed) {
                emptyList()
            } else {
                BlockedKind.entries.filter { it in blocked }
            }

    val emptiedShown: Boolean get() = emptied && !emptiedClosed

    fun withBlocked(kind: BlockedKind): DocBands = if (kind in blocked) this else copy(blocked = blocked + kind)
}

/** What the viewer shows: the document or what takes its place, its bands, and the band of a wait for a network. */
data class DocViewerState(
    val body: DocBody,
    val bands: DocBands = DocBands(),
    val noNetwork: Boolean = false,
)

/**
 * The document viewer of [file], a Markdown, HTML or SVG file ([format]): it opens an SFTP session
 * of its own, receives the body within the document limits ([SizeLimit.DOCUMENT]) in pieces, and
 * renders it with [renderer]. Unlike the image viewer it keeps its session once the document is
 * shown: the document's images, styles and fonts are read through it ([resource]). From then on
 * the document stays whatever happens to the connection (decided 2026-12-04, C22): no connection
 * state replaces it and no band names it; what it still asks for after the session is gone gets a
 * loading error ([DocResources]).
 *
 * While the body is received, the image viewer's rules hold: a cancel while it receives, opens
 * again or waits in line closes the viewer ([closed]); a session the app closed in the background
 * opens again once when the app comes back and receives again; Reconnect and Try again receive
 * again.
 *
 * The bands: what the frame refused ([observed]), what the renderer replaced and what was read
 * as blocked add their kinds to the blocked band; the document's resources past its limit show
 * the emptied band.
 */
class DocViewerModel(
    private val file: ViewerFile,
    private val format: FileFormat,
    private val line: FilesLine,
    private val renderer: DocRenderer,
    /** The words of a failed image box, in the app's language. */
    private val imageFailedWords: String,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    /** Runs at the end, after the session is released: what the renderer holds goes. */
    private val onEnd: () -> Unit = {},
) : ScreenOwner,
    FileViewer {
    override val kind = OwnerKind.Viewer

    private val shown = MutableStateFlow(DocViewerState(DocBody.Receiving(0, file.size)))

    /** What the page shows now. */
    val state: StateFlow<DocViewerState> = shown.asStateFlow()

    private val closing = MutableStateFlow(false)

    /** True once a cancel closed the viewer: the page goes back to the screen that opened it. */
    val closed: StateFlow<Boolean> = closing.asStateFlow()

    /** The kind of page the document is. */
    val docKind: DocKind =
        when (format) {
            FileFormat.Markdown -> DocKind.Markdown

            FileFormat.Html -> DocKind.Html

            FileFormat.Svg -> DocKind.Svg

            FileFormat.Png, FileFormat.Jpeg, FileFormat.Gif, FileFormat.Webp, FileFormat.Bmp, FileFormat.Ico,
            FileFormat.Tiff,
            -> throw IllegalArgumentException("not a document format: $format")
        }

    // Guarded by this.
    private var turn = 0L
    private var attempt: FilesAttempt? = null
    private var receiving: Receiving? = null
    private var session: FilesSession? = null
    private var resources: DocResources? = null
    private var reopen = false
    private var ended = false
    private var watch: Job? = null

    /** Opens, receives and renders the document. */
    override fun start() {
        val (mine, before) =
            synchronized(this) {
                if (ended) return
                reopen = false
                resources = null
                ++turn to session.also { session = null }
            }
        shown.value = DocViewerState(DocBody.Receiving(0, file.size))
        scope.launch {
            before?.close()
            run(mine)
        }
    }

    /** Reconnect or Try again: receives the document again. */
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
                is AttemptStatus.Waiting -> DocBody.Queued(status.ahead)

                is AttemptStatus.Held, is AttemptStatus.Running -> DocBody.Receiving(0, file.size)

                is AttemptStatus.Done -> return
            }
        shown.update { if (it.body is DocBody.Receiving || it.body is DocBody.Queued) it.copy(body = body) else it }
    }

    @WorkerThread
    private fun receive(
        mine: Long,
        opened: FilesSession,
    ) {
        val reading = opened.files.receive(file.path, SizeLimit.DOCUMENT, ReadMode.Pieces, file.size)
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
        shown.update { it.copy(body = DocBody.Receiving(0, file.size)) }
        val received =
            reading.run { count ->
                if (current(mine)) shown.update { it.copy(body = DocBody.Receiving(count, file.size)) }
            }
        synchronized(this) { if (receiving === reading) receiving = null }
        if (!current(mine)) return
        when (received) {
            is Received.Bytes -> {
                render(mine, opened, received.bytes)
            }

            is Received.Failed -> {
                drop(opened)
                // The app closed it: its notice said why.
                if (received.failure !is ViewerFailure.Closed) fault(DocFault.File(received.failure))
            }

            Received.Cancelled -> {
                drop(opened)
            }
        }
    }

    /** Renders the bytes and shows the document, keeping [opened] for its resources. */
    @WorkerThread
    private fun render(
        mine: Long,
        opened: FilesSession,
        bytes: ByteArray,
    ) {
        when (val rendering = renderer.render(format, file.path, bytes)) {
            is DocRendering.Drawn -> {
                val drawn = rendering.drawn
                val listener =
                    object : DocResourceListener {
                        override fun blocked(kind: BlockedKind) = addBlocked(mine, kind)

                        override fun emptied() {
                            if (current(mine)) shown.update { it.copy(bands = it.bands.copy(emptied = true)) }
                        }
                    }
                val answers =
                    DocResources(opened.files.source, drawn.page.kind, drawn.page.path, imageFailedWords, listener)
                synchronized(this) {
                    if (ended || mine != turn) return@synchronized
                    resources = answers
                    shown.update {
                        var bands = DocBands()
                        for (kind in drawn.blocked) bands = bands.withBlocked(kind)
                        DocViewerState(DocBody.Shown(drawn), bands)
                    }
                }
            }

            is DocRendering.Failed -> {
                drop(opened)
                if (current(mine)) fault(DocFault.Doc(rendering.failure))
            }
        }
    }

    /** Closes [opened] when it is the session held. */
    @WorkerThread
    private fun drop(opened: FilesSession) {
        synchronized(this) { if (session === opened) session = null }
        opened.close()
    }

    private fun addBlocked(
        mine: Long,
        kind: BlockedKind,
    ) {
        if (current(mine)) shown.update { it.copy(bands = it.bands.withBlocked(kind)) }
    }

    /**
     * The answer to a resource the frame of the shown document asks for, read through the
     * document's session. Called on a WebView thread; blocks while the remote is read.
     */
    @WorkerThread
    fun resource(resource: DocResource): DocReply {
        val answers = synchronized(this) { resources } ?: return DocReply.Failed
        return answers.answer(resource)
    }

    /** Something the frame of the shown document saw: a refused load adds its kind, a renderer that ended fails. */
    fun observed(event: DocEvent) {
        val mine = synchronized(this) { turn }
        if (event is DocEvent.Request) {
            blockedKind(event)?.let { addBlocked(mine, it) }
            return
        }
        val failure = webViewFailure(event) ?: return
        if (current(mine)) fault(DocFault.Doc(failure))
    }

    /** Closes the blocked band; it shows again when a new kind is added. */
    fun closeBlocked() {
        shown.update { it.copy(bands = it.bands.copy(blockedClosed = it.bands.blocked)) }
    }

    /** Closes the emptied band. */
    fun closeEmptied() {
        shown.update { it.copy(bands = it.bands.copy(emptiedClosed = true)) }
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
        fault(DocFault.Open(failure))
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
                fault(DocFault.NetworkChanged)
            }

            StopReason.NetworkLost -> {
                fault(DocFault.NoNetwork(back = false))
            }

            StopReason.OwnerGone -> {
                Unit
            }
        }
    }

    private fun closedInBackground() {
        synchronized(this) { reopen = true }
        fault(DocFault.Background)
        if (line.foreground()) reopenOn(ReopenReason.Foreground)
    }

    private fun fault(fault: DocFault) {
        shown.update { DocViewerState(DocBody.Failed(fault)) }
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
                shown.update { if (it.body is DocBody.Receiving) it.copy(noNetwork = true) else it }
            }

            is SshNotice.CanReopen -> {
                reopenOn(notice.reason)
            }
        }
    }

    private fun closedByApp(reason: CloseReason) {
        val had =
            synchronized(this) {
                // A shown document stays as it is (C22): what it still asks for gets a loading error.
                if (resources != null) return
                session.also { session = null }
            } != null
        // An attempt that was stopped says so itself.
        if (!had) return
        when (reason) {
            CloseReason.Background -> closedInBackground()
            CloseReason.NetworkChanged -> fault(DocFault.NetworkChanged)
            CloseReason.NetworkLost -> fault(DocFault.NoNetwork(back = false))
            CloseReason.ProfileRemoved -> fault(DocFault.Open(OpenFailure.ProfileMissing))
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
                val closed = DocBody.Failed(DocFault.NoNetwork(back = false))
                shown.update {
                    when {
                        it.body == closed -> DocViewerState(DocBody.Failed(DocFault.NoNetwork(back = true)))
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
                resources = null
                session = null
                receiving
            }
        reading?.cancel()
        line.release(this)
        onEnd()
        scope.cancel()
    }

    private companion object {
        val QUIET_PLACE = FeedbackPlace("", 0) { FeedbackAction.TryAgain }
    }
}
