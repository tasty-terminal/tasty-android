package dev.tasty.android.ui.remote

import android.content.Context
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.tasty.android.AppNet
import dev.tasty.android.MainActivity
import dev.tasty.android.core.SshProfileException
import dev.tasty.android.net.AttemptInfo
import dev.tasty.android.remote.files.FileFormat
import dev.tasty.android.remote.files.LinkTarget
import dev.tasty.android.remote.files.SftpPath
import dev.tasty.android.remote.files.Viewer
import dev.tasty.android.remote.files.ViewerDispatch
import dev.tasty.android.remote.git.UnavailableReason
import dev.tasty.android.remote.viewer.AppDiagramDrawer
import dev.tasty.android.remote.viewer.AppDocRenderer
import dev.tasty.android.remote.viewer.DocLink
import dev.tasty.android.settings.LanguageSetting
import dev.tasty.android.ui.PopupFrame
import dev.tasty.android.ui.TastyIcons
import dev.tasty.android.ui.parts.FeedbackTone
import dev.tasty.android.ui.parts.FrameButton
import dev.tasty.android.ui.parts.ListRow
import dev.tasty.android.ui.parts.Mark
import dev.tasty.android.ui.parts.MarkTone
import dev.tasty.android.ui.parts.ProgressBlock
import dev.tasty.android.ui.parts.Replace
import dev.tasty.android.ui.parts.RowList
import dev.tasty.android.ui.parts.SurfaceFrame
import dev.tasty.android.ui.parts.TitleAction
import io.github.tasty_terminal.tasty.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import uniffi.tasty_net.SftpFileKindRecord
import uniffi.tasty_net.SshSessionCauseKind
import uniffi.tasty_net.SshSessionRecord
import uniffi.tasty_net.SshSessionStateKind

/** Explorer as a destination of a host: the remote files from the home folder, or from the path it is given. */
object ExplorerDestination : RemoteDestination {
    override val id = "explorer"
    override val label = R.string.host_open_explorer
    override val icon = TastyIcons.folder
    override val detail = R.string.host_open_explorer_sub
    override val needsPath = false
}

/**
 * The surface of [surface], an Explorer or a viewer. A cancel in it closes it ([onClose]). Go to
 * Remote, of a host deleted, goes to the list of hosts ([onGoToRemote]). A document's link to a
 * folder opens Explorer there ([onOpenExplorer]). While something covers the workspace ([covered])
 * it asks nothing. It shows whether it is the surface in focus ([focused]).
 */
@Composable
fun RemoteSurfaceView(
    surface: RemoteSurface,
    covered: Boolean,
    onClose: () -> Unit,
    onGoToRemote: () -> Unit,
    onOpenGit: (folder: String) -> Unit,
    onOpenExplorer: (folder: String) -> Unit,
    focused: Boolean = true,
) {
    val closed by surface.closed.collectAsState()
    LaunchedEffect(closed) { if (closed) onClose() }
    val context = LocalContext.current
    val net = remember(context) { AppNet.of(context) }
    val profileId = surface.profileId
    val activity = LocalActivity.current as? MainActivity
    val alias by produceState(surface.alias, surface) {
        withContext(Dispatchers.IO) { aliasOf(net, profileId) }?.let { surface.alias = it }
        value = surface.alias
    }
    // Counts the returns to the surface, so the local network button is read again on each.
    var resumes by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        resumes++
        onPauseOrDispose {}
    }
    val place =
        remember(alias, resumes) {
            FeedbackPlace(alias, net.sftpRequestTimeout.seconds) {
                activity?.localNetwork?.action() ?: FeedbackAction.TryAgain
            }
        }
    when (surface) {
        is ExplorerSurface -> {
            Explorer(surface.model, profileId, alias, place, net, covered, focused, onGoToRemote, onOpenGit)
        }

        is ViewerSurface -> {
            when (val model = surface.model) {
                is ImageViewerModel -> {
                    ImageViewer(model, surface.file, place, net, profileId, focused, onGoToRemote)
                }

                is DocViewerModel -> {
                    DocViewer(
                        surface,
                        model,
                        place,
                        net,
                        covered,
                        focused,
                        onGoToRemote,
                        onOpenExplorer,
                    )
                }
            }
        }
    }
}

