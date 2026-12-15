package dev.tasty.android.ui.remote

import androidx.annotation.WorkerThread
import androidx.compose.ui.text.input.TextFieldValue
import dev.tasty.android.AppNet
import dev.tasty.android.core.FileChange
import dev.tasty.android.core.SshAliasProblem
import dev.tasty.android.core.SshConfigHostBlock
import dev.tasty.android.core.SshFileException
import dev.tasty.android.core.SshProfileException
import dev.tasty.android.core.sshConfigHostBlocks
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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** A single-alias `Host` block of the saved config, as the SSH config page lists it after a save. */
data class ConfigBlock(
    val alias: String,
    /** Why the block cannot become a host, or null when it can. */
    val refusal: Int?,
)

/** The result of adding the host of one alias. */
data class AliasAdded(
    val alias: String,
    /** Why the host was not added, or null when it was (or was there already). */
    val failure: Feedback?,
)

/** What the SSH config page shows. */
sealed interface ConfigView {
    data object Loading : ConfigView

    /** The config could not be read: the failure, with Try again. */
    data class Failed(
        val feedback: Feedback,
    ) : ConfigView

    /** The editor over the config text. */
    data object Editing : ConfigView

    /** After a save: the blocks that can become hosts, with the ones [picked]. */
    data class Blocks(
        val blocks: List<ConfigBlock>,
        val picked: Set<String>,
    ) : ConfigView

    /** The hosts being added, then the result for each alias. */
    data class Adding(
        val results: List<AliasAdded>,
        val running: Boolean,
    ) : ConfigView
}

/**
 * The state of the SSH config page: the text under edit, the bytes it was read from, and what the
 * page shows. It lives as long as the page, also across a recreation of the activity.
 *
 * A file that is not all UTF-8 opens with U+FFFD in place of what could not be read, and a save
 * writes the text as UTF-8. A save publishes only while the file still holds the bytes the page
 * read; otherwise it says so, and Reload reads the file again in place of the text.
 */
