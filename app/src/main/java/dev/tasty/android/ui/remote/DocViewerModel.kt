package dev.tasty.android.ui.remote

import androidx.annotation.WorkerThread
import dev.tasty.android.net.AttemptInfo
import dev.tasty.android.net.AttemptStatus
import dev.tasty.android.net.CloseReason
import dev.tasty.android.net.OpenFailure
import dev.tasty.android.net.OpenResult
import dev.tasty.android.net.ReopenReason
import dev.tasty.android.net.SftpResult
import dev.tasty.android.net.SshNotice
import dev.tasty.android.net.StopReason
import dev.tasty.android.remote.files.FileFormat
import dev.tasty.android.remote.files.ReadMode
import dev.tasty.android.remote.files.Received
import dev.tasty.android.remote.files.Receiving
import dev.tasty.android.remote.files.SftpPath
import dev.tasty.android.remote.files.SftpSessionState
import dev.tasty.android.remote.files.SizeLimit
import dev.tasty.android.remote.files.SizeVerdict
import dev.tasty.android.remote.files.ViewerDispatch
import dev.tasty.android.remote.files.ViewerFailure
import dev.tasty.android.remote.files.sftpSessionState
import dev.tasty.android.remote.viewer.BlockedKind
import dev.tasty.android.remote.viewer.DocDrawn
import dev.tasty.android.remote.viewer.DocEvent
import dev.tasty.android.remote.viewer.DocKind
import dev.tasty.android.remote.viewer.DocLink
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

/**
 * The one band of a shown document's connection: gone, opening again, and how that ended. The
 * next state takes the place of the last; the document stays under each of them.
 */
sealed interface DocConnection {
    /** Gone, as the tapped link [text] found. The link stays out of logs, so this is no data class. */
    class Gone(
        val text: String,
    ) : DocConnection

    data object Opening : DocConnection

    /** Opening, in line behind [ahead] (null between two). */
    data class Queued(
        val ahead: AttemptInfo?,
    ) : DocConnection

    /** There again. */
    data object Opened : DocConnection

    /** It did not open. */
    data class Failed(
        val fault: DocFault,
    ) : DocConnection

    /** Whether the connection is being opened; its band then has Cancel and no close. */
    val underWay: Boolean
        get() =
            when (this) {
                is Opening, is Queued -> true
                is Gone, is Opened, is Failed -> false
            }
}

/**
 * What the viewer shows: the document or what takes its place, its bands, and whether the app has
 * no network ([noNetwork]). Over a shown document, [connection] is the band of its connection,
 * [link] the tapped link whose list is open, [linkResult] what came of a link and [ask] the size
 * question of a linked file; [connected] says whether the document's connection is there, as far
 * as the viewer knows.
 */
