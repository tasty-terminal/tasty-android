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
import dev.tasty.android.remote.files.LinkTarget
import dev.tasty.android.remote.files.RemoteEntry
import dev.tasty.android.remote.files.SftpPath
import dev.tasty.android.remote.files.SftpSessionState
import dev.tasty.android.remote.files.SizeLimit
import dev.tasty.android.remote.files.SizeVerdict
import dev.tasty.android.remote.files.Viewer
import dev.tasty.android.remote.files.ViewerDispatch
import dev.tasty.android.remote.files.ViewerFailure
import dev.tasty.android.remote.files.sftpSessionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import uniffi.tasty_net.SftpFailure
import uniffi.tasty_net.SftpFileKindRecord

/** An entry as Explorer shows it: the listed entry and, for a link, what it points to once read. */
data class ShownEntry(
    val entry: RemoteEntry,
    /** What a link points to; null for an entry that is not a link, and for a link still being read. */
    val link: LinkTarget? = null,
) {
    /** The viewer of a file by its name, which for a link is the link's own name. */
    val viewer: Viewer get() = ViewerDispatch.viewerOf(entry.name)

    /** Whether the row leads into a folder: a folder, or a link to one. */
    val isFolder: Boolean
        get() = entry.kind == SftpFileKindRecord.DIR || (entry.isLink && link is LinkTarget.Folder)

    /** Whether the row opens a viewer: a file, or a link to one, with a viewer of its name. */
    val opensViewer: Boolean
        get() {
            val file = entry.kind == SftpFileKindRecord.FILE || (entry.isLink && link is LinkTarget.File)
            return file && (viewer is Viewer.Image || viewer is Viewer.Document)
        }

    /** Whether the row cannot be opened: a name that was not UTF-8, or a link that cannot be followed. */
    val closed: Boolean
        get() =
            entry.nameReplaced || link is LinkTarget.Broken || link is LinkTarget.Denied || link is LinkTarget.Failed
}

/** What takes the listing's place, or the listing itself. */
sealed interface ExplorerBody {
    /** Opening the SFTP session; in line behind [ahead] when [queued] (null between two). */
    data class Opening(
        val queued: Boolean = false,
        val ahead: AttemptInfo? = null,
    ) : ExplorerBody

    /** Reading a folder that has no listing on screen. */
    data object Reading : ExplorerBody

    /** The folder's entries; [rereading] while Reload reads it again under them. */
    data class Listing(
        val entries: List<ShownEntry>,
        val rereading: Boolean = false,
    ) : ExplorerBody

    data class Failed(
        val fault: ExplorerFault,
    ) : ExplorerBody
}

/** Why Explorer shows no listing. */
sealed interface ExplorerFault {
    /** The SFTP session did not open. */
    data class Open(
        val failure: OpenFailure,
    ) : ExplorerFault

    /** An SFTP call failed; [session] says whether the session is still there. */
    data class Folder(
        val failure: SftpFailure,
        val session: SftpSessionState = sftpSessionState(failure),
    ) : ExplorerFault

    /** Closed in the background; it opens again once when the app comes back. */
    data object Background : ExplorerFault

    /** Closed for want of a network; [back] says one came back since. */
    data class NoNetwork(
        val back: Boolean,
    ) : ExplorerFault

    data object NetworkChanged : ExplorerFault
}

/** A band over the listing, closed by the user. */
sealed interface ExplorerBand {
    /** A file with no viewer was tapped. */
    data class Unsupported(
        val name: String,
    ) : ExplorerBand

    /** A file over the hard limit was tapped; nothing opens. */
    data class TooLarge(
        val name: String,
        val size: ULong,
        val limit: SizeLimit,
    ) : ExplorerBand

    /** Looking at the tapped file [entry] failed while the session stays; Try again looks at it again. */
    data class FileFailed(
        val entry: RemoteEntry,
        val failure: SftpFailure,
    ) : ExplorerBand
}

/** A file to show in a viewer: its path, its name and the size the server gave (null: none). */
data class ViewerFile(
    val path: String,
    val name: String,
    val size: ULong?,
)

