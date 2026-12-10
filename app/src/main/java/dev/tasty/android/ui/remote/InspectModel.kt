package dev.tasty.android.ui.remote

import androidx.annotation.WorkerThread
import dev.tasty.android.AppNet
import dev.tasty.android.core.SshProfileException
import dev.tasty.android.net.OpenFailure
import dev.tasty.android.net.SshDiagnosis
import dev.tasty.android.net.SshNotice
import dev.tasty.android.net.StopReason
import dev.tasty.android.ui.parts.FeedbackTone
import io.github.tasty_terminal.tasty.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import uniffi.tasty_net.ConfigNoteRecord
import uniffi.tasty_net.RefusalRecord
import uniffi.tasty_net.SshBackendChoiceRecord
import uniffi.tasty_net.SshInspectionRecord
import uniffi.tasty_net.SshPurposeInput
import kotlin.concurrent.thread

/** What the settings check page shows. */
sealed interface InspectView {
    data object Reading : InspectView

    /** The check could not be made: the failure in place of the page, with Try again. */
    data class Failed(
        val feedback: Feedback,
    ) : InspectView

    /**
     * The reading: [record], with [band] over it when the destination was refused, could not be
     * decided, or the host did not register.
     */
    data class Read(
        val record: SshInspectionRecord,
        val band: Feedback?,
    ) : InspectView
}

/**
 * The state of the settings check page: what SSH config resolves for the host [profileId], read
 * without connecting. It lives as long as the page, also across a recreation of the activity, and
 * is the owner of the registration the reading needs ([ScreenOwner]).
 */
