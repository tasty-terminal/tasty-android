package dev.tasty.android.workspace

import android.app.Activity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.tasty.android.core.PaneNode
import dev.tasty.android.core.SplitOrientation
import dev.tasty.android.core.StoreSnapshot
import dev.tasty.android.core.SurfaceKind
import dev.tasty.android.core.SurfaceNode
import dev.tasty.android.core.TabInfo
import dev.tasty.android.settings.AppAction
import dev.tasty.android.settings.AppSettings
import dev.tasty.android.settings.BayWidget
import dev.tasty.android.settings.EasyControls
import dev.tasty.android.settings.Edge
import dev.tasty.android.settings.LayoutSetup
import dev.tasty.android.settings.Layouts
import dev.tasty.android.settings.ShownLayout
import dev.tasty.android.terminal.TerminalStatus
import dev.tasty.android.terminal.TerminalView
import dev.tasty.android.ui.AboutScreen
import dev.tasty.android.ui.InputPopup
import dev.tasty.android.ui.LicensesScreen
import dev.tasty.android.ui.ListPopup
import dev.tasty.android.ui.NewSizePopup
import dev.tasty.android.ui.PopupItem
import dev.tasty.android.ui.SettingsScreen
import dev.tasty.android.ui.TastyTokens
import dev.tasty.android.ui.defaultLayoutName
import dev.tasty.android.ui.rememberNewSize
import dev.tasty.android.ui.remote.ExplorerDestination
import dev.tasty.android.ui.remote.GitDestination
import dev.tasty.android.ui.remote.GitPopup
import dev.tasty.android.ui.remote.RemoteScreen
import dev.tasty.android.ui.remote.RemoteSurfaceView
import dev.tasty.android.ui.windowSize
import io.github.tasty_terminal.tasty.R
import kotlin.math.roundToInt

/**
 * The main screen: the active workspace with the desktop's two layout levels. Panes are placed
 * by the upper layout and each has its own tab bar; each tab places its surfaces with the lower
 * layout. The Tasty logo sits at the end of the tab bar of the pane in the top right corner.
 *
 * What stands around the panes is the layout that the size of the window shows ([Layouts]): a bay on
 * each edge ([BayView]), the Easy controls buttons and the floating keys. The bays take their room from the
 * workspace. A bay that holds the logo or the buttons takes them out of the tab bar. When the window
 * comes to rest at a size that is new, a popup asks for its layout ([NewSizePopup]).
 *
 * Menus open as a [ListPopup] over the whole screen area. That area ends above an open on-screen
 * keyboard, so the keyboard stays open and the popup sits above it. A [Page] such as About covers
 * the workspace, which keeps running under it; going back closes the page. Git of a remote host
 * opens in a popup over both ([GitPopup]). Explorer and the viewers are surfaces, opened in a tab
 * of their own.
 *
 * The floating keys ([FloatingKeysPad]), when they are on, float over the panes, between the bays,
 * and under what opens over the workspace.
 *
 * Going back cancels what is open over the workspace. With nothing open it opens the logo's menu,
 * and going back again from that menu leaves the app ([exitApp]), as the menu's Quit does. The menu
 * opened from the logo only closes.
 *
 * [overlay] is drawn over all of it in the same area, so a popup the activity puts there (an SSH
 * question, for one) also ends above the keyboard and inside the system bars, as the menus do.
 * [overlayOpen] says there is one, so nothing is asked under it.
 */