/** A viewer Explorer opens over its listing: started when its file opens, ended after it closes. */
interface FileViewer {
    /** Starts receiving the file. */
    fun start()

    /** Ends the viewer and releases what it holds. Off the main thread. */
    @WorkerThread
    fun end()
}

/** A file over the confirm size within the hard limit: asked before it opens. [pick] is the tap it answers. */
data class SizeAsk(
    val file: ViewerFile,
    val size: ULong,
    val limit: SizeLimit,
    val pick: Long = 0L,
)

/**
 * What Explorer shows: the folders shown in order ([history], the last is the folder shown, empty
 * until the first is known), the listing or what takes its place ([body]), the band of a connection
 * that waits for a network ([noNetwork]), a band of a tapped file ([band]), a size question ([ask])
 * and the files shown in viewers over it ([viewers], the last on top). [opens] counts the sessions
 * opened, so a hint about other connections can start from each. [git] says whether the folder can
 * open in Git.
 */
data class ExplorerState(
    val history: List<String> = emptyList(),
    val opens: Int = 0,
    val body: ExplorerBody = ExplorerBody.Opening(),
    val noNetwork: Boolean = false,
    val band: ExplorerBand? = null,
    val ask: SizeAsk? = null,
    val viewers: List<ViewerFile> = emptyList(),
    val git: FolderGit = FolderGit.NotChecked,
) {
    /** The file of the viewer on top, or null when the listing shows. */
    val viewer: ViewerFile? get() = viewers.lastOrNull()

    /** The folder shown, once one is known. */
    val folder: String? get() = history.lastOrNull()

    /** Whether a session is there to act on, so Up and Reload can run. */
    val connected: Boolean
        get() =
            when (val shown = body) {
                is ExplorerBody.Listing, ExplorerBody.Reading -> true
                is ExplorerBody.Failed -> (shown.fault as? ExplorerFault.Folder)?.session == SftpSessionState.Open
                is ExplorerBody.Opening -> false
            }

    /** Whether Up can run: a session is there and the folder has a parent. */
    val canGoUp: Boolean get() = connected && folder?.let(SftpPath::parent) != null
}

/**
 * Explorer of the profile [profileId]: one SFTP session, the home folder first, then the folders
 * the user opens. It is the page's owner ([ScreenOwner]), lives as long as the page, also across a
 * recreation of the activity, and [end] releases it.
 *
 * Back goes to the folder shown before ([history]) and from the first one closes Explorer; Up goes
 * to the parent folder, one more step for Back. A cancel while it opens, waits in line or opens
 * again closes Explorer ([closed]): it is not a failure, and the screen that opened it shows as it
 * was. A session the app closed in the background opens again once when the app comes back, and
 * reads the folder it showed. A lost session offers Reconnect, which opens a new one and reads the
 * folder the title shows.
 *
 * One folder read counts at a time: a newer read or open drops the result of an older one, and one
 * read runs at a time, so a read that is no longer the newest does not start. Reload while the
 * folder shown is still being read adds no read. Links of a listing are read after it, one at a
 * time; a lost session stops them and shows in place of the listing.
 *
 * Of the files tapped, only the last one looked at counts: an older answer opens nothing.
 *
 * Viewers stack over the listing: the one on top shows, the ones under it stay as they were, and
 * Back closes the top one. A viewer is made by [viewers] and started when its file opens.
 *
 * Whether the folder can open in Git ([ExplorerState.git]) is checked with [git] after each session
 * opens, behind the listing; until its answer comes it is not checked yet, and only the answer of
 * the last check counts.
 */
