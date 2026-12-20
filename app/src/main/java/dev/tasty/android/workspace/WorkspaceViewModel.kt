package dev.tasty.android.workspace

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.tasty.android.AppNet
import dev.tasty.android.core.SplitOrientation
import dev.tasty.android.core.StoreSnapshot
import dev.tasty.android.core.SurfaceKind
import dev.tasty.android.core.WorkspaceStore
import dev.tasty.android.settings.LanguageSetting
import dev.tasty.android.terminal.RemoteTerminal
import dev.tasty.android.terminal.SurfaceSession
import dev.tasty.android.terminal.TerminalStatus
import dev.tasty.android.ui.remote.AppFilesLine
import dev.tasty.android.ui.remote.AppFolderGitCheck
import dev.tasty.android.ui.remote.ExplorerModel
import dev.tasty.android.ui.remote.ExplorerSurface
import dev.tasty.android.ui.remote.RemoteSurface
import dev.tasty.android.ui.remote.ViewerFile
import dev.tasty.android.ui.remote.ViewerSurface
import dev.tasty.android.ui.remote.viewerOf
import io.github.tasty_terminal.tasty.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Holds the workspaces and what each surface shows, a shell or something of a remote host, so they
 * survive configuration changes.
 *
 * The Rust [WorkspaceStore] owns the structure. After each change this model publishes a new
 * snapshot and ends what the surfaces that no longer exist held.
 */