/**
 * Explorer of the profile [profileId]. A file with a viewer opens in a surface of its own, after a
 * size question when it is large. The first row of a folder read opens it in Git ([onOpenGit] with
 * the folder's path) once the host's shell, Git, path style and destination allow it; until then
 * it says why not.
 */
@Composable
private fun Explorer(
    model: ExplorerModel,
    profileId: String,
    alias: String,
    place: FeedbackPlace,
    net: AppNet,
    covered: Boolean,
    focused: Boolean,
    onGoToRemote: () -> Unit,
    onOpenGit: (folder: String) -> Unit,
) {
    val activity = LocalActivity.current as? MainActivity
    val state by model.state.collectAsState()
    val maybeLost = rememberMaybeLost(net, profileId, state.opens)
    Box(Modifier.fillMaxSize()) {
        ExplorerContent(
            alias = alias,
            state = state,
            place = place,
            maybeLost = maybeLost,
            onUp = model::up,
            onReload = model::reload,
            onTap = model::tap,
            onOpenGit = { state.folder?.let(onOpenGit) },
            focused = focused,
            onCloseBand = model::closeBand,
            onAction = { action -> explorerAction(action, model, activity, onGoToRemote) },
            onBandAction = { action ->
                if (action == FeedbackAction.TryAgain) {
                    model.tryAgainFile()
                } else {
                    explorerAction(action, model, activity, onGoToRemote)
                }
            },
        )
        state.ask?.takeUnless { covered }?.let { ask -> SizeQuestion(ask, onAnswer = model::answer) }
    }
}

/**
 * The viewer of [file]: the document viewer for Markdown, HTML and SVG, the image viewer
 * otherwise. A file a document links to goes to [onOpen].
 */
internal fun viewerOf(
    file: ViewerFile,
    line: FilesLine,
    app: Context,
    onOpen: (ViewerFile) -> Unit,
): FileViewer =
    when (val viewer = ViewerDispatch.viewerOf(file.name)) {
        is Viewer.Document -> {
            // Read when the viewer is made, in the language the app shows now.
            val words = LanguageSetting.localized(app).getString(R.string.doc_image_failed)
            val diagrams = AppDiagramDrawer(app)
            val renderer = AppDocRenderer(words, diagrams)
            DocViewerModel(file, viewer.format, line, renderer, words, onEnd = diagrams::close, onOpen = onOpen)
        }

        is Viewer.Image, is Viewer.None -> {
            ImageViewerModel(file, line)
        }
    }

private fun aliasOf(
    net: AppNet,
    profileId: String,
): String? =
    try {
        net.profiles.get(profileId)?.alias
    } catch (_: SshProfileException) {
        null
    }

private fun explorerAction(
    action: FeedbackAction,
    model: ExplorerModel,
    activity: MainActivity?,
    onGoToRemote: () -> Unit,
) {
    when (action) {
        FeedbackAction.TryAgain -> model.tryAgain()

        FeedbackAction.Reconnect -> model.reconnect()

        FeedbackAction.Cancel -> model.close()

        FeedbackAction.CancelOther -> (model.state.value.body as? ExplorerBody.Opening)?.ahead?.let(model::cancelAhead)

        FeedbackAction.RequestPermission -> activity?.localNetwork?.request()

        FeedbackAction.OpenSettings -> activity?.localNetwork?.openSettings()

        FeedbackAction.GoToRemote -> onGoToRemote()

        FeedbackAction.SetShell,
        FeedbackAction.EditConfig,
        FeedbackAction.Reload,
        FeedbackAction.RemoveFromHosts,
        FeedbackAction.FinishDelete,
        -> Unit
    }
}

/**
 * Whether another connection to the host of [profileId] was lost since the session [opens] opened:
 * a closed session of the library's list, lost, at the host's endpoint. A hint only: the session
 * the screen holds may still work.
 */
@Composable
internal fun rememberMaybeLost(
    net: AppNet,
    profileId: String,
    opens: Any,
): Boolean {
    val none = remember { MutableStateFlow(emptyList<SshSessionRecord>()) }
    val records by (net.events?.sessions ?: none).collectAsState()
    val endpoints by net.endpoints.all.collectAsState()
    val endpoint = endpoints[profileId] ?: return false
    val lost =
        records.count { record ->
            record.state == SshSessionStateKind.CLOSED &&
                record.cause?.kind is SshSessionCauseKind.Lost &&
                record.host == endpoint.host &&
                (record.port?.toInt() ?: 22) == endpoint.port &&
                record.user == endpoint.user
        }
    val before = remember(opens) { lost }
    return lost > before
}

