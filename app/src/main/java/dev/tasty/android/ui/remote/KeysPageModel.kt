package dev.tasty.android.ui.remote

import android.content.ContentResolver
import android.net.Uri
import androidx.annotation.WorkerThread
import dev.tasty.android.AppNet
import dev.tasty.android.core.FileChange
import dev.tasty.android.core.SshFileException
import dev.tasty.android.core.SshKeyException
import dev.tasty.android.core.SshProfileException
import dev.tasty.android.net.KeyDeletion
import dev.tasty.android.net.KeyNameBusyException
import dev.tasty.android.net.KeyNameInUseException
import dev.tasty.android.net.KeyVault
import dev.tasty.android.net.KeyVaultException
import dev.tasty.android.net.ProfileSave
import dev.tasty.android.net.SshKeyImportException
import dev.tasty.android.net.SshKeys
import dev.tasty.android.ui.parts.FeedbackTone
import io.github.tasty_terminal.tasty.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.FileNotFoundException
import java.io.IOException

/** A stored key as the Keys page shows it. */
data class KeyEntry(
    val name: String,
    /** The aliases of the hosts that use the key, in the hosts file's order. */
    val users: List<String>,
    /** The public key line, or null when it cannot be read from the key. */
    val publicLine: String?,
    /** Whether the key is being deleted, or its delete stopped while the page is open. */
    val deleting: Boolean,
)

/** What the Keys page shows of the stored keys. */
sealed interface KeysLoad {
    data object Loading : KeysLoad

    data class Loaded(
        val keys: List<KeyEntry>,
    ) : KeysLoad

    /** The keys or the hosts could not be read: the failure, with Try again. */
    data class Failed(
        val feedback: Feedback,
    ) : KeysLoad
}

/** A band of the Keys page; its buttons act on the key [name]. */
data class KeysBand(
    val feedback: Feedback,
    val name: String? = null,
)

/** A delete that stopped after the references were taken away: the key and the step it stopped at. */
data class DeleteStop(
    val name: String,
    val at: StepAt,
)

/**
 * The state of the Keys page: the stored keys, the band of the last result, and the delete that
 * stopped. It lives as long as the page, also across a recreation of the activity, so a create,
 * import or delete under way ends on the new screen.
 *
 * A key whose delete stopped keeps its Deleting mark as long as the page is open; a page opened
 * again shows it as a plain key, and its Delete key does what is left.
 */
