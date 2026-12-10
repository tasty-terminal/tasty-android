package dev.tasty.android.ui.remote

import android.util.Log
import androidx.annotation.WorkerThread
import androidx.lifecycle.ViewModel
import dev.tasty.android.AppNet
import dev.tasty.android.core.ProfileShell
import dev.tasty.android.core.SshProfile
import dev.tasty.android.core.SshProfileException
import dev.tasty.android.core.sshAliasDestinationProblem
import dev.tasty.android.net.KeyNameBusyException
import dev.tasty.android.net.KeyVaultException
import dev.tasty.android.net.ProfileSave
import dev.tasty.android.ui.parts.FeedbackTone
import io.github.tasty_terminal.tasty.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.concurrent.thread

/** A host as its page shows it. */
data class HostDetails(
    val profile: SshProfile,
    val problems: List<HostProblem>,
    /** The stored keys the host does not use, in the store's order, or null when they could not be listed. */
    val otherKeys: List<String>?,
    /** The stored keys being deleted now. */
    val deleting: Set<String>,
    /** Whether any key is stored; false also when the stored keys could not be listed. */
    val anyStored: Boolean,
    /** The alias of every host by profile ID, to name the host another screen connects to. */
    val aliases: Map<String, String>,
)

/** What the host page shows of its host. */
sealed interface HostLoad {
    data object Loading : HostLoad

    data class Loaded(
        val host: HostDetails,
    ) : HostLoad

    /** There is no host of the ID any more. */
    data object Gone : HostLoad

    /** The hosts file could not be opened or read. */
    data class Failed(
        val failure: SshProfileException,
    ) : HostLoad
}

/** Reads the host [profileId], its problems and the keys it can add. */
@WorkerThread
fun readHost(
    net: AppNet,
    profileId: String,
): HostLoad {
    val profiles =
        try {
            net.profiles.list()
        } catch (failure: SshProfileException) {
            return HostLoad.Failed(failure)
        }
    val profile = profiles.find { it.id == profileId } ?: return HostLoad.Gone
    val stored =
        try {
            net.keys.names()
        } catch (_: KeyVaultException) {
            null
        }
    val notDestination = sshAliasDestinationProblem(profile.alias) != null
    return HostLoad.Loaded(
        HostDetails(
            profile = profile,
            problems = HostProblems.of(profile, notDestination, stored?.toSet()),
            otherKeys = stored?.filterNot { it in profile.keyNames },
            deleting = net.keys.deleting(),
            anyStored = !stored.isNullOrEmpty(),
            aliases = profiles.associate { it.id to it.alias },
        ),
    )
}

/**
 * The state of one host page: the host, the connection check ([HostCheck]), and the saves the
 * page makes. It lives as long as the page, also across a recreation of the activity ([HostPages]
 * keeps it), so a save or a check under way ends on the new screen.
 *
 * A save marks the page busy until its result: no check starts meanwhile. The result is a band
 * ([band]): saved, not saved with the cause, or saved with a failed sync; a value equal to the
 * stored one is not saved and leaves no band. A save that finds no host shows the host as gone.
 * A delete ends the page ([ended]) with the band the Remote page shows.
 */