@Composable
fun WorkspaceScreen(
    modifier: Modifier = Modifier,
    model: WorkspaceViewModel = viewModel(),
    overlayOpen: Boolean = false,
    overlay: @Composable () -> Unit = {},
) {
    val snapshot by model.snapshot.collectAsStateWithLifecycle()
    val settings = AppSettings.of(LocalContext.current)
    val easy by settings.easy.collectAsStateWithLifecycle()
    val pad by settings.pad.collectAsStateWithLifecycle()
    val layouts by settings.layouts.collectAsStateWithLifecycle()
    val window = windowSize()
    val shown = layouts.shown(window)
    val firstName = defaultLayoutName(window)
    // A change made before the window has rested at its first size gets the layout made that it changes.
    val update = { change: (Layouts) -> Layouts ->
        settings.updateLayouts { change(if (it.active.isEmpty()) it.rested(window, firstName) else it) }
    }
    val statuses by model.statuses.collectAsStateWithLifecycle()
    var popup by remember { mutableStateOf<Popup?>(null) }
    var page by rememberSaveable { mutableStateOf<Page?>(null) }
    // The host whose page the Remote page opens at, and a count that starts it anew.
    var remoteHost by rememberSaveable { mutableStateOf<String?>(null) }
    var remoteVisit by rememberSaveable { mutableIntStateOf(0) }
    // Git over all: the profile and the path.
    var git by rememberSaveable { mutableStateOf<Pair<String, String>?>(null) }
    val folderNames by model.folderNames.collectAsStateWithLifecycle()
    val openRemote = { host: String? ->
        git = null
        remoteHost = host
        remoteVisit++
        page = Page.Remote
    }
    val openExplorer = { profileId: String, path: String? ->
        git = null
        page = null
        model.openExplorer(profileId, path)
    }
    val front = popup == null && page == null && git == null
    val newSize = rememberNewSize(window, layouts, settings)
    val asking = front && !overlayOpen && newSize.asks
    val labels = MenuLabels.load()
    val activity = LocalActivity.current
    val exit = { exitApp(activity) }
    val context =
        WorkspaceContext(
            snapshot,
            statuses,
            folderNames,
            model,
            labels,
            popupOpen = !front || asking,
            pageOpen = page != null || git != null,
            openPage = { if (it == Page.Remote) openRemote(null) else page = it },
            openGit = { profileId, folder -> git = profileId to folder },
            exit = exit,
            surfaceStates = rememberSaveableStateHolder(),
            easy = easy,
            shown = shown,
            openQuick =
                (popup as? Popup.Quick)?.start
                    ?: QuickStart.Button(QuickArrangement.LIST).takeIf {
                        (popup as? Popup.Menu)?.held == BayHeld.List
                    },
            bayHeld = (popup as? Popup.Menu)?.held,
            togglePad = { update { all -> all.changedAt(window) { it.with(pad = !it.pad) } } },
            toggleBay = { edge -> update { it.toggled(window, edge) } },
        ) { popup = it }
    // While nothing covers the workspace, the keys that are set run their actions.
    val appKeys = LocalAppKeys.current
    val takesKeys = front && !asking
    val current by rememberUpdatedState(context)
    DisposableEffect(appKeys, takesKeys) {
        appKeys.runner = if (takesKeys) ({ action: AppAction -> current.run(action) }) else null
        onDispose { appKeys.runner = null }
    }
    // Before the popups, the pages and the overlay: the one opened last takes Back first.
    val appName = stringResource(R.string.app_name)
    val exitHint = stringResource(R.string.menu_exit_hint)
    BackHandler(enabled = takesKeys) {
        popup = tastyMenu(context, appName, exitHint, onBack = exit)
    }
    Surface(modifier = modifier.fillMaxSize(), color = TastyTokens.bgApp) {
        Box(
            Modifier
                .windowInsetsPadding(WindowInsets.statusBars)
                .navigationBarsPadding()
                .imePadding()
                .fillMaxSize(),
        ) {
            BaysAround(context) {
                key(snapshot.layout.workspaceId) {
                    PaneTree(snapshot.layout.root.toLong(), context)
                }
                // Over the panes, and under what opens over the workspace: a popup's scrim and a page cover the keys.
                if (shown.setup.pad) {
                    FloatingKeysPad(
                        pad = pad,
                        icons = easy.icons,
                        savedPlace = shown.setup.place,
                        onPlace = { at -> update { all -> all.changedAt(window) { it.with(place = at) } } },
                        onType = { chord -> activity?.let { typeKey(it, appKeys, chord) } },
                    )
                }
            }
            when (val open = popup) {
                is Popup.Menu -> {
                    val dismiss = { popup = null }
                    ListPopup(
                        open.title,
                        open.items,
                        onDismiss = dismiss,
                        onBack = open.onBack ?: dismiss,
                        sub = open.sub,
                    )
                }

                is Popup.Quick -> {
                    QuickMenuPopup(easy, open.start, context) { popup = null }
                }

                is Popup.Input -> {
                    InputPopup(
                        title = open.title,
                        initial = open.initial,
                        placeholder = open.placeholder,
                        confirmLabel = open.confirmLabel,
                        cancelLabel = labels.cancel,
                        onConfirm = open.onConfirm,
                        onDismiss = { popup = null },
                    )
                }

                null -> {}
            }
            if (asking) NewSizePopup(window, layouts, settings, onDismiss = newSize::decline)
            when (page) {
                Page.Remote -> {
                    key(remoteVisit) {
                        RemoteScreen(
                            onClose = { page = null },
                            onTerminal = {
                                page = null
                                model.openTerminal(it)
                            },
                            onOpen = { id, profileId, path ->
                                when (id) {
                                    ExplorerDestination.id -> openExplorer(profileId, path)
                                    GitDestination.id -> git = profileId to path.orEmpty()
                                }
                            },
                            startHost = remoteHost,
                        )
                    }
                }

                Page.Settings -> {
                    SettingsScreen(onClose = { page = null })
                }

                Page.About -> {
                    AboutScreen(onOpenLicenses = { page = Page.Licenses }, onClose = { page = null })
                }

                Page.Licenses -> {
                    LicensesScreen(onClose = { page = Page.About })
                }

                null -> {}
            }
            git?.let { (profileId, path) ->
                key(profileId, path) {
                    GitPopup(
                        profileId = profileId,
                        path = path,
                        onClose = { git = null },
                        onOpenExplorer = { folder -> openExplorer(profileId, folder) },
                        onSetShell = { openRemote(profileId) },
                        onGoToRemote = { openRemote(null) },
                    )
                }
            }
            overlay()
        }
    }
}

