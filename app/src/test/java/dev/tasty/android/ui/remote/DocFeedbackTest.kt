package dev.tasty.android.ui.remote

import dev.tasty.android.net.OpenFailure
import dev.tasty.android.net.SshCause
import dev.tasty.android.remote.files.FileFormat
import dev.tasty.android.remote.files.SftpSessionState
import dev.tasty.android.remote.files.SizeLimit
import dev.tasty.android.remote.files.ViewerFailure
import dev.tasty.android.remote.viewer.BlockedKind
import dev.tasty.android.remote.viewer.WebViewFailure
import dev.tasty.android.ui.parts.FeedbackTone
import io.github.tasty_terminal.tasty.R
import org.junit.Assert.assertEquals
import org.junit.Test
import uniffi.tasty_net.SftpFailure
import uniffi.tasty_net.SshFailure

/**
 * The feedback of the document viewer against the design's frames: the connection and receiving
 * frames that take the document's place, the two failures of the document, and the lines of the
 * blocked band. Built without the native library: only feedback values are compared.
 */
class DocFeedbackTest {
    private val place = FeedbackPlace("build-box", 10) { FeedbackAction.TryAgain }
    private val tryAgain = listOf(FeedbackAction.TryAgain)
    private val reconnect = listOf(FeedbackAction.Reconnect)

    private fun error(
        title: Int,
        vararg args: Any,
        body: Words? = null,
        detail: FeedbackText? = null,
        actions: List<FeedbackAction> = emptyList(),
    ) = Feedback(FeedbackTone.Error, Words(title, args.toList()), body, detail, actions)

    private fun file(failure: SftpFailure) = DocFault.File(ViewerFailure.File(failure, SftpSessionState.Open))

    @Test
    fun everyFrameThatTakesTheDocumentsPlaceHasItsFeedback() {
        val frames =
            listOf(
                "doc-conn-background" to DocFault.Background to
                    Feedback(
                        FeedbackTone.Info,
                        words(R.string.conn_reopenable_title),
                        words(R.string.conn_background_body),
                    ),
                "doc-conn-no-network-closed" to DocFault.NoNetwork(back = false) to
                    Feedback(
                        FeedbackTone.Warning,
                        words(R.string.conn_no_network_title),
                        words(R.string.conn_no_network_closed),
                        actions = reconnect,
                    ),
                "doc-conn-network-back" to DocFault.NoNetwork(back = true) to
                    Feedback(
                        FeedbackTone.Info,
                        words(R.string.conn_reopenable_title),
                        words(R.string.conn_network_back_body),
                        actions = reconnect,
                    ),
                "doc-conn-network-changed" to DocFault.NetworkChanged to
                    Feedback(FeedbackTone.Warning, words(R.string.conn_network_changed_title), actions = reconnect),
                "doc-conn-channel-failed" to
                    DocFault.Open(OpenFailure.Ssh(SshCause.SessionRequestFailed(SshFailure.Session("lost")))) to
                    error(
                        R.string.conn_channel_failed_title,
                        body = words(R.string.conn_channel_failed_body),
                        actions = tryAgain,
                    ),
                "doc-conn-no-signal" to DocFault.Open(OpenFailure.NoSignals) to
                    error(
                        R.string.conn_no_signal_title,
                        body = words(R.string.conn_no_signal_body),
                        actions = tryAgain,
                    ),
                "doc-conn-host-gone" to DocFault.Open(OpenFailure.ProfileMissing) to
                    error(R.string.conn_profile_gone_title, actions = listOf(FeedbackAction.GoToRemote)),
                "doc-conn-auth" to
                    DocFault.Open(
                        OpenFailure.Ssh(
                            SshCause.AuthFailed(SshFailure.AuthFailed("me", "box", listOf("publickey"), emptyList())),
                        ),
                    ) to
                    error(R.string.conn_auth_failed, detail = details("publickey"), actions = tryAgain),
                "doc-conn-failed" to
                    DocFault.Open(
                        OpenFailure.Ssh(SshCause.ConnectFailed(SshFailure.Connect("box", 22u, "connection refused"))),
                    ) to
                    error(
                        R.string.conn_failed,
                        "build-box",
                        detail = details("connection refused"),
                        actions = tryAgain,
                    ),
                "doc-sftp-permission" to file(SftpFailure.PermissionDenied()) to
                    error(R.string.file_permission_denied),
                "doc-sftp-not-found" to file(SftpFailure.NotFound()) to error(R.string.file_not_found),
                "doc-sftp-lost" to file(SftpFailure.SessionLost()) to error(R.string.file_lost, actions = reconnect),
                "doc-sftp-timeout" to file(SftpFailure.Timeout()) to
                    error(R.string.file_timeout, 10L, actions = tryAgain),
                "doc-sftp-other" to file(SftpFailure.Other(4u, "Failure")) to
                    error(R.string.file_other, "4", detail = fromRemote("Failure")),
                "doc-sftp-other-no-code" to file(SftpFailure.Other(null, "unexpected end")) to
                    error(R.string.file_other_no_code, detail = details("unexpected end"), actions = reconnect),
                // The session the library closed under a read: as the image viewer, the SFTP
                // connection is called lost and Reconnect receives again.
                "doc-conn-session-lost" to
                    DocFault.File(ViewerFailure.File(SftpFailure.AlreadyClosed(), SftpSessionState.Lost)) to
                    error(R.string.file_lost, actions = reconnect),
            )
        for ((named, expected) in frames) {
            val (frame, fault) = named
            assertEquals(frame, expected, docFeedback(fault, "README.md", place))
        }
    }