class InspectModel(
    private val net: AppNet,
    val profileId: String,
) : PageModel,
    ScreenOwner {
    override val kind = OwnerKind.Check

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val diagnosis = SshDiagnosis.of(net.connections)

    private val shown = MutableStateFlow<InspectView>(InspectView.Reading)
    val view: StateFlow<InspectView> = shown.asStateFlow()

    private val name = MutableStateFlow("")

    /** The host's alias. */
    val alias: StateFlow<String> = name.asStateFlow()

    private var job: Job? = null

    // The purpose of the last reading, read again by Try again.
    @Volatile private var purpose: SshPurposeInput = SshPurposeInput.Sftp

    init {
        run(SshPurposeInput.Sftp)
    }

    /** Reads again for the last purpose. */
    fun retry() = run(purpose)

    /** Reads for the command [command] instead of an SFTP session. */
    fun checkCommand(command: String) = run(SshPurposeInput.Exec(command))

    override fun onNotice(notice: SshNotice) = Unit

    private fun run(purpose: SshPurposeInput) {
        this.purpose = purpose
        shown.value = InspectView.Reading
        job?.cancel()
        job = scope.launch { read(purpose)?.let { shown.value = it } }
    }

    @WorkerThread
    private fun read(purpose: SshPurposeInput): InspectView? {
        try {
            name.value =
                net.profiles
                    .get(profileId)
                    ?.alias
                    .orEmpty()
        } catch (_: SshProfileException) {
            // The alias is only the title's second line.
        }
        val result =
            try {
                diagnosis.run(this, profileId, purpose)
            } catch (failure: Exception) {
                return InspectView.Failed(failedFeedback(failure))
            } ?: return null
        val place = FeedbackPlace(name.value, net.sftpRequestTimeout.seconds) { FeedbackAction.TryAgain }
        return when (result) {
            is SshDiagnosis.Result.ForTarget -> {
                InspectView.Read(result.record, refusalFeedback(result.record))
            }

            is SshDiagnosis.Result.WithoutTarget -> {
                val failure = result.failure
                when {
                    failure is OpenFailure.ProfileMissing -> {
                        InspectView.Failed(unknownFeedback())
                    }

                    failure != null -> {
                        val band = refusalFeedback(result.record) ?: untargetedFeedback(failure, place)
                        InspectView.Read(result.record, band)
                    }

                    else -> {
                        InspectView.Read(result.record, result.stopped?.let(::stoppedFeedback))
                    }
                }
            }
        }
    }

    override fun end() {
        scope.cancel()
        thread(name = "settings check end") { net.connections.release(this) }
    }

    companion object {
        /** The rows of the SSH settings shown before Show all. */
        const val FOLD = 8

        private const val UNDETERMINABLE = "undeterminable"

        /** Whether the page opens with Check a command asking: when a page handed its [command] in. */
        fun asksFirst(command: String?): Boolean = command != null

        /** What Check a command holds when it opens: the [command] a page handed in, as it is, or nothing. */
        fun execInitial(command: String?): String = command.orEmpty()

        /** The check could not be made. */
        fun failedFeedback(failure: Throwable): Feedback =
            failed(
                words(R.string.inspect_failed_title),
                words(R.string.fail_io),
                details(reasonText(failure)),
                listOf(FeedbackAction.TryAgain),
            )

        /** The host is not registered: its profile is gone. */
        fun unknownFeedback(): Feedback =
            failed(
                words(R.string.inspect_unknown_title),
                words(R.string.fail_target),
                actions = listOf(FeedbackAction.TryAgain),
            )

        /** The host did not register: no per-destination values, and why. */
        fun untargetedFeedback(
            failure: OpenFailure,
            place: FeedbackPlace,
        ): Feedback {
            val kind = openFeedback(failure, place)
            return Feedback(FeedbackTone.Warning, words(R.string.inspect_untargeted_band), kind?.title, kind?.detail)
        }

        /** Registering stopped before it ended, which is not a failure; a stop because the page left says nothing. */
        fun stoppedFeedback(reason: StopReason): Feedback? {
            if (reason == StopReason.OwnerGone) return null
            return Feedback(
                FeedbackTone.Info,
                words(R.string.inspect_stopped_band),
                stopReasonWords(reason),
                actions = listOf(FeedbackAction.TryAgain),
            )
        }

        /**
         * The band of the record's refusal: over 100 keys refused before reading; a destination
         * that cannot be decided yet (with the user name named when the refusal has neither
         * keyword nor origin); or a refused destination. Null when nothing was refused.
         */
        fun refusalFeedback(record: SshInspectionRecord): Feedback? {
            val backend = record.backend
            if (backend is SshBackendChoiceRecord.Refused) {
                val refusal = record.target?.refusal
                return failed(
                    words(R.string.inspect_refused_keys_title),
                    words(R.string.inspect_refused_keys_body),
                    refusal?.let { fromConfig(refusalLines(it)) },
                )
            }
            val refusal = record.target?.refusal ?: return null
            val detail = fromConfig(refusalLines(refusal))
            return when {
                refusal.kind == UNDETERMINABLE && refusal.keyword == null && refusal.origin == null -> {
                    Feedback(FeedbackTone.Info, body = words(R.string.inspect_undecided_band), detail = detail)
                }

                refusal.kind == UNDETERMINABLE -> {
                    Feedback(FeedbackTone.Info, body = words(R.string.inspect_undecided_generic), detail = detail)
                }

                else -> {
                    Feedback(FeedbackTone.Error, body = words(R.string.inspect_refused_band), detail = detail)
                }
            }
        }

        /** A refusal as lines: where, the keyword when there is one, and the message as it is. */
        fun refusalLines(refusal: RefusalRecord): String =
            listOfNotNull(refusal.origin?.let(::originText), refusal.keyword, refusal.message).joinToString("\n")

        /**
         * Where a note or refusal is written, as a value: a file origin (`file:<path>:<line>`) as
         * the file name and line, the file name alone at line 0, another origin as it is.
         */
        fun originText(origin: String): String {
            if (!origin.startsWith(FILE_ORIGIN)) return origin
            val place = origin.removePrefix(FILE_ORIGIN)
            val colon = place.lastIndexOf(':')
            val line = if (colon < 0) null else place.substring(colon + 1).toLongOrNull()
            val path = if (line == null) place else place.substring(0, colon)
            val file = path.substringAfterLast('/')
            return if (line == null || line == 0L) file else "$file line $line"
        }

        /** A note as one line: where, then its keyword, what was done and its kind. */
        fun noteLine(note: ConfigNoteRecord): String =
            "${originText(note.origin)}: ${note.keyword} ${note.action} (${note.`class`})"

        private const val FILE_ORIGIN = "file:"
    }
}