/**
 * Explorer in [state]: the title row, the bands, and the listing or what takes its place. The
 * buttons of the band of a tapped file go to [onBandAction], the others to [onAction].
 */
@Composable
fun ExplorerContent(
    alias: String,
    state: ExplorerState,
    place: FeedbackPlace,
    maybeLost: Boolean,
    onUp: () -> Unit,
    onReload: () -> Unit,
    onTap: (ShownEntry) -> Unit,
    onCloseBand: () -> Unit,
    onAction: (FeedbackAction) -> Unit,
    onBandAction: (FeedbackAction) -> Unit = onAction,
    onOpenGit: () -> Unit = {},
    focused: Boolean = true,
) {
    val body = state.body
    val actions =
        listOf(
            TitleAction(TastyIcons.chevronUp, stringResource(R.string.explorer_up), state.canGoUp, onUp),
            TitleAction(
                TastyIcons.refresh,
                stringResource(R.string.explorer_reload),
                state.connected && state.folder != null,
                onReload,
            ),
        )
    val rereading = (body as? ExplorerBody.Listing)?.rereading == true
    SurfaceFrame(alias, state.folder, focused, actions = actions, busy = rereading) {
        if (state.noNetwork) {
            FeedbackBand(
                Feedback(
                    FeedbackTone.Warning,
                    words(R.string.conn_no_network_title),
                    words(R.string.conn_no_network_wait),
                ),
                onAction = {},
            )
        }
        val listed = body is ExplorerBody.Listing || body is ExplorerBody.Reading
        if (maybeLost && listed) {
            FeedbackBand(Feedback(FeedbackTone.Warning, body = words(R.string.conn_maybe_lost_band)), onAction = {})
        }
        state.band?.let { band ->
            FeedbackBand(explorerBandFeedback(band, place), onAction = onBandAction, onClose = onCloseBand)
        }
        when (body) {
            is ExplorerBody.Opening -> {
                OpeningBlock(body.queued, body.ahead?.let { queuedWords(it) }, alias, onAction)
            }

            is ExplorerBody.Reading -> {
                ProgressBlock(stringResource(R.string.explorer_reading))
            }

            is ExplorerBody.Listing -> {
                // The way to Git is the first row of every folder read, an empty one too.
                if (body.entries.isEmpty()) {
                    GitRow(state.git, onOpenGit)
                    Replace(
                        stringResource(R.string.explorer_empty_title),
                        tone = FeedbackTone.Empty,
                        glyph = TastyIcons.folder,
                    )
                } else {
                    RowList {
                        item(key = "git") { GitRow(state.git, onOpenGit) }
                        // Two names that were not UTF-8 can come as the same path: the place keeps keys apart.
                        itemsIndexed(body.entries, key = { i, shown -> "$i:${shown.entry.path}" }) { i, shown ->
                            EntryRow(shown, place, onTap, rule = i == 0)
                        }
                    }
                }
            }

            is ExplorerBody.Failed -> {
                val fault = body.fault
                explorerFeedback(fault, place)?.let { feedback ->
                    FeedbackReplace(
                        feedback,
                        onAction = onAction,
                        enabled = { action ->
                            action != FeedbackAction.Reconnect || fault != ExplorerFault.NoNetwork(back = false)
                        },
                    )
                }
            }
        }
    }
}

/**
 * The block of a session being opened: opening, or in line behind another screen ([queued]; [ahead]
 * names it when known), with Cancel, and Cancel other while in line behind a known one.
 */
@Composable
internal fun OpeningBlock(
    queued: Boolean,
    ahead: Words?,
    alias: String,
    onAction: (FeedbackAction) -> Unit,
) {
    val title = if (queued) stringResource(R.string.conn_queued_title) else stringResource(R.string.conn_opening, alias)
    ProgressBlock(
        title,
        body = ahead?.text(),
        actions = {
            FrameButton(stringResource(R.string.btn_cancel), { onAction(FeedbackAction.Cancel) }, block = true)
            if (ahead != null) {
                FrameButton(
                    stringResource(R.string.btn_cancel_other),
                    { onAction(FeedbackAction.CancelOther) },
                    block = true,
                )
            }
        },
    )
}

