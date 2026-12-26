package dev.tasty.android.hub

import dev.tasty.android.hub.CallbackAct.Drop
import dev.tasty.android.hub.CallbackAct.End
import dev.tasty.android.hub.CallbackAct.Exchange
import dev.tasty.android.hub.CallbackAct.KeepWaiting

/** How far a sign-in came. The user sees the last two as one. */
internal enum class LoginStage {
    /** The browser is open. */
    Waiting,

    /** The Hub is asked for the tokens. */
    Exchanging,

    /** The tokens are being stored, and the sign-in cannot be cancelled any more. */
    Storing,
}

/** What the client makes of an address that came back. What the Hub wrote in it is left out. */
internal sealed interface CallbackCheck {
    /** It does not answer this attempt; any app can send one. */
    data object Ignored : CallbackCheck

    /** The attempt was over before. */
    data object Ended : CallbackCheck

    data class Refused(
        /** Whether the user declined. */
        val accessDenied: Boolean,
    ) : CallbackCheck

    /** Whoever gets it closes [grant]. */
    class Approved(
        val grant: GrantHandle,
    ) : CallbackCheck
}

/** What is done about an address that came back. */
internal sealed interface CallbackAct {
    data object Drop : CallbackAct

    data object KeepWaiting : CallbackAct

    data object Exchange : CallbackAct

    data class End(
        val end: LoginEnd,
    ) : CallbackAct
}

/** [toFront] is whether the app comes to the front, which another app must not be able to ask for. */
internal data class CallbackStep(
    val act: CallbackAct,
    val toFront: Boolean,
)

/**
 * What is done about an address without a look at it; null when it has to be checked. [stage] is null
 * without an attempt. [alone] is whether the process was started for this address: the app that the
 * user left was ended meanwhile, so it opens again.
 */
internal fun beforeCheck(
    stage: LoginStage?,
    alone: Boolean,
): CallbackStep? =
    when (stage) {
        null -> CallbackStep(Drop, toFront = alone)

        // The answer that counts came before.
        LoginStage.Exchanging,
        LoginStage.Storing,
        -> CallbackStep(Drop, toFront = true)

        LoginStage.Waiting -> null
    }

/** What is done about an address that was checked. */
internal fun afterCheck(check: CallbackCheck): CallbackStep =
    when (check) {
        CallbackCheck.Ignored -> {
            CallbackStep(KeepWaiting, toFront = false)
        }

        CallbackCheck.Ended -> {
            CallbackStep(End(LoginEnd.TimedOut), toFront = true)
        }

        is CallbackCheck.Refused -> {
            CallbackStep(End(if (check.accessDenied) LoginEnd.Cancelled else LoginEnd.Unfinished), toFront = true)
        }

        is CallbackCheck.Approved -> {
            CallbackStep(Exchange, toFront = true)
        }
    }

/** What the page that a sign-in started from says after it. */
internal enum class LoginNotice {
    /** The user declined in the browser. */
    Cancelled,

    /** The Hub did not let the sign-in come to its end; it can be tried again. */
    Unfinished,
    TimedOut,
    Offline,

    /** The Hub did not take the approval. */
    Failed,

    /** The sign-in worked and could not be kept on this device, so it was given up. */
    NotKept,

    /** Another account signed in than the one whose change is to be confirmed. */
    OtherAccount,

    /** No app opens the address of the Hub. */
    NoBrowser,
}

/** Why the stored secrets cannot be used now. */
internal enum class SecretsWhy {
    /** The secure storage of the device did not open. */
    Store,

    /** Any other reason. */
    Unread,
}

/**
 * How a sign-in ended. With [notice] the page it started from says so; with [secrets] the screen of
 * the secure storage comes over that page.
 */
internal enum class LoginEnd(
    /** Whether tokens came that nobody will use, so that the Hub is told once to forget them. */
    val revokes: Boolean = false,
    val notice: LoginNotice? = null,
    val secrets: SecretsWhy? = null,
) {
    /** The tokens came after the user had given the attempt up. Nothing is shown. */
    Late(revokes = true),
    Cancelled(notice = LoginNotice.Cancelled),
    Unfinished(notice = LoginNotice.Unfinished),
    TimedOut(notice = LoginNotice.TimedOut),
    Offline(notice = LoginNotice.Offline),
    Failed(notice = LoginNotice.Failed),
    OtherAccount(revokes = true, notice = LoginNotice.OtherAccount),
    NotKept(revokes = true, notice = LoginNotice.NotKept),

    /** A data key is there and could not be read, so whose it is cannot be told. */
    KeyLocked(revokes = true, secrets = SecretsWhy.Store),
    KeyUnread(revokes = true, secrets = SecretsWhy.Unread),
    Done,
}

