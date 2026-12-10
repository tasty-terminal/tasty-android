package dev.tasty.android.ui.remote

import androidx.annotation.StringRes
import androidx.annotation.WorkerThread
import dev.tasty.android.AppNet
import dev.tasty.android.core.FileChange
import dev.tasty.android.core.SshAliasProblem
import dev.tasty.android.core.SshFileException
import dev.tasty.android.core.SshHostBlock
import dev.tasty.android.core.SshProfileException
import dev.tasty.android.core.sshAliasProblem
import dev.tasty.android.net.OpenResult
import dev.tasty.android.net.ProfileSave
import dev.tasty.android.net.SshDiagnosis
import dev.tasty.android.net.SshFolder
import dev.tasty.android.net.SshNotice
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
import uniffi.tasty_net.ResolvedTargetRecord
import uniffi.tasty_net.SshPurposeInput
import kotlin.concurrent.thread

/** What the Add host form holds; an empty User or Port is not written. */
data class AddEntry(
    val alias: String,
    val hostName: String,
    val user: String,
    val port: String,
)

/** A value in effect that is not the one entered: the field's [label], what was [entered] and what is [inEffect]. */
data class AddDiffer(
    @param:StringRes val label: Int,
    val entered: String,
    val inEffect: String,
)

/** What the Add host page shows. */
sealed interface AddView {
    /** The form. */
    data object Form : AddView

    /** The steps, the one at [at] running. */
    data class Running(
        val at: Int,
    ) : AddView

    /** The steps stopped at [at], with why ([band]); Try again goes on from there. */
    data class Stopped(
        val at: Int,
        val band: Feedback,
    ) : AddView

    /** Every step ended; [differs] are the values in effect that are not the ones entered. */
    data class Finished(
        val profileId: String,
        val differs: List<AddDiffer>,
    ) : AddView
}

/**
 * The state of the Add host page: the four steps that add a host and their results. It lives as
 * long as the page, also across a recreation of the activity, and is the owner of the
 * registration it makes ([ScreenOwner]), so a question asked while it registers is still answered
 * on the new screen.
 *
 * The steps: the Host block into SSH config, the host, its registration, and the reading of the
 * values in effect. A save whose folder sync failed does not stop them; its band stays until it is
 * closed or the page is left. Try again goes on from the step that stopped: a Host block already
 * in SSH config is not added again and a host already saved is not saved twice. A first Add that
 * finds a Host block of its alias in SSH config, put there after the form read it, goes back to
 * the form with the alias refused.
 */