/**
 * The workspace ([content]) between the bays that stand: the top and bottom bars take the whole
 * width, and the sidebars stand between them.
 */
@Composable
private fun BaysAround(
    context: WorkspaceContext,
    content: @Composable () -> Unit,
) {
    val shown = context.shown
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val widths = shown.drawnWidths(maxWidth.value)
        Column(Modifier.fillMaxSize()) {
            if (shown.standing(Edge.Top)) BayView(Edge.Top, context)
            Row(Modifier.weight(1f).fillMaxWidth()) {
                widths[Edge.Left]?.let { BayView(Edge.Left, context, it) }
                Box(Modifier.weight(1f).fillMaxHeight()) { content() }
                widths[Edge.Right]?.let { BayView(Edge.Right, context, it) }
            }
            if (shown.standing(Edge.Bottom)) BayView(Edge.Bottom, context)
        }
    }
}

/**
 * Leaves the app: its task ends with the activity, so the shells and the connections the screens
 * hold end with their models.
 */
private fun exitApp(activity: Activity?) {
    activity?.finishAndRemoveTask()
}

/** A page that covers the workspace, opened from the logo menu. */
internal enum class Page {
    /** The Remote page and the pages it opens. */
    Remote,
    Settings,
    About,

    /** Opened from About; going back returns to About. */
    Licenses,
}

/** A popup over the screen: a menu ([ListPopup]) or a short text entry ([InputPopup]). */
internal sealed interface Popup {
    class Menu(
        val title: String,
        val items: List<PopupItem>,
        /** What going back does; null closes the menu. */
        val onBack: (() -> Unit)? = null,
        /** A second line under the title. */
        val sub: String? = null,
        /** What on a bay, or before the tabs, opened it. */
        val held: BayHeld? = null,
    ) : Popup

    /** The menu of an Easy controls button, or of `…`. */
    class Quick(
        val start: QuickStart,
    ) : Popup

    class Input(
        val title: String,
        val initial: String,
        val placeholder: String,
        val confirmLabel: String,
        val onConfirm: (String) -> Unit,
    ) : Popup
}