/** Which screen connects to which host ahead of this one, or null when it cannot be named. */
@Composable
internal fun queuedWords(ahead: AttemptInfo): Words? {
    val context = LocalContext.current
    val net = remember(context) { AppNet.of(context) }
    val kind = ownerKind(ahead) ?: return null
    val alias by produceState<String?>(null, ahead.profileId) {
        value = withContext(Dispatchers.IO) { aliasOf(net, ahead.profileId) }
    }
    return alias?.let { words(R.string.conn_queued_body, words(kind.label), it) }
}

/**
 * The row that opens the folder in Git: on with a chevron when [git] allows it, else off with the
 * reason in the words the Git page uses for its worktrees.
 */
@Composable
private fun GitRow(
    git: FolderGit,
    onOpenGit: () -> Unit,
) {
    val reason =
        when (git) {
            FolderGit.On -> null
            FolderGit.NotChecked -> R.string.cross_not_checked
            is FolderGit.Off -> folderGitReason(git.reason)
        }
    ListRow(
        name = stringResource(R.string.explorer_open_git),
        icon = TastyIcons.gitBranch,
        chevron = reason == null,
        enabled = reason == null,
        reason = reason?.let { stringResource(it) },
        onClick = onOpenGit,
    )
}

/**
 * The words of why Explorer's folder does not open in Git. A probe whose command could not be
 * matched to a destination says what the Git page says then: the shell is not known.
 */
internal fun folderGitReason(reason: UnavailableReason): Int =
    when (reason) {
        UnavailableReason.ShellUnknown, UnavailableReason.TargetDiffers -> R.string.cross_shell_unknown

        UnavailableReason.GitMissing -> R.string.cross_no_git

        UnavailableReason.PathSchemeUnknown -> R.string.cross_path_style_unknown

        UnavailableReason.SftpTargetDiffers -> R.string.cross_target_differs

        UnavailableReason.GitUnknown,
        UnavailableReason.VersionUnknown,
        UnavailableReason.GitTooOld,
        UnavailableReason.ShellCannotCarry,
        -> R.string.cross_not_checked
    }

/** One entry: its glyph, its name and mark, its second line, and a chevron when it opens something. */
@Composable
private fun EntryRow(
    shown: ShownEntry,
    place: FeedbackPlace,
    onTap: (ShownEntry) -> Unit,
    rule: Boolean = false,
) {
    val entry = shown.entry
    val reason = closedRowReason(shown, place)?.text()
    val mark = entryMark(shown)
    val nameEnd: (@Composable () -> Unit)? =
        if (mark == null) {
            null
        } else {
            { Mark(stringResource(mark.second), tone = mark.first) }
        }
    ListRow(
        name = entry.name,
        icon = entryIcon(shown),
        nameEnd = nameEnd,
        detail = entryDetail(shown),
        chevron = !shown.closed && (shown.isFolder || shown.opensViewer),
        enabled = !shown.closed,
        reason = reason,
        rule = rule,
        onClick = { onTap(shown) },
    )
}

private fun entryIcon(shown: ShownEntry) =
    when (shown.entry.kind) {
        SftpFileKindRecord.DIR -> TastyIcons.folder
        SftpFileKindRecord.SYMLINK -> TastyIcons.link
        SftpFileKindRecord.OTHER -> TastyIcons.file
        SftpFileKindRecord.FILE -> fileIcon(shown.viewer)
    }

private fun fileIcon(viewer: Viewer) =
    when (
        when (viewer) {
            is Viewer.Image -> viewer.format
            is Viewer.Document -> viewer.format
            is Viewer.None -> viewer.format
        }
    ) {
        FileFormat.Markdown -> {
            TastyIcons.markdown
        }

        FileFormat.Html -> {
            TastyIcons.html
        }

        FileFormat.Svg, FileFormat.Png, FileFormat.Jpeg, FileFormat.Gif, FileFormat.Webp, FileFormat.Bmp,
        FileFormat.Ico, FileFormat.Tiff,
        -> {
            TastyIcons.image
        }

        null -> {
            TastyIcons.file
        }
    }

