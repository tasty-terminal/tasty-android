package dev.tasty.android.remote.viewer

import dev.tasty.android.remote.files.FileFormat
import dev.tasty.android.remote.files.SftpSessionState
import dev.tasty.android.remote.files.ViewerFailure
import uniffi.tasty_net.SftpFailure

/**
 * Why the document viewer shows no document, as a value of the viewer: no wording here. The
 * screen turns each into its text.
 *
 * Only conversions live in this file: every `when` over a type names each variant (no `else`), so
 * a variant added later stops the build until it is placed.
 */
sealed interface WebViewFailure {
    /** The body is not UTF-8 text, or not of the format its extension names. */
    data class DocFailed(
        val format: FileFormat,
    ) : WebViewFailure

    /** The page's renderer ended ([DocEvent.RendererGone]); the view is dead. */
    data class RendererGone(
        val crashed: Boolean,
    ) : WebViewFailure
}

/**
 * The kinds of what the app blocked a page from loading, in the order the blocked band lists them.
 * Each is one line of the band; nothing is counted.
 */
enum class BlockedKind {
    /** An address on the web: http or https of another host. */
    Web,

    /** An address of another scheme: neither a file of this host nor a web address. */
    Scheme,

    /** A file outside the document's folder, or a path that does not read as one. */
    Outside,

    /** A file the app could not confirm is in the folder: its real path was not found out. */
    Unverified,

    /** A file other than an image, a style sheet or a font (or a style sheet of a Markdown page). */
    Type,

    /** A file that could not be read while the connection held. */
    Read,
}

/** What became of a relative resource that the app did not give a page. */
sealed interface ResourceLoss {
    /**
     * The connection was lost: the page shows a loading error in the place of an image and nothing
     * for a style sheet or a font. No band names it.
     */
    data object Lost : ResourceLoss

    /** Blocked as [kind], which the blocked band names. */
    data class Blocked(
        val kind: BlockedKind,
    ) : ResourceLoss
}

/** The failure an event of the frame tells, or null for one that is none. */
fun webViewFailure(event: DocEvent): WebViewFailure? =
    when (event) {
        is DocEvent.RendererGone -> WebViewFailure.RendererGone(event.crashed)
        is DocEvent.Request -> null
        is DocEvent.NavigationRefused -> null
        is DocEvent.DownloadRefused -> null
        is DocEvent.PermissionRefused -> null
        is DocEvent.GeolocationRefused -> null
        DocEvent.WindowRefused -> null
        DocEvent.DialogRefused -> null
        DocEvent.FileChooserRefused -> null
        is DocEvent.ServiceWorkerRefused -> null
        is DocEvent.PageStarted -> null
        is DocEvent.PageFinished -> null
    }

/**
 * The blocked kind a request the frame refused adds to the band, or null for one it does not add:
 * a request of no page shown, a top level navigation, one the frame answered, and those
 * [blockedKind] of its reason leaves out.
 */
fun blockedKind(request: DocEvent.Request): BlockedKind? {
    if (request.generation < 0 || request.mainFrame) return null
    val refused = request.route as? DocRoute.Refused ?: return null
    return blockedKind(refused.reason, request.url)
}

/**
 * The blocked kind of a request for [url] refused for [reason], or null for one the band leaves
 * out: a method other than GET (a form, a ping) and a navigation are not loads; an address of
 * another document's origin is a late request of a page shown before; `/favicon.ico` is the
 * WebView's own request after every page; an `about:` address loads nothing.
 */
fun blockedKind(
    reason: Refusal,
    url: String,
): BlockedKind? =
    when (reason) {
        Refusal.NotGet -> null
        Refusal.Navigation -> null
        Refusal.OtherOrigin -> otherOriginKind(url)
        Refusal.OutsideFolder -> if (DocAddress.isFavicon(url)) null else BlockedKind.Outside
        Refusal.BadPath -> BlockedKind.Outside
        Refusal.Type -> BlockedKind.Type
    }

private fun otherOriginKind(url: String): BlockedKind? {
    val scheme = DocAddress.schemeOf(url)
    return if (scheme == "http" || scheme == "https") {
        if (DocAddress.isDocumentHost(url)) null else BlockedKind.Web
    } else if (scheme == "about") {
        null
    } else {
        BlockedKind.Scheme
    }
}

/**
 * What became of a resource whose read gave [failure]. A session that ended or that the app
 * closed is the connection lost; a session that holds, or may hold, is a file that could not be
 * read.
 */
fun resourceLoss(failure: ViewerFailure): ResourceLoss =
    when (failure) {
        is ViewerFailure.File -> fileLoss(failure.session)
        is ViewerFailure.Closed -> ResourceLoss.Lost
        is ViewerFailure.TooLarge -> ResourceLoss.Blocked(BlockedKind.Read)
        is ViewerFailure.ConfirmDeclined -> ResourceLoss.Blocked(BlockedKind.Read)
        is ViewerFailure.GrewTooLarge -> ResourceLoss.Blocked(BlockedKind.Read)
        is ViewerFailure.DecodeTooLarge -> ResourceLoss.Blocked(BlockedKind.Read)
        is ViewerFailure.OutOfMemory -> ResourceLoss.Blocked(BlockedKind.Read)
        is ViewerFailure.DecodeFailed -> ResourceLoss.Blocked(BlockedKind.Read)
        is ViewerFailure.Unsupported -> ResourceLoss.Blocked(BlockedKind.Read)
    }

private fun fileLoss(session: SftpSessionState): ResourceLoss =
    when (session) {
        SftpSessionState.Lost -> ResourceLoss.Lost
        SftpSessionState.MaybeLost -> ResourceLoss.Blocked(BlockedKind.Read)
        SftpSessionState.Open -> ResourceLoss.Blocked(BlockedKind.Read)
        SftpSessionState.NotOpened -> ResourceLoss.Blocked(BlockedKind.Read)
    }

/**
 * What became of a resource whose real path (or its folder's) could not be found out, with
 * [failure]. A file that is not there is a file that could not be read; any other failure while
 * the session holds leaves its place unconfirmed.
 */
fun realPathLoss(failure: SftpFailure): ResourceLoss =
    when (failure) {
        is SftpFailure.SessionLost -> ResourceLoss.Lost
        is SftpFailure.ChannelTimeout -> ResourceLoss.Lost
        is SftpFailure.AlreadyClosed -> ResourceLoss.Lost
        is SftpFailure.NotFound -> ResourceLoss.Blocked(BlockedKind.Read)
        is SftpFailure.PermissionDenied -> ResourceLoss.Blocked(BlockedKind.Unverified)
        is SftpFailure.Other -> ResourceLoss.Blocked(BlockedKind.Unverified)
        is SftpFailure.Timeout -> ResourceLoss.Blocked(BlockedKind.Unverified)
        is SftpFailure.SubsystemUnavailable -> ResourceLoss.Blocked(BlockedKind.Unverified)
        is SftpFailure.EndedBeforeSftp -> ResourceLoss.Blocked(BlockedKind.Unverified)
        is SftpFailure.Cancelled -> ResourceLoss.Blocked(BlockedKind.Unverified)
        is SftpFailure.Ssh -> ResourceLoss.Blocked(BlockedKind.Unverified)
        is SftpFailure.UnknownSshTarget -> ResourceLoss.Blocked(BlockedKind.Unverified)
        is SftpFailure.NoSshSetup -> ResourceLoss.Blocked(BlockedKind.Unverified)
    }