/** What every part of the screen reads, passed down the tree as one value. */
internal class WorkspaceContext(
    val snapshot: StoreSnapshot,
    val statuses: Map<Long, TerminalStatus>,
    val folderNames: Map<Long, String>,
    val model: WorkspaceViewModel,
    val labels: MenuLabels,
    /** While a popup or a page is open the terminal leaves the focus to it. */
    val popupOpen: Boolean,
    /** While a page or the Git popup is open no terminal takes the focus or any input. */
    val pageOpen: Boolean,
    val openPage: (Page) -> Unit,
    /** Opens Git of a profile at a folder. */
    val openGit: (profileId: String, folder: String) -> Unit,
    /** Leaves the app ([exitApp]). */
    val exit: () -> Unit,
    /** What each surface of a remote host saves of its view, such as its scroll, while another tab shows. */
    val surfaceStates: SaveableStateHolder,
    /** Easy controls: the buttons beside the logo, or on a bay. */
    val easy: EasyControls,
    /** What the window shows: the layout of its size, and the bays put away there. */
    val shown: ShownLayout,
    /** The button whose menu is open, which keeps its pressed ground; null when none is. */
    val openQuick: QuickStart?,
    /** What on a bay, or before the tabs, opened the menu that is open. */
    val bayHeld: BayHeld?,
    /** Shows or hides the floating keys in the layout on screen. */
    val togglePad: () -> Unit,
    /** Puts the bay of an edge away, or opens it, at the window's size. */
    val toggleBay: (Edge) -> Unit,
    val openPopup: (Popup) -> Unit,
) {
    val setup: LayoutSetup get() = shown.setup

    /** Whether the surface in focus is a terminal. With another kind in focus no terminal takes keys. */
    val terminalFocused: Boolean =
        snapshot.focusedPane()?.let { pane ->
            val tab = pane.tabs.firstOrNull { it.id == pane.activeTab }
            tab
                ?.nodes
                ?.filterIsInstance<SurfaceNode.Surface>()
                ?.firstOrNull { it.id == tab.focusedSurface }
                ?.kind
        } == SurfaceKind.TERMINAL
    val panes = snapshot.layout.nodes.associateBy { it.nodeId() }

    /** The pane whose tab bar holds the logo and the buttons, while no bay does. */
    val endPane = cornerPane(snapshot, right = true)

    /** The pane whose tab bar starts with the button that opens a bay, while one is put away. */
    val leadPane = if (shown.collapsed.isEmpty()) null else cornerPane(snapshot, right = false)
}

@Composable
private fun PaneTree(
    nodeId: Long,
    context: WorkspaceContext,
    modifier: Modifier = Modifier,
) {
    when (val node = context.panes[nodeId]) {
        is PaneNode.Split -> {
            SplitView(
                splitId = node.id.toLong(),
                orientation = node.orientation,
                ratio = node.ratio,
                model = context.model,
                modifier = modifier,
                first = { PaneTree(node.first.toLong(), context, it) },
                second = { PaneTree(node.second.toLong(), context, it) },
            )
        }

        is PaneNode.Pane -> {
            PaneView(node, context, modifier)
        }

        null -> {}
    }
}

/**
 * A pane: its tab bar over the active tab's surfaces. The + and logo buttons are drawn over both,
 * because their targets reach below the bar into the pane's terminal.
 */
@Composable
private fun PaneView(
    pane: PaneNode.Pane,
    context: WorkspaceContext,
    modifier: Modifier,
) {
    val focused = context.snapshot.layout.focusedPane == pane.id
    val tab = pane.tabs.firstOrNull { it.id == pane.activeTab } ?: return
    BoxWithConstraints(modifier.fillMaxSize()) {
        val end = pane.id.toLong() == context.endPane
        val setup = context.setup
        val bar =
            PaneTabBarLayout(
                paneWidth = maxWidth,
                tabCount = pane.tabs.size,
                logo = end && setup.bayOf(BayWidget.Logo) == null,
                quick =
                    if (end) {
                        val own = setup.easy && setup.bayOf(BayWidget.Buttons) == null
                        QuickArrangement.of(
                            if (own) context.easy.buttons.size else 0,
                            quickSlots(maxWidth),
                            setup.list,
                        )
                    } else {
                        QuickArrangement(emptyList(), emptyList())
                    },
                lead = pane.id.toLong() == context.leadPane,
            )
        Column(Modifier.fillMaxSize()) {
            PaneTabBar(pane, focused, bar, context)
            val nodes = tab.nodes.associateBy { it.nodeId() }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                SurfaceTree(tab.root.toLong(), SurfaceTreeScope(nodes, tab, focused, context))
            }
        }
        PaneBarButtons(pane, bar, context)
    }
}