/** The one mark after a name: not UTF-8, a broken link, a link, or a file with no size. */
private fun entryMark(shown: ShownEntry): Pair<MarkTone, Int>? {
    val entry = shown.entry
    return when {
        entry.nameReplaced -> {
            MarkTone.Warning to R.string.explorer_mark_not_utf8
        }

        shown.link is LinkTarget.Broken -> {
            MarkTone.Danger to R.string.explorer_mark_broken
        }

        entry.isLink -> {
            MarkTone.Neutral to R.string.explorer_mark_link
        }

        entry.kind == SftpFileKindRecord.FILE && entry.size == null -> {
            MarkTone.Neutral to R.string.explorer_size_unknown
        }

        else -> {
            null
        }
    }
}

/**
 * The second line: for a link first what it points at, for a special file first that it is one;
 * then the size, the modified time and the permissions, each only when the server gave it.
 */
@Composable
private fun entryDetail(shown: ShownEntry): String {
    val entry = shown.entry
    val head =
        when {
            entry.isLink -> {
                val target = shown.link?.target ?: entry.linkTarget.orEmpty()
                when (shown.link) {
                    null -> {
                        stringResource(R.string.explorer_link_pending)
                    }

                    is LinkTarget.Folder -> {
                        stringResource(R.string.explorer_link_folder, target)
                    }

                    is LinkTarget.File -> {
                        stringResource(R.string.explorer_link_file, target)
                    }

                    is LinkTarget.Other, is LinkTarget.Broken, is LinkTarget.Denied, is LinkTarget.Failed -> {
                        stringResource(R.string.explorer_link_other, target)
                    }
                }
            }

            entry.kind == SftpFileKindRecord.OTHER -> {
                stringResource(R.string.explorer_kind_other)
            }

            else -> {
                null
            }
        }
    val values =
        listOfNotNull(
            entry.size?.let(FileValues::size),
            entry.modified?.let { FileValues.time(it) },
            entry.permissions?.let(FileValues::permissions),
        )
    return (listOfNotNull(head) + values).joinToString(" · ")
}

/** The question before a large file opens: its name, its size and the size that asks. */
@Composable
internal fun SizeQuestion(
    ask: SizeAsk,
    onAnswer: (Boolean) -> Unit,
) {
    val body =
        stringResource(
            sizeConfirmBody(ask.limit),
            ask.file.name,
            FileValues.size(ask.size),
            FileValues.size(ask.limit.confirm),
        )
    PopupFrame(stringResource(R.string.size_confirm_title), { onAnswer(false) }) { room ->
        PopupBody(room) { BodyText(body) }
        PopupActions(
            stringResource(R.string.btn_cancel) to { onAnswer(false) },
            stringResource(R.string.size_confirm_ok) to { onAnswer(true) },
        )
    }
}

/** The image viewer; Go to Remote goes to the hosts. */
@Composable
private fun ImageViewer(
    model: ImageViewerModel,
    file: ViewerFile,
    place: FeedbackPlace,
    net: AppNet,
    profileId: String,
    focused: Boolean,
    onGoToRemote: () -> Unit,
) {
    val state by model.state.collectAsState()
    val activity = LocalActivity.current as? MainActivity
    val maybeLost = rememberMaybeLost(net, profileId, model)
    ImageViewerContent(
        file = file,
        state = state,
        place = place,
        maybeLost = maybeLost,
        focused = focused,
        onAction = { action ->
            when (action) {
                FeedbackAction.TryAgain, FeedbackAction.Reconnect -> model.retry()

                FeedbackAction.Cancel -> model.cancel()

                FeedbackAction.CancelOther -> (state.body as? ImageBody.Queued)?.ahead?.let(model::cancelAhead)

                FeedbackAction.RequestPermission -> activity?.localNetwork?.request()

                FeedbackAction.OpenSettings -> activity?.localNetwork?.openSettings()

                FeedbackAction.GoToRemote -> onGoToRemote()

                FeedbackAction.SetShell,
                FeedbackAction.EditConfig,
                FeedbackAction.Reload,
                FeedbackAction.RemoveFromHosts,
                FeedbackAction.FinishDelete,
                -> Unit
            }
        },
    )
}