class ExplorerModel(
    private val line: FilesLine,
    history: List<String> = emptyList(),
    viewers: ((ViewerFile) -> FileViewer)? = null,
    private val git: FolderGitCheck? = null,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) : ScreenOwner {
    override val kind = OwnerKind.Explorer

    private val shown = MutableStateFlow(ExplorerState(history = history))

    /** What the page shows now. */
    val state: StateFlow<ExplorerState> = shown.asStateFlow()

    private val makeViewer = viewers

    private val viewing = MutableStateFlow<List<FileViewer>>(emptyList())

    /** The viewers of [ExplorerState.viewers], in the same order, the last on top. */
    val stack: StateFlow<List<FileViewer>> = viewing.asStateFlow()

    private val closing = MutableStateFlow(false)

    /** True once Explorer closed itself (a cancel, Back from the first folder): the page goes back. */
    val closed: StateFlow<Boolean> = closing.asStateFlow()

    // Guarded by this.
    private var turn = 0L
    private var session: FilesSession? = null
    private var attempt: FilesAttempt? = null
    private var reopen = false
    private var ended = false
    private var watch: Job? = null

    // The folder whose listing is being read, and the read's job. Guarded by this.
    private var listing: String? = null
    private var reading: Job? = null

    // The turn of the last file tapped. Guarded by this.
    private var looking = 0L

    // The number of the last check of the way to Git. Guarded by this.
    private var gitCheck = 0L

    // Viewers closed whose end has not run yet; Explorer's end ends them. Guarded by this.
    private val leaving = mutableListOf<FileViewer>()

    private val reads = Mutex()

    /** Opens the session and reads the folder: the last of the history, or the home folder. */
    fun start() = open()

    private fun open() {
        val mine =
            synchronized(this) {
                if (ended) return
                reopen = false
                ++turn
            }
        shown.update { it.copy(body = ExplorerBody.Opening(), noNetwork = false) }
        scope.launch { runOpen(mine) }
    }

    @WorkerThread
    private fun runOpen(mine: Long) {
        val open = line.start(this)
        synchronized(this) {
            if (ended || mine != turn) {
                open.cancel()
            }
            attempt = open
            watch?.cancel()
            watch = scope.launch { open.status.collect { status -> showStatus(mine, status) } }
        }
        val result = open.await()
        synchronized(this) {
            if (attempt === open) attempt = null
            watch?.cancel()
        }
        when (result) {
            is OpenResult.Opened -> opened(mine, result.value)
            is OpenResult.Failed -> failedOpen(mine, result.failure)
            is OpenResult.Stopped -> stopped(mine, result.reason)
        }
    }

    private fun showStatus(
        mine: Long,
        status: AttemptStatus,
    ) {
        if (!current(mine)) return
        val body =
            when (status) {
                is AttemptStatus.Waiting -> ExplorerBody.Opening(queued = true, ahead = status.ahead)
                is AttemptStatus.Held, is AttemptStatus.Running -> ExplorerBody.Opening()
                is AttemptStatus.Done -> return
            }
        shown.update { if (it.body is ExplorerBody.Opening) it.copy(body = body) else it }
    }

    private fun current(mine: Long) = synchronized(this) { !ended && mine == turn }

    /** Whether a read of the turn [mine] on [open] still counts: its turn, and that session still held. */
    private fun live(
        mine: Long,
        open: FilesSession,
    ) = !ended && mine == turn && session === open

    @WorkerThread
    private fun opened(
        mine: Long,
        opened: FilesSession,
    ) {
        val kept =
            synchronized(this) {
                if (ended || mine != turn) {
                    false
                } else {
                    session = opened
                    true
                }
            }
        if (!kept) {
            opened.close()
            return
        }
        shown.update { it.copy(opens = it.opens + 1) }
        checkGit()
        val folder = shown.value.folder
        if (folder != null) {
            read(folder, again = false)
            return
        }
        when (val start = opened.files.start()) {
            is SftpResult.Ok -> {
                shown.update { it.copy(history = listOf(start.value)) }
                read(start.value, again = false)
            }

            is SftpResult.Failed -> {
                fileFailed(mine, opened, start.failure)
            }

            // The app closed it; its notice says why.
            is SftpResult.Closed -> {
                Unit
            }
        }
    }

    /** Checks whether the folder can open in Git, off this thread; only the last check's answer counts. */
    private fun checkGit() {
        val check = git ?: return
        val mine =
            synchronized(this) {
                if (ended) return
                shown.update { it.copy(git = FolderGit.NotChecked) }
                ++gitCheck
            }
        scope.launch {
            val found = check.check()
            synchronized(this@ExplorerModel) {
                if (!ended && mine == gitCheck) shown.update { it.copy(git = found) }
            }
        }
    }

    private fun failedOpen(
        mine: Long,
        failure: OpenFailure,
    ) {
        if (!current(mine)) return
        if (openFeedback(failure, QUIET_PLACE) == null) {
            // Cancelled, or closed by the app: no failure to show; a cancel closes Explorer.
            closeSelf()
            return
        }
        shown.update { it.copy(body = ExplorerBody.Failed(ExplorerFault.Open(failure))) }
    }

    private fun stopped(
        mine: Long,
        reason: StopReason,
    ) {
        if (!current(mine)) return
        when (reason) {
            // Not a failure: Explorer closes, and the screen that opened it shows as it was. A host
            // being saved meanwhile is the same: the host page shows it.
            StopReason.UserCancel,
            StopReason.PassphraseTimedOut,
            StopReason.ProfileChanged,
            StopReason.RegistrationChanged,
            -> {
                closeSelf()
            }

            StopReason.Background -> {
                closedInBackground()
            }

            StopReason.NetworkChanged -> {
                fault(ExplorerFault.NetworkChanged)
            }

            StopReason.NetworkLost -> {
                fault(ExplorerFault.NoNetwork(back = false))
            }

            StopReason.OwnerGone -> {
                // The page went away: there is nothing to show.
            }
        }
    }

    private fun closedInBackground() {
        synchronized(this) { reopen = true }
        fault(ExplorerFault.Background)
        // The app may have come back before this was read: its notice found nothing to open again.
        if (line.foreground()) reopenOn(ReopenReason.Foreground)
    }

    private fun fault(fault: ExplorerFault) {
        shown.update { it.copy(body = ExplorerBody.Failed(fault), noNetwork = false, ask = null) }
    }

    private fun closeSelf() {
        closing.value = true
    }

    /** Reads [folder]: as a folder newly shown, or [again] under its listing (Reload). */
    private fun read(
        folder: String,
        again: Boolean,
    ) {
        val (mine, open) =
            synchronized(this) {
                if (ended) return
                // Reload while this folder's listing is still being read: that read answers it.
                if (again && listing == folder && reading?.isActive == true) return
                val open = session ?: return@synchronized ++turn to null
                reading?.cancel()
                listing = folder
                ++turn to open
            }
        if (open == null) {
            // No session to read with: Reconnect opens one and reads the folder the title shows.
            return
        }
        shown.update {
            val listed = it.body as? ExplorerBody.Listing
            val body = if (again && listed != null) listed.copy(rereading = true) else ExplorerBody.Reading
            it.copy(body = body)
        }
        val job = scope.launch { reads.withLock { runRead(mine, open, folder) } }
        synchronized(this) { if (mine == turn) reading = job }
    }

    @WorkerThread
    private fun runRead(
        mine: Long,
        open: FilesSession,
        folder: String,
    ) {
        // A newer read or open came while this one waited for its turn.
        if (!current(mine)) return
        val listed = open.files.list(folder)
        synchronized(this) { if (mine == turn) listing = null }
        when (listed) {
            is SftpResult.Ok -> {
                val entries = listed.value.map { ShownEntry(it) }
                // Shown only while it is still the read of the folder the title shows on the session
                // held, checked and shown in one step: a close in between drops it.
                val now =
                    synchronized(this) {
                        shown.updateAndGet {
                            if (live(mine, open) && it.folder == folder) {
                                it.copy(body = ExplorerBody.Listing(entries))
                            } else {
                                it
                            }
                        }
                    }
                if ((now.body as? ExplorerBody.Listing)?.entries !== entries) return
                readLinks(mine, open, folder, entries)
            }

            is SftpResult.Failed -> {
                fileFailed(mine, open, listed.failure, folder)
            }

            is SftpResult.Closed -> {
                Unit
            }
        }
    }

    /**
     * Reads the links of [entries] in order and puts each target in its own row, by its place: two
     * rows of the same name are two rows. The listing is shown again every [LINKS_SHOWN] links or
     * [LINKS_SHOWN_MS], and once at the end. A lost session stops it and shows in place of the
     * listing; a session the app closed stops it, as the app's notice says why.
     */
    @WorkerThread
    private fun readLinks(
        mine: Long,
        open: FilesSession,
        folder: String,
        entries: List<ShownEntry>,
    ) {
        val rows = entries.toMutableList()
        var unshown = 0
        var shownAt = System.nanoTime()
        for (index in rows.indices) {
            if (!rows[index].entry.isLink) continue
            if (!current(mine)) return
            val target = open.files.resolveLink(rows[index].entry)
            val failure = (target as? LinkTarget.Failed)?.failure
            if (failure is ViewerFailure.File && failure.session == SftpSessionState.Lost) {
                fileFailed(mine, open, failure.failure, folder)
                return
            }
            if (failure is ViewerFailure.Closed) return
            rows[index] = rows[index].copy(link = target)
            unshown++
            if (unshown >= LINKS_SHOWN || System.nanoTime() - shownAt >= LINKS_SHOWN_MS * NANOS_PER_MS) {
                showRows(mine, open, folder, rows)
                unshown = 0
                shownAt = System.nanoTime()
            }
        }
        if (unshown > 0) showRows(mine, open, folder, rows)
    }

    private fun showRows(
        mine: Long,
        open: FilesSession,
        folder: String,
        rows: List<ShownEntry>,
    ) {
        val entries = rows.toList()
        synchronized(this) {
            shown.update { state ->
                val listed = state.body as? ExplorerBody.Listing
                if (listed == null || !live(mine, open) || state.folder != folder) {
                    state
                } else {
                    state.copy(body = listed.copy(entries = entries))
                }
            }
        }
    }

    /**
     * A failed SFTP call of the turn [mine] on [open]: in place of the listing, while that turn and
     * session still count and, for a folder read, the title still shows [folder], checked and shown
     * in one step. A lost session is dropped, and what still runs on it no longer counts.
     */
    @WorkerThread
    private fun fileFailed(
        mine: Long,
        open: FilesSession,
        failure: SftpFailure,
        folder: String? = null,
    ) {
        val fault = ExplorerFault.Folder(failure)
        val lost =
            synchronized(this) {
                if (!live(mine, open)) return
                var placed = false
                shown.update {
                    placed = folder == null || it.folder == folder
                    if (placed) it.copy(body = ExplorerBody.Failed(fault)) else it
                }
                if (!placed || fault.session != SftpSessionState.Lost) return
                session = null
                ++turn
                open
            }
        lost.close()
    }

    @WorkerThread
    private fun dropSession() {
        synchronized(this) { session.also { session = null } }?.close()
    }

    /** Opens the folder [path] from a row: one more step for Back. */
    fun enter(path: String) {
        shown.update { it.copy(history = it.history + path, band = null) }
        read(path, again = false)
    }

    /** Goes to the parent folder, one more step for Back. */
    fun up() {
        val state = shown.value
        if (!state.canGoUp) return
        val parent = state.folder?.let(SftpPath::parent) ?: return
        enter(parent)
    }

    /** Reads the folder shown again, under its listing. */
    fun reload() {
        val state = shown.value
        val folder = state.folder ?: return
        if (state.connected) read(folder, again = true)
    }

    /**
     * Back: closes the viewer, or goes to the folder shown before, or from the first folder (and
     * before one is known) closes Explorer. With no session the title moves back and Reconnect
     * reads that folder.
     */
    fun back() {
        val state = shown.value
        when {
            state.viewer != null -> {
                closeViewer()
            }

            state.history.size > 1 && state.body !is ExplorerBody.Opening -> {
                val before = state.history.dropLast(1)
                shown.update { it.copy(history = before, band = null) }
                if (synchronized(this) { session } != null) read(before.last(), again = false)
            }

            else -> {
                cancel()
                closeSelf()
            }
        }
    }

    /** Try again: reads the folder again on the session there is, or opens a new one. */
    fun tryAgain() {
        val folder = shown.value.folder
        if (folder != null && shown.value.connected) read(folder, again = false) else reconnect()
    }

    /** Try again on the band of a file that could not be looked at: looks at that file again. */
    fun tryAgainFile() {
        val band = shown.value.band as? ExplorerBand.FileFailed ?: return
        shown.update { it.copy(band = null) }
        look(band.entry)
    }

    /** Reconnect: a new session, then the folder the title shows (the home folder before one is known). */
    fun reconnect() {
        scope.launch {
            dropSession()
            open()
        }
    }

    /** Cancels the open under way. */
    fun cancel() {
        synchronized(this) { attempt }?.cancel()
    }

    /** Cancels the attempt Explorer waits behind, when it is still [ahead]. */
    fun cancelAhead(ahead: AttemptInfo) {
        synchronized(this) { attempt }?.cancelAhead(ahead)
    }

    /** A row was tapped: a folder opens, a file is looked at before its viewer opens, or a band says why not. */
    fun tap(shownEntry: ShownEntry) {
        if (shownEntry.closed) return
        when {
            shownEntry.isFolder -> {
                enter(shownEntry.entry.path)
            }

            shownEntry.opensViewer -> {
                look(shownEntry.entry)
            }

            // A link still being read opens nothing yet.
            shownEntry.entry.isLink && shownEntry.link == null -> {
                Unit
            }

            // A file with no viewer: its band, and the look of the tap before no longer counts.
            else -> {
                synchronized(this) {
                    ++looking
                    shown.update { it.copy(ask = null, band = ExplorerBand.Unsupported(shownEntry.entry.name)) }
                }
            }
        }
    }

    /**
     * Looks at the size of the tapped [entry] before its viewer opens. A tap drops the size question
     * and the band of the tap before it; an answer counts only while its tap is the last one,
     * checked in the same step that shows it.
     */
    private fun look(entry: RemoteEntry) {
        val (mine, open, pick) =
            synchronized(this) {
                val pick = ++looking
                shown.update { it.copy(ask = null, band = null) }
                Triple(turn, session, pick)
            }
        open ?: return
        val limit = if (ViewerDispatch.viewerOf(entry.name) is Viewer.Document) SizeLimit.DOCUMENT else SizeLimit.IMAGE
        scope.launch {
            when (val sized = open.files.sizeOf(entry.path, limit)) {
                is SftpResult.Ok -> {
                    synchronized(this@ExplorerModel) {
                        if (picked(mine, pick)) showSize(entry, sized.value, limit, pick)
                    }
                }

                is SftpResult.Failed -> {
                    val failure = sized.failure
                    if (sftpSessionState(failure) == SftpSessionState.Lost) {
                        fileFailed(mine, open, failure)
                    } else {
                        synchronized(this@ExplorerModel) {
                            if (picked(mine, pick)) {
                                shown.update { it.copy(band = ExplorerBand.FileFailed(entry, failure)) }
                            }
                        }
                    }
                }

                is SftpResult.Closed -> {
                    Unit
                }
            }
        }
    }

    /** Shows what the size [verdict] of the tapped [entry] says: its viewer, the size question, or a band. */
    private fun showSize(
        entry: RemoteEntry,
        verdict: SizeVerdict,
        limit: SizeLimit,
        pick: Long,
    ) {
        val file = ViewerFile(entry.path, entry.name, null)
        when (verdict) {
            is SizeVerdict.Open -> {
                showViewer(file.copy(size = verdict.size))
            }

            SizeVerdict.Unknown -> {
                showViewer(file)
            }

            is SizeVerdict.Confirm -> {
                val ask = SizeAsk(file.copy(size = verdict.size), verdict.size, limit, pick)
                shown.update { it.copy(ask = ask) }
            }

            is SizeVerdict.TooLarge -> {
                shown.update { it.copy(band = ExplorerBand.TooLarge(entry.name, verdict.size, limit)) }
            }
        }
    }

    /** Whether the answer of the file look [pick] still counts: the last tapped, with no viewer open. */
    private fun picked(
        mine: Long,
        pick: Long,
    ) = synchronized(this) { !ended && mine == turn && pick == looking } && shown.value.viewer == null

    private fun showViewer(file: ViewerFile) {
        shown.update { it.copy(viewers = it.viewers + file, band = null, ask = null) }
        val made = makeViewer?.invoke(file) ?: return
        synchronized(this) {
            if (ended) return
            viewing.update { it + made }
        }
        made.start()
    }

    /** The answer to the size question: open the file, or leave the listing as it was. */
    fun answer(open: Boolean) {
        synchronized(this) {
            val ask = shown.value.ask ?: return
            shown.update { it.copy(ask = null) }
            // Only the question of the last tap opens its file.
            if (open && ask.pick == looking && shown.value.viewer == null) showViewer(ask.file)
        }
    }

    /** Closes the viewer on top; the one under it, or Explorer's folder, shows as it was. */
    fun closeViewer() {
        shown.update { it.copy(viewers = it.viewers.dropLast(1)) }
        val top =
            synchronized(this) {
                val top = viewing.value.lastOrNull() ?: return
                viewing.update { it.dropLast(1) }
                leaving += top
                top
            }
        endLater(top)
    }

    /** Ends the closed viewer [closed] off the main thread, unless Explorer's end ended it first. */
    private fun endLater(closed: FileViewer) {
        scope.launch {
            val mine = synchronized(this@ExplorerModel) { leaving.remove(closed) }
            if (mine) closed.end()
        }
    }

    fun closeBand() {
        shown.update { it.copy(band = null) }
    }

    override fun onNotice(notice: SshNotice) {
        when (notice) {
            is SshNotice.Closed -> {
                closedByApp(notice.reason)
            }

            is SshNotice.NetworkMissing -> {
                // The connections wait a while for a network before they close.
                shown.update { if (it.body is ExplorerBody.Failed) it else it.copy(noNetwork = true) }
            }

            is SshNotice.CanReopen -> {
                reopenOn(notice.reason)
            }
        }
    }

    /** The app closed the session for [reason]: what replaces the listing, if anything. */
    private fun closedByApp(reason: CloseReason) {
        // What still runs on the closed session no longer counts.
        val had =
            synchronized(this) {
                session?.also {
                    session = null
                    ++turn
                }
            } != null
        // An attempt that the app stopped says so itself.
        if (!had) return
        when (reason) {
            CloseReason.Background -> closedInBackground()
            CloseReason.NetworkChanged -> fault(ExplorerFault.NetworkChanged)
            CloseReason.NetworkLost -> fault(ExplorerFault.NoNetwork(back = false))
            CloseReason.ProfileRemoved -> fault(ExplorerFault.Open(OpenFailure.ProfileMissing))
            CloseReason.Owner, CloseReason.Late, CloseReason.Ended -> Unit
        }
    }

    private fun reopenOn(reason: ReopenReason) {
        when (reason) {
            ReopenReason.Foreground -> {
                val again = synchronized(this) { reopen.also { reopen = false } }
                if (again) open()
            }

            ReopenReason.NetworkAppeared, ReopenReason.NetworkReturned -> {
                val closed = ExplorerBody.Failed(ExplorerFault.NoNetwork(back = false))
                shown.update {
                    when {
                        it.body == closed -> it.copy(body = ExplorerBody.Failed(ExplorerFault.NoNetwork(back = true)))
                        it.noNetwork -> it.copy(noNetwork = false)
                        else -> it
                    }
                }
            }

            ReopenReason.NetworkSettled -> {
                // A closed session for a changed network already offers Reconnect.
            }
        }
    }

    /**
     * Ends Explorer: its attempt stops, its session closes and its viewers end, those closed whose
     * end has not run too. Off the main thread.
     */
    @WorkerThread
    fun end() {
        val left =
            synchronized(this) {
                ended = true
                reopen = false
                val all = viewing.getAndUpdate { emptyList() }.asReversed() + leaving
                leaving.clear()
                all
            }
        left.forEach(FileViewer::end)
        git?.release()
        line.release(this)
        scope.cancel()
    }

    private companion object {
        // Only to tell whether a failure shows anything; its words are made where it is shown.
        val QUIET_PLACE = FeedbackPlace("", 0) { FeedbackAction.TryAgain }

        // How often the links read so far show: every so many links, or every so long.
        const val LINKS_SHOWN = 32
        const val LINKS_SHOWN_MS = 200L
        const val NANOS_PER_MS = 1_000_000L
    }
}