class WorkspaceViewModel(
    application: Application,
) : AndroidViewModel(application) {
    private val store = WorkspaceStore()
    private val sessions = mutableMapOf<Long, SurfaceSession>()
    private val remotes = mutableMapOf<Long, RemoteSurface>()
    private val folders = mutableMapOf<Long, Job>()
    private val _snapshot = MutableStateFlow(store.snapshot())
    private val _statuses = MutableStateFlow<Map<Long, TerminalStatus>>(emptyMap())

    val snapshot: StateFlow<StoreSnapshot> = _snapshot.asStateFlow()

    /** Shell status by surface id, for tab titles. */
    val statuses: StateFlow<Map<Long, TerminalStatus>> = _statuses.asStateFlow()

    private val _folderNames = MutableStateFlow<Map<Long, String>>(emptyMap())

    /** The name of the folder each Explorer surface shows, by surface id, for tab titles. */
    val folderNames: StateFlow<Map<Long, String>> = _folderNames.asStateFlow()

    /** What the surface of a remote host holds; null for a terminal or a surface that is gone. */
    fun remote(surfaceId: Long): RemoteSurface? = remotes[surfaceId]

    /** Opens Explorer of the profile at [path], its home folder when null, in a new tab of the focused pane. */
    fun openExplorer(
        profileId: String,
        path: String?,
    ) {
        val app = getApplication<Application>()
        val net = AppNet.of(app)
        val model =
            ExplorerModel(
                AppFilesLine(net.connections, profileId),
                path,
                // The answer comes from another thread.
                onOpen = { file -> viewModelScope.launch(Dispatchers.Main) { openViewer(profileId, file) } },
                git = AppFolderGitCheck(net, profileId),
            )
        val title = LanguageSetting.localized(app).getString(R.string.host_open_explorer)
        val id = open(SurfaceKind.EXPLORER, title, ExplorerSurface(profileId, model)) ?: return
        folders[id] =
            viewModelScope.launch {
                model.state.collect { state ->
                    state.folder?.let { _folderNames.value = _folderNames.value + (id to folderName(it)) }
                }
            }
    }

    /** Opens the viewer of [file] of the profile in a new tab of the focused pane. */
    fun openViewer(
        profileId: String,
        file: ViewerFile,
    ) {
        val app = getApplication<Application>()
        val line = AppFilesLine(AppNet.of(app).connections, profileId)
        val model =
            viewerOf(file, line, app) { linked ->
                viewModelScope.launch(Dispatchers.Main) { openViewer(profileId, linked) }
            }
        open(SurfaceKind.VIEWER, file.name, ViewerSurface(app, profileId, file, model))
    }

    /** Opens [surface] in a new tab and starts it; gives back the surface's id. */
    private fun open(
        kind: SurfaceKind,
        title: String,
        surface: RemoteSurface,
    ): Long? {
        var id: Long? = null
        update {
            id = store.openTab(kind, title)?.toLong()
            id?.let { remotes[it] = surface }
        }
        if (id == null) surface.end() else surface.start()
        return id
    }

    fun openTerminal(remote: RemoteTerminal) =
        update {
            store.openTab(SurfaceKind.TERMINAL, remote.title)?.toLong()?.let { id ->
                sessions[id] = makeSession(id, remote)
            }
        }

    private fun makeSession(
        id: Long,
        remote: RemoteTerminal? = null,
    ) = SurfaceSession(getApplication(), id, remote) { changed ->
        _statuses.value = _statuses.value + (changed.surfaceId to changed.status)
    }

    /** The session for a surface, created on first use. */
    fun session(surfaceId: Long): SurfaceSession = sessions.getOrPut(surfaceId) { makeSession(surfaceId) }

    fun selectWorkspace(workspaceId: Long) = update { store.selectWorkspace(workspaceId.toULong()) }

    fun newWorkspace() = update { store.newWorkspace() }

    fun closeWorkspace(workspaceId: Long) = update { store.closeWorkspace(workspaceId.toULong()) }

    /** Names a workspace; a blank name changes nothing. */
    fun renameWorkspace(
        workspaceId: Long,
        name: String,
    ) = update { store.renameWorkspace(workspaceId.toULong(), name) }

    fun newTab(paneId: Long) = update { store.newTab(paneId.toULong()) }

    fun selectTab(tabId: Long) = update { store.selectTab(tabId.toULong()) }

    fun closeTab(tabId: Long) = update { store.closeTab(tabId.toULong()) }

    /** Names a tab; a blank name brings back the shell's title. */
    fun renameTab(
        tabId: Long,
        title: String,
    ) = update { store.renameTab(tabId.toULong(), title) }

    /** Moves a tab by [offset] places within its pane. */
    fun moveTab(
        tabId: Long,
        offset: Int,
    ) = update { store.moveTab(tabId.toULong(), offset) }

    fun splitPane(
        paneId: Long,
        orientation: SplitOrientation,
    ) = update { store.splitPane(paneId.toULong(), orientation) }

    fun closePane(paneId: Long) = update { store.closePane(paneId.toULong()) }

    fun splitSurface(
        surfaceId: Long,
        orientation: SplitOrientation,
    ) = update { store.splitSurface(surfaceId.toULong(), orientation) }

    fun closeSurface(surfaceId: Long) = update { store.closeSurface(surfaceId.toULong()) }

    /** Focuses a surface, which also selects its tab and focuses its pane. */
    fun focusSurface(surfaceId: Long) = update { store.focusSurface(surfaceId.toULong()) }

    fun setSplitRatio(
        splitId: Long,
        ratio: Float,
    ) = update { store.setSplitRatio(splitId.toULong(), ratio) }

    override fun onCleared() {
        sessions.values.forEach(SurfaceSession::close)
        sessions.clear()
        remotes.values.forEach(RemoteSurface::end)
        remotes.clear()
        store.close()
    }

    private fun update(change: () -> Any?) {
        change()
        val next = store.snapshot()
        val live = next.surfaces.map(ULong::toLong).toSet()
        val gone = sessions.keys - live
        gone.forEach { sessions.remove(it)?.close() }
        if (gone.isNotEmpty()) _statuses.value = _statuses.value - gone
        val ended = remotes.keys - live
        for (id in ended) {
            folders.remove(id)?.cancel()
            remotes.remove(id)?.end()
        }
        if (ended.isNotEmpty()) _folderNames.value = _folderNames.value - ended
        _snapshot.value = next
    }
}

/** The last part of the folder [path], or the path itself for a root. */
internal fun folderName(path: String): String = path.trimEnd('/').substringAfterLast('/').ifEmpty { path }