/** The document viewer, its document in the frame the [surface] keeps; Go to Remote goes to the hosts. */
@Composable
private fun DocViewer(
    surface: ViewerSurface,
    model: DocViewerModel,
    place: FeedbackPlace,
    net: AppNet,
    covered: Boolean,
    focused: Boolean,
    onGoToRemote: () -> Unit,
    onOpenExplorer: (folder: String) -> Unit,
) {
    val state by model.state.collectAsState()
    val activity = LocalActivity.current as? MainActivity
    val maybeLost = rememberMaybeLost(net, surface.profileId, model)
    // A document that gave way to a failure or is received again needs its frame no more.
    val shows = state.body is DocBody.Shown
    LaunchedEffect(shows) { if (!shows) surface.dropFrame() }
    val context = LocalContext.current

    // [band]: of the band of a shown document's connection; else of what takes the document's place.
    fun act(
        action: FeedbackAction,
        band: Boolean,
    ) {
        when (action) {
            FeedbackAction.TryAgain, FeedbackAction.Reconnect -> {
                if (band) model.reconnect() else model.retry()
            }

            FeedbackAction.Cancel -> {
                if (band) model.cancelReconnect() else model.cancel()
            }

            FeedbackAction.CancelOther -> {
                val queued = (state.connection as? DocConnection.Queued)?.ahead
                val ahead = if (band) queued else (state.body as? DocBody.Queued)?.ahead
                ahead?.let(model::cancelAhead)
            }

            FeedbackAction.RequestPermission -> {
                activity?.localNetwork?.request()
            }

            FeedbackAction.OpenSettings -> {
                activity?.localNetwork?.openSettings()
            }

            FeedbackAction.GoToRemote -> {
                onGoToRemote()
            }

            FeedbackAction.SetShell,
            FeedbackAction.EditConfig,
            FeedbackAction.Reload,
            FeedbackAction.RemoveFromHosts,
            FeedbackAction.FinishDelete,
            -> {}
        }
    }
    Box(Modifier.fillMaxSize()) {
        DocViewerContent(
            file = surface.file,
            state = state,
            place = place,
            maybeLost = maybeLost,
            focused = focused,
            onAction = { act(it, band = false) },
            onCloseBlocked = model::closeBlocked,
            onCloseEmptied = model::closeEmptied,
            onCloseLinkResult = model::closeLinkResult,
            onCloseConnection = model::closeConnection,
            onConnectionAction = { act(it, band = true) },
        ) { drawn -> KeptDocFrame(surface, drawn, focused) }
        if (!covered) {
            val drawn = (state.body as? DocBody.Shown)?.drawn
            val link = state.link
            if (drawn != null && link != null) {
                LinkListOf(
                    tapped = link,
                    alias = place.alias,
                    targets = drawn.targets,
                    onChoose = { row -> followLink(row, link, context, surface, model, onOpenExplorer) },
                    onDismiss = model::closeLink,
                )
            }
            state.ask?.let { ask -> SizeQuestion(ask, onAnswer = model::answer) }
        }
    }
}

/** Runs the row [row] of the list of [tapped]. */
private fun followLink(
    row: LinkRow,
    tapped: TappedLink,
    context: Context,
    surface: ViewerSurface,
    model: DocViewerModel,
    onOpenExplorer: (folder: String) -> Unit,
) {
    val label = context.getString(row.label)
    when (row) {
        LinkRow.GoToTarget -> {
            surface.goTo((tapped.link as? DocLink.Place)?.name ?: (tapped.link as? DocLink.Self)?.name)
        }

        LinkRow.GoToTop -> {
            surface.goTo(null)
        }

        LinkRow.OpenInBrowser, LinkRow.OpenInApp -> {
            openOnDevice(context, tapped.link)
        }

        LinkRow.Open -> {
            model.openLinked(tapped)
        }

        LinkRow.ShowInExplorer -> {
            tapped.path?.let(SftpPath::parent)?.let(onOpenExplorer)
        }

        LinkRow.OpenInExplorer -> {
            tapped.path?.let(onOpenExplorer)
        }

        LinkRow.CopyLink -> {
            if (copyText(context, label, tapped.text)) model.showLinkResult(LinkResult.LinkCopied)
        }

        LinkRow.CopyPath -> {
            if (copyText(context, label, tapped.path.orEmpty())) model.showLinkResult(LinkResult.PathCopied)
        }
    }
}