data class DocViewerState(
    val body: DocBody,
    val bands: DocBands = DocBands(),
    val noNetwork: Boolean = false,
    val connection: DocConnection? = null,
    val link: TappedLink? = null,
    val linkResult: LinkResult? = null,
    val ask: SizeAsk? = null,
    val connected: Boolean = true,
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
 * [reconnect] opens the connection of a shown document again and nothing else (decided
 * 2026-12-16): the document, its place and its other bands stay, nothing is received again and no
 * link is followed by itself. A cancel or a failure leaves the document too. An open the app
 * stopped in the background starts again once when the app comes back, as a receive does.
 *
 * While the body is received, the image viewer's rules hold: a cancel while it receives, opens
 * again or waits in line closes the viewer ([closed]); a session the app closed in the background
 * opens again once when the app comes back and receives again; Reconnect and Try again receive
 * again.
 *
 * The bands: what the frame refused ([observed]), what the renderer replaced and what was read
 * as blocked add their kinds to the blocked band; the document's resources past its limit show
 * the emptied band.
 *
 * A tapped link ([tapLink]) is read first; only a path of the remote other than the document's own
 * is asked for, with one stat on the document's session, and nothing changes on the screen until it
 * answers. While the connection opens again nothing is asked: the list has the copies only and says
 * what it waits for. Only the last link tapped counts. A linked file to show goes to [onOpen].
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
    private val onOpen: (ViewerFile) -> Unit = {},
) : ScreenOwner,
    FileViewer {
    override val kind = OwnerKind.Viewer

    private val shown = MutableStateFlow(DocViewerState(DocBody.Receiving(0, file.size)))

    /** What the page shows now. */
    val state: StateFlow<DocViewerState> = shown.asStateFlow()

    private val closing = MutableStateFlow(false)

    override val closed: StateFlow<Boolean> = closing.asStateFlow()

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

    // The number of the last link tapped. Guarded by this.
    private var tapped = 0L

    // The number of the last reconnect, whether it is under way, and the link whose tap found the
    // connection gone. Guarded by this.
    private var joining = 0L
    private var joins = false
    private var goneFor = ""

    /** Opens, receives and renders the document. */
    override fun start() {
        val (mine, before) =
            synchronized(this) {
                if (ended) return
                reopen = false
                resources = null
                joins = false
                ++joining
                ++turn to session.also { session = null }
            }
        shown.value = DocViewerState(DocBody.Receiving(0, file.size))
        scope.launch {
            before?.close()
            run(mine)
        }
    }

    /** Reconnect or Try again where no document is shown: receives it again. */
    fun retry() = start()

    @WorkerThread
    private fun run(mine: Long) {
        when (val result = open({ !ended && mine == turn }) { showStatus(mine, it) }) {
            is OpenResult.Opened -> receive(mine, result.value)
            is OpenResult.Failed -> failedOpen(mine, result.failure)
            is OpenResult.Stopped -> stopped(mine, result.reason)
        }
    }

    /**
     * Opens a session, telling [onStatus] where the attempt is. An attempt no longer [wanted], asked
     * under the lock once it started, is cancelled.
     */
    @WorkerThread
    private fun open(
        wanted: () -> Boolean,
        onStatus: (AttemptStatus) -> Unit,
    ): OpenResult<FilesSession> {
        val open = line.start(this)
        synchronized(this) {
            if (wanted()) {
                attempt = open
                watch?.cancel()
                watch = scope.launch { open.status.collect { onStatus(it) } }
            } else {
                open.cancel()
            }
        }
        val result = open.await()
        synchronized(this) {
            if (attempt === open) {
                attempt = null
                watch?.cancel()
            }
        }
        return result
    }

    /** Opens the connection of the shown document again; the document stays as it is. */
    fun reconnect() {
        val (mine, before) =
            synchronized(this) {
                if (ended || joins || resources == null || shown.value.body !is DocBody.Shown) return
                reopen = false
                joins = true
                shown.update { it.copy(connection = DocConnection.Opening, connected = false) }
                ++joining to session.also { session = null }
            }
        scope.launch {
            before?.close()
            join(mine)
        }
    }

    @WorkerThread
    private fun join(mine: Long) {
        when (val result = open({ !ended && mine == joining }) { showJoining(mine, it) }) {
            is OpenResult.Opened -> {
                val opened = result.value
                val keep = {
                    session = opened
                    resources?.source = opened.files.source
                }
                val kept = endJoin(mine, keep) { it.copy(connection = DocConnection.Opened, connected = true) }
                if (!kept) opened.close()
            }

            is OpenResult.Failed -> {
                val quiet = openFeedback(result.failure, QUIET_PLACE) == null
                val ended = if (quiet) null else DocConnection.Failed(DocFault.Open(result.failure))
                endJoin(mine) { it.copy(connection = ended ?: DocConnection.Gone(goneFor)) }
            }

            is OpenResult.Stopped -> {
                joinStopped(mine, result.reason)
            }
        }
    }

    @WorkerThread
    private fun joinStopped(
        mine: Long,
        reason: StopReason,
    ) {
        when (reason) {
            StopReason.UserCancel,
            StopReason.PassphraseTimedOut,
            StopReason.ProfileChanged,
            StopReason.RegistrationChanged,
            -> {
                endJoin(mine) { it.copy(connection = DocConnection.Gone(goneFor)) }
            }

            StopReason.Background -> {
                // Opens again on return; its band stays as it is until then.
                val again = endJoin(mine, { reopen = true }) { it.copy(connection = DocConnection.Opening) }
                if (again && line.foreground()) reopenOn(ReopenReason.Foreground)
            }

            StopReason.NetworkChanged -> {
                endJoin(mine) { it.copy(connection = DocConnection.Failed(DocFault.NetworkChanged), noNetwork = false) }
            }

            StopReason.NetworkLost -> {
                val lost = DocConnection.Failed(DocFault.NoNetwork(back = false))
                endJoin(mine) { it.copy(connection = lost, noNetwork = true) }
            }

            StopReason.OwnerGone -> {}
        }
    }

    /**
     * Ends the reconnect [mine]: [also] runs under the lock and [change] shows. False, and nothing
     * runs, when it is no longer the one under way.
     */
    private fun endJoin(
        mine: Long,
        also: () -> Unit = {},
        change: (DocViewerState) -> DocViewerState,
    ): Boolean =
        synchronized(this) {
            if (ended || mine != joining || !joins) return false
            joins = false
            also()
            shown.update { if (it.body is DocBody.Shown) change(it) else it }
            true
        }

    private fun showJoining(
        mine: Long,
        status: AttemptStatus,
    ) {
        val now =
            when (status) {
                is AttemptStatus.Waiting -> DocConnection.Queued(status.ahead)
                is AttemptStatus.Held, is AttemptStatus.Running -> DocConnection.Opening
                is AttemptStatus.Done -> return
            }
        synchronized(this) {
            if (ended || mine != joining || !joins) return
            shown.update { if (it.connection?.underWay == true) it.copy(connection = now) else it }
        }
    }

    /** Cancels the reconnect under way: the band says again that the connection is gone. */
    fun cancelReconnect() {
        val open =
            synchronized(this) {
                // One the app stopped in the background is no longer under way and waits for the return.
                if (!joins && !reopen) return
                joins = false
                reopen = false
                ++joining
                shown.update {
                    if (it.connection?.underWay == true) it.copy(connection = DocConnection.Gone(goneFor)) else it
                }
                attempt.also { attempt = null }
            }
        open?.cancel()
    }

    /** Closes the band of the connection; one under way has no close. */
    fun closeConnection() {
        shown.update { if (it.connection?.underWay == true) it else it.copy(connection = null) }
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
                        DocViewerState(DocBody.Shown(drawn), bands, noNetwork = it.noNetwork)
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

    /** The link numbered [number] of the shown document was tapped: its list opens once its kind is known. */
    fun tapLink(number: Int) {
        val drawn = (shown.value.body as? DocBody.Shown)?.drawn ?: return
        val text = drawn.links.getOrNull(number) ?: return
        val (mine, open, tap) = synchronized(this) { Triple(turn, session, ++tapped) }
        when (val link = DocLink.of(text, file.path)) {
            is DocLink.Remote -> {
                scope.launch { lookAt(text, link, open, mine, tap) }
            }

            is DocLink.Self -> {
                showLink(mine, tap) { it.copy(link = TappedLink(text, link, file.path, connected = it.connected)) }
            }

            is DocLink.Place, is DocLink.Web, is DocLink.App, is DocLink.Other -> {
                showLink(mine, tap) { it.copy(link = TappedLink(text, link, null)) }
            }
        }
    }

    /**
     * Asks the server through [open] what [link] is, and opens its list; a failure shows its band
     * under the list. While the connection opens again it is not asked, and no failure is shown.
     */
    @WorkerThread
    private fun lookAt(
        text: String,
        link: DocLink.Remote,
        open: FilesSession?,
        mine: Long,
        tap: Long,
    ) {
        if (shownWaiting(text, link, mine, tap)) return
        val looked = open?.files?.source?.stat(link.path)
        if (looked is SftpResult.Ok) {
            val linked = LinkedPath.of(looked.value.kind, looked.value.size)
            showLink(mine, tap) { it.copy(link = TappedLink(text, link, link.path, linked)) }
            return
        }
        val failure = (looked as? SftpResult.Failed)?.failure
        val unknown = TappedLink(text, link, link.path, LinkedPath.Unknown)
        if (failure != null && sftpSessionState(failure) != SftpSessionState.Lost) {
            showLink(mine, tap) { it.copy(link = unknown, linkResult = LinkResult.Failed(text, failure)) }
            return
        }
        val now =
            synchronized(this) {
                // The connection was opened again, or is being opened, since the question went out.
                if (session !== open || shown.value.connection?.underWay == true) return@synchronized session
                showLink(mine, tap) {
                    goneFor = text
                    it.copy(link = unknown, connection = DocConnection.Gone(text), connected = false)
                }
                return
            }
        lookAt(text, link, now, mine, tap)
    }

    /** Opens the list of a link that needs the connection while that opens again; false when it does not. */
    private fun shownWaiting(
        text: String,
        link: DocLink.Remote,
        mine: Long,
        tap: Long,
    ): Boolean =
        synchronized(this) {
            val state = shown.value
            val connection = state.connection?.takeIf { it.underWay } ?: return false
            val wait =
                when {
                    state.noNetwork -> LinkWait.Network
                    connection is DocConnection.Queued -> LinkWait.Line
                    else -> LinkWait.Opening
                }
            showLink(mine, tap) {
                it.copy(link = TappedLink(text, link, link.path, LinkedPath.Unknown, wait = wait))
            }
            true
        }

    /** Changes what shows of the link [tap], while it is the last one tapped on the document shown. */
    private fun showLink(
        mine: Long,
        tap: Long,
        change: (DocViewerState) -> DocViewerState,
    ) = synchronized(this) {
        if (!ended && mine == turn && tap == tapped) {
            shown.update {
                if (it.body is DocBody.Shown) {
                    val next = change(it)
                    // The list shows that the connection is there again, so its band goes.
                    if (next.connection == DocConnection.Opened) next.copy(connection = null) else next
                } else {
                    it
                }
            }
        }
    }

    /** Closes the list of the tapped link. */
    fun closeLink() {
        shown.update { it.copy(link = null) }
    }

    /** Opens the file of [tapped] in its viewer, after the size question when it is large. */
    fun openLinked(tapped: TappedLink) {
        val linked = tapped.linked as? LinkedPath.File ?: return
        val path = tapped.path ?: return
        val name = SftpPath.name(path) ?: return
        val target = (tapped.link as? DocLink.Remote)?.name
        val linkedFile = ViewerFile(path, name, linked.size, target)
        val limit = ViewerDispatch.limitOf(name)
        when (val verdict = limit.before(linked.size)) {
            is SizeVerdict.Open, is SizeVerdict.Unknown -> {
                onOpen(linkedFile)
            }

            is SizeVerdict.Confirm -> {
                shown.update { it.copy(ask = SizeAsk(linkedFile, verdict.size, limit)) }
            }

            is SizeVerdict.TooLarge -> {
                showLinkResult(LinkResult.TooLarge(name, verdict.size, limit))
            }
        }
    }

    /** The answer to the size question of a linked file. */
    fun answer(open: Boolean) {
        val ask = shown.value.ask ?: return
        shown.update { it.copy(ask = null) }
        if (open) onOpen(ask.file)
    }

    /** Shows [result] in place of the result of the link before it. */
    fun showLinkResult(result: LinkResult) {
        shown.update { if (it.body is DocBody.Shown) it.copy(linkResult = result) else it }
    }

    fun closeLinkResult() {
        shown.update { it.copy(linkResult = null) }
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

            StopReason.OwnerGone -> {}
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
                shown.update {
                    if (it.body is DocBody.Receiving || it.body is DocBody.Shown) it.copy(noNetwork = true) else it
                }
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
                if (resources != null) {
                    shownLost(reason)
                    return
                }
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

    /** The app closed the connection of the shown document: only the band that said it was there goes. */
    private fun shownLost(reason: CloseReason) {
        val noNetwork =
            when (reason) {
                CloseReason.NetworkLost -> true
                CloseReason.NetworkChanged -> false
                CloseReason.Background, CloseReason.ProfileRemoved -> null
                CloseReason.Owner, CloseReason.Late, CloseReason.Ended -> return
            }
        shown.update {
            it.copy(
                connected = false,
                connection = it.connection.takeIf { band -> band != DocConnection.Opened },
                noNetwork = noNetwork ?: it.noNetwork,
            )
        }
    }

    private fun reopenOn(reason: ReopenReason) {
        when (reason) {
            ReopenReason.Foreground -> {
                val (again, kept) = synchronized(this) { reopen.also { reopen = false } to (resources != null) }
                when {
                    !again -> {}

                    kept -> {
                        reconnect()
                    }

                    else -> {
                        start()
                    }
                }
            }

            ReopenReason.NetworkAppeared, ReopenReason.NetworkReturned -> {
                val closed = DocBody.Failed(DocFault.NoNetwork(back = false))
                val lost = DocConnection.Failed(DocFault.NoNetwork(back = false))
                val back = DocConnection.Failed(DocFault.NoNetwork(back = true))
                shown.update {
                    when {
                        it.connection == lost -> it.copy(connection = back, noNetwork = false)
                        it.body == closed -> DocViewerState(DocBody.Failed(DocFault.NoNetwork(back = true)))
                        it.noNetwork -> it.copy(noNetwork = false)
                        else -> it
                    }
                }
            }

            ReopenReason.NetworkSettled -> {
                // A viewer with nothing open hears of a network that came in another's place only here.
                shown.update { if (it.body is DocBody.Shown) it.copy(noNetwork = false) else it }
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
