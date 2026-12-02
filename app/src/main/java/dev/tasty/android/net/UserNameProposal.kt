package dev.tasty.android.net

import androidx.annotation.WorkerThread
import dev.tasty.android.core.SshConfigRead
import dev.tasty.android.core.SshConfigWritten
import dev.tasty.android.core.SshUserBlock
import uniffi.tasty_net.SshInspectionRecord

/**
 * What the app offers when an open ended with no user name for [host]
 * ([SshCause.UserRequired]): to put a `User` line into the profile's own `Host` block, or only to
 * show the host and lead to the config editor.
 */
sealed interface UserNameProposal {
    val host: String

    /**
     * Ask for a user name and put it into the `Host` block of [alias] with [SshFolder.setUser],
     * over the bytes of [config]; then open again.
     */
    data class Offer(
        val alias: String,
        override val host: String,
        val config: SshConfigRead,
    ) : UserNameProposal {
        /**
         * Puts `User` [user] into the `Host` block of [alias] in [folder], over the bytes this
         * offer read. The errors are those of [SshFolder.setUser]: a config changed since then is
         * [dev.tasty.android.core.SshFileException.Changed], and the screen reads it again.
         */
        @WorkerThread
        fun write(
            folder: SshFolder,
            user: String,
        ): SshConfigWritten = folder.setUser(config.text, alias, user)
    }

    /**
     * Show [host] and lead to the config editor, with the note that a hop's user is set by
     * `ProxyJump`'s `user@host` or by that hop's own `Host` block. [reason] says why no offer.
     */
    data class EditConfig(
        override val host: String,
        val reason: Reason,
    ) : UserNameProposal

    enum class Reason {
        /** The diagnosis gave no record. */
        NoDiagnosis,

        /** The config changed between the reads around the diagnosis. */
        ConfigChanged,

        /** The final target was not read out of the config. */
        NoTarget,

        /** The final target has a user, so the missing one is a hop's. */
        FinalUserSet,

        /** The library refused the target for another reason than an undeterminable value. */
        Refused,

        /** The final host name is not the host the failure named. */
        OtherHost,

        /** No single `Host` block of exactly the alias. */
        NoSingleBlock,

        /** The block already has a `User` line. */
        BlockHasUser,
    }

    companion object {
        /** The refusal kind the library gives when a value, such as the user, cannot be told. */
        const val UNDETERMINABLE = "undeterminable"

        /**
         * Decides for the profile alias [alias] whose open ended with no user for [host]. [before]
         * and [after] are the config read before and after the diagnosis [record] (the same
         * registration, the same purpose as the failed open); the diagnosis is taken as the one of
         * those bytes only when both reads are the same generation and bytes. Every condition
         * must hold for an offer: a record, a final target read out with no user, no refusal or
         * an undeterminable one, its host name equal to [host], and one `Host` block of exactly
         * [alias] without a `User` line.
         */
        fun decide(
            alias: String,
            host: String,
            before: SshConfigRead,
            record: SshInspectionRecord?,
            after: SshConfigRead,
            userBlock: (ByteArray, String) -> SshUserBlock = SshFolder::userBlock,
        ): UserNameProposal {
            val facts =
                record?.let { found ->
                    val target = found.target
                    UserNameFacts(
                        target = target != null,
                        resolved = target?.resolved != null,
                        user = target?.resolved?.user,
                        hostname = target?.resolved?.hostname,
                        refusalKind = target?.refusal?.kind,
                    )
                }
            return decide(alias, host, before, facts, after, userBlock)
        }

        /** [decide] on what the diagnosis said of the final target; null facts: no record. */
        internal fun decide(
            alias: String,
            host: String,
            before: SshConfigRead,
            facts: UserNameFacts?,
            after: SshConfigRead,
            userBlock: (ByteArray, String) -> SshUserBlock,
        ): UserNameProposal {
            fun no(reason: Reason) = EditConfig(host, reason)
            if (facts == null) return no(Reason.NoDiagnosis)
            if (before.generation != after.generation || !before.text.contentEquals(after.text)) {
                return no(Reason.ConfigChanged)
            }
            if (!facts.target || !facts.resolved) return no(Reason.NoTarget)
            if (!facts.user.isNullOrEmpty()) return no(Reason.FinalUserSet)
            if (facts.refusalKind != null && facts.refusalKind != UNDETERMINABLE) return no(Reason.Refused)
            if (facts.hostname != host) return no(Reason.OtherHost)
            return when (userBlock(after.text, alias)) {
                SshUserBlock.WITHOUT_USER -> Offer(alias, host, after)
                SshUserBlock.WITH_USER -> no(Reason.BlockHasUser)
                SshUserBlock.MISSING, SshUserBlock.SEVERAL -> no(Reason.NoSingleBlock)
            }
        }
    }
}

/** What a diagnosis said of the final target, as [UserNameProposal.decide] needs it. */
internal data class UserNameFacts(
    val target: Boolean,
    val resolved: Boolean,
    val user: String?,
    val hostname: String?,
    val refusalKind: String?,
)