class KeysPageModel(
    private val net: AppNet,
    private val resolver: ContentResolver,
) : PageModel {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val loaded = MutableStateFlow<KeysLoad>(KeysLoad.Loading)
    val load: StateFlow<KeysLoad> = loaded.asStateFlow()

    private val shown = MutableStateFlow<KeysBand?>(null)

    /** The band of the last result, other than a delete that stopped. */
    val band: StateFlow<KeysBand?> = shown.asStateFlow()

    private val stoppedBand = MutableStateFlow<KeysBand?>(null)

    /**
     * The band of the delete that stopped, with its Try again. Another result does not take its
     * place: it stays until a delete of that key ends otherwise, or the page is left.
     */
    val stopBand: StateFlow<KeysBand?> = stoppedBand.asStateFlow()

    private val stopped = MutableStateFlow<DeleteStop?>(null)

    /** The delete that stopped after the references were taken away, with its steps. */
    val stop: StateFlow<DeleteStop?> = stopped.asStateFlow()

    private val adding = MutableStateFlow(false)

    /** Whether a key is being created or imported. */
    val busy: StateFlow<Boolean> = adding.asStateFlow()

    // The names this page deletes now, and those whose delete stopped while it is open.
    private val running = MutableStateFlow(emptySet<String>())
    private val unfinished = MutableStateFlow(emptySet<String>())

    /**
     * The names a create or import cannot take now: being deleted, or a delete stopped while the
     * page is open. A new key under such a name would be the next Finish deleting's to delete.
     */
    fun nameBlocked(name: String): Boolean =
        name in running.value || name in unfinished.value || name in net.keys.deleting()

    init {
        reload()
    }

    /** Reads the keys again. */
    fun reload() {
        scope.launch { loaded.value = readKeys() }
    }

    fun closeBand() {
        shown.value = null
    }

    /** Creates an Ed25519 key [name]; its public key line's comment is the name. */
    fun create(name: String) = add(name, R.string.key_created_band) { net.keys.make(name, name) }

    /** Imports the private key file at [uri] as [name]. */
    fun import(
        name: String,
        uri: Uri,
    ) = add(name, R.string.key_imported_band) {
        val input = resolver.openInputStream(uri) ?: throw FileNotFoundException("the provider gave no stream")
        input.use { net.keys.importKey(name, it) }
    }

    /** The public key line was put on the clipboard. */
    fun copied() {
        shown.value = KeysBand(Feedback(FeedbackTone.Success, body = words(R.string.key_copied_band), closable = true))
    }

    /** The file picker gave nothing readable, or could not be opened. */
    fun pickerFailed() {
        shown.value = KeysBand(pickerFeedback(null))
    }

    /** Deletes the key [name]: the hosts' references, the stored key, then its public key file. */
    fun delete(name: String) {
        if (name in running.value) return
        running.update { it + name }
        scope.launch {
            try {
                reloadNow()
                val result = net.connections.deleteKey(net.profiles, net.keys, name)
                val band = deleteBand(name, result)
                when (result) {
                    is KeyDeletion.Unfinished -> {
                        unfinished.update { it + name }
                        stopped.value = DeleteStop(name, StepAt(if (result.key == null) 1 else 2, failed = true))
                        stoppedBand.value = band
                        if (shown.value?.name == name) shown.value = null
                    }

                    is KeyDeletion.Deleted -> {
                        unfinished.update { it - name }
                        if (stopped.value?.name == name) stopped.value = null
                        if (stoppedBand.value?.name == name) stoppedBand.value = null
                        shown.value = band
                    }

                    is KeyDeletion.Busy, is KeyDeletion.NothingChanged -> {
                        // The band from the result says it; the marks and a stopped delete's band stay.
                        shown.value = band
                    }
                }
            } finally {
                running.update { it - name }
                reloadNow()
            }
        }
    }

    /** Runs the button [action] of [band]. */
    fun act(
        band: KeysBand,
        action: FeedbackAction,
    ) {
        val name = band.name ?: return
        when (action) {
            FeedbackAction.TryAgain, FeedbackAction.RemoveFromHosts, FeedbackAction.FinishDelete -> {
                delete(name)
            }

            FeedbackAction.Reconnect,
            FeedbackAction.CancelOther,
            FeedbackAction.RequestPermission,
            FeedbackAction.OpenSettings,
            FeedbackAction.Cancel,
            FeedbackAction.SetShell,
            FeedbackAction.EditConfig,
            FeedbackAction.GoToRemote,
            FeedbackAction.Reload,
            -> {}
        }
    }

    private fun add(
        name: String,
        done: Int,
        block: () -> SshKeys.Added,
    ) {
        if (adding.value) return
        if (nameBlocked(name)) {
            // The name field refuses it; this stays for a name that became blocked meanwhile.
            shown.value = KeysBand(blockedDeletingFeedback(name, FeedbackTone.Warning, null))
            return
        }
        adding.value = true
        scope.launch {
            try {
                shown.value = addBand(name, done, block)
                reloadNow()
            } finally {
                adding.value = false
            }
        }
    }

    private fun reloadNow() {
        loaded.value = readKeys()
    }

    @WorkerThread
    private fun readKeys(): KeysLoad {
        val names =
            try {
                net.keys.names()
            } catch (failure: KeyVaultException) {
                return KeysLoad.Failed(keyVaultFeedback(failure).copy(actions = listOf(FeedbackAction.TryAgain)))
            }
        val profiles =
            try {
                net.profiles.list()
            } catch (failure: SshProfileException) {
                return KeysLoad.Failed(profileFileFeedback(failure).copy(actions = listOf(FeedbackAction.TryAgain)))
            }
        val deleting = net.keys.deleting() + running.value + unfinished.value
        return KeysLoad.Loaded(
            names.map { name ->
                KeyEntry(
                    name = name,
                    users = profiles.filter { name in it.keyNames }.map { it.alias },
                    publicLine = publicLine(name),
                    deleting = name in deleting,
                )
            },
        )
    }

    private fun publicLine(name: String): String? =
        try {
            net.keys.publicLine(name)
        } catch (_: KeyVaultException) {
            null
        } catch (_: SshFileException) {
            null
        }

    override fun end() {
        scope.cancel()
    }

    companion object {
        /** The steps of a delete, in order. */
        val DELETE_STEPS =
            listOf(
                R.string.delete_step_refs,
                R.string.delete_step_key,
                R.string.delete_step_public,
                R.string.delete_step_mark,
            )

        /** The band of a create or import of [name]; [done] is the words of a key this call stored. */
        fun addBand(
            name: String,
            done: Int,
            block: () -> SshKeys.Added,
        ): KeysBand =
            try {
                val added = block()
                val band =
                    when (added.stored) {
                        KeyVault.StoreResult.Inserted -> {
                            Feedback(FeedbackTone.Success, body = words(done, name), closable = true)
                        }

                        KeyVault.StoreResult.Exists -> {
                            Feedback(FeedbackTone.Info, body = words(R.string.key_kept_band, name), closable = true)
                        }
                    }
                val failure = added.publicFailure
                if (failure == null) {
                    KeysBand(band)
                } else {
                    // The key is stored; only its public key file is not: both are said.
                    val written = words(R.string.key_public_not_written)
                    val detail = sshFileFeedback(failure).detail
                    KeysBand(band.copy(tone = FeedbackTone.Warning, title = band.body, body = written, detail = detail))
                }
            } catch (failure: KeyNameBusyException) {
                KeysBand(blockedDeletingFeedback(failure.name, FeedbackTone.Warning, FeedbackAction.FinishDelete), name)
            } catch (failure: KeyNameInUseException) {
                val body = words(R.string.key_blocked_used_band, failure.name, failure.profileIds.size)
                val actions = listOf(FeedbackAction.RemoveFromHosts)
                KeysBand(Feedback(FeedbackTone.Warning, body = body, actions = actions, closable = true), name)
            } catch (failure: SshKeyImportException) {
                KeysBand(notSaved(keyImportFeedback(failure)))
            } catch (failure: SshKeyException) {
                KeysBand(notSaved(keyMakeFeedback(failure)))
            } catch (failure: KeyVaultException) {
                KeysBand(notSaved(keyVaultFeedback(failure)))
            } catch (failure: SshFileException) {
                KeysBand(notSaved(sshFileFeedback(failure)))
            } catch (failure: SshProfileException) {
                KeysBand(notSaved(profileFileFeedback(failure)))
            } catch (failure: IOException) {
                KeysBand(pickerFeedback(failure))
            } catch (_: SecurityException) {
                KeysBand(pickerFeedback(null))
            }

        /** The chosen file could not be read; [failure] is the stream's own failure. */
        fun pickerFeedback(failure: IOException?): Feedback =
            if (failure == null) {
                Feedback(FeedbackTone.Error, title = words(R.string.fail_picker), closable = true)
            } else {
                keyFileReadFeedback(failure).copy(actions = emptyList(), closable = true)
            }

        private fun blockedDeletingFeedback(
            name: String,
            tone: FeedbackTone,
            action: FeedbackAction?,
        ): Feedback =
            Feedback(
                tone,
                body = words(R.string.key_blocked_deleting_band, name),
                actions = listOfNotNull(action),
                closable = true,
            )

        /**
         * The band of a delete of [name]: a sync that failed at any step comes first; then
         * Deleted when a step changed something; nothing when no step had anything to do.
         */
        fun deleteBand(
            name: String,
            result: KeyDeletion,
        ): KeysBand? =
            when (result) {
                is KeyDeletion.Busy -> {
                    KeysBand(blockedDeletingFeedback(name, FeedbackTone.Info, null))
                }

                is KeyDeletion.NothingChanged -> {
                    val kind = failureFeedback(result.failure)
                    val feedback =
                        kind.copy(
                            title = words(R.string.key_delete_unchanged_band),
                            body = kind.title,
                            actions = listOf(FeedbackAction.TryAgain),
                            closable = true,
                        )
                    KeysBand(feedback, name)
                }

                is KeyDeletion.Unfinished -> {
                    val step = if (result.key == null) R.string.delete_step_key else R.string.delete_step_public
                    val kind = failureFeedback(result.failure)
                    val feedback =
                        kind.copy(
                            title = words(R.string.key_delete_stopped_band, name, words(step)),
                            body = kind.title,
                            actions = listOf(FeedbackAction.TryAgain),
                            closable = false,
                        )
                    KeysBand(feedback, name)
                }

                is KeyDeletion.Deleted -> {
                    deletedBand(name, result)
                }
            }

        private fun deletedBand(
            name: String,
            result: KeyDeletion.Deleted,
        ): KeysBand? {
            val syncFailure =
                (result.references as? ProfileSave.PublishedSyncFailed)?.failure?.let(::reasonText)
                    ?: (result.key as? KeyVault.Removal.RemovedUnsynced)?.let { it.failure.message.orEmpty() }
                    ?: (result.publicKey as? FileChange.PublishedUnsynced)?.reason
            if (syncFailure != null) {
                val feedback =
                    Feedback(
                        FeedbackTone.Warning,
                        body = words(R.string.save_sync_failed),
                        detail = details(syncFailure),
                        closable = true,
                    )
                return KeysBand(feedback)
            }
            val changed =
                result.references != ProfileSave.Unchanged ||
                    result.key.removed ||
                    result.publicKey != FileChange.Unchanged
            if (!changed) return null
            val done = words(R.string.key_deleted_band, name)
            return KeysBand(Feedback(FeedbackTone.Success, body = done, closable = true))
        }

        /** The words of a failure of a key's files or of the hosts file, by its kind. */
        private fun failureFeedback(failure: Throwable): Feedback =
            when (failure) {
                is KeyVaultException -> keyVaultFeedback(failure)
                is SshFileException -> sshFileFeedback(failure)
                else -> HostPageModel.saveFailureFeedback(failure)
            }
    }
}