/** Why no tokens came for an approval. */
internal enum class ExchangeFailure {
    /** There was no connection, so nothing was sent. */
    Offline,
    InvalidGrant,

    /** Anything else. The approval may be used up, so it is not sent again. */
    Other,
}

internal fun ExchangeFailure.end(): LoginEnd =
    when (this) {
        ExchangeFailure.Offline -> LoginEnd.Offline
        ExchangeFailure.InvalidGrant -> LoginEnd.Failed
        ExchangeFailure.Other -> LoginEnd.Unfinished
    }

/** The end of a sign-in whose tokens were to be stored. */
internal fun LoginStore.end(): LoginEnd =
    when (this) {
        LoginStore.Stored -> LoginEnd.Done

        LoginStore.SlotKeyLocked -> LoginEnd.KeyLocked

        LoginStore.SlotKeyUnread -> LoginEnd.KeyUnread

        LoginStore.Refused,
        LoginStore.Locked,
        LoginStore.Failed,
        -> LoginEnd.NotKept
    }

/** Where the user goes after another look at the data key that was in the way of a sign-in. */
internal sealed interface AfterProbe {
    /** The page the sign-in started from, which says [LoginNotice.NotKept]: the tokens are gone. */
    data object Back : AfterProbe

    data class Stay(
        val why: SecretsWhy,
    ) : AfterProbe
}

internal fun afterProbe(read: VaultRead<Unit>): AfterProbe =
    when (read) {
        is VaultRead.Found,
        VaultRead.Missing,
        VaultRead.KeyLost,
        -> AfterProbe.Back

        VaultRead.Locked -> AfterProbe.Stay(SecretsWhy.Store)

        VaultRead.Failed -> AfterProbe.Stay(SecretsWhy.Unread)
    }

/** How long the browser is waited for. */
internal const val LOGIN_LIMIT_MS = 600_000L

/** Both in the time of the device that goes on while it sleeps, which the client's own may not. */
internal fun timedOut(
    startedAt: Long,
    now: Long,
): Boolean = now - startedAt >= LOGIN_LIMIT_MS

/** A change whose outcome is not known. */
internal enum class UnsureWhat { SlotSave, SlotClear, KeyChange }

/** The change that a sign-in is to confirm, and the account it was made in. Only that account may sign in. */
internal class Confirming(
    val accountId: String,
    val what: UnsureWhat,
) {
    override fun toString(): String = "Confirming($what)"
}

/** Which window comes to the front. */
internal sealed interface WindowPick {
    data class MoveTo(
        val taskId: Int,
    ) : WindowPick

    /** There is none, so the app is opened. */
    data object Launch : WindowPick
}

/** Picks [wanted] of the app's [tasks], or else the first. [own] shows no window, so it does not count. */
internal fun pickWindow(
    tasks: List<Int>,
    own: Int,
    wanted: Int?,
): WindowPick {
    val windows = tasks.filter { it != own }
    val pick = windows.firstOrNull { it == wanted } ?: windows.firstOrNull()
    return if (pick == null) WindowPick.Launch else WindowPick.MoveTo(pick)
}

/**
 * The device name to send with a sign-in: [stored], or the [model] when the user never set one. Null
 * for none: the user wants none, or the Hub would refuse the name, and that must not stop the
 * sign-in. The Hub counts code points, and takes no space at either end.
 */
internal fun sendableDeviceName(
    stored: String?,
    model: String,
    maxChars: Int,
): String? {
    val name = stored ?: model
    val fits =
        name.isNotEmpty() &&
            name.codePointCount(0, name.length) <= maxChars &&
            !name.first().isWhitespace() &&
            !name.last().isWhitespace() &&
            name.codePoints().noneMatch(::isRefusedInName)
    return name.takeIf { fits }
}

/** Controls, line and paragraph separators, characters that change the text direction, and half a pair. */
private fun isRefusedInName(char: Int): Boolean =
    Character.isISOControl(char) ||
        char == 0x061c ||
        char in 0x200e..0x200f ||
        char in 0x2028..0x202e ||
        char in 0x2066..0x2069 ||
        char in 0xd800..0xdfff
