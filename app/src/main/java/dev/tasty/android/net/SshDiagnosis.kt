package dev.tasty.android.net

import androidx.annotation.WorkerThread
import uniffi.tasty_net.SshInspectionRecord
import uniffi.tasty_net.SshPurposeInput
import java.util.concurrent.atomic.AtomicLong

/**
 * The entry of a host's "check the settings": the library's reading of the configuration
 * for one purpose, without connecting. It registers the profile first ([SshConnections.prepareTarget]),
 * since the library knows only registered targets:
 * - when that holds, the reading is for the profile's alias ([Result.ForTarget]);
 * - when it fails or stops, the reading has no target ([Result.WithoutTarget]): the settings rows,
 *   the files read and the backend, with the failure next to it; nothing is read per target.
 *
 * The host screens ask for SFTP and "no target" readings; a Git screen hands its exact command in as
 * [SshPurposeInput.Exec] (an example command cannot stand for it: `Match command` can tell them
 * apart). A reading is not cancelled, so a later [run] makes the earlier one's result dropped
 * (null), and so does a registration that changed before the reading came back.
 */
class SshDiagnosis<R>(
    private val connections: SshConnections,
    private val read: (alias: String?, purpose: SshPurposeInput) -> R,
) {
    /** The result of [run]. */
    sealed interface Result<out R> {
        /** The profile is registered as [registered]; [record] is the reading of its alias. */
        data class ForTarget<R>(
            val record: R,
            val registered: Registered,
        ) : Result<R>

        /**
         * The registration failed ([failure]) or stopped ([stopped]); [record] is the reading
         * without a target.
         */
        data class WithoutTarget<R>(
            val record: R,
            val failure: OpenFailure?,
            val stopped: StopReason?,
        ) : Result<R>
    }

    private val latest = AtomicLong()

    /**
     * Reads the configuration of [profileId] for [purpose], for [owner]. Null when a later [run]
     * began meanwhile, or the registration changed before the reading came back: the result is
     * dropped. [started] is given the registration's attempt before it waits its turn, so the
     * caller can show it and cancel it.
     */
    @WorkerThread
    fun run(
        owner: SshOwner,
        profileId: String,
        purpose: SshPurposeInput,
        started: (SshConnections.Attempt<Registered>) -> Unit = {},
    ): Result<R>? {
        val number = latest.incrementAndGet()
        val prepare = connections.prepareTarget(owner, profileId)
        started(prepare)
        val result: Result<R>? =
            when (val prepared = prepare.await()) {
                is OpenResult.Opened -> {
                    val registered = prepared.value
                    val record = read(registered.alias, purpose)
                    if (connections.isCurrent(profileId, registered)) Result.ForTarget(record, registered) else null
                }

                is OpenResult.Failed -> {
                    Result.WithoutTarget(read(null, purpose), prepared.failure, null)
                }

                is OpenResult.Stopped -> {
                    Result.WithoutTarget(read(null, purpose), null, prepared.reason)
                }
            }
        return result.takeIf { number == latest.get() }
    }

    companion object {
        /** The diagnosis of the app's connections, reading with the library. */
        fun of(connections: SshConnections): SshDiagnosis<SshInspectionRecord> =
            SshDiagnosis(connections, connections::inspect)
    }
}