class ConfigPageModel(
    private val net: AppNet,
) : PageModel {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val shown = MutableStateFlow<ConfigView>(ConfigView.Loading)
    val view: StateFlow<ConfigView> = shown.asStateFlow()

    private val edited = MutableStateFlow(TextFieldValue(""))

    /** The text under edit. */
    val text: StateFlow<TextFieldValue> = edited.asStateFlow()

    private val readText = MutableStateFlow("")

    /** The text as it was read or last saved; Save is available while [text] differs. */
    val base: StateFlow<String> = readText.asStateFlow()

    private val result = MutableStateFlow<Feedback?>(null)

    /** The band of the last save. */
    val band: StateFlow<Feedback?> = result.asStateFlow()

    private val saving = MutableStateFlow(false)

    /** Whether a save or a read runs. */
    val busy: StateFlow<Boolean> = saving.asStateFlow()

    // The bytes of the file the text was read from or saved as: a save expects them there.
    @Volatile private var expected = ByteArray(0)

    init {
        reload()
    }

    /** Takes the edited text; while a save runs the text stays what is being saved. */
    fun edit(value: TextFieldValue) {
        if (saving.value && value.text != edited.value.text) return
        edited.value = value
    }

    /** Reads the file again, in place of the text and of any band. */
    fun reload() {
        shown.value = ConfigView.Loading
        result.value = null
        scope.launch {
            shown.value =
                try {
                    val read = net.sshFolder.readConfig()
                    val text = String(read.text, Charsets.UTF_8)
                    expected = read.text
                    readText.value = text
                    edited.value = TextFieldValue(text)
                    ConfigView.Editing
                } catch (failure: SshFileException) {
                    ConfigView.Failed(sshFileFeedback(failure).copy(actions = listOf(FeedbackAction.TryAgain)))
                }
        }
    }

    fun closeBand() {
        result.value = null
    }

    /** Saves the text, then lists the blocks that can become hosts. */
    fun save() {
        if (saving.value) return
        val text = edited.value.text
        if (text == readText.value) return
        saving.value = true
        scope.launch {
            try {
                val bytes = text.toByteArray(Charsets.UTF_8)
                val written =
                    try {
                        net.sshFolder.replaceConfig(expected, bytes)
                    } catch (failure: SshFileException) {
                        result.value = saveFailedFeedback(failure)
                        return@launch
                    }
                expected = bytes
                readText.value = text
                result.value = savedFeedback(written.change)
                shown.value = blocksOf(bytes)
            } finally {
                saving.value = false
            }
        }
    }

    /** Picks or leaves out the block [alias]. */
    fun toggle(alias: String) {
        shown.update { view ->
            if (view !is ConfigView.Blocks) return@update view
            val picked = if (alias in view.picked) view.picked - alias else view.picked + alias
            view.copy(picked = picked)
        }
    }

    /** Adds a host for each picked block, in the config's order. */
    fun add() {
        val view = shown.value as? ConfigView.Blocks ?: return
        val aliases = view.blocks.map { it.alias }.filter { it in view.picked }
        if (aliases.isEmpty()) return
        run(aliases.map { AliasAdded(it, null) }) { true }
    }

    /** Adds again the hosts that were not added; the ones added are left as they are. */
    fun retry() {
        val view = shown.value as? ConfigView.Adding ?: return
        if (view.running) return
        run(view.results) { it.failure != null }
    }

    private fun run(
        results: List<AliasAdded>,
        again: (AliasAdded) -> Boolean,
    ) {
        result.value = null
        shown.value = ConfigView.Adding(results, running = true)
        scope.launch {
            val done =
                results.map { added ->
                    if (again(added)) AliasAdded(added.alias, addHost(added.alias)) else added
                }
            shown.value = ConfigView.Adding(done, running = false)
        }
    }

    @WorkerThread
    private fun addHost(alias: String): Feedback? =
        try {
            when (val save = net.profiles.profileFor(alias).save) {
                is ProfileSave.NotPublished -> HostPageModel.saveFailureFeedback(save.failure)
                is ProfileSave.Published, is ProfileSave.PublishedSyncFailed, is ProfileSave.Unchanged -> null
            }
        } catch (failure: SshProfileException) {
            profileFileFeedback(failure)
        } catch (failure: Exception) {
            HostPageModel.saveFailureFeedback(failure)
        }

    @WorkerThread
    private fun blocksOf(bytes: ByteArray): ConfigView.Blocks {
        val have =
            try {
                net.profiles
                    .list()
                    .map { it.alias }
                    .toSet()
            } catch (_: SshProfileException) {
                emptySet()
            }
        return ConfigView.Blocks(sshConfigHostBlocks(bytes).map { block(it, have) }, emptySet())
    }

    override fun end() {
        scope.cancel()
    }

    companion object {
        /** The block [block] as the page lists it: why it cannot become a host, if it cannot. */
        fun block(
            block: SshConfigHostBlock,
            have: Set<String>,
        ): ConfigBlock {
            val refusal =
                when {
                    block.alias in have -> R.string.config_host_added_already
                    block.count > 1u -> R.string.config_host_same_alias
                    else -> block.problem?.let(::refusalOf)
                }
            return ConfigBlock(block.alias, refusal)
        }

        private fun refusalOf(problem: SshAliasProblem): Int =
            when (problem) {
                SshAliasProblem.NOT_DESTINATION -> R.string.config_host_not_destination

                SshAliasProblem.EMPTY,
                SshAliasProblem.TOO_LONG,
                SshAliasProblem.CHARACTERS,
                SshAliasProblem.READS_OTHERWISE,
                -> R.string.config_host_bad_alias
            }

        /** The band of a save that published [change]: saved, saved with a failed sync, or none for no change. */
        fun savedFeedback(change: FileChange): Feedback? =
            when (change) {
                is FileChange.Published -> {
                    Feedback(FeedbackTone.Success, body = words(R.string.config_saved_band), closable = true)
                }

                is FileChange.PublishedUnsynced -> {
                    Feedback(
                        FeedbackTone.Warning,
                        body = words(R.string.save_sync_failed),
                        detail = details(change.reason),
                        closable = true,
                    )
                }

                is FileChange.Unchanged -> {
                    null
                }
            }

        /** The band of a save that did not publish: the conflict with Reload, or not saved and why. */
        fun saveFailedFeedback(failure: SshFileException): Feedback =
            if (failure is SshFileException.Changed) {
                sshFileFeedback(failure).copy(actions = listOf(FeedbackAction.Reload))
            } else {
                notSaved(sshFileFeedback(failure))
            }
    }
}