class HostPageModel(
    private val net: AppNet,
    val profileId: String,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val check = HostCheck(profileId, AppCheckLine(net, profileId), net.endpoints)

    private val loaded = MutableStateFlow<HostLoad>(HostLoad.Loading)
    val load: StateFlow<HostLoad> = loaded.asStateFlow()

    private val saved = MutableStateFlow<Feedback?>(null)

    /** The result of the last save. */
    val band: StateFlow<Feedback?> = saved.asStateFlow()

    private val saving = MutableStateFlow(false)

    /** Whether a save runs. */
    val busy: StateFlow<Boolean> = saving.asStateFlow()

    private val end = MutableStateFlow<Ended?>(null)

    /** Set when the host was deleted: the page goes back to the Remote page with [Ended.band]. */
    val ended: StateFlow<Ended?> = end.asStateFlow()

    /** How the page ended; [band] is null when there is nothing to say. */
    data class Ended(
        val band: Feedback?,
    )

    init {
        reload()
    }

    /** Reads the host again. */
    fun reload() {
        scope.launch { loaded.value = readHost(net, profileId) }
    }

    /** Closes the band of the last save. */
    fun closeBand() {
        saved.value = null
    }

    fun setShell(shell: ProfileShell) = change { it.copy(shell = shell) }

    fun addKey(name: String) = change { it.copy(keyNames = it.keyNames + name) }

    fun removeKey(name: String) = change { it.copy(keyNames = it.keyNames - name) }

    /** Saves [edit] of the host, unless it leaves the host as it is. */
    private fun change(edit: (SshProfile) -> SshProfile) {
        val profile = (loaded.value as? HostLoad.Loaded)?.host?.profile ?: return
        val changed = edit(profile)
        if (changed == profile) return
        save { saveFeedback(net.connections.updateProfile(net.profiles, changed), savedFeedback()) }
    }

    /** Gives the host the alias [alias]; SSH config keeps its `Host` line. */
    fun rename(alias: String) {
        val profile = (loaded.value as? HostLoad.Loaded)?.host?.profile ?: return
        if (alias == profile.alias) return
        save {
            val result = net.connections.renameProfile(net.profiles, profileId, alias)
            // Another alias can read another Host block: the endpoint is read again on the next check.
            if (result !is ProfileSave.NotPublished) net.endpoints.drop(profileId)
            saveFeedback(result, renamedFeedback(profile.alias))
        }
    }

    /** Deletes the host; the page then ends ([ended]). */
    fun delete() {
        val profile = (loaded.value as? HostLoad.Loaded)?.host?.profile ?: return
        if (saving.value) return
        saving.value = true
        scope.launch {
            val removal = net.connections.removeProfile(net.profiles, profileId)
            removal.forgetFailure?.let { Log.w(TAG, "the registration of a deleted host stayed", it) }
            if (removal.save !is ProfileSave.NotPublished) net.endpoints.drop(profileId)
            end.value = Ended(deleteFeedback(removal.save, profile.alias))
            saving.value = false
        }
    }

    private fun save(block: () -> Feedback?) {
        if (saving.value) return
        saving.value = true
        scope.launch {
            try {
                val result = block()
                if (result === GONE) {
                    loaded.value = HostLoad.Gone
                } else {
                    saved.value = result
                    loaded.value = readHost(net, profileId)
                }
            } finally {
                saving.value = false
            }
        }
    }

    /** Ends the page: the check stops and nothing more is saved. */
    fun end() {
        scope.cancel()
        thread(name = "host page end") { check.end() }
    }

    companion object {
        private const val TAG = "HostPage"

        /** The result of a save that found no host: the page shows the host as gone. */
        private val GONE = Feedback(FeedbackTone.Empty)

        /** Saved. */
        fun savedFeedback(): Feedback =
            Feedback(FeedbackTone.Success, body = words(R.string.save_done), closable = true)

        /** Renamed: SSH config still has the Host line of [oldAlias]. */
        fun renamedFeedback(oldAlias: String): Feedback =
            Feedback(
                FeedbackTone.Info,
                body = words(R.string.host_renamed_band, oldAlias),
                actions = listOf(FeedbackAction.EditConfig),
                closable = true,
            )

        /** The band of a save's [result]; [done] when it was saved. */
        fun saveFeedback(
            result: ProfileSave,
            done: Feedback,
        ): Feedback =
            when (result) {
                is ProfileSave.Published -> done
                is ProfileSave.PublishedSyncFailed -> syncFailedFeedback(result.failure)
                is ProfileSave.NotPublished -> notSaved(saveFailureFeedback(result.failure))
                is ProfileSave.Unchanged -> GONE
            }

        /** The band the Remote page shows after a delete of [alias], or null for none. */
        fun deleteFeedback(
            result: ProfileSave,
            alias: String,
        ): Feedback? =
            when (result) {
                is ProfileSave.Published -> {
                    Feedback(FeedbackTone.Success, body = words(R.string.host_deleted_band, alias), closable = true)
                }

                is ProfileSave.PublishedSyncFailed -> {
                    syncFailedFeedback(result.failure)
                }

                is ProfileSave.NotPublished -> {
                    val kind = saveFailureFeedback(result.failure)
                    kind.copy(title = words(R.string.host_delete_failed_band), body = kind.title, closable = true)
                }

                is ProfileSave.Unchanged -> {
                    null
                }
            }

        private fun syncFailedFeedback(failure: Throwable): Feedback =
            Feedback(
                FeedbackTone.Warning,
                body = words(R.string.save_sync_failed),
                detail = details(reasonText(failure)),
                closable = true,
            )

        /** The failure of a save that did not happen, by its kind. */
        fun saveFailureFeedback(failure: Throwable): Feedback =
            when (failure) {
                is SshProfileException -> profileFileFeedback(failure)
                is KeyNameBusyException -> keyNameBusyFeedback(failure)
                else -> failed(words(R.string.fail_profile_store), detail = details(reasonText(failure)))
            }
    }
}

/**
 * The host pages' models, kept across a recreation of the activity: a page takes its model by a
 * key it keeps ([model]) and drops it when it leaves for good ([drop]). A page a destination
 * covers keeps its model in [kept] until it leaves the stack.
 */
class HostPages : ViewModel() {
    private val models = HashMap<String, HostPageModel>()

    /** The pages a destination covers, each dropped when it leaves the stack. */
    val kept = KeptPages(::drop)

    /** The model of the page [key], made with [make] the first time. */
    fun model(
        key: String,
        make: () -> HostPageModel,
    ): HostPageModel = synchronized(models) { models.getOrPut(key, make) }

    /** Ends and forgets the model of the page [key]. */
    fun drop(key: String) {
        synchronized(models) { models.remove(key) }?.end()
    }

    override fun onCleared() {
        val all = synchronized(models) { models.values.toList().also { models.clear() } }
        all.forEach(HostPageModel::end)
    }
}