/** What the surface tree of one tab reads. */
private class SurfaceTreeScope(
    val nodes: Map<Long, SurfaceNode>,
    val tab: TabInfo,
    val paneFocused: Boolean,
    val context: WorkspaceContext,
)

@Composable
private fun SurfaceTree(
    nodeId: Long,
    scope: SurfaceTreeScope,
    modifier: Modifier = Modifier,
) {
    when (val node = scope.nodes[nodeId]) {
        is SurfaceNode.Split -> {
            SplitView(
                splitId = node.id.toLong(),
                orientation = node.orientation,
                ratio = node.ratio,
                model = scope.context.model,
                modifier = modifier,
                first = { SurfaceTree(node.first.toLong(), scope, it) },
                second = { SurfaceTree(node.second.toLong(), scope, it) },
            )
        }

        is SurfaceNode.Surface -> {
            SurfaceView(node.id.toLong(), node.kind, scope, modifier)
        }

        null -> {}
    }
}

@Composable
private fun SurfaceView(
    surfaceId: Long,
    kind: SurfaceKind,
    scope: SurfaceTreeScope,
    modifier: Modifier,
) {
    val model = scope.context.model
    val focused = scope.paneFocused && scope.tab.focusedSurface.toLong() == surfaceId
    // What is open over the workspace has the focus while it is there.
    val lit = focused && !scope.context.popupOpen
    Box(modifier.fillMaxSize()) {
        key(surfaceId) {
            if (kind == SurfaceKind.TERMINAL) {
                var terminal by remember { mutableStateOf<TerminalView?>(null) }
                AndroidView(
                    factory = { ctx -> TerminalView(ctx, model.session(surfaceId)).also { terminal = it } },
                    update = { view ->
                        view.onTap = { if (!focused) model.focusSurface(surfaceId) }
                        view.covered = scope.context.pageOpen || !scope.context.terminalFocused
                        // Each update of an active view asks for the focus, so it is not active under what took it.
                        view.active = focused && !scope.context.popupOpen
                        view.lit = lit
                        // Take the focus back once a popup that held it closes.
                        if (focused && !scope.context.popupOpen && !view.hasFocus()) view.requestFocus()
                    },
                    modifier = Modifier.fillMaxSize(),
                )
                // Compose clears a focus the view takes while it is being added, so the new view takes it
                // again once the changes that added it are applied.
                DisposableEffect(Unit) {
                    if (focused && !scope.context.popupOpen) terminal?.requestFocus()
                    onDispose {}
                }
            } else {
                RemoteSurfaceBox(surfaceId, focused, lit, scope.context)
            }
        }
    }
}

/** A surface of a remote host: a touch anywhere in it focuses it, and what is touched still gets the touch. */
@Composable
private fun RemoteSurfaceBox(
    surfaceId: Long,
    focused: Boolean,
    lit: Boolean,
    context: WorkspaceContext,
) {
    val model = context.model
    val surface = model.remote(surfaceId) ?: return
    val isFocused by rememberUpdatedState(focused)
    Box(
        Modifier
            .fillMaxSize()
            .pointerInput(surfaceId) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    if (!isFocused) model.focusSurface(surfaceId)
                }
            },
    ) {
        context.surfaceStates.SaveableStateProvider(surfaceId) {
            RemoteSurfaceView(
                surface = surface,
                covered = context.pageOpen,
                onClose = { model.closeSurface(surfaceId) },
                onGoToRemote = { context.openPage(Page.Remote) },
                onOpenGit = { folder -> context.openGit(surface.profileId, folder) },
                onOpenExplorer = { folder -> model.openExplorer(surface.profileId, folder) },
                focused = lit,
            )
        }
    }
}