    @Test
    fun theTwoFailuresOfTheDocumentNameTheirLimitAndExtension() {
        val limit = SizeLimit.DOCUMENT
        val over = docFeedback(DocFault.File(ViewerFailure.GrewTooLarge(limit.hard + 1, limit)), "trace.html", place)!!
        assertEquals(words(R.string.recv_over_title), over.title)
        assertEquals(words(R.string.recv_over_body_doc, FileValues.size(limit.hard)), over.body)
        assertEquals(emptyList<FeedbackAction>(), over.actions)

        val failed = docFeedback(DocFault.Doc(WebViewFailure.DocFailed(FileFormat.Svg)), "diagram.svg", place)!!
        assertEquals(failed(words(R.string.doc_failed_title), words(R.string.doc_failed_body, "svg")), failed)
        val upper = webViewFeedback(WebViewFailure.DocFailed(FileFormat.Html), "INDEX.HTM")
        assertEquals(words(R.string.doc_failed_body, "HTM"), upper.body)

        val gone = webViewFeedback(WebViewFailure.RendererGone(crashed = true), "a.md")
        assertEquals(words(R.string.doc_failed_title), gone.title)
        assertEquals(words(R.string.doc_renderer_gone_body), gone.body)
        assertEquals(listOf(FeedbackAction.TryAgain), gone.actions)
    }

    @Test
    fun theSizeWordsFollowTheLimitTheyName() {
        assertEquals(R.string.size_confirm_body_doc, sizeConfirmBody(SizeLimit.DOCUMENT))
        assertEquals(R.string.size_over_body_doc, sizeOverBody(SizeLimit.DOCUMENT))
        assertEquals(R.string.size_confirm_body_image, sizeConfirmBody(SizeLimit.IMAGE))
        assertEquals(R.string.size_over_body_image, sizeOverBody(SizeLimit.IMAGE))
        val tooLarge = ExplorerBand.TooLarge("trace.html", (SizeLimit.DOCUMENT.hard + 1).toULong(), SizeLimit.DOCUMENT)
        assertEquals(R.string.size_over_body_doc, explorerBandFeedback(tooLarge, place).body?.id)
    }

    @Test
    fun everyBlockedKindHasItsOwnLine() {
        val lines = BlockedKind.entries.map(::blockedLine)
        assertEquals(
            listOf(
                R.string.doc_blocked_web,
                R.string.doc_blocked_scheme,
                R.string.doc_blocked_outside,
                R.string.doc_blocked_unverified,
                R.string.doc_blocked_type,
                R.string.doc_blocked_read,
            ),
            lines,
        )
    }
}