class AddHostModel(
    private val net: AppNet,
) : PageModel,
    ScreenOwner {
    override val kind = OwnerKind.Check

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val shown = MutableStateFlow<AddView>(AddView.Form)
    val view: StateFlow<AddView> = shown.asStateFlow()

    private val syncs = MutableStateFlow(emptyList<Feedback>())

    /** The bands of the saves whose sync failed, in step order. */
    val syncBands: StateFlow<List<Feedback>> = syncs.asStateFlow()

    private val taken = MutableStateFlow(emptySet<String>())

    /** The aliases of the hosts and of the plain `Host` lines already there. */
    val aliases: StateFlow<Set<String>> = taken.asStateFlow()

    private val ready = MutableStateFlow<String?>(null)

    /** The new host, once every step ended with the values entered: the page opens it. */
    val opened: StateFlow<String?> = ready.asStateFlow()

    @Volatile private var entry: AddEntry? = null

    @Volatile private var profileId: String? = null

    init {
        scope.launch { taken.value = readAliases() }
    }

    /** Adds the host of [entry]. */
    fun add(entry: AddEntry) {
        if (shown.value != AddView.Form) return
        this.entry = entry
        run(0, first = true)
    }

    /** Goes on from the step that stopped. */
    fun retry() {
        val stopped = shown.value as? AddView.Stopped ?: return
        run(stopped.at, first = false)
    }

    fun closeSync(band: Feedback) {
        syncs.update { it - band }
    }

    override fun onNotice(notice: SshNotice) = Unit

    /** Runs the steps from [from]; [first] is a first Add, not a Try again. */
    private fun run(
        from: Int,
        first: Boolean,
    ) {
        val entry = entry ?: return
        shown.value = AddView.Running(from)
        scope.launch {
            for (step in from until STEPS.size) {
                shown.value = AddView.Running(step)
                val stop =
                    if (step == 0) {
                        when (val end = addBlock(entry)) {
                            is BlockEnd.Added -> {
                                null
                            }

                            is BlockEnd.AlreadyThere -> {
                                // The form read the aliases before this block came: it is not this
                                // host's to take over. A Try again takes the block it may have put.
                                if (first) {
                                    taken.value = readAliases() + entry.alias
                                    shown.value = AddView.Form
                                    return@launch
                                }
                                null
                            }

                            is BlockEnd.Stopped -> {
                                end.band
                            }
                        }
                    } else {
                        step(step, entry)
                    }
                if (stop != null) {
                    shown.value = AddView.Stopped(step, stop)
                    return@launch
                }
            }
        }
    }

    /** Runs the step [step] after the first; the band of a stop, or null when the step ended. */
    @WorkerThread
    private fun step(
        step: Int,
        entry: AddEntry,
    ): Feedback? =
        when (step) {
            1 -> addProfile(entry)
            2 -> register(entry)
            else -> inspect(entry)
        }

    /** How the first step ended. */
    private sealed interface BlockEnd {
        data object Added : BlockEnd

        /** SSH config already had a Host block of the alias; nothing was written. */
        data object AlreadyThere : BlockEnd

        data class Stopped(
            val band: Feedback,
        ) : BlockEnd
    }

    @WorkerThread
    private fun addBlock(entry: AddEntry): BlockEnd {
        val written =
            try {
                val read = net.sshFolder.readConfig()
                net.sshFolder.addHost(read.text, blockOf(entry))
            } catch (failure: SshFileException) {
                return BlockEnd.Stopped(configStopFeedback(failure))
            }
        if (written.change == FileChange.Unchanged) return BlockEnd.AlreadyThere
        syncFeedback(R.string.add_step_config, written.change)?.let { band -> syncs.update { it + band } }
        return BlockEnd.Added
    }

    @WorkerThread
    private fun addProfile(entry: AddEntry): Feedback? {
        val added =
            try {
                net.profiles.profileFor(entry.alias)
            } catch (failure: SshProfileException) {
                return profileStopFeedback(profileFileFeedback(failure))
            } catch (failure: Exception) {
                return profileStopFeedback(HostPageModel.saveFailureFeedback(failure))
            }
        when (val save = added.save) {
            is ProfileSave.NotPublished -> {
                return profileStopFeedback(HostPageModel.saveFailureFeedback(save.failure))
            }

            is ProfileSave.PublishedSyncFailed -> {
                val band = syncBand(R.string.add_step_profile, reasonText(save.failure))
                syncs.update { it + band }
            }

            is ProfileSave.Published, is ProfileSave.Unchanged -> {
                // Nothing to say: the step is done.
            }
        }
        profileId = added.profile.id
        return null
    }

    @WorkerThread
    private fun register(entry: AddEntry): Feedback? {
        val id = profileId ?: return stopFeedback(2, words(R.string.fail_profile_store), null)
        return when (val result = net.connections.prepareTarget(this, id).await()) {
            is OpenResult.Opened -> {
                null
            }

            is OpenResult.Failed -> {
                val kind = openFeedback(result.failure, place(entry))
                stopFeedback(2, kind?.title ?: words(R.string.conn_cancelled), kind?.detail)
            }

            is OpenResult.Stopped -> {
                stopFeedback(2, stopReasonWords(result.reason), null)
            }
        }
    }

    @WorkerThread
    private fun inspect(entry: AddEntry): Feedback? {
        val id = profileId ?: return stopFeedback(3, words(R.string.inspect_failed_title), null)
        val failedRead = stopFeedback(3, words(R.string.inspect_failed_title), null)
        val read =
            try {
                SshDiagnosis.of(net.connections).run(this, id, SshPurposeInput.Sftp)
            } catch (failure: Exception) {
                return stopFeedback(3, words(R.string.inspect_failed_title), details(reasonText(failure)))
            } ?: return failedRead
        return when (read) {
            is SshDiagnosis.Result.ForTarget -> {
                val target = read.record.target
                val resolved = target?.resolved
                if (resolved == null) {
                    stopFeedback(3, words(R.string.inspect_refused_band), fromConfig(target?.refusal?.message))
                } else {
                    finish(id, differsOf(entry, resolved))
                    null
                }
            }

            is SshDiagnosis.Result.WithoutTarget -> {
                val failure = read.failure
                val stopped = read.stopped
                when {
                    failure != null -> {
                        val kind = openFeedback(failure, place(entry))
                        stopFeedback(3, kind?.title ?: words(R.string.inspect_failed_title), kind?.detail)
                    }

                    stopped != null -> {
                        stopFeedback(3, stopReasonWords(stopped), null)
                    }

                    else -> {
                        failedRead
                    }
                }
            }
        }
    }

    private fun finish(
        id: String,
        differs: List<AddDiffer>,
    ) {
        shown.value = AddView.Finished(id, differs)
        if (differs.isEmpty() && syncs.value.isEmpty()) ready.value = id
    }

    private fun place(entry: AddEntry) =
        FeedbackPlace(entry.alias, net.sftpRequestTimeout.seconds) { FeedbackAction.TryAgain }

    @WorkerThread
    private fun readAliases(): Set<String> {
        val hosts =
            try {
                net.profiles.list().map { it.alias }
            } catch (_: SshProfileException) {
                emptyList()
            }
        val blocks =
            try {
                SshFolder.hosts(net.sshFolder.readConfig().text)
            } catch (_: SshFileException) {
                emptyList()
            }
        return (hosts + blocks).toSet()
    }

    override fun end() {
        scope.cancel()
        thread(name = "add host end") { net.connections.release(this) }
    }

    companion object {
        /** The steps, in order. */
        val STEPS =
            listOf(
                R.string.add_step_config,
                R.string.add_step_profile,
                R.string.add_step_register,
                R.string.add_step_inspect,
            )

        /** The longest alias, in bytes. */
        const val MAX_ALIAS_BYTES = 255

        private const val PORT_MIN = 1
        private const val PORT_MAX = 65535

        /** The Host block [entry] writes: an empty User or Port is not written. */
        fun blockOf(entry: AddEntry): SshHostBlock =
            SshHostBlock(
                alias = entry.alias,
                hostName = entry.hostName,
                user = entry.user.ifEmpty { null },
                port = entry.port.ifEmpty { null }?.toUShort(),
            )

        /** Why the alias is refused, from the problem the core found, or null when it is taken. */
        fun aliasRefusal(
            problem: SshAliasProblem?,
            alias: String,
            taken: Set<String>,
        ): Words? =
            when (problem) {
                null -> if (alias in taken) words(R.string.add_alias_exists, alias) else null
                SshAliasProblem.EMPTY -> null
                SshAliasProblem.TOO_LONG -> words(R.string.add_alias_too_long, MAX_ALIAS_BYTES)
                SshAliasProblem.CHARACTERS -> words(R.string.add_alias_rules)
                SshAliasProblem.READS_OTHERWISE -> words(R.string.add_alias_hash)
                SshAliasProblem.NOT_DESTINATION -> words(R.string.add_alias_not_destination)
            }

        /** Why the alias is refused, or null when it can be added. */
        fun aliasRefusal(
            alias: String,
            taken: Set<String>,
        ): Words? = aliasRefusal(sshAliasProblem(alias), alias, taken)

        /**
         * Whether a HostName or User value holds what SSH config cannot hold there: a control
         * character, a quote, a backslash, a percent sign, or `${`.
         */
        fun valueRefused(value: String): Boolean =
            value.any { it.isISOControl() || it == '"' || it == '\'' || it == '\\' || it == '%' } || "\${" in value

        /** Why the port is refused, or null when it is empty or a port number. */
        fun portRefusal(port: String): Words? {
            if (port.isEmpty()) return null
            val number = port.takeIf { text -> text.all { it in '0'..'9' } }?.toIntOrNull()
            if (number != null && number in PORT_MIN..PORT_MAX) return null
            return words(R.string.add_port_range, PORT_MIN, PORT_MAX)
        }

        /**
         * The values in effect that are not the ones entered; an empty User or Port is not
         * compared. The port is compared as the number written, so `0022` is 22.
         */
        fun differsOf(
            entry: AddEntry,
            resolved: ResolvedTargetRecord,
        ): List<AddDiffer> {
            val hostName = AddDiffer(R.string.add_hostname, entry.hostName, resolved.hostname)
            val user = AddDiffer(R.string.add_user, entry.user, resolved.user.orEmpty())
            val port = AddDiffer(R.string.add_port, entry.port, resolved.port.toString())
            return listOfNotNull(
                hostName.takeIf { it.entered != it.inEffect },
                user.takeIf { entry.user.isNotEmpty() && it.entered != it.inEffect },
                port.takeIf { entry.port.isNotEmpty() && entry.port.toIntOrNull() != resolved.port.toInt() },
            )
        }

        /** The band of a stop at [step]: the step's name, then why. */
        fun stopFeedback(
            step: Int,
            why: Words?,
            detail: FeedbackText?,
        ): Feedback =
            Feedback(
                FeedbackTone.Error,
                title = words(R.string.add_stopped_band, words(STEPS[step])),
                body = why,
                detail = detail,
            )

        /** A stop at the first step: the conflict, or not saved and the kind. */
        fun configStopFeedback(failure: SshFileException): Feedback {
            val kind = sshFileFeedback(failure)
            val why =
                if (failure is SshFileException.Changed) {
                    words(R.string.config_conflict_band)
                } else {
                    words(R.string.text_lines, words(R.string.save_failed), kind.title ?: words(R.string.fail_io))
                }
            return stopFeedback(0, why, kind.detail.takeUnless { failure is SshFileException.Changed })
        }

        /** A stop at the second step: the block is in SSH config, the host was not created, and why. */
        fun profileStopFeedback(kind: Feedback): Feedback {
            val kindWords = kind.title ?: words(R.string.fail_io)
            val why = words(R.string.text_lines, words(R.string.add_profile_failed_body), kindWords)
            return stopFeedback(1, why, kind.detail)
        }

        /** The warning of a save at [step] whose sync failed, or null for a write that synced or changed nothing. */
        fun syncFeedback(
            @StringRes step: Int,
            change: FileChange,
        ): Feedback? =
            when (change) {
                is FileChange.PublishedUnsynced -> syncBand(step, change.reason)
                is FileChange.Published, is FileChange.Unchanged -> null
            }

        private fun syncBand(
            @StringRes step: Int,
            reason: String?,
        ): Feedback =
            Feedback(
                FeedbackTone.Warning,
                title = words(step),
                body = words(R.string.save_sync_failed),
                detail = details(reason),
                closable = true,
            )
    }
}
