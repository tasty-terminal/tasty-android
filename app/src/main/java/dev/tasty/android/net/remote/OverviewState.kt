package dev.tasty.android.net.remote

import dev.tasty.android.core.RemoteWorkspaceOverview

/**
 * What the app knows about the workspaces of a remote Tasty. Each failure is its own case so the
 * screen can say what went wrong; none of them is shown as an empty list. The states carry no
 * library or exception text, so the screen words each case itself.
 */
sealed interface OverviewState {
    /** No channel was given yet. */
    data object Idle : OverviewState

    /** A channel was given and its first read has not come back. */
    data object Loading : OverviewState

    /** The workspaces, as the remote sent them. */
    data class Listed(
        val overview: RemoteWorkspaceOverview,
        val instanceId: String? = null,
    ) : OverviewState

    /**
     * The remote did not offer the request channel (`net.request`). This does not say the remote
     * is old: an old remote is refused when the channel is opened.
     */
    data object RequestsNotOffered : OverviewState

    /** The remote has no `workspace.overview` method. Only a visual hint, the app goes on. */
    data object Unsupported : OverviewState

    /**
     * The overview came, but the remote lacks capability names this app needs ([missing]). This is
     * not [Unsupported]: the method is there, a feature behind it is not.
     */
    data class MissingCapabilities(
        val missing: Set<String>,
        val overview: RemoteWorkspaceOverview,
        val instanceId: String? = null,
    ) : OverviewState

    /**
     * The remote answered with an error other than a missing method. [code] is the JSON text of
     * the code taken from the error as the network library wrote it out again (a string code keeps
     * its quotes) and null when the key is missing; [message] is null when it is missing or null.
     * Both come from the remote, but not byte for byte: the library reads the error as JSON, may
     * mask parts of its strings and keys (secrets of this end), a string code included, and writes
     * it out again. Values not to be trusted, to show at most as a detail, never as the app's own
     * words.
     */
    data class RemoteError(
        val code: String?,
        val message: String?,
    ) : OverviewState

    /** Something the remote sent was not of the expected shape; [part] says what. */
    data class Malformed(
        val part: MalformedPart,
    ) : OverviewState

    /**
     * The answer did not fit in one frame. Only its size is known: it may be a long list or a short
     * one with many capability names. It does not say the list is empty.
     */
    data object ResponseTooLarge : OverviewState

    /** No answer within the call timeout. The channel is kept, so a refresh tries again. */
    data object TimedOut : OverviewState

    /** The request could not be written. */
    data object IoFailed : OverviewState

    /** The app sent parameters that are not JSON text: a defect of the app, which is logged. */
    data object InvalidParams : OverviewState

    /** A failure the network library does not know. */
    data object Failed : OverviewState

    /** There is no open channel any more; [cause] says why. */
    data class Closed(
        val cause: ClosedCause,
    ) : OverviewState
}

/** The part of an answer that was not of the expected shape. */
enum class MalformedPart {
    /** The error object of an error answer. */
    ErrorObject,

    /** The `result` of a `workspace.overview` answer. */
    Overview,

    /** The answer frame itself, as the network library read it. */
    Answer,
}

/** Why a [OverviewState.Closed] channel is gone. */
enum class ClosedCause {
    /** The channel ended (the remote closed it or the connection broke). */
    ChannelEnded,

    /** The app went to the background, which ends the channel. */
    InBackground,

    /** The repository was closed. */
    RepositoryClosed,
}