/**
 * Two children with a line between them. The line is dragged by a wider strip over it. Used by both
 * layout levels.
 */
@Composable
private fun SplitView(
    splitId: Long,
    orientation: SplitOrientation,
    ratio: Float,
    model: WorkspaceViewModel,
    modifier: Modifier,
    first: @Composable (Modifier) -> Unit,
    second: @Composable (Modifier) -> Unit,
) {
    var size by remember { mutableIntStateOf(1) }
    val currentRatio by rememberUpdatedState(ratio)
    val sideBySide = orientation == SplitOrientation.SIDE_BY_SIDE
    val dragState = rememberDraggableState { delta -> model.setSplitRatio(splitId, currentRatio + delta / size) }
    val line = Modifier.background(TastyTokens.borderFrame)
    Box(modifier.fillMaxSize().onSizeChanged { size = (if (sideBySide) it.width else it.height).coerceAtLeast(1) }) {
        if (sideBySide) {
            Row(Modifier.fillMaxSize()) {
                first(Modifier.weight(ratio))
                Box(line.fillMaxHeight().width(TastyTokens.borderWidth))
                second(Modifier.weight(1f - ratio))
            }
        } else {
            Column(Modifier.fillMaxSize()) {
                first(Modifier.weight(ratio))
                Box(line.fillMaxWidth().height(TastyTokens.borderWidth))
                second(Modifier.weight(1f - ratio))
            }
        }
        val strip =
            Modifier
                .offset {
                    val middle =
                        (size - TastyTokens.borderWidth.toPx()) * currentRatio + TastyTokens.borderWidth.toPx() / 2
                    val start = (middle - DIVIDER.toPx() / 2).roundToInt()
                    if (sideBySide) IntOffset(start, 0) else IntOffset(0, start)
                }.draggable(dragState, if (sideBySide) Orientation.Horizontal else Orientation.Vertical)
        Box(if (sideBySide) strip.fillMaxHeight().width(DIVIDER) else strip.fillMaxWidth().height(DIVIDER))
    }
}

/**
 * The name the user gave the tab, else the title of the surface in focus (the shell's, or the folder
 * Explorer shows), else the tab's own: "Terminal N", or the file of a viewer.
 */
internal fun tabTitle(
    tab: TabInfo,
    statuses: Map<Long, TerminalStatus>,
    folderNames: Map<Long, String>,
): String =
    tab.customTitle
        ?: folderNames[tab.focusedSurface.toLong()]
        ?: statuses[tab.focusedSurface.toLong()]?.title?.takeIf { it.isNotBlank() }
        ?: tab.title

/**
 * The pane whose tab bar reaches the workspace's top right corner, or its top left one: follow the
 * child of side-by-side splits on that side and the top child of stacked splits.
 */
private fun cornerPane(
    snapshot: StoreSnapshot,
    right: Boolean,
): Long {
    val nodes = snapshot.layout.nodes.associateBy { it.nodeId() }
    var node = nodes[snapshot.layout.root.toLong()]
    while (node is PaneNode.Split) {
        val next = if (right && node.orientation == SplitOrientation.SIDE_BY_SIDE) node.second else node.first
        node = nodes[next.toLong()]
    }
    return node?.nodeId() ?: -1
}

internal fun StoreSnapshot.focusedPane(): PaneNode.Pane? =
    layout.nodes.filterIsInstance<PaneNode.Pane>().firstOrNull { it.id == layout.focusedPane }

private fun PaneNode.nodeId(): Long =
    when (this) {
        is PaneNode.Pane -> id.toLong()
        is PaneNode.Split -> id.toLong()
    }

private fun SurfaceNode.nodeId(): Long =
    when (this) {
        is SurfaceNode.Surface -> id.toLong()
        is SurfaceNode.Split -> id.toLong()
    }

/** The strip over the line between two surfaces or panes that drags it. */
private val DIVIDER = 4.dp
